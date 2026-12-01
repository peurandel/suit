package prd.minecraft.suit.exosuit

import prd.minecraft.suit.bazaar.StaleResolutionAction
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
    suspend fun mintSuit(
        ownerUuid: UUID,
        spec: SuitMk1Spec = SuitMk1Spec.DEFAULT,
        actorUuid: UUID = ownerUuid,
        detail: String = "Minted ${spec.modelId}"
    ): SuitRecord {
        val revision = SuitBlueprintRegistry.resolve(spec.modelId)?.revision ?: 1
        return mintSuitInternal(
            ownerUuid = ownerUuid,
            modelId = spec.modelId,
            blueprintRevision = revision,
            maxFuel = spec.maxFuel,
            maxHeat = spec.maxHeat,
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
        actorUuid = actorUuid,
        detail = detail
    )

    private suspend fun mintSuitInternal(
        ownerUuid: UUID,
        modelId: String,
        blueprintRevision: Int,
        maxFuel: Int,
        maxHeat: Double,
        actorUuid: UUID,
        detail: String
    ): SuitRecord = db.dbQuery {
        val conn = jdbc()
        val suit = insertSuitRow(conn, ownerUuid, modelId, blueprintRevision, maxFuel, maxHeat)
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
        val revision = SuitBlueprintRegistry.resolve(spec.modelId)?.revision ?: 1
        return purchaseSuitInternal(
            buyerUuid = buyerUuid,
            modelId = spec.modelId,
            blueprintRevision = revision,
            maxFuel = spec.maxFuel,
            maxHeat = spec.maxHeat,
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
        price = price
    )

    private suspend fun purchaseSuitInternal(
        buyerUuid: UUID,
        modelId: String,
        blueprintRevision: Int,
        maxFuel: Int,
        maxHeat: Double,
        price: Long
    ): SuitRecord? = db.dbQuery {
        require(price > 0L) { "price must be positive" }
        val conn = jdbc()
        val balance = lockUserBalance(conn, buyerUuid)
        if (balance < price) {
            return@dbQuery null
        }

        updateUserBalance(conn, buyerUuid, balance - price)
        val suit = insertSuitRow(conn, buyerUuid, modelId, blueprintRevision, maxFuel, maxHeat)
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
     * Lists DELIVERING suits older than olderThanMinutes for operator audit (INV-CNC-005).
     * Strictly read-only: never modifies or auto-reissues stuck deliveries.
     */
    suspend fun findStaleSuitDeliveries(olderThanMinutes: Long = 5L): List<SuitRecord> = db.dbQuery {
        require(olderThanMinutes >= 0L) { "olderThanMinutes must be non-negative" }
        val cutoff = Timestamp.from(clock.instant().minusSeconds(olderThanMinutes * 60L))
        val sql = """
            SELECT * FROM suits
            WHERE delivery_status = 'DELIVERING'
              AND delivery_reserved_at IS NOT NULL
              AND delivery_reserved_at < ?
            ORDER BY delivery_reserved_at ASC, suit_uuid ASC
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
    suspend fun resolveStaleSuitDelivery(suitUuid: UUID, action: StaleResolutionAction): Boolean = db.dbQuery {
        val conn = jdbc()
        when (action) {
            StaleResolutionAction.CONFIRM_DELIVERED -> {
                val now = Timestamp.from(clock.instant())
                val sql = """
                    UPDATE suits
                    SET delivery_status = 'DELIVERED', delivered_at = ?
                    WHERE suit_uuid = ? AND delivery_status = 'DELIVERING'
                    RETURNING owner_uuid
                """.trimIndent()
                val ownerUuid = conn.prepareStatement(sql).use { stmt ->
                    stmt.setTimestamp(1, now)
                    stmt.setObject(2, suitUuid)
                    stmt.executeQuery().use { rs ->
                        if (!rs.next()) null else rs.getObject("owner_uuid", UUID::class.java)
                    }
                } ?: return@dbQuery false
                insertSuitEvent(conn, suitUuid, ownerUuid, SuitEventType.DELIVERED, "Manual stale delivery confirmation")
                true
            }

            StaleResolutionAction.REOPEN_AVAILABLE -> {
                val sql = """
                    UPDATE suits
                    SET delivery_status = 'AVAILABLE', delivery_token = NULL, delivery_reserved_at = NULL
                    WHERE suit_uuid = ? AND delivery_status = 'DELIVERING'
                """.trimIndent()
                conn.prepareStatement(sql).use { stmt ->
                    stmt.setObject(1, suitUuid)
                    stmt.executeUpdate() > 0
                }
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

        // Ensure actor exists in users so suit_events.actor_uuid FK never rolls back permadeath (C-4).
        ensureUserRow(conn, actorUuid)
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

    suspend fun listSuitsForOwner(ownerUuid: UUID): List<SuitRecord> = db.dbQuery {
        jdbc().prepareStatement(
            "SELECT * FROM suits WHERE owner_uuid = ? ORDER BY created_at DESC"
        ).use { stmt ->
            stmt.setObject(1, ownerUuid)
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

    private fun insertSuitRow(
        conn: Connection,
        ownerUuid: UUID,
        modelId: String,
        blueprintRevision: Int,
        maxFuel: Int,
        maxHeat: Double
    ): SuitRecord {
        val suitUuid = UUID.randomUUID()
        val now = Timestamp.from(clock.instant())
        val sql = """
            INSERT INTO suits (suit_uuid, owner_uuid, model_id, blueprint_revision, status, delivery_status, fuel, max_fuel, heat, max_heat, created_at)
            VALUES (?, ?, ?, ?, 'ACTIVE', 'AVAILABLE', ?, ?, 0.0, ?, ?)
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
