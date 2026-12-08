package prd.minecraft.suit.bazaar

import prd.minecraft.suit.core.persistence.OpsCircuitBreakerGate
import prd.minecraft.suit.core.persistence.StaleResolutionAction
import prd.minecraft.suit.database.DatabaseHandle
import prd.minecraft.suit.database.jdbcConnection
import java.sql.Timestamp
import java.time.Clock
import java.util.UUID

/**
 * Coin/item settlement reservation, completion, fallback, and stale-audit operations extracted from [BazaarService] (`ADR-020` M1).
 */
internal class BazaarSettlementService(
    private val db: DatabaseHandle,
    private val clock: Clock,
    private val sqlSupport: BazaarSqlSupport
) {
    private fun enforceBazaarTradingOpen() {
        if (OpsCircuitBreakerGate.isTrippedGlobal(OpsCircuitBreakerGate.GATE_BAZAAR_TRADING)) {
            val reason = OpsCircuitBreakerGate.reasonGlobal(OpsCircuitBreakerGate.GATE_BAZAAR_TRADING).orEmpty()
            throw IllegalStateException("바자 거래가 긴급 동결(TRIPPED) 상태입니다${if (reason.isNotBlank()) ": $reason" else "."}")
        }
    }

    /**
     * Atomically claims a single AVAILABLE COIN settlement for its owner following the global
     * lock order `users -> bazaar_settlements` (`AUD-40`, `INV-CNC-002`, `INV-CNC-004`, `INV-CNC-005`).
     */
    suspend fun claimCoinSettlement(ownerUuid: UUID, settlementId: Long): Long? = db.dbQuery {
        val conn = jdbcConnection()
        sqlSupport.ensureUserRow(conn, ownerUuid)
        val currentBalance = sqlSupport.lockUserBalance(conn, ownerUuid)

        val selectSql = """
            SELECT coin_amount
            FROM bazaar_settlements
            WHERE id = ? AND owner_uuid = ? AND kind = 'COIN' AND status = 'AVAILABLE'
            FOR UPDATE
        """.trimIndent()

        val coinAmount = conn.prepareStatement(selectSql).use { stmt ->
            stmt.setLong(1, settlementId)
            stmt.setObject(2, ownerUuid)
            stmt.executeQuery().use { rs ->
                if (!rs.next()) null else rs.getLong("coin_amount")
            }
        } ?: return@dbQuery null

        conn.prepareStatement(
            "UPDATE bazaar_settlements SET status = 'DELIVERED', delivered_at = NOW() WHERE id = ? AND status = 'AVAILABLE'"
        ).use { stmt ->
            stmt.setLong(1, settlementId)
            if (stmt.executeUpdate() == 0) return@dbQuery null
        }

        sqlSupport.updateUserBalance(conn, ownerUuid, Math.addExact(currentBalance, coinAmount))
        coinAmount
    }

    /**
     * Reserves a single AVAILABLE ITEM settlement by transitioning it to DELIVERING with a unique token.
     * Prevents concurrent or non-owner claims (INV-CNC-003, INV-CNC-004, INV-CNC-005).
     */
    suspend fun reserveItemSettlement(ownerUuid: UUID, settlementId: Long): ItemReservation? {
        enforceBazaarTradingOpen()
        return db.dbQuery {
            val conn = jdbcConnection()
            val selectSql = """
                SELECT item_id, item_amount
                FROM bazaar_settlements
                WHERE id = ? AND owner_uuid = ? AND kind = 'ITEM' AND status = 'AVAILABLE'
                FOR UPDATE
            """.trimIndent()

            val row = conn.prepareStatement(selectSql).use { stmt ->
                stmt.setLong(1, settlementId)
                stmt.setObject(2, ownerUuid)
                stmt.executeQuery().use { rs ->
                    if (!rs.next()) null else rs.getString("item_id") to rs.getInt("item_amount")
                }
            } ?: return@dbQuery null

            val token = UUID.randomUUID()
            val now = Timestamp.from(clock.instant())
            val updateSql = """
                UPDATE bazaar_settlements
                SET status = 'DELIVERING', delivery_token = ?, reserved_at = ?
                WHERE id = ? AND status = 'AVAILABLE'
            """.trimIndent()
            conn.prepareStatement(updateSql).use { stmt ->
                stmt.setObject(1, token)
                stmt.setTimestamp(2, now)
                stmt.setLong(3, settlementId)
                if (stmt.executeUpdate() == 0) return@dbQuery null
            }

            ItemReservation(
                settlementId = settlementId,
                ownerUuid = ownerUuid,
                itemId = row.first,
                itemAmount = row.second,
                deliveryToken = token
            )
        }
    }

    /**
     * Finalizes a DELIVERING item settlement using its issued delivery token.
     * - deliveredQuantity == 0: releases reservation back to AVAILABLE (INV-CNC-003).
     * - deliveredQuantity == itemAmount: marks DELIVERED.
     * - 0 < deliveredQuantity < itemAmount: completes delivered portion and creates a child AVAILABLE
     *   remainder settlement referencing parent_settlement_id (INV-CONS-006, INV-INST-004, Audit A-04).
     */
    suspend fun finishItemDelivery(
        settlementId: Long,
        deliveryToken: UUID,
        deliveredQuantity: Int
    ): DeliveryCompletionResult? = db.dbQuery {
        require(deliveredQuantity >= 0) { "deliveredQuantity must be non-negative" }
        val conn = jdbcConnection()
        val selectSql = """
            SELECT owner_uuid, item_id, item_amount, reason, order_id, trade_id
            FROM bazaar_settlements
            WHERE id = ? AND kind = 'ITEM' AND status = 'DELIVERING' AND delivery_token = ?
            FOR UPDATE
        """.trimIndent()

        data class LockedSettlement(
            val ownerUuid: UUID,
            val itemId: String,
            val itemAmount: Int,
            val reason: SettlementReason,
            val orderId: Long?,
            val tradeId: Long?
        )

        val locked = conn.prepareStatement(selectSql).use { stmt ->
            stmt.setLong(1, settlementId)
            stmt.setObject(2, deliveryToken)
            stmt.executeQuery().use { rs ->
                if (!rs.next()) {
                    null
                } else {
                    LockedSettlement(
                        ownerUuid = rs.getObject("owner_uuid", UUID::class.java),
                        itemId = rs.getString("item_id"),
                        itemAmount = rs.getInt("item_amount"),
                        reason = SettlementReason.valueOf(rs.getString("reason")),
                        orderId = rs.getObject("order_id")?.let { (it as Number).toLong() },
                        tradeId = rs.getObject("trade_id")?.let { (it as Number).toLong() }
                    )
                }
            }
        } ?: return@dbQuery null

        require(deliveredQuantity <= locked.itemAmount) {
            "deliveredQuantity ($deliveredQuantity) exceeds reserved itemAmount (${locked.itemAmount})"
        }

        if (deliveredQuantity == 0) {
            conn.prepareStatement(
                """
                UPDATE bazaar_settlements
                SET status = 'AVAILABLE', delivery_token = NULL, reserved_at = NULL
                WHERE id = ? AND status = 'DELIVERING' AND delivery_token = ?
                """.trimIndent()
            ).use { stmt ->
                stmt.setLong(1, settlementId)
                stmt.setObject(2, deliveryToken)
                stmt.executeUpdate()
            }
            return@dbQuery DeliveryCompletionResult(
                settlementId = settlementId,
                deliveredQuantity = 0,
                remainderSettlementId = null,
                releasedToAvailable = true
            )
        }

        val now = Timestamp.from(clock.instant())
        val remainder = locked.itemAmount - deliveredQuantity
        conn.prepareStatement(
            """
            UPDATE bazaar_settlements
            SET item_amount = ?, status = 'DELIVERED', delivered_at = ?
            WHERE id = ? AND status = 'DELIVERING' AND delivery_token = ?
            """.trimIndent()
        ).use { stmt ->
            stmt.setInt(1, deliveredQuantity)
            stmt.setTimestamp(2, now)
            stmt.setLong(3, settlementId)
            stmt.setObject(4, deliveryToken)
            stmt.executeUpdate()
        }

        val remainderId = if (remainder > 0) {
            sqlSupport.insertItemSettlement(
                conn = conn,
                ownerUuid = locked.ownerUuid,
                reason = locked.reason,
                itemId = locked.itemId,
                quantity = remainder,
                orderId = locked.orderId,
                tradeId = locked.tradeId,
                parentSettlementId = settlementId
            )
        } else {
            null
        }

        DeliveryCompletionResult(
            settlementId = settlementId,
            deliveredQuantity = deliveredQuantity,
            remainderSettlementId = remainderId,
            releasedToAvailable = false
        )
    }

    /**
     * Atomically reserves a batch of AVAILABLE ITEM settlements for [ownerUuid] in one transaction (`OPT-04`, `INV-CNC-003 ~ 004`).
     */
    suspend fun reserveItemSettlementsBatch(
        ownerUuid: UUID,
        settlementIds: List<Long>
    ): List<ItemReservation> {
        enforceBazaarTradingOpen()
        val uniqueIds = settlementIds.distinct()
        if (uniqueIds.isEmpty()) return emptyList()
        return db.dbQuery {
            val conn = jdbcConnection()
            val idArray = conn.createArrayOf("bigint", uniqueIds.toTypedArray())
            val rows = try {
                conn.prepareStatement(
                    """
                    SELECT id, item_id, item_amount
                    FROM bazaar_settlements
                    WHERE id = ANY(?) AND owner_uuid = ? AND kind = 'ITEM' AND status = 'AVAILABLE'
                    ORDER BY id ASC
                    FOR UPDATE
                    """.trimIndent()
                ).use { stmt ->
                    stmt.setArray(1, idArray)
                    stmt.setObject(2, ownerUuid)
                    stmt.executeQuery().use { rs ->
                        buildList {
                            while (rs.next()) {
                                add(Triple(rs.getLong("id"), rs.getString("item_id"), rs.getInt("item_amount")))
                            }
                        }
                    }
                }
            } finally {
                runCatching { idArray.free() }
            }
            if (rows.isEmpty()) return@dbQuery emptyList()

            val now = Timestamp.from(clock.instant())
            val reservations = ArrayList<ItemReservation>(rows.size)
            conn.prepareStatement(
                """
                UPDATE bazaar_settlements
                SET status = 'DELIVERING', delivery_token = ?, reserved_at = ?
                WHERE id = ? AND status = 'AVAILABLE'
                """.trimIndent()
            ).use { stmt ->
                for ((id, itemId, itemAmount) in rows) {
                    val token = UUID.randomUUID()
                    stmt.setObject(1, token)
                    stmt.setTimestamp(2, now)
                    stmt.setLong(3, id)
                    stmt.addBatch()
                    reservations.add(ItemReservation(id, ownerUuid, itemId, itemAmount, token))
                }
                stmt.executeBatch()
            }
            reservations
        }
    }

    /**
     * Atomically finalizes a batch of DELIVERING item settlements (`settlementId, deliveryToken, deliveredQuantity`)
     * in canonical `id ASC` lock order (`OPT-04`, `INV-CNC-003`, `INV-CONS-006`).
     */
    suspend fun finishItemDeliveriesBatch(
        completions: List<Triple<Long, UUID, Int>>
    ): List<DeliveryCompletionResult> {
        if (completions.isEmpty()) return emptyList()
        require(completions.distinctBy { it.first }.size == completions.size) {
            "completions must not contain duplicate settlementId entries"
        }
        val ordered = completions.sortedBy { it.first }
        return db.dbQuery {
            val conn = jdbcConnection()
            val now = Timestamp.from(clock.instant())
            val results = ArrayList<DeliveryCompletionResult>(ordered.size)

            val selectSql = """
                SELECT owner_uuid, item_id, item_amount, reason, order_id, trade_id
                FROM bazaar_settlements
                WHERE id = ? AND kind = 'ITEM' AND status = 'DELIVERING' AND delivery_token = ?
                FOR UPDATE
            """.trimIndent()
            val releaseSql = """
                UPDATE bazaar_settlements
                SET status = 'AVAILABLE', delivery_token = NULL, reserved_at = NULL
                WHERE id = ? AND status = 'DELIVERING' AND delivery_token = ?
            """.trimIndent()
            val deliverSql = """
                UPDATE bazaar_settlements
                SET item_amount = ?, status = 'DELIVERED', delivered_at = ?
                WHERE id = ? AND status = 'DELIVERING' AND delivery_token = ?
            """.trimIndent()

            conn.prepareStatement(selectSql).use { selectStmt ->
                conn.prepareStatement(releaseSql).use { releaseStmt ->
                    conn.prepareStatement(deliverSql).use { deliverStmt ->
                        var releaseBatched = 0
                        var deliverBatched = 0
                        for ((settlementId, deliveryToken, deliveredQuantity) in ordered) {
                            require(deliveredQuantity >= 0) { "deliveredQuantity must be non-negative" }
                            selectStmt.setLong(1, settlementId)
                            selectStmt.setObject(2, deliveryToken)
                            val row = selectStmt.executeQuery().use { rs ->
                                if (!rs.next()) {
                                    null
                                } else {
                                    listOf(
                                        rs.getObject("owner_uuid", UUID::class.java),
                                        rs.getString("item_id"),
                                        rs.getInt("item_amount"),
                                        SettlementReason.valueOf(rs.getString("reason")),
                                        rs.getObject("order_id")?.let { (it as Number).toLong() },
                                        rs.getObject("trade_id")?.let { (it as Number).toLong() }
                                    )
                                }
                            } ?: continue

                            val ownerUuid = row[0] as UUID
                            val itemId = row[1] as String
                            val itemAmount = row[2] as Int
                            val reason = row[3] as SettlementReason
                            val orderId = row[4] as Long?
                            val tradeId = row[5] as Long?

                            require(deliveredQuantity <= itemAmount) {
                                "deliveredQuantity ($deliveredQuantity) exceeds reserved itemAmount ($itemAmount)"
                            }
                            if (deliveredQuantity == 0) {
                                releaseStmt.setLong(1, settlementId)
                                releaseStmt.setObject(2, deliveryToken)
                                releaseStmt.addBatch()
                                releaseBatched++
                                results.add(DeliveryCompletionResult(settlementId, 0, null, releasedToAvailable = true))
                            } else {
                                deliverStmt.setInt(1, deliveredQuantity)
                                deliverStmt.setTimestamp(2, now)
                                deliverStmt.setLong(3, settlementId)
                                deliverStmt.setObject(4, deliveryToken)
                                deliverStmt.addBatch()
                                deliverBatched++
                                val remainder = itemAmount - deliveredQuantity
                                val remainderId = if (remainder > 0) {
                                    sqlSupport.insertItemSettlement(
                                        conn = conn,
                                        ownerUuid = ownerUuid,
                                        reason = reason,
                                        itemId = itemId,
                                        quantity = remainder,
                                        orderId = orderId,
                                        tradeId = tradeId,
                                        parentSettlementId = settlementId
                                    )
                                } else {
                                    null
                                }
                                results.add(DeliveryCompletionResult(settlementId, deliveredQuantity, remainderId, releasedToAvailable = false))
                            }
                        }
                        if (releaseBatched > 0) {
                            val counts = releaseStmt.executeBatch()
                            check(counts.size == releaseBatched && counts.all { it == 1 }) {
                                "Unexpected batch update count while releasing item settlements: ${counts.contentToString()}"
                            }
                        }
                        if (deliverBatched > 0) {
                            val counts = deliverStmt.executeBatch()
                            check(counts.size == deliverBatched && counts.all { it == 1 }) {
                                "Unexpected batch update count while finalizing item settlements: ${counts.contentToString()}"
                            }
                        }
                    }
                }
            }
            results
        }
    }

    /**
     * Preserves undelivered items from an instant buy/sell capacity race as an AVAILABLE settlement (INV-INST-004).
     * Auto-ensures the `users` row exists (`H-8`) so fallback storage never fails on a missing user FK.
     */
    suspend fun createFallbackItemSettlement(
        ownerUuid: UUID,
        itemId: String,
        quantity: Int,
        reason: SettlementReason,
        orderId: Long? = null,
        tradeId: Long? = null
    ): Long = db.dbQuery {
        require(quantity > 0) { "quantity must be positive" }
        val conn = jdbcConnection()
        sqlSupport.ensureUserRow(conn, ownerUuid)
        sqlSupport.insertItemSettlement(
            conn = conn,
            ownerUuid = ownerUuid,
            reason = reason,
            itemId = itemId,
            quantity = quantity,
            orderId = orderId,
            tradeId = tradeId,
            parentSettlementId = null
        )
    }


    /**
     * Lists DELIVERING settlements older than olderThanMinutes for operator audit (Audit A-01).
     * Never modifies rows automatically (INV-CNC-005).
     */
    suspend fun findStaleDeliveries(
        olderThanMinutes: Long = 5L,
        limit: Int = 200
    ): List<BazaarSettlementRecord> = db.readOnlyJdbc { conn ->
        require(olderThanMinutes in 0L..BazaarService.MAX_STALE_MINUTES) {
            "olderThanMinutes must be in 0..${BazaarService.MAX_STALE_MINUTES}"
        }
        val safeLimit = limit.coerceIn(1, 1_000)
        val cutoff = Timestamp.from(clock.instant().minusSeconds(Math.multiplyExact(olderThanMinutes, 60L)))
        val sql = """
            SELECT *
            FROM bazaar_settlements
            WHERE status = 'DELIVERING' AND reserved_at IS NOT NULL AND reserved_at < ?
            ORDER BY reserved_at ASC, id ASC
            LIMIT ?
        """.trimIndent()
        conn.prepareStatement(sql).use { stmt ->
            stmt.setTimestamp(1, cutoff)
            stmt.setInt(2, safeLimit)
            stmt.executeQuery().use { rs ->
                buildList {
                    while (rs.next()) add(rs.toSettlementRecord())
                }
            }
        }
    }

    /**
     * Explicit operator-only resolution for a stuck DELIVERING settlement (Audit A-01).
     * When [minAgeMinutes] is non-null, requires `reserved_at < cutoff` so live in-flight
     * deliveries cannot be accidentally reopened (`M-9`).
     */
    suspend fun resolveStaleDelivery(
        settlementId: Long,
        action: StaleResolutionAction,
        minAgeMinutes: Long? = null
    ): Boolean = db.dbQuery {
        if (minAgeMinutes != null) {
            require(minAgeMinutes in 0L..BazaarService.MAX_STALE_MINUTES) {
                "minAgeMinutes must be in 0..${BazaarService.MAX_STALE_MINUTES}"
            }
        }
        val conn = jdbcConnection()
        val ageClause = if (minAgeMinutes != null) " AND reserved_at IS NOT NULL AND reserved_at < ?" else ""
        val cutoff = minAgeMinutes?.let {
            Timestamp.from(clock.instant().minusSeconds(Math.multiplyExact(it, 60L)))
        }
        val sql = when (action) {
            StaleResolutionAction.CONFIRM_DELIVERED -> """
                UPDATE bazaar_settlements
                SET status = 'DELIVERED', delivered_at = ?
                WHERE id = ? AND status = 'DELIVERING'$ageClause
            """.trimIndent()

            StaleResolutionAction.REOPEN_AVAILABLE -> """
                UPDATE bazaar_settlements
                SET status = 'AVAILABLE', delivery_token = NULL, reserved_at = NULL
                WHERE id = ? AND status = 'DELIVERING'$ageClause
            """.trimIndent()
        }

        conn.prepareStatement(sql).use { stmt ->
            var idx = 1
            if (action == StaleResolutionAction.CONFIRM_DELIVERED) {
                stmt.setTimestamp(idx++, Timestamp.from(clock.instant()))
            }
            stmt.setLong(idx++, settlementId)
            if (cutoff != null) {
                stmt.setTimestamp(idx, cutoff)
            }
            stmt.executeUpdate() > 0
        }
    }


    /**
     * Atomically claims all AVAILABLE COIN settlements for [ownerUuid] in one transaction
     * following the global lock order `users -> bazaar_settlements (id ASC)` (`AUD-40`, `INV-CNC-002`, `INV-CNC-005`).
     */
    suspend fun claimAllAvailableCoinSettlements(
        ownerUuid: UUID,
        batchLimit: Int = 500
    ): Pair<Int, Long> = db.dbQuery {
        val safeLimit = batchLimit.coerceIn(1, 2_000)
        val conn = jdbcConnection()
        sqlSupport.ensureUserRow(conn, ownerUuid)
        val currentBalance = sqlSupport.lockUserBalance(conn, ownerUuid)

        val selectSql = """
            SELECT id, coin_amount
            FROM bazaar_settlements
            WHERE owner_uuid = ? AND kind = 'COIN' AND status = 'AVAILABLE'
            ORDER BY id ASC
            LIMIT ?
            FOR UPDATE
        """.trimIndent()
        val claimedIds = mutableListOf<Long>()
        var totalCoins = 0L
        conn.prepareStatement(selectSql).use { stmt ->
            stmt.setObject(1, ownerUuid)
            stmt.setInt(2, safeLimit)
            stmt.executeQuery().use { rs ->
                while (rs.next()) {
                    claimedIds += rs.getLong("id")
                    totalCoins = Math.addExact(totalCoins, rs.getLong("coin_amount"))
                }
            }
        }
        if (claimedIds.isEmpty()) return@dbQuery (0 to 0L)

        val sqlArray = conn.createArrayOf("bigint", claimedIds.toTypedArray())
        try {
            conn.prepareStatement(
                "UPDATE bazaar_settlements SET status = 'DELIVERED', delivered_at = NOW() WHERE id = ANY(?) AND status = 'AVAILABLE'"
            ).use { stmt ->
                stmt.setArray(1, sqlArray)
                stmt.executeUpdate()
            }
        } finally {
            runCatching { sqlArray.free() }
        }
        sqlSupport.updateUserBalance(conn, ownerUuid, Math.addExact(currentBalance, totalCoins))
        claimedIds.size to totalCoins
    }

    /**
     * Marks a bounded batch of `AVAILABLE` `ITEM` settlements owned by a headless system account
     * (e.g. [ColdStartMarketMaker.FACTORY_AI_UUID]) as `DELIVERED` so market-maker order consolidations
     * and BUY fills do not accumulate unbounded `AVAILABLE` rows in `bazaar_settlements` (`INV-MM-001`).
     * Never modifies `DELIVERING` rows (`INV-CNC-003`, `INV-CNC-005`) or `COIN` settlements.
     */
    suspend fun consumeAvailableItemSettlements(
        ownerUuid: UUID,
        batchLimit: Int = 500
    ): Int = db.dbQuery {
        val safeLimit = batchLimit.coerceIn(1, 2_000)
        val conn = jdbcConnection()
        val now = Timestamp.from(clock.instant())
        val sql = """
            WITH batch AS (
                SELECT id
                FROM bazaar_settlements
                WHERE owner_uuid = ? AND kind = 'ITEM' AND status = 'AVAILABLE'
                ORDER BY id ASC
                LIMIT ?
                FOR UPDATE SKIP LOCKED
            )
            UPDATE bazaar_settlements s
            SET status = 'DELIVERED', delivered_at = ?
            FROM batch
            WHERE s.id = batch.id AND s.status = 'AVAILABLE'
        """.trimIndent()
        conn.prepareStatement(sql).use { stmt ->
            stmt.setObject(1, ownerUuid)
            stmt.setInt(2, safeLimit)
            stmt.setTimestamp(3, now)
            stmt.executeUpdate()
        }
    }

}
