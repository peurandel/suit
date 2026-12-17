package prd.minecraft.suit.exosuit

import prd.minecraft.suit.config.DynamicParameterRegistry
import prd.minecraft.suit.config.SystemParameterSnapshot
import prd.minecraft.suit.core.economy.SuitEconomyApi
import prd.minecraft.suit.core.module.SuitResearchApi
import prd.minecraft.suit.core.persistence.OpsCircuitBreakerGate
import prd.minecraft.suit.core.persistence.StaleResolutionAction
import prd.minecraft.suit.core.persistence.staleCutoffTimestamp
import prd.minecraft.suit.database.DatabaseHandle
import prd.minecraft.suit.database.jdbcConnection
import java.sql.Connection
import java.sql.ResultSet
import java.sql.Timestamp
import java.sql.Types
import java.time.Clock
import java.util.UUID

sealed class SuitTuneResult {
    data class Success(val updatedSuit: SuitRecord, val feePaid: Long) : SuitTuneResult()
    data object NotFoundOrDestroyed : SuitTuneResult()
    data object Sealed : SuitTuneResult()
    data class StaleCarrierVersion(val expectedTuningCount: Int, val actualTuningCount: Int) : SuitTuneResult()
    data class InsufficientFunds(val required: Long, val currentBalance: Long) : SuitTuneResult()
}

data class StarterCoreGrantStatus(
    val userUuid: UUID,
    val remainingGrants: Int,
    val totalGranted: Int,
    val totalClaimed: Int,
    val activeCorePartId: String,
    val activeCoreDisplayName: String,
    val activeCoreSummary: String,
    val requiredResearchNode: String,
    val researchUnlocked: Boolean
)

sealed class StarterCoreClaimResult {
    data class Reserved(
        val core: SuitCoreRecord,
        val delivery: ArmoryDeliveryReservation,
        val remainingAfter: Int
    ) : StarterCoreClaimResult()

    data class NoGrantsRemaining(val totalGranted: Int, val totalClaimed: Int) : StarterCoreClaimResult()
    data class ResearchLocked(val requiredNodeKey: String) : StarterCoreClaimResult()
    data class InvalidCoreConfig(val corePartId: String) : StarterCoreClaimResult()
}

internal class ArmoryCircuitTrippedException(message: String) : IllegalStateException(message)

internal fun enforceArmoryCommitOpen() {
    if (OpsCircuitBreakerGate.isTrippedGlobal(OpsCircuitBreakerGate.GATE_ARMORY_COMMIT)) {
        val reason = OpsCircuitBreakerGate.reasonGlobal(OpsCircuitBreakerGate.GATE_ARMORY_COMMIT).orEmpty()
        throw ArmoryCircuitTrippedException("아머리 커밋이 긴급 동결(TRIPPED) 상태입니다${if (reason.isNotBlank()) ": $reason" else "."}")
    }
}

/**
 * PostgreSQL-backed Exosuit Physical Core ledger, Armory assembly, re-tuning, and 3-step delivery service.
 *
 * Guarantees:
 * - All DB work runs on `Dispatchers.IO` via [DatabaseHandle.dbQuery] (`INV-THR-001`).
 * - [purchaseCoreAndReserve] atomically debits `users.balance` (`FOR UPDATE`), inserts `suit_cores`,
 *   and creates a `DELIVERING` `armory_deliveries` package in a SINGLE transaction (`INV-CNC-002`, `INV-CNC-003`).
 * - [assembleSuitFromCoreAndReserve] atomically locks `suit_cores` (`FOR UPDATE`, `AVAILABLE`),
 *   inserts `suits` directly in `DELIVERING` with a fresh `delivery_token` + `assembly_idempotency_key`,
 *   promotes `suit_cores` to `ASSEMBLED` (verified at COMMIT by V6 bidirectional composite FKs),
 *   and appends `suit_events` in ONE transaction (`INV-CORE-ONCE`, `REQ-HARD-01`).
 * - [tuneExistingSuitWithDelivery] atomically updates `suits`, debits tuning fee under `users` `FOR UPDATE`,
 *   and inserts a `DELIVERING` `armory_deliveries` (`TUNED_OUTPUT`) row in ONE transaction (`REQ-HARD-02`).
 * - [finishArmoryDelivery] supports 0-item release back to `AVAILABLE`, partial delivery splitting via
 *   `parent_delivery_id` (`INV-INST-004`, `REQ-HARD-04`), and full `DELIVERED` confirmation (`INV-CNC-003`).
 */
class SuitArmoryService(
    private val db: DatabaseHandle,
    private val clock: Clock = Clock.systemUTC()
) {
    /**
     * Atomically debits [price] from [buyerUuid] and mints an `AVAILABLE` physical suit core record.
     * Kept for existing callers/tests; player-facing `/suit core buy` uses [purchaseCoreAndReserve].
     */
    suspend fun purchaseCore(
        buyerUuid: UUID,
        corePartId: String,
        priceOverride: Long? = null
    ): SuitCoreRecord? {
        enforceArmoryCommitOpen()
        return db.dbQuery {
            val coreDef = requireNotNull(SuitPartRegistry.findCore(corePartId)) {
                "Unknown active corePartId: $corePartId"
            }
            val price = priceOverride ?: coreDef.costCoins
            require(price > 0L) { "Core purchase price must be positive" }

            val conn = jdbc()
            SuitEconomyApi.ensureUserRow(conn, buyerUuid)
            if (SuitEconomyApi.tryDebitLocked(conn, buyerUuid, price) == null) {
                return@dbQuery null
            }

            insertCoreRow(conn, buyerUuid, coreDef, price)
        }
    }

    /**
     * Single-TX physical core purchase + `DELIVERING` `armory_deliveries` (`CORE_PURCHASE`) reservation
     * (`REQ-ALIGN-01`, `INV-CNC-002`, `INV-CNC-003`, `INV-CONS-006`).
     */
    suspend fun purchaseCoreAndReserve(
        buyerUuid: UUID,
        corePartId: String,
        priceOverride: Long? = null,
        idempotencyKey: UUID? = null
    ): CorePurchaseReservation? {
        enforceArmoryCommitOpen()
        return db.dbQuery {
            val coreDef = requireNotNull(SuitPartRegistry.findCore(corePartId)) {
                "Unknown active corePartId: $corePartId"
            }
            val price = priceOverride ?: coreDef.costCoins
            require(price > 0L) { "Core purchase price must be positive" }

            val conn = jdbc()
            SuitEconomyApi.ensureUserRow(conn, buyerUuid)
            if (idempotencyKey != null) {
                SuitEconomyApi.lockUserForNoKeyUpdate(conn, buyerUuid)
                val existing = findArmoryDeliveryByIdempotencyKey(conn, buyerUuid, idempotencyKey)
                if (existing != null) {
                    val decodedPayload = existing.decodePayload()
                    val coreEntry = decodedPayload.items.firstOrNull() as? ArmoryDeliveryItemEntry.PhysicalCore
                    val existingCore = coreEntry?.let { entry ->
                        conn.prepareStatement("SELECT * FROM suit_cores WHERE core_uuid = ?").use { stmt ->
                            stmt.setObject(1, entry.coreUuid)
                            stmt.executeQuery().use { rs -> if (rs.next()) rs.toCoreRecord() else null }
                        }
                    }
                    if (existingCore != null) {
                        return@dbQuery CorePurchaseReservation(
                            core = existingCore,
                            delivery = ArmoryDeliveryReservation(
                                deliveryId = existing.deliveryId,
                                ownerUuid = existing.ownerUuid,
                                suitUuid = existing.suitUuid,
                                packageType = existing.packageType,
                                payload = decodedPayload,
                                deliveryToken = existing.deliveryToken ?: existing.deliveryId
                            )
                        )
                    }
                }
            }
            if (SuitEconomyApi.tryDebitLocked(conn, buyerUuid, price) == null) {
                return@dbQuery null
            }
            val core = insertCoreRow(conn, buyerUuid, coreDef, price)
            val payload = ArmoryDeliveryPayload(
                listOf(ArmoryDeliveryItemEntry.PhysicalCore(core.coreUuid, coreDef))
            )
            val delivery = insertArmoryDeliveryRow(
                conn = conn,
                ownerUuid = buyerUuid,
                suitUuid = null,
                packageType = ArmoryDeliveryPackageType.CORE_PURCHASE,
                payload = payload,
                initialStatus = SuitDeliveryStatus.DELIVERING,
                idempotencyKey = idempotencyKey,
                parentDeliveryId = null
            )
            CorePurchaseReservation(
                core = core,
                delivery = ArmoryDeliveryReservation(
                    deliveryId = delivery.deliveryId,
                    ownerUuid = buyerUuid,
                    suitUuid = null,
                    packageType = ArmoryDeliveryPackageType.CORE_PURCHASE,
                    payload = payload,
                    deliveryToken = requireNotNull(delivery.deliveryToken)
                )
            )
        }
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
        val conn = jdbc()
        SuitEconomyApi.ensureUserRow(conn, mintedByUuid)
        insertCoreRow(conn, mintedByUuid, coreDef, 0L)
    }

    suspend fun getCore(coreUuid: UUID): SuitCoreRecord? = db.readOnlyJdbc { conn ->
        conn.prepareStatement("SELECT * FROM suit_cores WHERE core_uuid = ?").use { stmt ->
            stmt.setObject(1, coreUuid)
            stmt.executeQuery().use { rs ->
                if (rs.next()) rs.toCoreRecord() else null
            }
        }
    }

    suspend fun listAvailableCoresMintedBy(mintedByUuid: UUID): List<SuitCoreRecord> = db.readOnlyJdbc { conn ->
        conn.prepareStatement(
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
     * assembled suit row with full immutable snapshots (`INV-CORE-ONCE`, `INV-SPEC-IMMUTABLE`).
     */
    suspend fun assembleSuitFromCore(
        assemblerUuid: UUID,
        coreUuid: UUID,
        assembly: ComposedSuitAssembly,
        idempotencyKey: UUID? = null
    ): SuitRecord? = db.dbQuery {
        assembleSuitCoreInternal(
            conn = jdbc(),
            assemblerUuid = assemblerUuid,
            coreUuid = coreUuid,
            assembly = assembly,
            reserveImmediately = false,
            idempotencyKey = idempotencyKey
        )?.first
    }

    /**
     * Single-TX atomic core promotion + initial `DELIVERING` suit delivery reservation (`REQ-HARD-01`).
     * Eliminates the failure window between DB assembly commit and separate `reserveSuitDelivery`.
     */
    suspend fun assembleSuitFromCoreAndReserve(
        assemblerUuid: UUID,
        coreUuid: UUID,
        assembly: ComposedSuitAssembly,
        idempotencyKey: UUID? = null
    ): AssembledSuitReservation? = db.dbQuery {
        val pair = assembleSuitCoreInternal(
            conn = jdbc(),
            assemblerUuid = assemblerUuid,
            coreUuid = coreUuid,
            assembly = assembly,
            reserveImmediately = true,
            idempotencyKey = idempotencyKey
        ) ?: return@dbQuery null
        AssembledSuitReservation(suit = pair.first, reservation = requireNotNull(pair.second))
    }

    private fun assembleSuitCoreInternal(
        conn: Connection,
        assemblerUuid: UUID,
        coreUuid: UUID,
        assembly: ComposedSuitAssembly,
        reserveImmediately: Boolean,
        idempotencyKey: UUID?
    ): Pair<SuitRecord, SuitDeliveryReservation?>? {
        enforceArmoryCommitOpen()
        ensureUserRow(conn, assemblerUuid)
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
        } ?: return null

        if (lockedCorePartId != assembly.loadout.corePartId) {
            return null
        }

        val suitUuid = UUID.randomUUID()
        val now = Timestamp.from(clock.instant())
        val bakedSpecJson = assembly.bakedSpec.toJson()
        val loadoutJson = assembly.loadout.toJson()
        val armorSnapshotJson = assembly.armorSnapshot?.takeIf { !it.isEmpty }?.toJson()
        val deliveryStatus = if (reserveImmediately) SuitDeliveryStatus.DELIVERING else SuitDeliveryStatus.AVAILABLE
        val deliveryToken = if (reserveImmediately) UUID.randomUUID() else null
        val reservedAt = if (reserveImmediately) now else null
        val displayName = assembly.displayName.take(128)

        val suit = conn.prepareStatement(
            """
            INSERT INTO suits (
                suit_uuid, owner_uuid, model_id, blueprint_revision, status, delivery_status,
                delivery_token, delivery_reserved_at,
                fuel, max_fuel, heat, max_heat, created_at,
                core_uuid, deployment_mode, sealed, tuning_count,
                baked_spec_json, loadout_json, armor_snapshot_json,
                assembly_idempotency_key, display_name
            )
            VALUES (?, ?, ?, 1, 'ACTIVE', ?, ?, ?, ?, ?, 0.0, ?, ?, ?, ?, ?, 0, ?::jsonb, ?::jsonb, ?::jsonb, ?, ?)
            RETURNING *
            """.trimIndent()
        ).use { stmt ->
            stmt.setObject(1, suitUuid)
            stmt.setObject(2, assemblerUuid)
            stmt.setString(3, assembly.modelId)
            stmt.setString(4, deliveryStatus.name)
            stmt.setObject(5, deliveryToken)
            stmt.setTimestamp(6, reservedAt)
            stmt.setInt(7, assembly.bakedSpec.maxFuel)
            stmt.setInt(8, assembly.bakedSpec.maxFuel)
            stmt.setDouble(9, assembly.bakedSpec.maxHeat)
            stmt.setTimestamp(10, now)
            stmt.setObject(11, coreUuid)
            stmt.setString(12, assembly.deploymentMode.name)
            stmt.setBoolean(13, assembly.sealed)
            stmt.setString(14, bakedSpecJson)
            stmt.setString(15, loadoutJson)
            stmt.setString(16, armorSnapshotJson)
            stmt.setObject(17, idempotencyKey)
            stmt.setString(18, displayName)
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

        val reservation = if (reserveImmediately && deliveryToken != null) {
            SuitDeliveryReservation(
                suitUuid = suit.suitUuid,
                ownerUuid = suit.ownerUuid,
                modelId = suit.modelId,
                blueprintRevision = suit.blueprintRevision,
                deliveryToken = deliveryToken,
                deploymentMode = suit.deploymentMode,
                sealed = suit.sealed,
                tuningCount = suit.tuningCount,
                bakedSpecJson = suit.bakedSpecJson,
                loadoutJson = suit.loadoutJson,
                armorSnapshotJson = suit.armorSnapshotJson,
                displayName = suit.displayName
            )
        } else {
            null
        }
        return suit to reservation
    }

    /**
     * Re-tunes an existing `ACTIVE`, non-sealed suit at the Armory Workbench (`REQ-3A1-006`).
     * Kept for direct DB tests; GUI/workbench commits use [tuneExistingSuitWithDelivery] so tuned carrier
     * and detached parts/armor are atomically persisted for zero-loss disconnect/overflow recovery.
     */
    suspend fun tuneExistingSuit(
        actorUuid: UUID,
        suitUuid: UUID,
        updatedAssembly: ComposedSuitAssembly,
        tuningFeeCoins: Long,
        expectedTuningCount: Int? = null
    ): SuitTuneResult = db.dbQuery {
        when (
            val res = tuneExistingSuitInternal(
                conn = jdbc(),
                actorUuid = actorUuid,
                suitUuid = suitUuid,
                updatedAssembly = updatedAssembly,
                tuningFeeCoins = tuningFeeCoins,
                deliveryPayload = null,
                idempotencyKey = null,
                expectedTuningCount = expectedTuningCount
            )
        ) {
            is SuitTuneWithDeliveryResult.Success -> SuitTuneResult.Success(res.updatedSuit, res.feePaid)
            is SuitTuneWithDeliveryResult.InsufficientFunds -> SuitTuneResult.InsufficientFunds(res.required, res.currentBalance)
            is SuitTuneWithDeliveryResult.StaleCarrierVersion -> SuitTuneResult.StaleCarrierVersion(res.expectedTuningCount, res.actualTuningCount)
            SuitTuneWithDeliveryResult.Sealed -> SuitTuneResult.Sealed
            SuitTuneWithDeliveryResult.NotFoundOrDestroyed -> SuitTuneResult.NotFoundOrDestroyed
        }
    }

    /**
     * Single-TX re-tuning + persisted `DELIVERING` `armory_deliveries` (`TUNED_OUTPUT`) creation (`REQ-HARD-02`).
     * Guarantees that if the player disconnects or inventory overflows right after DB commit, the updated suit
     * carrier, detached `RECOVERABLE` parts, and detached 4-piece armor are never lost or duplicated.
     * When [expectedTuningCount] is provided, enforces optimistic CAS against `suits.tuning_count` under `FOR UPDATE`
     * so stale or duplicated carrier items cannot replay re-tuning or double-extract `RECOVERABLE` parts.
     */
    suspend fun tuneExistingSuitWithDelivery(
        actorUuid: UUID,
        suitUuid: UUID,
        updatedAssembly: ComposedSuitAssembly,
        tuningFeeCoins: Long,
        deliveryPayload: ArmoryDeliveryPayload,
        idempotencyKey: UUID? = null,
        expectedTuningCount: Int? = null
    ): SuitTuneWithDeliveryResult = db.dbQuery {
        tuneExistingSuitInternal(
            conn = jdbc(),
            actorUuid = actorUuid,
            suitUuid = suitUuid,
            updatedAssembly = updatedAssembly,
            tuningFeeCoins = tuningFeeCoins,
            deliveryPayload = deliveryPayload,
            idempotencyKey = idempotencyKey,
            expectedTuningCount = expectedTuningCount
        )
    }

    private fun tuneExistingSuitInternal(
        conn: Connection,
        actorUuid: UUID,
        suitUuid: UUID,
        updatedAssembly: ComposedSuitAssembly,
        tuningFeeCoins: Long,
        deliveryPayload: ArmoryDeliveryPayload?,
        idempotencyKey: UUID?,
        expectedTuningCount: Int?
    ): SuitTuneWithDeliveryResult {
        enforceArmoryCommitOpen()
        require(tuningFeeCoins >= 0L) { "tuningFeeCoins must be non-negative" }

        // M-12: Global lock DAG requires locking users (FOR NO KEY UPDATE) BEFORE suits (FOR UPDATE).
        SuitEconomyApi.ensureUserRow(conn, actorUuid)
        val lockedBalance = SuitEconomyApi.lockBalanceForNoKeyUpdate(conn, actorUuid)
            ?: error("User not found: $actorUuid")

        data class SuitLockRow(
            val status: SuitStatus,
            val deliveryStatus: SuitDeliveryStatus,
            val sealed: Boolean,
            val tuningCount: Int
        )
        val suitLockRow = conn.prepareStatement(
            """
            SELECT status, delivery_status, sealed, tuning_count
            FROM suits
            WHERE suit_uuid = ?
            FOR UPDATE
            """.trimIndent()
        ).use { stmt ->
            stmt.setObject(1, suitUuid)
            stmt.executeQuery().use { rs ->
                if (!rs.next()) null
                else SuitLockRow(
                    status = SuitStatus.valueOf(rs.getString("status")),
                    deliveryStatus = SuitDeliveryStatus.valueOf(rs.getString("delivery_status")),
                    sealed = rs.getBoolean("sealed"),
                    tuningCount = rs.getInt("tuning_count")
                )
            }
        } ?: return SuitTuneWithDeliveryResult.NotFoundOrDestroyed

        if (suitLockRow.status != SuitStatus.ACTIVE || suitLockRow.deliveryStatus != SuitDeliveryStatus.DELIVERED) {
            return SuitTuneWithDeliveryResult.NotFoundOrDestroyed
        }
        if (suitLockRow.sealed) {
            return SuitTuneWithDeliveryResult.Sealed
        }
        if (expectedTuningCount != null && suitLockRow.tuningCount != expectedTuningCount) {
            return SuitTuneWithDeliveryResult.StaleCarrierVersion(
                expectedTuningCount = expectedTuningCount,
                actualTuningCount = suitLockRow.tuningCount
            )
        }

        if (tuningFeeCoins > 0L) {
            if (lockedBalance < tuningFeeCoins || SuitEconomyApi.tryDebitLocked(conn, actorUuid, tuningFeeCoins) == null) {
                return SuitTuneWithDeliveryResult.InsufficientFunds(tuningFeeCoins, lockedBalance)
            }
        }

        val now = Timestamp.from(clock.instant())
        val bakedSpecJson = updatedAssembly.bakedSpec.toJson()
        val loadoutJson = updatedAssembly.loadout.toJson()
        val armorSnapshotJson = updatedAssembly.armorSnapshot?.takeIf { !it.isEmpty }?.toJson()
        val displayName = updatedAssembly.displayName.take(128)

        val updateSql = if (expectedTuningCount != null) {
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
                armor_snapshot_json = ?::jsonb,
                display_name = ?
            WHERE suit_uuid = ? AND status = 'ACTIVE' AND delivery_status = 'DELIVERED' AND sealed = FALSE AND tuning_count = ?
            RETURNING *
            """.trimIndent()
        } else {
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
                armor_snapshot_json = ?::jsonb,
                display_name = ?
            WHERE suit_uuid = ? AND status = 'ACTIVE' AND delivery_status = 'DELIVERED' AND sealed = FALSE
            RETURNING *
            """.trimIndent()
        }
        val updatedSuit = conn.prepareStatement(updateSql).use { stmt ->
            stmt.setInt(1, updatedAssembly.bakedSpec.maxFuel)
            stmt.setInt(2, updatedAssembly.bakedSpec.maxFuel)
            stmt.setDouble(3, updatedAssembly.bakedSpec.maxHeat)
            stmt.setDouble(4, updatedAssembly.bakedSpec.maxHeat)
            stmt.setString(5, updatedAssembly.deploymentMode.name)
            stmt.setBoolean(6, updatedAssembly.sealed)
            stmt.setString(7, bakedSpecJson)
            stmt.setString(8, loadoutJson)
            stmt.setString(9, armorSnapshotJson)
            stmt.setString(10, displayName)
            stmt.setObject(11, suitUuid)
            if (expectedTuningCount != null) {
                stmt.setInt(12, expectedTuningCount)
            }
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

        val reservation = if (deliveryPayload != null) {
            val syncedPayload = ArmoryDeliveryPayload(
                deliveryPayload.items.map { entry ->
                    if (entry is ArmoryDeliveryItemEntry.TunedSuitCarrier && entry.suitUuid == suitUuid) {
                        entry.copy(tuningCount = updatedSuit.tuningCount)
                    } else {
                        entry
                    }
                }
            )
            val deliveryRow = insertArmoryDeliveryRow(
                conn = conn,
                ownerUuid = actorUuid,
                suitUuid = suitUuid,
                packageType = ArmoryDeliveryPackageType.TUNED_OUTPUT,
                payload = syncedPayload,
                initialStatus = SuitDeliveryStatus.DELIVERING,
                idempotencyKey = idempotencyKey,
                parentDeliveryId = null
            )
            ArmoryDeliveryReservation(
                deliveryId = deliveryRow.deliveryId,
                ownerUuid = actorUuid,
                suitUuid = suitUuid,
                packageType = ArmoryDeliveryPackageType.TUNED_OUTPUT,
                payload = syncedPayload,
                deliveryToken = requireNotNull(deliveryRow.deliveryToken)
            )
        } else {
            ArmoryDeliveryReservation(
                deliveryId = UUID.randomUUID(),
                ownerUuid = actorUuid,
                suitUuid = suitUuid,
                packageType = ArmoryDeliveryPackageType.TUNED_OUTPUT,
                payload = ArmoryDeliveryPayload(emptyList()),
                deliveryToken = UUID.randomUUID()
            )
        }

        return SuitTuneWithDeliveryResult.Success(updatedSuit, tuningFeeCoins, reservation)
    }

    // --- armory_deliveries 3-step delivery persistence (INV-CNC-003 ~ 005, INV-INST-004) ---

    suspend fun createRollbackEscrowDelivery(
        ownerUuid: UUID,
        payload: ArmoryDeliveryPayload,
        suitUuid: UUID? = null,
        packageType: ArmoryDeliveryPackageType = ArmoryDeliveryPackageType.ROLLBACK_ESCROW,
        idempotencyKey: UUID? = null
    ): ArmoryDeliveryRecord = db.dbQuery {
        require(payload.items.isNotEmpty()) { "Rollback escrow payload must not be empty" }
        val conn = jdbc()
        // Ensure owner exists in users so armory_deliveries.owner_uuid FK never fails on early disconnect/death (C-5/C-6).
        ensureUserRow(conn, ownerUuid)
        if (idempotencyKey != null) {
            findArmoryDeliveryByIdempotencyKey(conn, ownerUuid, idempotencyKey)?.let { return@dbQuery it }
        }
        insertArmoryDeliveryRow(
            conn = conn,
            ownerUuid = ownerUuid,
            suitUuid = suitUuid,
            packageType = packageType,
            payload = payload,
            initialStatus = SuitDeliveryStatus.AVAILABLE,
            idempotencyKey = idempotencyKey,
            parentDeliveryId = null
        )
    }

    suspend fun reserveArmoryDelivery(
        ownerUuid: UUID,
        deliveryId: UUID
    ): ArmoryDeliveryReservation? {
        enforceArmoryCommitOpen()
        return db.dbQuery {
            val conn = jdbc()
            val existing = conn.prepareStatement(
                """
                SELECT suit_uuid, package_type, payload_json
                FROM armory_deliveries
                WHERE delivery_id = ? AND owner_uuid = ? AND delivery_status = 'AVAILABLE'
                FOR UPDATE
                """.trimIndent()
            ).use { stmt ->
                stmt.setObject(1, deliveryId)
                stmt.setObject(2, ownerUuid)
                stmt.executeQuery().use { rs ->
                    if (!rs.next()) null
                    else Triple(
                        rs.getObject("suit_uuid")?.let { it as UUID },
                        ArmoryDeliveryPackageType.valueOf(rs.getString("package_type")),
                        rs.getString("payload_json")
                    )
                }
            } ?: return@dbQuery null

            val token = UUID.randomUUID()
            val now = Timestamp.from(clock.instant())
            val updated = conn.prepareStatement(
                """
                UPDATE armory_deliveries
                SET delivery_status = 'DELIVERING', delivery_token = ?, delivery_reserved_at = ?
                WHERE delivery_id = ? AND owner_uuid = ? AND delivery_status = 'AVAILABLE'
                """.trimIndent()
            ).use { stmt ->
                stmt.setObject(1, token)
                stmt.setTimestamp(2, now)
                stmt.setObject(3, deliveryId)
                stmt.setObject(4, ownerUuid)
                stmt.executeUpdate()
            }
            if (updated == 0) return@dbQuery null

            val payload = ArmoryDeliveryPayload.fromJson(existing.third) ?: ArmoryDeliveryPayload(emptyList())
            ArmoryDeliveryReservation(
                deliveryId = deliveryId,
                ownerUuid = ownerUuid,
                suitUuid = existing.first,
                packageType = existing.second,
                payload = payload,
                deliveryToken = token
            )
        }
    }

    /**
     * Finalizes a `DELIVERING` armory package (`INV-CNC-003`, `INV-INST-004`, `REQ-HARD-04`):
     * - [deliveredEntries] == 0: releases token back to `AVAILABLE` so `/suit claim` can retry cleanly.
     * - [deliveredEntries] > 0 && [remainingPayload] non-empty: marks current row `DELIVERED` and inserts
     *   a linked child `AVAILABLE` row (`parent_delivery_id`) containing only the undelivered remainder.
     * - [deliveredEntries] > 0 && [remainingPayload] null/empty: marks row `DELIVERED`.
     */
    suspend fun finishArmoryDelivery(
        deliveryId: UUID,
        deliveryToken: UUID,
        deliveredEntries: Int,
        remainingPayload: ArmoryDeliveryPayload? = null
    ): ArmoryDeliveryFinishResult? = db.dbQuery {
        require(deliveredEntries >= 0) { "deliveredEntries must be non-negative" }
        val conn = jdbc()
        val locked = conn.prepareStatement(
            """
            SELECT owner_uuid, suit_uuid, package_type
            FROM armory_deliveries
            WHERE delivery_id = ? AND delivery_status = 'DELIVERING' AND delivery_token = ?
            FOR UPDATE
            """.trimIndent()
        ).use { stmt ->
            stmt.setObject(1, deliveryId)
            stmt.setObject(2, deliveryToken)
            stmt.executeQuery().use { rs ->
                if (!rs.next()) null
                else Triple(
                    rs.getObject("owner_uuid", UUID::class.java),
                    rs.getObject("suit_uuid")?.let { it as UUID },
                    ArmoryDeliveryPackageType.valueOf(rs.getString("package_type"))
                )
            }
        } ?: return@dbQuery null

        if (deliveredEntries == 0) {
            val released = conn.prepareStatement(
                """
                UPDATE armory_deliveries
                SET delivery_status = 'AVAILABLE', delivery_token = NULL, delivery_reserved_at = NULL
                WHERE delivery_id = ? AND delivery_status = 'DELIVERING' AND delivery_token = ?
                """.trimIndent()
            ).use { stmt ->
                stmt.setObject(1, deliveryId)
                stmt.setObject(2, deliveryToken)
                stmt.executeUpdate() > 0
            }
            return@dbQuery if (released) {
                ArmoryDeliveryFinishResult(0, null, releasedToAvailable = true)
            } else {
                null
            }
        }

        val now = Timestamp.from(clock.instant())
        val confirmed = conn.prepareStatement(
            """
            UPDATE armory_deliveries
            SET delivery_status = 'DELIVERED', delivery_token = NULL, delivered_at = ?
            WHERE delivery_id = ? AND delivery_status = 'DELIVERING' AND delivery_token = ?
            """.trimIndent()
        ).use { stmt ->
            stmt.setTimestamp(1, now)
            stmt.setObject(2, deliveryId)
            stmt.setObject(3, deliveryToken)
            stmt.executeUpdate()
        }
        if (confirmed == 0) return@dbQuery null

        val remainderId = if (remainingPayload != null && remainingPayload.items.isNotEmpty()) {
            val child = insertArmoryDeliveryRow(
                conn = conn,
                ownerUuid = locked.first,
                suitUuid = locked.second,
                packageType = locked.third,
                payload = remainingPayload,
                initialStatus = SuitDeliveryStatus.AVAILABLE,
                idempotencyKey = null,
                parentDeliveryId = deliveryId
            )
            child.deliveryId
        } else {
            null
        }

        ArmoryDeliveryFinishResult(
            deliveredCount = deliveredEntries,
            remainderDeliveryId = remainderId,
            releasedToAvailable = false
        )
    }

    suspend fun listClaimableArmoryDeliveries(ownerUuid: UUID): List<ArmoryDeliveryRecord> = db.readOnlyJdbc { conn ->
        conn.prepareStatement(
            """
            SELECT * FROM armory_deliveries
            WHERE owner_uuid = ? AND delivery_status = 'AVAILABLE'
            ORDER BY created_at ASC, delivery_id ASC
            """.trimIndent()
        ).use { stmt ->
            stmt.setObject(1, ownerUuid)
            stmt.executeQuery().use { rs ->
                buildList {
                    while (rs.next()) add(rs.toArmoryDeliveryRecord())
                }
            }
        }
    }

    suspend fun getArmoryDelivery(deliveryId: UUID): ArmoryDeliveryRecord? = db.readOnlyJdbc { conn ->
        conn.prepareStatement("SELECT * FROM armory_deliveries WHERE delivery_id = ?").use { stmt ->
            stmt.setObject(1, deliveryId)
            stmt.executeQuery().use { rs ->
                if (rs.next()) rs.toArmoryDeliveryRecord() else null
            }
        }
    }

    suspend fun findAssemblyByIdempotencyKey(idempotencyKey: UUID): SuitRecord? = db.readOnlyJdbc { conn ->
        conn.prepareStatement("SELECT * FROM suits WHERE assembly_idempotency_key = ?").use { stmt ->
            stmt.setObject(1, idempotencyKey)
            stmt.executeQuery().use { rs ->
                if (rs.next()) rs.toSuitRecord() else null
            }
        }
    }

    suspend fun findArmoryDeliveryByIdempotencyKey(idempotencyKey: UUID): ArmoryDeliveryRecord? = db.readOnlyJdbc { conn ->
        conn.prepareStatement("SELECT * FROM armory_deliveries WHERE idempotency_key = ?").use { stmt ->
            stmt.setObject(1, idempotencyKey)
            stmt.executeQuery().use { rs ->
                if (rs.next()) rs.toArmoryDeliveryRecord() else null
            }
        }
    }

    /**
     * Strictly read-only stale `DELIVERING` audit for `armory_deliveries` (`INV-CNC-005`).
     */
    suspend fun findStaleArmoryDeliveries(olderThanMinutes: Long = 5L): List<ArmoryDeliveryRecord> = db.readOnlyJdbc { conn ->
        val cutoff = staleCutoffTimestamp(clock, olderThanMinutes, SuitService.MAX_STALE_MINUTES)
        conn.prepareStatement(
            """
            SELECT * FROM armory_deliveries
            WHERE delivery_status = 'DELIVERING'
              AND delivery_reserved_at IS NOT NULL
              AND delivery_reserved_at < ?
            ORDER BY delivery_reserved_at ASC, delivery_id ASC
            LIMIT 200
            """.trimIndent()
        ).use { stmt ->
            stmt.setTimestamp(1, cutoff)
            stmt.executeQuery().use { rs ->
                buildList {
                    while (rs.next()) add(rs.toArmoryDeliveryRecord())
                }
            }
        }
    }

    /**
     * Explicit operator-only resolution for stuck `DELIVERING` armory packages (`INV-CNC-005`).
     */
    suspend fun resolveStaleArmoryDelivery(
        deliveryId: UUID,
        action: StaleResolutionAction,
        minAgeMinutes: Long? = null
    ): Boolean = db.dbQuery {
        val cutoff = minAgeMinutes?.let { staleCutoffTimestamp(clock, it, SuitService.MAX_STALE_MINUTES) }
        val conn = jdbc()
        when (action) {
            StaleResolutionAction.CONFIRM_DELIVERED -> {
                val now = Timestamp.from(clock.instant())
                val sql = if (cutoff != null) {
                    """
                    UPDATE armory_deliveries
                    SET delivery_status = 'DELIVERED', delivery_token = NULL, delivered_at = ?
                    WHERE delivery_id = ? AND delivery_status = 'DELIVERING'
                      AND delivery_reserved_at IS NOT NULL AND delivery_reserved_at < ?
                    """.trimIndent()
                } else {
                    """
                    UPDATE armory_deliveries
                    SET delivery_status = 'DELIVERED', delivery_token = NULL, delivered_at = ?
                    WHERE delivery_id = ? AND delivery_status = 'DELIVERING'
                    """.trimIndent()
                }
                conn.prepareStatement(sql).use { stmt ->
                    stmt.setTimestamp(1, now)
                    stmt.setObject(2, deliveryId)
                    if (cutoff != null) {
                        stmt.setTimestamp(3, cutoff)
                    }
                    stmt.executeUpdate() > 0
                }
            }

            StaleResolutionAction.REOPEN_AVAILABLE -> {
                val sql = if (cutoff != null) {
                    """
                    UPDATE armory_deliveries
                    SET delivery_status = 'AVAILABLE', delivery_token = NULL, delivery_reserved_at = NULL
                    WHERE delivery_id = ? AND delivery_status = 'DELIVERING'
                      AND delivery_reserved_at IS NOT NULL AND delivery_reserved_at < ?
                    """.trimIndent()
                } else {
                    """
                    UPDATE armory_deliveries
                    SET delivery_status = 'AVAILABLE', delivery_token = NULL, delivery_reserved_at = NULL
                    WHERE delivery_id = ? AND delivery_status = 'DELIVERING'
                    """.trimIndent()
                }
                conn.prepareStatement(sql).use { stmt ->
                    stmt.setObject(1, deliveryId)
                    if (cutoff != null) {
                        stmt.setTimestamp(2, cutoff)
                    }
                    stmt.executeUpdate() > 0
                }
            }
        }
    }

    /**
     * Explicit operator-only partial recovery for a stuck `DELIVERING` armory package (`INV-CNC-005`).
     * Marks the parent `DELIVERING` row `DELIVERED` (for items verified already inserted into player inventory)
     * and atomically creates a child `AVAILABLE` row (`parent_delivery_id = deliveryId`) containing ONLY
     * the operator-verified undelivered entries at [remainingIndices] (0-based into `payload.items`).
     *
     * Rejects empty or full-package index sets (use `CONFIRM_DELIVERED` or `REOPEN_AVAILABLE` respectively).
     * Returns the newly created child `AVAILABLE` delivery ID, or `null` if the row is not an eligible stale `DELIVERING` row.
     */
    suspend fun resolveStaleArmoryDeliveryPartial(
        deliveryId: UUID,
        remainingIndices: Set<Int>,
        minAgeMinutes: Long? = null
    ): UUID? = db.dbQuery {
        require(remainingIndices.isNotEmpty()) {
            "remainingIndices must not be empty (use CONFIRM_DELIVERED instead)"
        }
        minAgeMinutes?.let {
            require(it in 0L..SuitService.MAX_STALE_MINUTES) {
                "minAgeMinutes must be in 0..${SuitService.MAX_STALE_MINUTES}"
            }
        }
        val cutoff = minAgeMinutes?.let { Timestamp.from(clock.instant().minusSeconds(it * 60L)) }
        val conn = jdbc()
        val selectSql = if (cutoff != null) {
            """
            SELECT * FROM armory_deliveries
            WHERE delivery_id = ? AND delivery_status = 'DELIVERING'
              AND delivery_reserved_at IS NOT NULL AND delivery_reserved_at < ?
            FOR UPDATE
            """.trimIndent()
        } else {
            """
            SELECT * FROM armory_deliveries
            WHERE delivery_id = ? AND delivery_status = 'DELIVERING'
            FOR UPDATE
            """.trimIndent()
        }
        val locked = conn.prepareStatement(selectSql).use { stmt ->
            stmt.setObject(1, deliveryId)
            if (cutoff != null) {
                stmt.setTimestamp(2, cutoff)
            }
            stmt.executeQuery().use { rs ->
                if (rs.next()) rs.toArmoryDeliveryRecord() else null
            }
        } ?: return@dbQuery null

        val items = locked.decodePayload().items
        require(items.size >= 2) {
            "Cannot partial-split armory delivery $deliveryId with ${items.size} item(s); use CONFIRM_DELIVERED or REOPEN_AVAILABLE"
        }
        for (idx in remainingIndices) {
            require(idx in items.indices) {
                "Index $idx out of bounds for armory delivery $deliveryId (size=${items.size})"
            }
        }
        require(remainingIndices.size < items.size) {
            "All ${items.size} item(s) were selected as remaining; use REOPEN_AVAILABLE instead of partial split"
        }

        val remainingItems = remainingIndices.sorted().map { items[it] }
        val now = Timestamp.from(clock.instant())
        val updated = conn.prepareStatement(
            """
            UPDATE armory_deliveries
            SET delivery_status = 'DELIVERED', delivery_token = NULL, delivered_at = ?
            WHERE delivery_id = ? AND delivery_status = 'DELIVERING'
            """.trimIndent()
        ).use { stmt ->
            stmt.setTimestamp(1, now)
            stmt.setObject(2, deliveryId)
            stmt.executeUpdate()
        }
        if (updated == 0) return@dbQuery null

        val child = insertArmoryDeliveryRow(
            conn = conn,
            ownerUuid = locked.ownerUuid,
            suitUuid = locked.suitUuid,
            packageType = locked.packageType,
            payload = ArmoryDeliveryPayload(remainingItems),
            initialStatus = SuitDeliveryStatus.AVAILABLE,
            idempotencyKey = null,
            parentDeliveryId = deliveryId
        )
        child.deliveryId
    }

    suspend fun getStarterCoreGrantStatus(
        userUuid: UUID,
        snapshot: SystemParameterSnapshot = DynamicParameterRegistry.snapshot(),
        researchUnlockedChecker: (String) -> Boolean = { SuitResearchApi.isUnlocked(it) }
    ): StarterCoreGrantStatus {
        val corePartId = snapshot.starterCorePartId
        val reqNode = snapshot.starterCoreRequiredResearchNode
        val defaultGrants = snapshot.starterCoreDefaultGrants
        val coreDef = SuitPartRegistry.findCore(corePartId)
        val researchUnlocked = reqNode.equals("NONE", ignoreCase = true) || researchUnlockedChecker(reqNode)

        val row = db.readOnlyJdbc { conn ->
            conn.prepareStatement(
                "SELECT remaining_grants, total_granted, total_claimed FROM suit_starter_core_grants WHERE user_uuid = ?"
            ).use { st ->
                st.setObject(1, userUuid)
                st.executeQuery().use { rs ->
                    if (rs.next()) {
                        Triple(
                            rs.getInt("remaining_grants"),
                            rs.getInt("total_granted"),
                            rs.getInt("total_claimed")
                        )
                    } else null
                }
            }
        }
        return StarterCoreGrantStatus(
            userUuid = userUuid,
            remainingGrants = row?.first ?: defaultGrants,
            totalGranted = row?.second ?: defaultGrants,
            totalClaimed = row?.third ?: 0,
            activeCorePartId = corePartId,
            activeCoreDisplayName = coreDef?.displayName ?: corePartId,
            activeCoreSummary = coreDef?.summary ?: "등록된 코어 설명 없음",
            requiredResearchNode = reqNode,
            researchUnlocked = researchUnlocked
        )
    }

    suspend fun grantStarterCoreAllowance(
        targetUuid: UUID,
        delta: Int,
        actorUuid: UUID?,
        reason: String,
        snapshot: SystemParameterSnapshot = DynamicParameterRegistry.snapshot()
    ): Pair<Int, Int> {
        require(delta > 0) { "Starter core grant delta must be positive, got $delta" }
        val defaultGrants = snapshot.starterCoreDefaultGrants
        val now = Timestamp.from(clock.instant())
        return db.dbQuery {
            val conn = jdbc()
            val lockedUsers = buildList {
                add(targetUuid)
                if (actorUuid != null && actorUuid != targetUuid) add(actorUuid)
            }
            for (u in lockedUsers) {
                SuitEconomyApi.ensureUserRow(conn, u)
            }
            SuitEconomyApi.lockUsersCanonical(conn, lockedUsers)

            conn.prepareStatement(
                """
                INSERT INTO suit_starter_core_grants (
                    user_uuid, remaining_grants, total_granted, total_claimed, updated_at
                ) VALUES (?, ?, ?, 0, ?)
                ON CONFLICT (user_uuid) DO NOTHING
                """.trimIndent()
            ).use { st ->
                st.setObject(1, targetUuid)
                st.setInt(2, defaultGrants)
                st.setInt(3, defaultGrants)
                st.setTimestamp(4, now)
                st.executeUpdate()
            }

            conn.prepareStatement(
                "SELECT remaining_grants FROM suit_starter_core_grants WHERE user_uuid = ? FOR UPDATE"
            ).use { st ->
                st.setObject(1, targetUuid)
                st.executeQuery().close()
            }

            val updated = conn.prepareStatement(
                """
                UPDATE suit_starter_core_grants
                SET remaining_grants = remaining_grants + ?,
                    total_granted = total_granted + ?,
                    updated_at = ?
                WHERE user_uuid = ?
                RETURNING remaining_grants, total_granted
                """.trimIndent()
            ).use { st ->
                st.setInt(1, delta)
                st.setInt(2, delta)
                st.setTimestamp(3, now)
                st.setObject(4, targetUuid)
                st.executeQuery().use { rs ->
                    check(rs.next())
                    rs.getInt("remaining_grants") to rs.getInt("total_granted")
                }
            }

            conn.prepareStatement(
                """
                INSERT INTO suit_starter_core_grant_audit (
                    audit_id, user_uuid, action, delta, actor_uuid, core_uuid, core_part_id, reason, created_at
                ) VALUES (?, ?, 'OPS_GRANT', ?, ?, NULL, NULL, ?, ?)
                """.trimIndent()
            ).use { st ->
                st.setObject(1, UUID.randomUUID())
                st.setObject(2, targetUuid)
                st.setInt(3, delta)
                if (actorUuid != null) st.setObject(4, actorUuid) else st.setNull(4, Types.OTHER)
                st.setString(5, reason.trim().take(255))
                st.setTimestamp(6, now)
                st.executeUpdate()
            }
            updated
        }
    }

    suspend fun claimStarterCoreAndReserve(
        claimantUuid: UUID,
        idempotencyKey: UUID? = null,
        snapshot: SystemParameterSnapshot = DynamicParameterRegistry.snapshot(),
        researchUnlockedChecker: (String) -> Boolean = { SuitResearchApi.isUnlocked(it) }
    ): StarterCoreClaimResult {
        enforceArmoryCommitOpen()
        val corePartId = snapshot.starterCorePartId
        val reqNode = snapshot.starterCoreRequiredResearchNode
        val defaultGrants = snapshot.starterCoreDefaultGrants
        val coreDef = SuitPartRegistry.findCore(corePartId)
            ?: return StarterCoreClaimResult.InvalidCoreConfig(corePartId)
        if (!reqNode.equals("NONE", ignoreCase = true) && !researchUnlockedChecker(reqNode)) {
            return StarterCoreClaimResult.ResearchLocked(reqNode)
        }

        return db.dbQuery {
            val conn = jdbc()
            SuitEconomyApi.ensureUserRow(conn, claimantUuid)
            SuitEconomyApi.lockUserForNoKeyUpdate(conn, claimantUuid)

            conn.prepareStatement(
                """
                INSERT INTO suit_starter_core_grants (
                    user_uuid, remaining_grants, total_granted, total_claimed, updated_at
                ) VALUES (?, ?, ?, 0, ?)
                ON CONFLICT (user_uuid) DO NOTHING
                """.trimIndent()
            ).use { st ->
                val nowTs = Timestamp.from(clock.instant())
                st.setObject(1, claimantUuid)
                st.setInt(2, defaultGrants)
                st.setInt(3, defaultGrants)
                st.setTimestamp(4, nowTs)
                st.executeUpdate()
            }

            if (idempotencyKey != null) {
                val existing = findArmoryDeliveryByIdempotencyKey(conn, claimantUuid, idempotencyKey)
                if (existing != null) {
                    val decoded = existing.decodePayload()
                    val coreEntry = decoded.items.firstOrNull() as? ArmoryDeliveryItemEntry.PhysicalCore
                    val existingCore = coreEntry?.let { entry ->
                        conn.prepareStatement("SELECT * FROM suit_cores WHERE core_uuid = ?").use { stmt ->
                            stmt.setObject(1, entry.coreUuid)
                            stmt.executeQuery().use { rs -> if (rs.next()) rs.toCoreRecord() else null }
                        }
                    }
                    val rem = conn.prepareStatement(
                        "SELECT remaining_grants FROM suit_starter_core_grants WHERE user_uuid = ?"
                    ).use { st ->
                        st.setObject(1, claimantUuid)
                        st.executeQuery().use { rs -> if (rs.next()) rs.getInt("remaining_grants") else 0 }
                    }
                    if (existingCore != null) {
                        return@dbQuery StarterCoreClaimResult.Reserved(
                            core = existingCore,
                            delivery = ArmoryDeliveryReservation(
                                deliveryId = existing.deliveryId,
                                ownerUuid = existing.ownerUuid,
                                suitUuid = existing.suitUuid,
                                packageType = existing.packageType,
                                payload = decoded,
                                deliveryToken = existing.deliveryToken ?: existing.deliveryId
                            ),
                            remainingAfter = rem
                        )
                    }
                }
            }

            val grantRow = conn.prepareStatement(
                """
                SELECT remaining_grants, total_granted, total_claimed
                FROM suit_starter_core_grants
                WHERE user_uuid = ?
                FOR UPDATE
                """.trimIndent()
            ).use { st ->
                st.setObject(1, claimantUuid)
                st.executeQuery().use { rs ->
                    check(rs.next())
                    Triple(
                        rs.getInt("remaining_grants"),
                        rs.getInt("total_granted"),
                        rs.getInt("total_claimed")
                    )
                }
            }
            if (grantRow.first <= 0) {
                return@dbQuery StarterCoreClaimResult.NoGrantsRemaining(grantRow.second, grantRow.third)
            }

            val now = Timestamp.from(clock.instant())
            val remainingAfter = conn.prepareStatement(
                """
                UPDATE suit_starter_core_grants
                SET remaining_grants = remaining_grants - 1,
                    total_claimed = total_claimed + 1,
                    last_claimed_at = ?,
                    updated_at = ?
                WHERE user_uuid = ? AND remaining_grants > 0
                RETURNING remaining_grants
                """.trimIndent()
            ).use { st ->
                st.setTimestamp(1, now)
                st.setTimestamp(2, now)
                st.setObject(3, claimantUuid)
                st.executeQuery().use { rs ->
                    if (!rs.next()) return@dbQuery StarterCoreClaimResult.NoGrantsRemaining(grantRow.second, grantRow.third)
                    rs.getInt("remaining_grants")
                }
            }

            val core = insertCoreRow(conn, claimantUuid, coreDef, 0L)
            val payload = ArmoryDeliveryPayload(
                listOf(ArmoryDeliveryItemEntry.PhysicalCore(core.coreUuid, coreDef))
            )
            val delivery = insertArmoryDeliveryRow(
                conn = conn,
                ownerUuid = claimantUuid,
                suitUuid = null,
                packageType = ArmoryDeliveryPackageType.STARTER_CORE_GRANT,
                payload = payload,
                initialStatus = SuitDeliveryStatus.DELIVERING,
                idempotencyKey = idempotencyKey,
                parentDeliveryId = null
            )

            conn.prepareStatement(
                """
                INSERT INTO suit_starter_core_grant_audit (
                    audit_id, user_uuid, action, delta, actor_uuid, core_uuid, core_part_id, reason, created_at
                ) VALUES (?, ?, 'CLAIM', -1, ?, ?, ?, 'spawn starter core terminal claim', ?)
                """.trimIndent()
            ).use { st ->
                st.setObject(1, UUID.randomUUID())
                st.setObject(2, claimantUuid)
                st.setObject(3, claimantUuid)
                st.setObject(4, core.coreUuid)
                st.setString(5, coreDef.partId)
                st.setTimestamp(6, now)
                st.executeUpdate()
            }

            StarterCoreClaimResult.Reserved(
                core = core,
                delivery = ArmoryDeliveryReservation(
                    deliveryId = delivery.deliveryId,
                    ownerUuid = claimantUuid,
                    suitUuid = null,
                    packageType = ArmoryDeliveryPackageType.STARTER_CORE_GRANT,
                    payload = payload,
                    deliveryToken = delivery.deliveryToken ?: delivery.deliveryId
                ),
                remainingAfter = remainingAfter
            )
        }
    }

    // --- Internal JDBC helpers ---

    private fun prd.minecraft.suit.database.SuitTransaction.jdbc(): Connection = jdbcConnection()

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

    private fun findArmoryDeliveryByIdempotencyKey(
        conn: Connection,
        ownerUuid: UUID,
        idempotencyKey: UUID
    ): ArmoryDeliveryRecord? =
        conn.prepareStatement(
            "SELECT * FROM armory_deliveries WHERE idempotency_key = ? AND owner_uuid = ?"
        ).use { stmt ->
            stmt.setObject(1, idempotencyKey)
            stmt.setObject(2, ownerUuid)
            stmt.executeQuery().use { rs ->
                if (rs.next()) rs.toArmoryDeliveryRecord() else null
            }
        }

    private fun insertArmoryDeliveryRow(
        conn: Connection,
        ownerUuid: UUID,
        suitUuid: UUID?,
        packageType: ArmoryDeliveryPackageType,
        payload: ArmoryDeliveryPayload,
        initialStatus: SuitDeliveryStatus,
        idempotencyKey: UUID?,
        parentDeliveryId: UUID?
    ): ArmoryDeliveryRecord {
        val deliveryId = UUID.randomUUID()
        val now = Timestamp.from(clock.instant())
        val token = if (initialStatus == SuitDeliveryStatus.DELIVERING) UUID.randomUUID() else null
        val reservedAt = if (initialStatus == SuitDeliveryStatus.DELIVERING) now else null
        val sql = if (idempotencyKey != null) {
            """
            INSERT INTO armory_deliveries (
                delivery_id, idempotency_key, owner_uuid, suit_uuid, package_type,
                payload_json, delivery_status, delivery_token, delivery_reserved_at,
                parent_delivery_id, created_at
            )
            VALUES (?, ?, ?, ?, ?, ?::jsonb, ?, ?, ?, ?, ?)
            ON CONFLICT (idempotency_key) WHERE idempotency_key IS NOT NULL DO NOTHING
            RETURNING *
            """.trimIndent()
        } else {
            """
            INSERT INTO armory_deliveries (
                delivery_id, idempotency_key, owner_uuid, suit_uuid, package_type,
                payload_json, delivery_status, delivery_token, delivery_reserved_at,
                parent_delivery_id, created_at
            )
            VALUES (?, ?, ?, ?, ?, ?::jsonb, ?, ?, ?, ?, ?)
            RETURNING *
            """.trimIndent()
        }
        val inserted = conn.prepareStatement(sql).use { stmt ->
            stmt.setObject(1, deliveryId)
            stmt.setObject(2, idempotencyKey)
            stmt.setObject(3, ownerUuid)
            stmt.setObject(4, suitUuid)
            stmt.setString(5, packageType.name)
            stmt.setString(6, payload.toJson())
            stmt.setString(7, initialStatus.name)
            stmt.setObject(8, token)
            stmt.setTimestamp(9, reservedAt)
            stmt.setObject(10, parentDeliveryId)
            stmt.setTimestamp(11, now)
            stmt.executeQuery().use { rs ->
                if (rs.next()) rs.toArmoryDeliveryRecord() else null
            }
        }
        if (inserted != null) return inserted
        if (idempotencyKey != null) {
            return findArmoryDeliveryByIdempotencyKey(conn, ownerUuid, idempotencyKey)
                ?: error("Idempotency conflict on armory_deliveries for key=$idempotencyKey owned by another user")
        }
        error("Expected RETURNING row from armory_deliveries insert")
    }

    private fun ensureUserRow(conn: Connection, userUuid: UUID) = SuitEconomyApi.ensureUserRow(conn, userUuid)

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
        assembledAt = getTimestamp("assembled_at")?.toInstant(),
        destroyedAt = getTimestamp("destroyed_at")?.toInstant()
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
        armorSnapshotJson = getString("armor_snapshot_json"),
        displayName = getString("display_name")
    )

    private fun ResultSet.toArmoryDeliveryRecord(): ArmoryDeliveryRecord = ArmoryDeliveryRecord(
        deliveryId = getObject("delivery_id", UUID::class.java),
        idempotencyKey = getObject("idempotency_key")?.let { it as UUID },
        ownerUuid = getObject("owner_uuid", UUID::class.java),
        suitUuid = getObject("suit_uuid")?.let { it as UUID },
        packageType = ArmoryDeliveryPackageType.valueOf(getString("package_type")),
        payloadJson = getString("payload_json"),
        deliveryStatus = SuitDeliveryStatus.valueOf(getString("delivery_status")),
        deliveryToken = getObject("delivery_token")?.let { it as UUID },
        deliveryReservedAt = getTimestamp("delivery_reserved_at")?.toInstant(),
        deliveredAt = getTimestamp("delivered_at")?.toInstant(),
        parentDeliveryId = getObject("parent_delivery_id")?.let { it as UUID },
        createdAt = getTimestamp("created_at").toInstant()
    )
}
