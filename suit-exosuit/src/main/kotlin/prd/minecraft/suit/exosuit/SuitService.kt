package prd.minecraft.suit.exosuit

import prd.minecraft.suit.core.SuitCoreRuntime
import prd.minecraft.suit.core.persistence.StaleResolutionAction
import prd.minecraft.suit.database.DatabaseHandle
import java.sql.Connection
import java.sql.ResultSet
import java.sql.Timestamp
import java.time.Clock
import java.util.UUID

/**
 * PostgreSQL-backed Exosuit lifecycle & permadeath service.
 *
 * Guarantees:
 * - All DB operations execute on Dispatchers.IO via [DatabaseHandle.dbQuery] (INV-THR-001).
 * - [purchaseSuit] locks `users.balance` (`FOR UPDATE`) and debits atomically in the same
 *   transaction as minting the suit (INV-CNC-002, INV-CONS-004).
 * - [destroySuitOnDeath] locks the suit row (`FOR UPDATE`) and transitions `ACTIVE -> DESTROYED`
 *   at most once (idempotent under concurrent death/destruction triggers).
 */
class SuitService(
    private val db: DatabaseHandle,
    private val clock: Clock = Clock.systemUTC()
) {
    companion object {
        const val MAX_STALE_MINUTES: Long = 525_600L
    }

    suspend fun mintSuit(
        ownerUuid: UUID,
        spec: SuitMk1Spec = SuitMk1Spec.DEFAULT,
        actorUuid: UUID = ownerUuid,
        detail: String = "Minted ${spec.modelId}"
    ): SuitRecord {
        val resolvedBp = SuitBlueprintRegistry.resolve(spec.modelId)
        val revision = resolvedBp?.revision ?: 1
        val bakedSpecJson = (resolvedBp?.bakedSpec ?: spec.toBakedSpec()).toJson()
        return mintSuitInternal(
            ownerUuid = ownerUuid,
            modelId = spec.modelId,
            blueprintRevision = revision,
            maxFuel = spec.maxFuel,
            maxHeat = spec.maxHeat,
            bakedSpecJson = bakedSpecJson,
            displayName = spec.displayName,
            actorUuid = actorUuid,
            detail = detail
        )
    }

    suspend fun mintSuitFromBlueprint(
        ownerUuid: UUID,
        blueprint: SuitBlueprint,
        actorUuid: UUID = ownerUuid,
        detail: String = "Minted ${blueprint.blueprintId}@rev${blueprint.revision}"
    ): SuitRecord = mintSuitInternal(
        ownerUuid = ownerUuid,
        modelId = blueprint.blueprintId,
        blueprintRevision = blueprint.revision,
        maxFuel = blueprint.bakedSpec.maxFuel,
        maxHeat = blueprint.bakedSpec.maxHeat,
        bakedSpecJson = blueprint.bakedSpec.toJson(),
        displayName = blueprint.displayName,
        actorUuid = actorUuid,
        detail = detail
    )

    private suspend fun mintSuitInternal(
        ownerUuid: UUID,
        modelId: String,
        blueprintRevision: Int,
        maxFuel: Int,
        maxHeat: Double,
        bakedSpecJson: String?,
        displayName: String?,
        actorUuid: UUID,
        detail: String
    ): SuitRecord = db.dbQuery {
        val conn = jdbc()
        ensureUserRow(conn, ownerUuid)
        if (actorUuid != ownerUuid) {
            ensureUserRow(conn, actorUuid)
        }
        val suit = insertSuitRow(conn, ownerUuid, modelId, blueprintRevision, maxFuel, maxHeat, bakedSpecJson, displayName)
        insertSuitEvent(conn, suit.suitUuid, actorUuid, SuitEventType.MINTED, detail)
        suit
    }

    /**
     * Atomically debits [price] from [buyerUuid] and creates a new ACTIVE suit record.
     * Returns null if the buyer has insufficient balance (INV-CNC-002, INV-CONS-004).
     */
    suspend fun purchaseSuit(
        buyerUuid: UUID,
        spec: SuitMk1Spec = SuitMk1Spec.DEFAULT,
        price: Long = spec.purchasePrice
    ): SuitRecord? {
        val resolvedBp = SuitBlueprintRegistry.resolve(spec.modelId)
        val revision = resolvedBp?.revision ?: 1
        val bakedSpecJson = (resolvedBp?.bakedSpec ?: spec.toBakedSpec()).toJson()
        return purchaseSuitInternal(
            buyerUuid = buyerUuid,
            modelId = spec.modelId,
            blueprintRevision = revision,
            maxFuel = spec.maxFuel,
            maxHeat = spec.maxHeat,
            bakedSpecJson = bakedSpecJson,
            displayName = spec.displayName,
            price = price
        )
    }

    suspend fun purchaseSuitFromBlueprint(
        buyerUuid: UUID,
        blueprint: SuitBlueprint,
        price: Long = blueprint.purchasePrice
    ): SuitRecord? = purchaseSuitInternal(
        buyerUuid = buyerUuid,
        modelId = blueprint.blueprintId,
        blueprintRevision = blueprint.revision,
        maxFuel = blueprint.bakedSpec.maxFuel,
        maxHeat = blueprint.bakedSpec.maxHeat,
        bakedSpecJson = blueprint.bakedSpec.toJson(),
        displayName = blueprint.displayName,
        price = price
    )

    private suspend fun purchaseSuitInternal(
        buyerUuid: UUID,
        modelId: String,
        blueprintRevision: Int,
        maxFuel: Int,
        maxHeat: Double,
        bakedSpecJson: String?,
        displayName: String?,
        price: Long
    ): SuitRecord? = db.dbQuery {
        require(price > 0L) { "price must be positive" }
        val conn = jdbc()
        ensureUserRow(conn, buyerUuid)
        val balance = lockUserBalance(conn, buyerUuid)
        if (balance < price) {
            return@dbQuery null
        }

        updateUserBalance(conn, buyerUuid, balance - price)
        val suit = insertSuitRow(conn, buyerUuid, modelId, blueprintRevision, maxFuel, maxHeat, bakedSpecJson, displayName)
        insertSuitEvent(conn, suit.suitUuid, buyerUuid, SuitEventType.PURCHASED, "Purchased $modelId@rev$blueprintRevision for $price coins")
        suit
    }

    /**
     * Records an immutable REFUELED audit event after the carrier `ItemStack` has been refueled directly.
     * Runtime fuel state lives solely in `CUSTOM_DATA["suit"].runtime_state`; this method never mirrors
     * or overrides carrier fuel in PostgreSQL.
     */
    suspend fun recordRefuelAuditEvent(
        suitUuid: UUID,
        ownerUuid: UUID,
        previousFuel: Int,
        newFuel: Int
    ): Boolean = db.dbQuery {
        val conn = jdbc()
        val status = conn.prepareStatement(
            "SELECT status FROM suits WHERE suit_uuid = ? AND owner_uuid = ?"
        ).use { stmt ->
            stmt.setObject(1, suitUuid)
            stmt.setObject(2, ownerUuid)
            stmt.executeQuery().use { rs ->
                if (!rs.next()) null else rs.getString("status")
            }
        }
        if (status != SuitStatus.ACTIVE.name) {
            return@dbQuery false
        }
        insertSuitEvent(conn, suitUuid, ownerUuid, SuitEventType.REFUELED, "Fuel $previousFuel -> $newFuel")
        true
    }

    /**
     * Reserves an ACTIVE suit in AVAILABLE delivery state by issuing a single delivery token
     * and transitioning AVAILABLE -> DELIVERING (INV-CNC-003, INV-CNC-004).
     */
    suspend fun reserveSuitDelivery(ownerUuid: UUID, suitUuid: UUID): SuitDeliveryReservation? = db.dbQuery {
        val conn = jdbc()
        val selectSql = """
            SELECT model_id, blueprint_revision, deployment_mode, sealed, tuning_count,
                   baked_spec_json, loadout_json, armor_snapshot_json, display_name
            FROM suits
            WHERE suit_uuid = ? AND owner_uuid = ? AND status = 'ACTIVE' AND delivery_status = 'AVAILABLE'
            FOR UPDATE
        """.trimIndent()
        val row = conn.prepareStatement(selectSql).use { stmt ->
            stmt.setObject(1, suitUuid)
            stmt.setObject(2, ownerUuid)
            stmt.executeQuery().use { rs ->
                if (!rs.next()) null else SuitDeliveryReservation(
                    suitUuid = suitUuid,
                    ownerUuid = ownerUuid,
                    modelId = rs.getString("model_id"),
                    blueprintRevision = rs.getInt("blueprint_revision"),
                    deliveryToken = UUID.randomUUID(),
                    deploymentMode = rs.getString("deployment_mode")
                        ?.let { runCatching { SuitDeploymentMode.valueOf(it.uppercase()) }.getOrNull() }
                        ?: SuitDeploymentMode.DIRECT_CHEST,
                    sealed = rs.getBoolean("sealed"),
                    tuningCount = rs.getInt("tuning_count"),
                    bakedSpecJson = rs.getString("baked_spec_json"),
                    loadoutJson = rs.getString("loadout_json"),
                    armorSnapshotJson = rs.getString("armor_snapshot_json"),
                    displayName = rs.getString("display_name")
                )
            }
        } ?: return@dbQuery null

        val token = row.deliveryToken
        val now = Timestamp.from(clock.instant())
        val updateSql = """
            UPDATE suits
            SET delivery_status = 'DELIVERING', delivery_token = ?, delivery_reserved_at = ?
            WHERE suit_uuid = ? AND owner_uuid = ? AND status = 'ACTIVE' AND delivery_status = 'AVAILABLE'
        """.trimIndent()
        val updated = conn.prepareStatement(updateSql).use { stmt ->
            stmt.setObject(1, token)
            stmt.setTimestamp(2, now)
            stmt.setObject(3, suitUuid)
            stmt.setObject(4, ownerUuid)
            stmt.executeUpdate()
        }
        if (updated == 0) return@dbQuery null

        row
    }

    /**
     * Finalizes a DELIVERING suit using its issued delivery token (INV-CNC-003, INV-CONS-006, INV-INST-004).
     * - delivered == false: releases reservation back to AVAILABLE so the player can claim via /suit claim.
     * - delivered == true: marks DELIVERED and records SuitEventType.DELIVERED.
     */
    suspend fun finishSuitDelivery(
        suitUuid: UUID,
        deliveryToken: UUID,
        delivered: Boolean
    ): Boolean = db.dbQuery {
        val conn = jdbc()
        val selectSql = """
            SELECT owner_uuid
            FROM suits
            WHERE suit_uuid = ? AND delivery_status = 'DELIVERING' AND delivery_token = ?
            FOR UPDATE
        """.trimIndent()
        val ownerUuid = conn.prepareStatement(selectSql).use { stmt ->
            stmt.setObject(1, suitUuid)
            stmt.setObject(2, deliveryToken)
            stmt.executeQuery().use { rs ->
                if (!rs.next()) null else rs.getObject("owner_uuid", UUID::class.java)
            }
        } ?: return@dbQuery false

        if (!delivered) {
            val releaseSql = """
                UPDATE suits
                SET delivery_status = 'AVAILABLE', delivery_token = NULL, delivery_reserved_at = NULL
                WHERE suit_uuid = ? AND delivery_status = 'DELIVERING' AND delivery_token = ?
            """.trimIndent()
            return@dbQuery conn.prepareStatement(releaseSql).use { stmt ->
                stmt.setObject(1, suitUuid)
                stmt.setObject(2, deliveryToken)
                stmt.executeUpdate() > 0
            }
        }

        val now = Timestamp.from(clock.instant())
        val confirmSql = """
            UPDATE suits
            SET delivery_status = 'DELIVERED', delivered_at = ?
            WHERE suit_uuid = ? AND delivery_status = 'DELIVERING' AND delivery_token = ?
        """.trimIndent()
        val changed = conn.prepareStatement(confirmSql).use { stmt ->
            stmt.setTimestamp(1, now)
            stmt.setObject(2, suitUuid)
            stmt.setObject(3, deliveryToken)
            stmt.executeUpdate()
        }
        if (changed == 0) return@dbQuery false

        insertSuitEvent(conn, suitUuid, ownerUuid, SuitEventType.DELIVERED, "Delivered to inventory")
        true
    }

    suspend fun listClaimableSuitsForOwner(ownerUuid: UUID): List<SuitRecord> = db.dbQuery {
        jdbc().prepareStatement(
            """
            SELECT * FROM suits
            WHERE owner_uuid = ? AND status = 'ACTIVE' AND delivery_status = 'AVAILABLE'
            ORDER BY created_at ASC
            """.trimIndent()
        ).use { stmt ->
            stmt.setObject(1, ownerUuid)
            stmt.executeQuery().use { rs ->
                buildList {
                    while (rs.next()) add(rs.toSuitRecord())
                }
            }
        }
    }

    /**
     * Lists ACTIVE DELIVERING suits older than olderThanMinutes for operator audit (INV-CNC-005).
     * Strictly read-only: never modifies or auto-reissues stuck deliveries.
     */
    suspend fun findStaleSuitDeliveries(olderThanMinutes: Long = 5L): List<SuitRecord> = db.dbQuery {
        require(olderThanMinutes in 0L..MAX_STALE_MINUTES) {
            "olderThanMinutes must be in 0..$MAX_STALE_MINUTES"
        }
        val cutoff = Timestamp.from(clock.instant().minusSeconds(olderThanMinutes * 60L))
        val sql = """
            SELECT * FROM suits
            WHERE status = 'ACTIVE'
              AND delivery_status = 'DELIVERING'
              AND delivery_reserved_at IS NOT NULL
              AND delivery_reserved_at < ?
            ORDER BY delivery_reserved_at ASC, suit_uuid ASC
            LIMIT 200
        """.trimIndent()
        jdbc().prepareStatement(sql).use { stmt ->
            stmt.setTimestamp(1, cutoff)
            stmt.executeQuery().use { rs ->
                buildList {
                    while (rs.next()) add(rs.toSuitRecord())
                }
            }
        }
    }

    /**
     * Explicit operator-only resolution for a stuck DELIVERING suit (INV-CNC-005).
     */
    suspend fun resolveStaleSuitDelivery(
        suitUuid: UUID,
        action: StaleResolutionAction,
        minAgeMinutes: Long? = null,
        operatorUuid: UUID? = null
    ): Boolean = db.dbQuery {
        minAgeMinutes?.let {
            require(it in 0L..MAX_STALE_MINUTES) { "minAgeMinutes must be in 0..$MAX_STALE_MINUTES" }
        }
        val cutoff = minAgeMinutes?.let { Timestamp.from(clock.instant().minusSeconds(it * 60L)) }
        val conn = jdbc()
        when (action) {
            StaleResolutionAction.CONFIRM_DELIVERED -> {
                val now = Timestamp.from(clock.instant())
                val sql = if (cutoff != null) {
                    """
                    UPDATE suits
                    SET delivery_status = 'DELIVERED', delivered_at = ?
                    WHERE suit_uuid = ? AND delivery_status = 'DELIVERING'
                      AND delivery_reserved_at IS NOT NULL AND delivery_reserved_at < ?
                    RETURNING owner_uuid
                    """.trimIndent()
                } else {
                    """
                    UPDATE suits
                    SET delivery_status = 'DELIVERED', delivered_at = ?
                    WHERE suit_uuid = ? AND delivery_status = 'DELIVERING'
                    RETURNING owner_uuid
                    """.trimIndent()
                }
                val ownerUuid = conn.prepareStatement(sql).use { stmt ->
                    stmt.setTimestamp(1, now)
                    stmt.setObject(2, suitUuid)
                    if (cutoff != null) {
                        stmt.setTimestamp(3, cutoff)
                    }
                    stmt.executeQuery().use { rs ->
                        if (!rs.next()) null else rs.getObject("owner_uuid", UUID::class.java)
                    }
                } ?: return@dbQuery false
                val actor = operatorUuid ?: ownerUuid
                ensureUserRow(conn, actor)
                insertSuitEvent(conn, suitUuid, actor, SuitEventType.DELIVERED, "Manual stale delivery confirmation")
                SuitCoreRuntime.logger.warn(
                    "Operator {} manually resolved stale suit delivery {} with CONFIRM_DELIVERED",
                    actor, suitUuid
                )
                true
            }

            StaleResolutionAction.REOPEN_AVAILABLE -> {
                val sql = if (cutoff != null) {
                    """
                    UPDATE suits
                    SET delivery_status = 'AVAILABLE', delivery_token = NULL, delivery_reserved_at = NULL
                    WHERE suit_uuid = ? AND status = 'ACTIVE' AND delivery_status = 'DELIVERING'
                      AND delivery_reserved_at IS NOT NULL AND delivery_reserved_at < ?
                    """.trimIndent()
                } else {
                    """
                    UPDATE suits
                    SET delivery_status = 'AVAILABLE', delivery_token = NULL, delivery_reserved_at = NULL
                    WHERE suit_uuid = ? AND status = 'ACTIVE' AND delivery_status = 'DELIVERING'
                    """.trimIndent()
                }
                val reopened = conn.prepareStatement(sql).use { stmt ->
                    stmt.setObject(1, suitUuid)
                    if (cutoff != null) {
                        stmt.setTimestamp(2, cutoff)
                    }
                    stmt.executeUpdate() > 0
                }
                if (reopened) {
                    SuitCoreRuntime.logger.warn(
                        "Operator {} manually resolved stale suit delivery {} with REOPEN_AVAILABLE",
                        operatorUuid ?: "CONSOLE/SYSTEM", suitUuid
                    )
                }
                reopened
            }
        }
    }

    /**
     * Permanently destroys an ACTIVE suit upon pilot death (Phase 2 Permadeath pipeline).
     * Returns true if the suit transitioned ACTIVE -> DESTROYED, false if already DESTROYED or missing.
     */
    suspend fun destroySuitOnDeath(
        suitUuid: UUID,
        actorUuid: UUID,
        cause: String
    ): Boolean = db.dbQuery {
        val conn = jdbc()
        val selectSql = "SELECT status, core_uuid FROM suits WHERE suit_uuid = ? FOR UPDATE"
        val currentRow = conn.prepareStatement(selectSql).use { stmt ->
            stmt.setObject(1, suitUuid)
            stmt.executeQuery().use { rs ->
                if (!rs.next()) null else (
                    SuitStatus.valueOf(rs.getString("status")) to
                        rs.getObject("core_uuid")?.let { it as UUID }
                )
            }
        } ?: return@dbQuery false

        if (currentRow.first != SuitStatus.ACTIVE) {
            return@dbQuery false
        }

        val now = Timestamp.from(clock.instant())
        val normalizedCause = cause.trim().ifBlank { "unknown" }.take(64)
        val updateSql = """
            UPDATE suits
            SET status = 'DESTROYED', destroyed_at = ?, destruction_cause = ?
            WHERE suit_uuid = ? AND status = 'ACTIVE'
        """.trimIndent()
        val changed = conn.prepareStatement(updateSql).use { stmt ->
            stmt.setTimestamp(1, now)
            stmt.setString(2, normalizedCause)
            stmt.setObject(3, suitUuid)
            stmt.executeUpdate()
        }
        if (changed == 0) {
            return@dbQuery false
        }

        // Also mark linked physical core as permanently DESTROYED with destroyed_at (V6 CHECK, INV-CORE-ONCE, INV-DEATH-LOOT-ONCE)
        currentRow.second?.let { linkedCoreUuid ->
            conn.prepareStatement(
                "UPDATE suit_cores SET status = 'DESTROYED', destroyed_at = ? WHERE core_uuid = ?"
            ).use { stmt ->
                stmt.setTimestamp(1, now)
                stmt.setObject(2, linkedCoreUuid)
                stmt.executeUpdate()
            }
        }
        // Ensure actor exists in users so suit_events.actor_uuid and suit_docked_stands.claimed_by_uuid FKs never fail (C-4, AUD-32).
        ensureUserRow(conn, actorUuid)
        // AUD-32: Invalidate any active docked stand for this destroyed suit so it can never be resurrected
        conn.prepareStatement(
            "UPDATE suit_docked_stands SET status = 'CAPTURED', claimed_by_uuid = ?, resolved_at = ? WHERE suit_uuid = ? AND status = 'DOCKED'"
        ).use { stmt ->
            stmt.setObject(1, actorUuid)
            stmt.setTimestamp(2, now)
            stmt.setObject(3, suitUuid)
            stmt.executeUpdate()
        }
        insertSuitEvent(conn, suitUuid, actorUuid, SuitEventType.DESTROYED, "Pilot death: $normalizedCause")
        true
    }

    suspend fun getSuit(suitUuid: UUID): SuitRecord? = db.dbQuery {
        jdbc().prepareStatement("SELECT * FROM suits WHERE suit_uuid = ?").use { stmt ->
            stmt.setObject(1, suitUuid)
            stmt.executeQuery().use { rs ->
                if (rs.next()) rs.toSuitRecord() else null
            }
        }
    }

    suspend fun listSuitsForOwner(ownerUuid: UUID, limit: Int = 50): List<SuitRecord> = db.dbQuery {
        val boundedLimit = limit.coerceIn(1, 500)
        jdbc().prepareStatement(
            "SELECT * FROM suits WHERE owner_uuid = ? ORDER BY created_at DESC LIMIT ?"
        ).use { stmt ->
            stmt.setObject(1, ownerUuid)
            stmt.setInt(2, boundedLimit)
            stmt.executeQuery().use { rs ->
                buildList {
                    while (rs.next()) add(rs.toSuitRecord())
                }
            }
        }
    }

    suspend fun listEventsForSuit(suitUuid: UUID): List<SuitEventRecord> = db.dbQuery {
        jdbc().prepareStatement(
            "SELECT * FROM suit_events WHERE suit_uuid = ? ORDER BY created_at ASC, id ASC"
        ).use { stmt ->
            stmt.setObject(1, suitUuid)
            stmt.executeQuery().use { rs ->
                buildList {
                    while (rs.next()) {
                        add(
                            SuitEventRecord(
                                id = rs.getLong("id"),
                                suitUuid = rs.getObject("suit_uuid", UUID::class.java),
                                actorUuid = rs.getObject("actor_uuid", UUID::class.java),
                                eventType = SuitEventType.valueOf(rs.getString("event_type")),
                                detail = rs.getString("detail"),
                                createdAt = rs.getTimestamp("created_at").toInstant()
                            )
                        )
                    }
                }
            }
        }
    }

    // --- Internal JDBC helpers ---

    private fun org.jetbrains.exposed.v1.jdbc.JdbcTransaction.jdbc(): Connection =
        connection.connection as Connection

    private fun ensureUserRow(conn: Connection, userUuid: UUID) {
        val fallbackName = "u_${userUuid.toString().replace("-", "").take(16)}"
        conn.prepareStatement(
            """
            INSERT INTO users (uuid, username, balance, first_joined_at, last_seen_at)
            VALUES (?, ?, 0, NOW(), NOW())
            ON CONFLICT (uuid) DO NOTHING
            """.trimIndent()
        ).use { stmt ->
            stmt.setObject(1, userUuid)
            stmt.setString(2, fallbackName)
            stmt.executeUpdate()
        }
    }

    private fun lockUserBalance(conn: Connection, userUuid: UUID): Long {
        conn.prepareStatement("SELECT balance FROM users WHERE uuid = ? FOR NO KEY UPDATE").use { stmt ->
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

    private fun insertSuitRow(
        conn: Connection,
        ownerUuid: UUID,
        modelId: String,
        blueprintRevision: Int,
        maxFuel: Int,
        maxHeat: Double,
        bakedSpecJson: String? = null,
        displayName: String? = null
    ): SuitRecord {
        val suitUuid = UUID.randomUUID()
        val now = Timestamp.from(clock.instant())
        val normalizedDisplayName = displayName?.trim()?.takeIf { it.isNotBlank() }?.take(128)
        val sql = """
            INSERT INTO suits (
                suit_uuid, owner_uuid, model_id, blueprint_revision, status, delivery_status,
                fuel, max_fuel, heat, max_heat, created_at, baked_spec_json, display_name
            )
            VALUES (?, ?, ?, ?, 'ACTIVE', 'AVAILABLE', ?, ?, 0.0, ?, ?, ?::jsonb, ?)
            RETURNING *
        """.trimIndent()
        return conn.prepareStatement(sql).use { stmt ->
            stmt.setObject(1, suitUuid)
            stmt.setObject(2, ownerUuid)
            stmt.setString(3, modelId)
            stmt.setInt(4, blueprintRevision)
            stmt.setInt(5, maxFuel)
            stmt.setInt(6, maxFuel)
            stmt.setDouble(7, maxHeat)
            stmt.setTimestamp(8, now)
            stmt.setString(9, bakedSpecJson)
            stmt.setString(10, normalizedDisplayName)
            stmt.executeQuery().use { rs ->
                check(rs.next()) { "Expected RETURNING row from suits insert" }
                rs.toSuitRecord()
            }
        }
    }

    private fun insertSuitEvent(
        conn: Connection,
        suitUuid: UUID,
        actorUuid: UUID,
        eventType: SuitEventType,
        detail: String?
    ) {
        val sql = """
            INSERT INTO suit_events (suit_uuid, actor_uuid, event_type, detail, created_at)
            VALUES (?, ?, ?, ?, ?)
        """.trimIndent()
        conn.prepareStatement(sql).use { stmt ->
            stmt.setObject(1, suitUuid)
            stmt.setObject(2, actorUuid)
            stmt.setString(3, eventType.name)
            stmt.setString(4, detail)
            stmt.setTimestamp(5, Timestamp.from(clock.instant()))
            stmt.executeUpdate()
        }
    }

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
}
