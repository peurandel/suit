package prd.minecraft.suit.storage

import prd.minecraft.suit.core.economy.SuitEconomyApi
import prd.minecraft.suit.core.persistence.OpsCircuitBreakerGate
import prd.minecraft.suit.core.persistence.StaleResolutionAction
import prd.minecraft.suit.database.DatabaseHandle
import prd.minecraft.suit.database.fetchDbNow
import prd.minecraft.suit.database.jdbcConnection
import java.sql.Connection
import java.sql.ResultSet
import java.sql.Timestamp
import java.sql.Types
import java.time.Clock
import java.time.Instant
import java.util.UUID

/**
 * PostgreSQL SSOT service for `:suit-storage` (`ADR-018`, `INV-STR-001 ~ 003`, `INV-CNC-003`, `INV-CNC-005`).
 *
 * Lock DAG: `users (FOR NO KEY UPDATE)` -> `storage_containers (FOR UPDATE)` -> `storage_entries (FOR UPDATE)`
 * -> `storage_deliveries (FOR UPDATE)`.
 */
class StorageService(
    private val db: DatabaseHandle,
    private val clock: Clock = Clock.systemUTC()
) {
    companion object {
        const val DEFAULT_MOTHERSHIP_SLOTS: Int = 27
        const val MAX_SLOTS: Int = 1024
        const val MAX_STALE_MINUTES: Long = 525_600L
    }

    suspend fun ensureMothershipPersonalContainer(
        ownerUuid: UUID,
        defaultSlots: Int = DEFAULT_MOTHERSHIP_SLOTS
    ): StorageContainerRecord = db.dbQuery {
        require(defaultSlots in 0..MAX_SLOTS) { "defaultSlots must be in 0..$MAX_SLOTS" }
        val conn = jdbcConnection()
        SuitEconomyApi.ensureUserRow(conn, ownerUuid)
        SuitEconomyApi.lockUserForNoKeyUpdate(conn, ownerUuid)

        val existing = findMothershipPersonalTx(conn, ownerUuid)
        if (existing != null) return@dbQuery existing

        val containerUuid = UUID.randomUUID()
        conn.prepareStatement(
            """
            INSERT INTO storage_containers (
                container_uuid, container_type, owner_type, owner_id, zone_id, max_slots, access_state, created_at, updated_at
            ) VALUES (?, 'MOTHERSHIP_PERSONAL', 'PLAYER', ?, NULL, ?, 'ACTIVE', NOW(), NOW())
            ON CONFLICT (owner_id) WHERE container_type = 'MOTHERSHIP_PERSONAL' DO NOTHING
            """.trimIndent()
        ).use { stmt ->
            stmt.setObject(1, containerUuid)
            stmt.setObject(2, ownerUuid)
            stmt.setInt(3, defaultSlots)
            stmt.executeUpdate()
        }
        findMothershipPersonalTx(conn, ownerUuid)
            ?: error("Failed to create or fetch MOTHERSHIP_PERSONAL container for $ownerUuid")
    }

    suspend fun createGuildContainer(
        guildId: UUID,
        zoneId: UUID?,
        maxSlots: Int,
        containerType: StorageContainerType = StorageContainerType.GUILD_CARGO
    ): StorageContainerRecord = db.dbQuery {
        require(containerType != StorageContainerType.MOTHERSHIP_PERSONAL) {
            "Use ensureMothershipPersonalContainer for MOTHERSHIP_PERSONAL"
        }
        require(maxSlots in 0..MAX_SLOTS) { "maxSlots must be in 0..$MAX_SLOTS" }
        val conn = jdbcConnection()
        val containerUuid = UUID.randomUUID()
        conn.prepareStatement(
            """
            INSERT INTO storage_containers (
                container_uuid, container_type, owner_type, owner_id, zone_id, max_slots, access_state, created_at, updated_at
            ) VALUES (?, ?, 'GUILD', ?, ?, ?, 'ACTIVE', NOW(), NOW())
            RETURNING *
            """.trimIndent()
        ).use { stmt ->
            stmt.setObject(1, containerUuid)
            stmt.setString(2, containerType.name)
            stmt.setObject(3, guildId)
            if (zoneId != null) stmt.setObject(4, zoneId) else stmt.setNull(4, Types.OTHER)
            stmt.setInt(5, maxSlots)
            stmt.executeQuery().use { rs ->
                check(rs.next())
                rs.toContainerRecord()
            }
        }
    }

    /**
     * Idempotent deposit into a DB Cargo container (`INV-STR-001`, `INV-STR-002`, `INV-STR-003`).
     * Caller MUST explicitly pass [isAuthorized] (`AUD-25` fail-closed).
     */
    suspend fun depositEntry(
        containerUuid: UUID,
        actorUuid: UUID,
        slotIndex: Int,
        resourceKind: StorageResourceKind,
        resourceKey: String,
        payloadBytes: ByteArray,
        quantity: Int,
        isAuthorized: Boolean,
        idempotencyKey: UUID? = null,
        nestingDepth: Int = 0,
        nowOverride: Instant? = null
    ): StorageActionResult<StorageEntryRecord> {
        if (!isAuthorized) return StorageActionResult.fail("해당 Cargo 컨테이너에 입고할 권한이 없습니다.", StorageDepositOutcome.REJECTED)
        if (quantity <= 0) return StorageActionResult.fail("입고 수량은 1 이상이어야 합니다.", StorageDepositOutcome.REJECTED)
        if (resourceKey.isBlank() || resourceKey.length > 128) return StorageActionResult.fail("유효하지 않은 리소스 키입니다.", StorageDepositOutcome.REJECTED)
        val payloadCheck = ItemComponentStorageCodec.validateDbCargoPayload(payloadBytes, nestingDepth)
        if (!payloadCheck.allowed) return StorageActionResult.fail(payloadCheck.reason, StorageDepositOutcome.REJECTED)

        return db.dbQuery {
            val conn = jdbcConnection()
            SuitEconomyApi.ensureUserRow(conn, actorUuid)
            SuitEconomyApi.lockUserForNoKeyUpdate(conn, actorUuid)

            val container = lockContainerForUpdate(conn, containerUuid)
                ?: return@dbQuery StorageActionResult.fail("존재하지 않는 Cargo 컨테이너입니다.", StorageDepositOutcome.REJECTED)
            if (container.containerType == StorageContainerType.MOTHERSHIP_PERSONAL && container.ownerId != actorUuid) {
                return@dbQuery StorageActionResult.fail("모선 개인 Cargo에는 소유자 본인만 입고할 수 있습니다.", StorageDepositOutcome.REJECTED)
            }

            // Check actor-scoped idempotency BEFORE accessState/slot mutations so retries of an
            // already-committed deposit never return REJECTED even if the entry was later withdrawn
            // or the container subsequently became FROZEN / WITHDRAW_ONLY (INV-STR-001, INV-CNC-005).
            if (idempotencyKey != null) {
                val prior = findDepositIdempotencyTx(conn, actorUuid, idempotencyKey)
                if (prior != null) {
                    if (prior.containerUuid != containerUuid) {
                        return@dbQuery StorageActionResult.fail(
                            "다른 Cargo 컨테이너에서 이미 사용된 멱등키입니다 (idempotencyKey=$idempotencyKey).",
                            StorageDepositOutcome.REJECTED
                        )
                    }
                    val existing = findEntryByIdTx(conn, prior.entryId)
                    return@dbQuery if (existing != null) {
                        StorageActionResult.idempotentReplay(existing, "idempotent replay")
                    } else {
                        StorageActionResult.idempotentReplay(null, "idempotent replay (entry already withdrawn)")
                    }
                }
            }

            val now = nowOverride ?: conn.fetchDbNow()
            val hasOverflow = hasOverflowSlotsTx(conn, containerUuid, container.maxSlots)
            val effectiveState = container.effectiveAccessState(now, hasOverflow)
            if (container.accessState == StorageAccessState.FROZEN && effectiveState != StorageAccessState.FROZEN) {
                normalizeContainerAccessStateTx(conn, containerUuid, effectiveState)
            }
            if (effectiveState == StorageAccessState.FROZEN) {
                return@dbQuery StorageActionResult.fail("압류/동결(FROZEN) 상태의 Cargo에는 입고할 수 없습니다.", StorageDepositOutcome.REJECTED)
            }
            if (effectiveState == StorageAccessState.WITHDRAW_ONLY) {
                return@dbQuery StorageActionResult.fail("반출 전용(WITHDRAW_ONLY) 상태의 Cargo에는 신규 입고할 수 없습니다.", StorageDepositOutcome.REJECTED)
            }
            if (slotIndex !in 0 until container.maxSlots) {
                return@dbQuery StorageActionResult.fail("슬롯 인덱스($slotIndex)가 컨테이너 용량(${container.maxSlots})을 초과합니다.", StorageDepositOutcome.REJECTED)
            }

            // Lock existing slot if present; reject collision with different resource/payload
            val existingSlot = conn.prepareStatement(
                "SELECT * FROM storage_entries WHERE container_uuid = ? AND slot_index = ? FOR UPDATE"
            ).use { stmt ->
                stmt.setObject(1, containerUuid)
                stmt.setInt(2, slotIndex)
                stmt.executeQuery().use { rs -> if (rs.next()) rs.toEntryRecord() else null }
            }

            val saved = if (existingSlot != null) {
                if (existingSlot.resourceKind != resourceKind ||
                    existingSlot.resourceKey != resourceKey ||
                    !existingSlot.payloadBytes.contentEquals(payloadBytes)
                ) {
                    return@dbQuery StorageActionResult.fail("해당 슬롯($slotIndex)에 이미 다른 품목이 적재되어 있습니다.", StorageDepositOutcome.REJECTED)
                }
                val sumLong = existingSlot.quantity.toLong() + quantity.toLong()
                if (sumLong > Int.MAX_VALUE.toLong()) {
                    return@dbQuery StorageActionResult.fail("슬롯 수량이 허용 상한(${Int.MAX_VALUE})을 초과합니다.", StorageDepositOutcome.REJECTED)
                }
                val nextQty = sumLong.toInt()
                conn.prepareStatement(
                    """
                    UPDATE storage_entries
                    SET quantity = ?, revision = revision + 1, updated_at = NOW()
                    WHERE entry_id = ?
                    RETURNING *
                    """.trimIndent()
                ).use { stmt ->
                    stmt.setInt(1, nextQty)
                    stmt.setObject(2, existingSlot.entryId)
                    stmt.executeQuery().use { rs ->
                        check(rs.next())
                        rs.toEntryRecord()
                    }
                }
            } else {
                val entryId = UUID.randomUUID()
                conn.prepareStatement(
                    """
                    INSERT INTO storage_entries (
                        entry_id, container_uuid, slot_index, resource_kind, resource_key, payload_bytes, quantity, revision, created_at, updated_at
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, 1, NOW(), NOW())
                    RETURNING *
                    """.trimIndent()
                ).use { stmt ->
                    stmt.setObject(1, entryId)
                    stmt.setObject(2, containerUuid)
                    stmt.setInt(3, slotIndex)
                    stmt.setString(4, resourceKind.name)
                    stmt.setString(5, resourceKey)
                    stmt.setBytes(6, payloadBytes)
                    stmt.setInt(7, quantity)
                    stmt.executeQuery().use { rs ->
                        check(rs.next())
                        rs.toEntryRecord()
                    }
                }
            }

            if (idempotencyKey != null) {
                val inserted = conn.prepareStatement(
                    """
                    INSERT INTO storage_deposit_idempotency (actor_uuid, idempotency_key, container_uuid, entry_id, quantity, created_at)
                    VALUES (?, ?, ?, ?, ?, NOW())
                    ON CONFLICT (actor_uuid, idempotency_key) DO NOTHING
                    """.trimIndent()
                ).use { stmt ->
                    stmt.setObject(1, actorUuid)
                    stmt.setObject(2, idempotencyKey)
                    stmt.setObject(3, containerUuid)
                    stmt.setObject(4, saved.entryId)
                    stmt.setInt(5, quantity)
                    stmt.executeUpdate()
                }
                if (inserted == 0) {
                    rollback()
                    return@dbQuery StorageActionResult.fail(
                        "동시 요청에서 이미 사용된 멱등키입니다 (idempotencyKey=$idempotencyKey).",
                        StorageDepositOutcome.REJECTED
                    )
                }
            }
            StorageActionResult.ok(saved, depositOutcome = StorageDepositOutcome.COMMITTED)
        }
    }

    /**
     * Reserves withdrawal from a DB Cargo entry into 3-step `DELIVERING` (`INV-STR-001`, `INV-STR-002`).
     *
     * - `MOTHERSHIP_PERSONAL` permanently rejects unauthorized/raid access even when [isZoneBreached] is true.
     * - `GUILD_CARGO` permits unauthorized raiders ONLY when [isZoneBreached] is true, serializing races via `FOR UPDATE`.
     */
    suspend fun reserveWithdrawal(
        containerUuid: UUID,
        entryId: UUID,
        actorUuid: UUID,
        requestedQuantity: Int,
        isAuthorized: Boolean,
        isZoneBreached: Boolean = false,
        nowOverride: Instant? = null
    ): StorageActionResult<StorageReservation> {
        if (OpsCircuitBreakerGate.isTrippedGlobal(OpsCircuitBreakerGate.GATE_STORAGE_WITHDRAW)) {
            return StorageActionResult.fail("스토리지 인출이 긴급 동결(TRIPPED) 상태입니다.")
        }
        if (requestedQuantity <= 0) return StorageActionResult.fail("인출 수량은 1 이상이어야 합니다.")

        return db.dbQuery {
            val conn = jdbcConnection()
            SuitEconomyApi.ensureUserRow(conn, actorUuid)
            SuitEconomyApi.lockUserForNoKeyUpdate(conn, actorUuid)

            val container = lockContainerForUpdate(conn, containerUuid)
                ?: return@dbQuery StorageActionResult.fail("존재하지 않는 Cargo 컨테이너입니다.")
            val now = nowOverride ?: conn.fetchDbNow()
            val hadOverflow = hasOverflowSlotsTx(conn, containerUuid, container.maxSlots)
            val effectiveState = container.effectiveAccessState(now, hadOverflow)

            if (effectiveState == StorageAccessState.FROZEN) {
                return@dbQuery StorageActionResult.fail("동결/압류(FROZEN) 상태의 Cargo에서는 인출할 수 없습니다.")
            }

            // INV-STR-002: Mothership personal cargo is permanently immune to player/guild raids.
            if (container.containerType == StorageContainerType.MOTHERSHIP_PERSONAL) {
                if (!isAuthorized || container.ownerId != actorUuid) {
                    return@dbQuery StorageActionResult.fail("모선 개인 Cargo는 타 유저·길드가 약탈할 수 없습니다.")
                }
            } else if (!isAuthorized) {
                if (!isZoneBreached) {
                    return@dbQuery StorageActionResult.fail("인가되지 않은 길드 Cargo 접근입니다 (BREACHED 상태에서만 약탈 가능).")
                }
            }

            val entry = conn.prepareStatement(
                "SELECT * FROM storage_entries WHERE entry_id = ? AND container_uuid = ? FOR UPDATE"
            ).use { stmt ->
                stmt.setObject(1, entryId)
                stmt.setObject(2, containerUuid)
                stmt.executeQuery().use { rs -> if (rs.next()) rs.toEntryRecord() else null }
            } ?: return@dbQuery StorageActionResult.fail("이미 인출되었거나 존재하지 않는 Cargo 항목입니다.")

            val withdrawQty = minOf(requestedQuantity, entry.quantity)
            val remaining = entry.quantity - withdrawQty
            val entryRef: UUID? = if (remaining == 0) {
                conn.prepareStatement("DELETE FROM storage_entries WHERE entry_id = ?").use { stmt ->
                    stmt.setObject(1, entryId)
                    stmt.executeUpdate()
                }
                // AUD-24: Automatically restore ACTIVE once the last overflow slot is emptied
                if (effectiveState == StorageAccessState.WITHDRAW_ONLY || container.accessState == StorageAccessState.FROZEN) {
                    val stillOverflow = hasOverflowSlotsTx(conn, containerUuid, container.maxSlots)
                    val targetState = if (stillOverflow) StorageAccessState.WITHDRAW_ONLY else StorageAccessState.ACTIVE
                    if (container.accessState != targetState || container.freezeUntil != null) {
                        normalizeContainerAccessStateTx(conn, containerUuid, targetState)
                    }
                }
                null
            } else {
                conn.prepareStatement(
                    "UPDATE storage_entries SET quantity = ?, revision = revision + 1, updated_at = NOW() WHERE entry_id = ?"
                ).use { stmt ->
                    stmt.setInt(1, remaining)
                    stmt.setObject(2, entryId)
                    stmt.executeUpdate()
                }
                entryId
            }

            val deliveryId = UUID.randomUUID()
            val token = UUID.randomUUID()
            val reservedAt = Timestamp.from(clock.instant())
            conn.prepareStatement(
                """
                INSERT INTO storage_deliveries (
                    delivery_id, entry_id, container_uuid, actor_uuid, resource_kind, resource_key, payload_bytes,
                    initial_quantity, quantity, status, delivery_token, reserved_at, created_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 'DELIVERING', ?, ?, ?)
                """.trimIndent()
            ).use { stmt ->
                stmt.setObject(1, deliveryId)
                if (entryRef != null) stmt.setObject(2, entryRef) else stmt.setNull(2, Types.OTHER)
                stmt.setObject(3, containerUuid)
                stmt.setObject(4, actorUuid)
                stmt.setString(5, entry.resourceKind.name)
                stmt.setString(6, entry.resourceKey)
                stmt.setBytes(7, entry.payloadBytes)
                stmt.setInt(8, withdrawQty)
                stmt.setInt(9, withdrawQty)
                stmt.setObject(10, token)
                stmt.setTimestamp(11, reservedAt)
                stmt.setTimestamp(12, reservedAt)
                stmt.executeUpdate()
            }

            StorageActionResult.ok(
                StorageReservation(
                    deliveryId = deliveryId,
                    containerUuid = containerUuid,
                    actorUuid = actorUuid,
                    resourceKind = entry.resourceKind,
                    resourceKey = entry.resourceKey,
                    payloadBytes = entry.payloadBytes,
                    quantity = withdrawQty,
                    deliveryToken = token
                )
            )
        }
    }

    /**
     * Re-reserves an `AVAILABLE` delivery into `DELIVERING` with a fresh single-use token (`INV-STR-001`, `INV-CNC-003`).
     */
    suspend fun reserveAvailableDelivery(actorUuid: UUID, deliveryId: UUID): StorageReservation? {
        if (OpsCircuitBreakerGate.isTrippedGlobal(OpsCircuitBreakerGate.GATE_STORAGE_WITHDRAW)) {
            val reason = OpsCircuitBreakerGate.reasonGlobal(OpsCircuitBreakerGate.GATE_STORAGE_WITHDRAW).orEmpty()
            throw IllegalStateException("스토리지 인출이 긴급 동결(TRIPPED) 상태입니다${if (reason.isNotBlank()) ": $reason" else "."}")
        }
        return db.dbQuery {
            val conn = jdbcConnection()
            // Read container_uuid first so we lock users -> storage_containers -> storage_deliveries in global DAG order.
            val preContainerUuid = conn.prepareStatement(
                "SELECT container_uuid FROM storage_deliveries WHERE delivery_id = ? AND actor_uuid = ? AND status = 'AVAILABLE'"
            ).use { stmt ->
                stmt.setObject(1, deliveryId)
                stmt.setObject(2, actorUuid)
                stmt.executeQuery().use { rs -> if (rs.next()) rs.getObject("container_uuid", UUID::class.java) else null }
            } ?: return@dbQuery null

            SuitEconomyApi.ensureUserRow(conn, actorUuid)
            SuitEconomyApi.lockUserForNoKeyUpdate(conn, actorUuid)

            val container = lockContainerForUpdate(conn, preContainerUuid) ?: return@dbQuery null
            val dbNow = conn.fetchDbNow()
            val hadOverflow = hasOverflowSlotsTx(conn, container.containerUuid, container.maxSlots)
            if (container.effectiveAccessState(dbNow, hadOverflow) == StorageAccessState.FROZEN) {
                throw IllegalStateException("동결/압류(FROZEN) 상태의 Cargo에서는 인출할 수 없습니다.")
            }

            val row = conn.prepareStatement(
                """
                SELECT * FROM storage_deliveries
                WHERE delivery_id = ? AND actor_uuid = ? AND status = 'AVAILABLE'
                FOR UPDATE
                """.trimIndent()
            ).use { stmt ->
                stmt.setObject(1, deliveryId)
                stmt.setObject(2, actorUuid)
                stmt.executeQuery().use { rs -> if (rs.next()) rs.toDeliveryRecord() else null }
            } ?: return@dbQuery null

            val token = UUID.randomUUID()
            val now = Timestamp.from(clock.instant())
            conn.prepareStatement(
                """
                UPDATE storage_deliveries
                SET status = 'DELIVERING', delivery_token = ?, reserved_at = ?
                WHERE delivery_id = ? AND status = 'AVAILABLE'
                """.trimIndent()
            ).use { stmt ->
                stmt.setObject(1, token)
                stmt.setTimestamp(2, now)
                stmt.setObject(3, deliveryId)
                stmt.executeUpdate()
            }

            StorageReservation(
                deliveryId = row.deliveryId,
                containerUuid = row.containerUuid,
                actorUuid = row.actorUuid,
                resourceKind = row.resourceKind,
                resourceKey = row.resourceKey,
                payloadBytes = row.payloadBytes,
                quantity = row.quantity,
                deliveryToken = token
            )
        }
    }

    /**
     * Completes a reserved `DELIVERING` storage delivery (`INV-STR-001`, `INV-CNC-003`, `INV-CNC-005`).
     * - `0`: reopens same row to `AVAILABLE` (`delivery_token = NULL`).
     * - `full`: marks `DELIVERED` (`delivery_token = NULL`).
     * - `partial`: marks delivered quantity `DELIVERED` and inserts child remainder as `AVAILABLE`.
     */
    suspend fun finishDelivery(
        deliveryId: UUID,
        deliveryToken: UUID,
        deliveredQuantity: Int
    ): StorageDeliveryCompletion? = db.dbQuery {
        require(deliveredQuantity >= 0) { "deliveredQuantity must be non-negative" }
        val conn = jdbcConnection()
        val row = conn.prepareStatement(
            """
            SELECT * FROM storage_deliveries
            WHERE delivery_id = ? AND delivery_token = ? AND status = 'DELIVERING'
            FOR UPDATE
            """.trimIndent()
        ).use { stmt ->
            stmt.setObject(1, deliveryId)
            stmt.setObject(2, deliveryToken)
            stmt.executeQuery().use { rs -> if (rs.next()) rs.toDeliveryRecord() else null }
        } ?: return@dbQuery null

        require(deliveredQuantity <= row.quantity) {
            "deliveredQuantity ($deliveredQuantity) exceeds reserved quantity (${row.quantity})"
        }

        if (deliveredQuantity == 0) {
            conn.prepareStatement(
                """
                UPDATE storage_deliveries
                SET status = 'AVAILABLE', delivery_token = NULL, reserved_at = NULL
                WHERE delivery_id = ? AND delivery_token = ? AND status = 'DELIVERING'
                """.trimIndent()
            ).use { stmt ->
                stmt.setObject(1, deliveryId)
                stmt.setObject(2, deliveryToken)
                stmt.executeUpdate()
            }
            return@dbQuery StorageDeliveryCompletion(
                deliveryId = deliveryId,
                deliveredQuantity = 0,
                finalStatus = StorageDeliveryStatus.AVAILABLE,
                remainderDeliveryId = null,
                remainderQuantity = row.quantity
            )
        }

        val remainder = row.quantity - deliveredQuantity
        val now = Timestamp.from(clock.instant())
        conn.prepareStatement(
            """
            UPDATE storage_deliveries
            SET quantity = ?, status = 'DELIVERED', delivery_token = NULL, delivered_at = ?
            WHERE delivery_id = ? AND delivery_token = ? AND status = 'DELIVERING'
            """.trimIndent()
        ).use { stmt ->
            stmt.setInt(1, deliveredQuantity)
            stmt.setTimestamp(2, now)
            stmt.setObject(3, deliveryId)
            stmt.setObject(4, deliveryToken)
            stmt.executeUpdate()
        }

        val childId = if (remainder > 0) {
            val remainderId = UUID.randomUUID()
            conn.prepareStatement(
                """
                INSERT INTO storage_deliveries (
                    delivery_id, entry_id, container_uuid, actor_uuid, resource_kind, resource_key, payload_bytes,
                    initial_quantity, quantity, status, delivery_token, parent_delivery_id, created_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 'AVAILABLE', NULL, ?, ?)
                """.trimIndent()
            ).use { stmt ->
                stmt.setObject(1, remainderId)
                if (row.entryId != null) stmt.setObject(2, row.entryId) else stmt.setNull(2, Types.OTHER)
                stmt.setObject(3, row.containerUuid)
                stmt.setObject(4, row.actorUuid)
                stmt.setString(5, row.resourceKind.name)
                stmt.setString(6, row.resourceKey)
                stmt.setBytes(7, row.payloadBytes)
                stmt.setInt(8, remainder)
                stmt.setInt(9, remainder)
                stmt.setObject(10, deliveryId)
                stmt.setTimestamp(11, now)
                stmt.executeUpdate()
            }
            remainderId
        } else {
            null
        }

        StorageDeliveryCompletion(
            deliveryId = deliveryId,
            deliveredQuantity = deliveredQuantity,
            finalStatus = StorageDeliveryStatus.DELIVERED,
            remainderDeliveryId = childId,
            remainderQuantity = remainder
        )
    }

    /**
     * Strictly read-only stale `DELIVERING` audit (`INV-CNC-005`). Never auto-reissues stuck deliveries.
     */
    suspend fun findStaleDeliveries(
        olderThanMinutes: Long = 5L,
        limit: Int = 200
    ): List<StorageDeliveryRecord> = db.readOnlyJdbc { conn ->
        require(olderThanMinutes in 0L..MAX_STALE_MINUTES) {
            "olderThanMinutes must be in 0..$MAX_STALE_MINUTES"
        }
        val safeLimit = limit.coerceIn(1, 1_000)
        val cutoff = Timestamp.from(clock.instant().minusSeconds(Math.multiplyExact(olderThanMinutes, 60L)))
        conn.prepareStatement(
            """
            SELECT * FROM storage_deliveries
            WHERE status = 'DELIVERING' AND reserved_at IS NOT NULL AND reserved_at < ?
            ORDER BY reserved_at ASC, delivery_id ASC
            LIMIT ?
            """.trimIndent()
        ).use { stmt ->
            stmt.setTimestamp(1, cutoff)
            stmt.setInt(2, safeLimit)
            stmt.executeQuery().use { rs ->
                buildList { while (rs.next()) add(rs.toDeliveryRecord()) }
            }
        }
    }

    suspend fun resolveStaleDelivery(
        deliveryId: UUID,
        action: StaleResolutionAction,
        minAgeMinutes: Long? = null
    ): Boolean = db.dbQuery {
        if (minAgeMinutes != null) {
            require(minAgeMinutes in 0L..MAX_STALE_MINUTES) { "minAgeMinutes must be in 0..$MAX_STALE_MINUTES" }
        }
        val conn = jdbcConnection()
        val ageClause = if (minAgeMinutes != null) " AND reserved_at IS NOT NULL AND reserved_at < ?" else ""
        val cutoff = minAgeMinutes?.let {
            Timestamp.from(clock.instant().minusSeconds(Math.multiplyExact(it, 60L)))
        }
        val sql = when (action) {
            StaleResolutionAction.CONFIRM_DELIVERED ->
                "UPDATE storage_deliveries SET status = 'DELIVERED', delivery_token = NULL, delivered_at = ? WHERE delivery_id = ? AND status = 'DELIVERING'$ageClause"
            StaleResolutionAction.REOPEN_AVAILABLE ->
                "UPDATE storage_deliveries SET status = 'AVAILABLE', delivery_token = NULL, reserved_at = NULL WHERE delivery_id = ? AND status = 'DELIVERING'$ageClause"
        }
        conn.prepareStatement(sql).use { stmt ->
            var idx = 1
            if (action == StaleResolutionAction.CONFIRM_DELIVERED) {
                stmt.setTimestamp(idx++, Timestamp.from(clock.instant()))
            }
            stmt.setObject(idx++, deliveryId)
            if (cutoff != null) stmt.setTimestamp(idx, cutoff)
            stmt.executeUpdate() > 0
        }
    }

    // -------------------------------------------------------------------------
    // Mothership Civic Sanctions & Dynamic Quota (`INV-STR-002`)
    // -------------------------------------------------------------------------

    /**
     * Adjusts personal Cargo slot quota (title expansion or civic crime reduction).
     * When quota shrinks below occupied slots, automatically switches to `WITHDRAW_ONLY` without destroying items (`INV-STR-002`).
     */
    suspend fun applyQuotaChange(
        containerUuid: UUID,
        actorUuid: UUID,
        newMaxSlots: Int,
        reason: String,
        nowOverride: Instant? = null
    ): StorageActionResult<StorageContainerRecord> {
        if (newMaxSlots !in 0..MAX_SLOTS) return StorageActionResult.fail("슬롯 용량은 0..$MAX_SLOTS 범위여야 합니다.")
        if (reason.isBlank() || reason.length > 256) return StorageActionResult.fail("사유는 1~256자여야 합니다.")

        return db.dbQuery {
            val conn = jdbcConnection()
            SuitEconomyApi.ensureUserRow(conn, actorUuid)
            SuitEconomyApi.lockUserForNoKeyUpdate(conn, actorUuid)
            val preContainer = lockContainerForUpdate(conn, containerUuid)
                ?: return@dbQuery StorageActionResult.fail("존재하지 않는 Cargo 컨테이너입니다.")
            val targetUuid = preContainer.ownerId

            val hasOverflow = hasOverflowSlotsTx(conn, containerUuid, newMaxSlots)
            val now = nowOverride ?: conn.fetchDbNow()
            val effectivePre = preContainer.effectiveAccessState(now, hasOverflow)
            val nextState = when {
                effectivePre == StorageAccessState.FROZEN -> StorageAccessState.FROZEN
                hasOverflow -> StorageAccessState.WITHDRAW_ONLY
                else -> StorageAccessState.ACTIVE
            }

            val updated = conn.prepareStatement(
                """
                UPDATE storage_containers
                SET max_slots = ?,
                    access_state = ?,
                    freeze_until = CASE WHEN ? = 'FROZEN' THEN freeze_until ELSE NULL END,
                    updated_at = NOW()
                WHERE container_uuid = ?
                RETURNING *
                """.trimIndent()
            ).use { stmt ->
                stmt.setInt(1, newMaxSlots)
                stmt.setString(2, nextState.name)
                stmt.setString(3, nextState.name)
                stmt.setObject(4, containerUuid)
                stmt.executeQuery().use { rs ->
                    check(rs.next())
                    rs.toContainerRecord()
                }
            }

            insertSanctionAuditTx(
                conn = conn,
                containerUuid = containerUuid,
                targetUuid = targetUuid,
                actorUuid = actorUuid,
                actionType = StorageSanctionAction.QUOTA_CHANGE,
                reason = reason.trim(),
                destinationRef = null,
                detailsJson = """{"prevMaxSlots":${preContainer.maxSlots},"newMaxSlots":$newMaxSlots,"nextState":"${nextState.name}"}"""
            )
            StorageActionResult.ok(updated)
        }
    }

    suspend fun applyFreeze(
        containerUuid: UUID,
        actorUuid: UUID,
        freezeUntil: Instant?,
        reason: String
    ): StorageActionResult<StorageContainerRecord> {
        if (reason.isBlank() || reason.length > 256) return StorageActionResult.fail("사유는 1~256자여야 합니다.")
        return db.dbQuery {
            val conn = jdbcConnection()
            SuitEconomyApi.ensureUserRow(conn, actorUuid)
            SuitEconomyApi.lockUserForNoKeyUpdate(conn, actorUuid)
            val pre = lockContainerForUpdate(conn, containerUuid)
                ?: return@dbQuery StorageActionResult.fail("존재하지 않는 Cargo 컨테이너입니다.")

            val updated = conn.prepareStatement(
                """
                UPDATE storage_containers
                SET access_state = 'FROZEN', freeze_until = ?, updated_at = NOW()
                WHERE container_uuid = ?
                RETURNING *
                """.trimIndent()
            ).use { stmt ->
                if (freezeUntil != null) stmt.setTimestamp(1, Timestamp.from(freezeUntil)) else stmt.setNull(1, Types.TIMESTAMP_WITH_TIMEZONE)
                stmt.setObject(2, containerUuid)
                stmt.executeQuery().use { rs ->
                    check(rs.next())
                    rs.toContainerRecord()
                }
            }
            insertSanctionAuditTx(
                conn = conn,
                containerUuid = containerUuid,
                targetUuid = pre.ownerId,
                actorUuid = actorUuid,
                actionType = StorageSanctionAction.FREEZE,
                reason = reason.trim(),
                destinationRef = null,
                detailsJson = """{"freezeUntil":${freezeUntil?.let { "\"$it\"" } ?: "null"}}"""
            )
            StorageActionResult.ok(updated)
        }
    }

    /**
     * Explicitly lifts a civic `FROZEN` sanction (`AUD-24`), transitioning to `WITHDRAW_ONLY` if overflow slots
     * remain or `ACTIVE` otherwise, and recording an `UNFREEZE` sanction audit entry.
     */
    suspend fun unfreezeContainer(
        containerUuid: UUID,
        actorUuid: UUID,
        reason: String
    ): StorageActionResult<StorageContainerRecord> {
        if (reason.isBlank() || reason.length > 256) return StorageActionResult.fail("사유는 1~256자여야 합니다.")
        return db.dbQuery {
            val conn = jdbcConnection()
            SuitEconomyApi.ensureUserRow(conn, actorUuid)
            SuitEconomyApi.lockUserForNoKeyUpdate(conn, actorUuid)
            val pre = lockContainerForUpdate(conn, containerUuid)
                ?: return@dbQuery StorageActionResult.fail("존재하지 않는 Cargo 컨테이너입니다.")

            val hasOverflow = hasOverflowSlotsTx(conn, containerUuid, pre.maxSlots)
            val nextState = if (hasOverflow) StorageAccessState.WITHDRAW_ONLY else StorageAccessState.ACTIVE
            val updated = conn.prepareStatement(
                """
                UPDATE storage_containers
                SET access_state = ?, freeze_until = NULL, updated_at = NOW()
                WHERE container_uuid = ?
                RETURNING *
                """.trimIndent()
            ).use { stmt ->
                stmt.setString(1, nextState.name)
                stmt.setObject(2, containerUuid)
                stmt.executeQuery().use { rs ->
                    check(rs.next())
                    rs.toContainerRecord()
                }
            }
            insertSanctionAuditTx(
                conn = conn,
                containerUuid = containerUuid,
                targetUuid = pre.ownerId,
                actorUuid = actorUuid,
                actionType = StorageSanctionAction.UNFREEZE,
                reason = reason.trim(),
                destinationRef = null,
                detailsJson = """{"prevState":"${pre.accessState.name}","nextState":"${nextState.name}"}"""
            )
            StorageActionResult.ok(updated)
        }
    }

    /**
     * Confiscates an entry into Mothership treasury or public auction with mandatory audit log (`INV-STR-002`).
     */
    suspend fun confiscateEntry(
        containerUuid: UUID,
        entryId: UUID,
        actorUuid: UUID,
        destinationRef: String,
        reason: String,
        nowOverride: Instant? = null
    ): StorageActionResult<StorageSanctionAuditRecord> {
        val cleanDest = destinationRef.trim()
        if (cleanDest.isBlank() || cleanDest.length > 128) {
            return StorageActionResult.fail("몰수 자산 귀속처(destinationRef)가 필수입니다.")
        }
        if (reason.isBlank() || reason.length > 256) {
            return StorageActionResult.fail("사유는 1~256자여야 합니다.")
        }

        return db.dbQuery {
            val conn = jdbcConnection()
            SuitEconomyApi.ensureUserRow(conn, actorUuid)
            SuitEconomyApi.lockUserForNoKeyUpdate(conn, actorUuid)
            val container = lockContainerForUpdate(conn, containerUuid)
                ?: return@dbQuery StorageActionResult.fail("존재하지 않는 Cargo 컨테이너입니다.")

            val entry = conn.prepareStatement(
                "SELECT * FROM storage_entries WHERE entry_id = ? AND container_uuid = ? FOR UPDATE"
            ).use { stmt ->
                stmt.setObject(1, entryId)
                stmt.setObject(2, containerUuid)
                stmt.executeQuery().use { rs -> if (rs.next()) rs.toEntryRecord() else null }
            } ?: return@dbQuery StorageActionResult.fail("존재하지 않는 Cargo 항목입니다.")

            conn.prepareStatement("DELETE FROM storage_entries WHERE entry_id = ?").use { stmt ->
                stmt.setObject(1, entryId)
                stmt.executeUpdate()
            }

            val now = nowOverride ?: conn.fetchDbNow()
            val stillOverflow = hasOverflowSlotsTx(conn, containerUuid, container.maxSlots)
            val effectiveAfter = container.effectiveAccessState(now, stillOverflow)
            val targetState = when {
                effectiveAfter == StorageAccessState.FROZEN -> StorageAccessState.FROZEN
                stillOverflow -> StorageAccessState.WITHDRAW_ONLY
                else -> StorageAccessState.ACTIVE
            }
            if (targetState != StorageAccessState.FROZEN &&
                (container.accessState != targetState || container.freezeUntil != null)
            ) {
                normalizeContainerAccessStateTx(conn, containerUuid, targetState)
            }

            val audit = insertSanctionAuditTx(
                conn = conn,
                containerUuid = containerUuid,
                targetUuid = container.ownerId,
                actorUuid = actorUuid,
                actionType = StorageSanctionAction.CONFISCATE,
                reason = reason.trim(),
                destinationRef = cleanDest,
                detailsJson = """{"entryId":"$entryId","slotIndex":${entry.slotIndex},"resourceKey":"${escapeJson(entry.resourceKey)}","quantity":${entry.quantity}}"""
            )
            StorageActionResult.ok(audit)
        }
    }

    // -------------------------------------------------------------------------
    // Read Queries
    // -------------------------------------------------------------------------

    suspend fun listEntries(containerUuid: UUID): List<StorageEntryRecord> = db.readOnlyJdbc { conn ->
        conn.prepareStatement(
            "SELECT * FROM storage_entries WHERE container_uuid = ? ORDER BY slot_index ASC"
        ).use { stmt ->
            stmt.setObject(1, containerUuid)
            stmt.executeQuery().use { rs ->
                buildList { while (rs.next()) add(rs.toEntryRecord()) }
            }
        }
    }

    suspend fun listSanctionAudits(
        containerUuid: UUID,
        limit: Int = 100
    ): List<StorageSanctionAuditRecord> = db.readOnlyJdbc { conn ->
        val safeLimit = limit.coerceIn(1, 500)
        conn.prepareStatement(
            "SELECT * FROM storage_sanction_audit WHERE container_uuid = ? ORDER BY created_at DESC LIMIT ?"
        ).use { stmt ->
            stmt.setObject(1, containerUuid)
            stmt.setInt(2, safeLimit)
            stmt.executeQuery().use { rs ->
                buildList { while (rs.next()) add(rs.toSanctionAuditRecord()) }
            }
        }
    }

    suspend fun getDelivery(deliveryId: UUID): StorageDeliveryRecord? = db.readOnlyJdbc { conn ->
        conn.prepareStatement("SELECT * FROM storage_deliveries WHERE delivery_id = ?").use { stmt ->
            stmt.setObject(1, deliveryId)
            stmt.executeQuery().use { rs -> if (rs.next()) rs.toDeliveryRecord() else null }
        }
    }

    /**
     * Read-only probe for a previously committed actor-scoped deposit idempotency record (`INV-STR-001`, `INV-CNC-005`).
     * Allows coordinators to distinguish already-committed deposits from rolled-back attempts without re-mutating state.
     */
    suspend fun findDepositIdempotency(
        actorUuid: UUID,
        idempotencyKey: UUID
    ): StorageDepositIdempotencyRecord? = db.readOnlyJdbc { conn ->
        findDepositIdempotencyTx(conn, actorUuid, idempotencyKey)
    }

    // -------------------------------------------------------------------------
    // Internal JDBC Helpers
    // -------------------------------------------------------------------------

    private fun findMothershipPersonalTx(conn: Connection, ownerUuid: UUID): StorageContainerRecord? =
        conn.prepareStatement(
            "SELECT * FROM storage_containers WHERE owner_id = ? AND container_type = 'MOTHERSHIP_PERSONAL'"
        ).use { stmt ->
            stmt.setObject(1, ownerUuid)
            stmt.executeQuery().use { rs -> if (rs.next()) rs.toContainerRecord() else null }
        }

    // AUD-05: FOR NO KEY UPDATE serializes container mutations without blocking child FK FOR KEY SHARE locks.
    private fun lockContainerForUpdate(conn: Connection, containerUuid: UUID): StorageContainerRecord? =
        conn.prepareStatement(
            "SELECT * FROM storage_containers WHERE container_uuid = ? FOR NO KEY UPDATE"
        ).use { stmt ->
            stmt.setObject(1, containerUuid)
            stmt.executeQuery().use { rs -> if (rs.next()) rs.toContainerRecord() else null }
        }

    private fun hasOverflowSlotsTx(conn: Connection, containerUuid: UUID, maxSlots: Int): Boolean =
        conn.prepareStatement(
            "SELECT 1 FROM storage_entries WHERE container_uuid = ? AND slot_index >= ? LIMIT 1"
        ).use { stmt ->
            stmt.setObject(1, containerUuid)
            stmt.setInt(2, maxSlots)
            stmt.executeQuery().use { it.next() }
        }

    private fun normalizeContainerAccessStateTx(conn: Connection, containerUuid: UUID, state: StorageAccessState) {
        conn.prepareStatement(
            "UPDATE storage_containers SET access_state = ?, freeze_until = NULL, updated_at = NOW() WHERE container_uuid = ?"
        ).use { stmt ->
            stmt.setString(1, state.name)
            stmt.setObject(2, containerUuid)
            stmt.executeUpdate()
        }
    }

    private fun findDepositIdempotencyTx(
        conn: Connection,
        actorUuid: UUID,
        key: UUID
    ): StorageDepositIdempotencyRecord? =
        conn.prepareStatement(
            """
            SELECT actor_uuid, idempotency_key, container_uuid, entry_id, quantity, created_at
            FROM storage_deposit_idempotency
            WHERE actor_uuid = ? AND idempotency_key = ?
            """.trimIndent()
        ).use { stmt ->
            stmt.setObject(1, actorUuid)
            stmt.setObject(2, key)
            stmt.executeQuery().use { rs ->
                if (rs.next()) {
                    StorageDepositIdempotencyRecord(
                        actorUuid = rs.getObject("actor_uuid", UUID::class.java),
                        idempotencyKey = rs.getObject("idempotency_key", UUID::class.java),
                        containerUuid = rs.getObject("container_uuid", UUID::class.java),
                        entryId = rs.getObject("entry_id", UUID::class.java),
                        quantity = rs.getInt("quantity"),
                        createdAt = rs.getTimestamp("created_at").toInstant()
                    )
                } else {
                    null
                }
            }
        }

    private fun escapeJson(raw: String): String = buildString(raw.length) {
        for (ch in raw) {
            when (ch) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> if (ch.code < 0x20) append("\\u%04x".format(ch.code)) else append(ch)
            }
        }
    }

    private fun findEntryByIdTx(conn: Connection, entryId: UUID): StorageEntryRecord? =
        conn.prepareStatement("SELECT * FROM storage_entries WHERE entry_id = ?").use { stmt ->
            stmt.setObject(1, entryId)
            stmt.executeQuery().use { rs -> if (rs.next()) rs.toEntryRecord() else null }
        }

    private fun insertSanctionAuditTx(
        conn: Connection,
        containerUuid: UUID,
        targetUuid: UUID,
        actorUuid: UUID,
        actionType: StorageSanctionAction,
        reason: String,
        destinationRef: String?,
        detailsJson: String
    ): StorageSanctionAuditRecord {
        val sanctionId = UUID.randomUUID()
        return conn.prepareStatement(
            """
            INSERT INTO storage_sanction_audit (
                sanction_id, container_uuid, target_uuid, actor_uuid, action_type, reason, destination_ref, details_json, created_at
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, NOW())
            RETURNING *
            """.trimIndent()
        ).use { stmt ->
            stmt.setObject(1, sanctionId)
            stmt.setObject(2, containerUuid)
            stmt.setObject(3, targetUuid)
            stmt.setObject(4, actorUuid)
            stmt.setString(5, actionType.name)
            stmt.setString(6, reason)
            if (destinationRef != null) stmt.setString(7, destinationRef) else stmt.setNull(7, Types.VARCHAR)
            stmt.setString(8, detailsJson)
            stmt.executeQuery().use { rs ->
                check(rs.next())
                rs.toSanctionAuditRecord()
            }
        }
    }

    private fun ResultSet.toContainerRecord(): StorageContainerRecord = StorageContainerRecord(
        containerUuid = getObject("container_uuid", UUID::class.java),
        containerType = StorageContainerType.valueOf(getString("container_type")),
        ownerType = StorageOwnerType.valueOf(getString("owner_type")),
        ownerId = getObject("owner_id", UUID::class.java),
        zoneId = getObject("zone_id")?.let { it as UUID },
        maxSlots = getInt("max_slots"),
        accessState = StorageAccessState.valueOf(getString("access_state")),
        freezeUntil = getTimestamp("freeze_until")?.toInstant(),
        createdAt = getTimestamp("created_at").toInstant(),
        updatedAt = getTimestamp("updated_at").toInstant()
    )

    private fun ResultSet.toEntryRecord(): StorageEntryRecord = StorageEntryRecord(
        entryId = getObject("entry_id", UUID::class.java),
        containerUuid = getObject("container_uuid", UUID::class.java),
        slotIndex = getInt("slot_index"),
        resourceKind = StorageResourceKind.valueOf(getString("resource_kind")),
        resourceKey = getString("resource_key"),
        payloadBytes = getBytes("payload_bytes"),
        quantity = getInt("quantity"),
        revision = getLong("revision"),
        createdAt = getTimestamp("created_at").toInstant(),
        updatedAt = getTimestamp("updated_at").toInstant()
    )

    private fun ResultSet.toDeliveryRecord(): StorageDeliveryRecord = StorageDeliveryRecord(
        deliveryId = getObject("delivery_id", UUID::class.java),
        entryId = getObject("entry_id")?.let { it as UUID },
        containerUuid = getObject("container_uuid", UUID::class.java),
        actorUuid = getObject("actor_uuid", UUID::class.java),
        resourceKind = StorageResourceKind.valueOf(getString("resource_kind")),
        resourceKey = getString("resource_key"),
        payloadBytes = getBytes("payload_bytes"),
        initialQuantity = getInt("initial_quantity"),
        quantity = getInt("quantity"),
        status = StorageDeliveryStatus.valueOf(getString("status")),
        deliveryToken = getObject("delivery_token")?.let { it as UUID },
        parentDeliveryId = getObject("parent_delivery_id")?.let { it as UUID },
        idempotencyKey = getObject("idempotency_key")?.let { it as UUID },
        reservedAt = getTimestamp("reserved_at")?.toInstant(),
        deliveredAt = getTimestamp("delivered_at")?.toInstant(),
        createdAt = getTimestamp("created_at").toInstant()
    )

    private fun ResultSet.toSanctionAuditRecord(): StorageSanctionAuditRecord = StorageSanctionAuditRecord(
        sanctionId = getObject("sanction_id", UUID::class.java),
        containerUuid = getObject("container_uuid", UUID::class.java),
        targetUuid = getObject("target_uuid", UUID::class.java),
        actorUuid = getObject("actor_uuid", UUID::class.java),
        actionType = StorageSanctionAction.valueOf(getString("action_type")),
        reason = getString("reason"),
        destinationRef = getString("destination_ref"),
        detailsJson = getString("details_json"),
        createdAt = getTimestamp("created_at").toInstant()
    )
}
