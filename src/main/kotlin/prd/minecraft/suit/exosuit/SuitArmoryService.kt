package prd.minecraft.suit.exosuit

import prd.minecraft.suit.database.DatabaseHandle
import java.sql.Connection
import java.sql.ResultSet
import java.sql.Timestamp
import java.time.Clock
import java.util.UUID

sealed class SuitTuneResult {
    data class Success(val updatedSuit: SuitRecord, val feePaid: Long) : SuitTuneResult()
    data object NotFoundOrDestroyed : SuitTuneResult()
    data object Sealed : SuitTuneResult()
    data class InsufficientFunds(val required: Long, val currentBalance: Long) : SuitTuneResult()
}

/**
 * PostgreSQL-backed Exosuit Physical Core ledger, Armory assembly, and re-tuning service (Phase 3A-1 Redesign).
 *
 * Guarantees:
 * - All DB work runs on `Dispatchers.IO` via [DatabaseHandle.dbQuery] (`INV-THR-001`).
 * - [purchaseCore] locks `users.balance` (`FOR UPDATE`) and debits atomically (`INV-CNC-002`, `INV-CONS-004`).
 * - Physical cores are tradable (`minted_by_uuid` does NOT lock assembly to original buyer), while
 *   [assembleSuitFromCore] locks `suit_cores` (`FOR UPDATE`, `status = 'AVAILABLE'`) and promotes
 *   `AVAILABLE -> ASSEMBLED` in the same transaction as inserting `suits` with `uq_suits_core_uuid`
 *   (`INV-CORE-ONCE`, `REQ-3A1-002`).
 * - Full snapshots (`baked_spec_json`, `loadout_json`, `armor_snapshot_json`, `deployment_mode`, `sealed`)
 *   are persisted atomically on both assembly and re-tuning (`INV-SPEC-IMMUTABLE`, `REQ-3A1-007`).
 * - [tuneExistingSuit] rejects `sealed = true` suits, debits tuning fee under `users` `FOR UPDATE`,
 *   and increments `tuning_count` (`REQ-3A1-006`).
 */
class SuitArmoryService(
    private val db: DatabaseHandle,
    private val clock: Clock = Clock.systemUTC()
) {
    /**
     * Atomically debits [price] from [buyerUuid] and mints an `AVAILABLE` physical suit core record
     * with its mint-time `baked_core_spec_json`. Returns null if balance is insufficient.
     */
    suspend fun purchaseCore(
        buyerUuid: UUID,
        corePartId: String,
        priceOverride: Long? = null
    ): SuitCoreRecord? = db.dbQuery {
        val coreDef = requireNotNull(SuitPartRegistry.findCore(corePartId)) {
            "Unknown active corePartId: $corePartId"
        }
        val price = priceOverride ?: coreDef.costCoins
        require(price > 0L) { "Core purchase price must be positive" }

        val conn = jdbc()
        val balance = lockUserBalance(conn, buyerUuid)
        if (balance < price) {
            return@dbQuery null
        }

        updateUserBalance(conn, buyerUuid, balance - price)
        insertCoreRow(conn, buyerUuid, coreDef, price)
    }

    /**
     * Operator-only free physical core minting for testing or event rewards.
     */
    suspend fun mintCore(
        mintedByUuid: UUID,
        corePartId: String
    ): SuitCoreRecord = db.dbQuery {
        val coreDef = requireNotNull(SuitPartRegistry.findCore(corePartId)) {
            "Unknown active corePartId: $corePartId"
        }
        insertCoreRow(jdbc(), mintedByUuid, coreDef, 0L)
    }

    suspend fun getCore(coreUuid: UUID): SuitCoreRecord? = db.dbQuery {
        jdbc().prepareStatement("SELECT * FROM suit_cores WHERE core_uuid = ?").use { stmt ->
            stmt.setObject(1, coreUuid)
            stmt.executeQuery().use { rs ->
                if (rs.next()) rs.toCoreRecord() else null
            }
        }
    }

    suspend fun listAvailableCoresMintedBy(mintedByUuid: UUID): List<SuitCoreRecord> = db.dbQuery {
        jdbc().prepareStatement(
            """
            SELECT * FROM suit_cores
            WHERE minted_by_uuid = ? AND status = 'AVAILABLE'
            ORDER BY created_at ASC, core_uuid ASC
            """.trimIndent()
        ).use { stmt ->
            stmt.setObject(1, mintedByUuid)
            stmt.executeQuery().use { rs ->
                buildList {
                    while (rs.next()) add(rs.toCoreRecord())
                }
            }
        }
    }

    /**
     * Atomically promotes one tradable `AVAILABLE` physical core into a single `ACTIVE` / `AVAILABLE`
     * assembled suit row with full immutable snapshots (`INV-CORE-ONCE`, `INV-SPEC-IMMUTABLE`, `REQ-3A1-007`).
     *
     * Because physical cores are tradable, [assemblerUuid] may differ from `suit_cores.minted_by_uuid`.
     * Returns null if the core does not exist, is already `ASSEMBLED`/`DESTROYED`, or does not match
     * [assembly.loadout.corePartId].
     */
    suspend fun assembleSuitFromCore(
        assemblerUuid: UUID,
        coreUuid: UUID,
        assembly: ComposedSuitAssembly
    ): SuitRecord? = db.dbQuery {
        val conn = jdbc()
        val lockedCorePartId = conn.prepareStatement(
            """
            SELECT core_part_id
            FROM suit_cores
            WHERE core_uuid = ? AND status = 'AVAILABLE'
            FOR UPDATE
            """.trimIndent()
        ).use { stmt ->
            stmt.setObject(1, coreUuid)
            stmt.executeQuery().use { rs ->
                if (!rs.next()) null else rs.getString("core_part_id")
            }
        } ?: return@dbQuery null

        if (lockedCorePartId != assembly.loadout.corePartId) {
            return@dbQuery null
        }

        val suitUuid = UUID.randomUUID()
        val now = Timestamp.from(clock.instant())
        val bakedSpecJson = assembly.bakedSpec.toJson()
        val loadoutJson = assembly.loadout.toJson()
        val armorSnapshotJson = assembly.armorSnapshot?.takeIf { !it.isEmpty }?.toJson()

        val suit = conn.prepareStatement(
            """
            INSERT INTO suits (
                suit_uuid, owner_uuid, model_id, blueprint_revision, status, delivery_status,
                fuel, max_fuel, heat, max_heat, created_at,
                core_uuid, deployment_mode, sealed, tuning_count,
                baked_spec_json, loadout_json, armor_snapshot_json
            )
            VALUES (?, ?, ?, 1, 'ACTIVE', 'AVAILABLE', ?, ?, 0.0, ?, ?, ?, ?, ?, 0, ?::jsonb, ?::jsonb, ?::jsonb)
            RETURNING *
            """.trimIndent()
        ).use { stmt ->
            stmt.setObject(1, suitUuid)
            stmt.setObject(2, assemblerUuid)
            stmt.setString(3, assembly.modelId)
            stmt.setInt(4, assembly.bakedSpec.maxFuel)
            stmt.setInt(5, assembly.bakedSpec.maxFuel)
            stmt.setDouble(6, assembly.bakedSpec.maxHeat)
            stmt.setTimestamp(7, now)
            stmt.setObject(8, coreUuid)
            stmt.setString(9, assembly.deploymentMode.name)
            stmt.setBoolean(10, assembly.sealed)
            stmt.setString(11, bakedSpecJson)
            stmt.setString(12, loadoutJson)
            stmt.setString(13, armorSnapshotJson)
            stmt.executeQuery().use { rs ->
                check(rs.next()) { "Expected RETURNING row from suits insert" }
                rs.toSuitRecord()
            }
        }

        val promotedRows = conn.prepareStatement(
            """
            UPDATE suit_cores
            SET status = 'ASSEMBLED', assembled_suit_uuid = ?, assembled_at = ?
            WHERE core_uuid = ? AND status = 'AVAILABLE'
            """.trimIndent()
        ).use { stmt ->
            stmt.setObject(1, suitUuid)
            stmt.setTimestamp(2, now)
            stmt.setObject(3, coreUuid)
            stmt.executeUpdate()
        }
        check(promotedRows == 1) { "Failed to promote locked suit_core $coreUuid to ASSEMBLED" }

        val detail = "Assembled from core=${coreUuid.toString().take(8)} " +
            "[core=${assembly.loadout.corePartId}, armor=${assembly.loadout.armorPartId}, " +
            "prop=${assembly.loadout.propulsionPartId}, frame=${assembly.loadout.framePartId}, " +
            "muzzle=${assembly.loadout.muzzlePartId}, tactical=${assembly.loadout.tacticalPartIds.joinToString(",")}, " +
            "software=${assembly.loadout.softwarePartIds.joinToString(",")}, mode=${assembly.deploymentMode}]"
        insertSuitEvent(conn, suitUuid, assemblerUuid, SuitEventType.ASSEMBLED, detail, now)
        if (assembly.sealed) {
            insertSuitEvent(conn, suitUuid, assemblerUuid, SuitEventType.SEALED, "Sealed on shipment by core policy", now)
        }

        suit
    }

    /**
     * Re-tunes an existing `ACTIVE`, non-sealed suit at the Armory Workbench (`REQ-3A1-006`, `INV-PART-CONSERVATION`).
     * Atomically locks the suit row (`FOR UPDATE`), verifies `!sealed`, debits [tuningFeeCoins] under
     * `users` `FOR UPDATE` (`INV-CNC-002`), updates full snapshots, increments `tuning_count`, and records `TUNED`.
     */
    suspend fun tuneExistingSuit(
        actorUuid: UUID,
        suitUuid: UUID,
        updatedAssembly: ComposedSuitAssembly,
        tuningFeeCoins: Long
    ): SuitTuneResult = db.dbQuery {
        require(tuningFeeCoins >= 0L) { "tuningFeeCoins must be non-negative" }
        val conn = jdbc()

        val suitLockRow = conn.prepareStatement(
            """
            SELECT status, sealed, tuning_count
            FROM suits
            WHERE suit_uuid = ?
            FOR UPDATE
            """.trimIndent()
        ).use { stmt ->
            stmt.setObject(1, suitUuid)
            stmt.executeQuery().use { rs ->
                if (!rs.next()) null
                else Triple(
                    SuitStatus.valueOf(rs.getString("status")),
                    rs.getBoolean("sealed"),
                    rs.getInt("tuning_count")
                )
            }
        } ?: return@dbQuery SuitTuneResult.NotFoundOrDestroyed

        if (suitLockRow.first != SuitStatus.ACTIVE) {
            return@dbQuery SuitTuneResult.NotFoundOrDestroyed
        }
        if (suitLockRow.second) {
            return@dbQuery SuitTuneResult.Sealed
        }

        if (tuningFeeCoins > 0L) {
            val balance = lockUserBalance(conn, actorUuid)
            if (balance < tuningFeeCoins) {
                return@dbQuery SuitTuneResult.InsufficientFunds(tuningFeeCoins, balance)
            }
            updateUserBalance(conn, actorUuid, balance - tuningFeeCoins)
        }

        val now = Timestamp.from(clock.instant())
        val bakedSpecJson = updatedAssembly.bakedSpec.toJson()
        val loadoutJson = updatedAssembly.loadout.toJson()
        val armorSnapshotJson = updatedAssembly.armorSnapshot?.takeIf { !it.isEmpty }?.toJson()

        val updatedSuit = conn.prepareStatement(
            """
            UPDATE suits
            SET max_fuel = ?,
                fuel = LEAST(fuel, ?),
                max_heat = ?,
                heat = LEAST(heat, ?),
                deployment_mode = ?,
                sealed = ?,
                tuning_count = tuning_count + 1,
                baked_spec_json = ?::jsonb,
                loadout_json = ?::jsonb,
                armor_snapshot_json = ?::jsonb
            WHERE suit_uuid = ? AND status = 'ACTIVE' AND sealed = FALSE
            RETURNING *
            """.trimIndent()
        ).use { stmt ->
            stmt.setInt(1, updatedAssembly.bakedSpec.maxFuel)
            stmt.setInt(2, updatedAssembly.bakedSpec.maxFuel)
            stmt.setDouble(3, updatedAssembly.bakedSpec.maxHeat)
            stmt.setDouble(4, updatedAssembly.bakedSpec.maxHeat)
            stmt.setString(5, updatedAssembly.deploymentMode.name)
            stmt.setBoolean(6, updatedAssembly.sealed)
            stmt.setString(7, bakedSpecJson)
            stmt.setString(8, loadoutJson)
            stmt.setString(9, armorSnapshotJson)
            stmt.setObject(10, suitUuid)
            stmt.executeQuery().use { rs ->
                check(rs.next()) { "Expected RETURNING row from suits tune update" }
                rs.toSuitRecord()
            }
        }

        insertSuitEvent(
            conn,
            suitUuid,
            actorUuid,
            SuitEventType.TUNED,
            "Tuned #${updatedSuit.tuningCount} (fee=$tuningFeeCoins) [muzzle=${updatedAssembly.loadout.muzzlePartId}, armor=${updatedAssembly.loadout.armorPartId}]",
            now
        )
        if (updatedSuit.sealed) {
            insertSuitEvent(conn, suitUuid, actorUuid, SuitEventType.SEALED, "Sealed after tuning #${updatedSuit.tuningCount}", now)
        }

        SuitTuneResult.Success(updatedSuit, tuningFeeCoins)
    }

    private fun org.jetbrains.exposed.v1.jdbc.JdbcTransaction.jdbc(): Connection =
        connection.connection as Connection

    private fun lockUserBalance(conn: Connection, userUuid: UUID): Long {
        conn.prepareStatement("SELECT balance FROM users WHERE uuid = ? FOR UPDATE").use { stmt ->
            stmt.setObject(1, userUuid)
            stmt.executeQuery().use { rs ->
                check(rs.next()) { "User not found: $userUuid" }
                return rs.getLong("balance")
            }
        }
    }

    private fun updateUserBalance(conn: Connection, userUuid: UUID, newBalance: Long) {
        require(newBalance >= 0L) { "balance cannot be negative" }
        conn.prepareStatement("UPDATE users SET balance = ? WHERE uuid = ?").use { stmt ->
            stmt.setLong(1, newBalance)
            stmt.setObject(2, userUuid)
            stmt.executeUpdate()
        }
    }

    private fun insertCoreRow(
        conn: Connection,
        mintedByUuid: UUID,
        coreDef: SuitPartDefinition,
        price: Long
    ): SuitCoreRecord {
        val coreUuid = UUID.randomUUID()
        val now = Timestamp.from(clock.instant())
        val sql = """
            INSERT INTO suit_cores (
                core_uuid, core_part_id, core_part_revision, minted_by_uuid,
                baked_core_spec_json, status, purchase_price, created_at
            )
            VALUES (?, ?, ?, ?, ?::jsonb, 'AVAILABLE', ?, ?)
            RETURNING *
        """.trimIndent()
        return conn.prepareStatement(sql).use { stmt ->
            stmt.setObject(1, coreUuid)
            stmt.setString(2, coreDef.partId)
            stmt.setInt(3, coreDef.revision)
            stmt.setObject(4, mintedByUuid)
            stmt.setString(5, coreDef.toFullJson())
            stmt.setLong(6, price)
            stmt.setTimestamp(7, now)
            stmt.executeQuery().use { rs ->
                check(rs.next()) { "Expected RETURNING row from suit_cores insert" }
                rs.toCoreRecord()
            }
        }
    }

    private fun insertSuitEvent(
        conn: Connection,
        suitUuid: UUID,
        actorUuid: UUID,
        eventType: SuitEventType,
        detail: String,
        now: Timestamp
    ) {
        conn.prepareStatement(
            """
            INSERT INTO suit_events (suit_uuid, actor_uuid, event_type, detail, created_at)
            VALUES (?, ?, ?, ?, ?)
            """.trimIndent()
        ).use { stmt ->
            stmt.setObject(1, suitUuid)
            stmt.setObject(2, actorUuid)
            stmt.setString(3, eventType.name)
            stmt.setString(4, detail)
            stmt.setTimestamp(5, now)
            stmt.executeUpdate()
        }
    }

    private fun ResultSet.toCoreRecord(): SuitCoreRecord = SuitCoreRecord(
        coreUuid = getObject("core_uuid", UUID::class.java),
        corePartId = getString("core_part_id"),
        corePartRevision = getInt("core_part_revision"),
        mintedByUuid = getObject("minted_by_uuid", UUID::class.java),
        bakedCoreSpecJson = getString("baked_core_spec_json"),
        status = SuitCoreStatus.valueOf(getString("status")),
        assembledSuitUuid = getObject("assembled_suit_uuid")?.let { it as UUID },
        purchasePrice = getLong("purchase_price"),
        createdAt = getTimestamp("created_at").toInstant(),
        assembledAt = getTimestamp("assembled_at")?.toInstant()
    )

    private fun ResultSet.toSuitRecord(): SuitRecord = SuitRecord(
        suitUuid = getObject("suit_uuid", UUID::class.java),
        ownerUuid = getObject("owner_uuid", UUID::class.java),
        modelId = getString("model_id"),
        blueprintRevision = getInt("blueprint_revision"),
        status = SuitStatus.valueOf(getString("status")),
        deliveryStatus = SuitDeliveryStatus.valueOf(getString("delivery_status")),
        deliveryToken = getObject("delivery_token")?.let { it as UUID },
        deliveryReservedAt = getTimestamp("delivery_reserved_at")?.toInstant(),
        deliveredAt = getTimestamp("delivered_at")?.toInstant(),
        fuel = getInt("fuel"),
        maxFuel = getInt("max_fuel"),
        heat = getDouble("heat"),
        maxHeat = getDouble("max_heat"),
        createdAt = getTimestamp("created_at").toInstant(),
        destroyedAt = getTimestamp("destroyed_at")?.toInstant(),
        destructionCause = getString("destruction_cause"),
        coreUuid = getObject("core_uuid")?.let { it as UUID },
        deploymentMode = getString("deployment_mode")
            ?.let { runCatching { SuitDeploymentMode.valueOf(it.uppercase()) }.getOrNull() }
            ?: SuitDeploymentMode.DIRECT_CHEST,
        sealed = getBoolean("sealed"),
        tuningCount = getInt("tuning_count"),
        bakedSpecJson = getString("baked_spec_json"),
        loadoutJson = getString("loadout_json"),
        armorSnapshotJson = getString("armor_snapshot_json")
    )
}
