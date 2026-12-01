package prd.minecraft.suit.bazaar

import prd.minecraft.suit.database.DatabaseHandle
import java.sql.Connection
import java.sql.ResultSet
import java.sql.Timestamp
import java.sql.Types
import java.time.Clock
import java.time.Instant
import java.util.UUID

/**
 * Core PostgreSQL-backed Bazaar matching, escrow, and settlement service.
 *
 * Concurrency & Conservation Guarantees:
 * - All DB work runs on Dispatchers.IO via DatabaseHandle.dbQuery (INV-THR-001).
 * - PostgreSQL SELECT ... FOR UPDATE row locks and CHECK constraints are the final boundary (ADR-001).
 * - Maker online presence is never queried or required for matching (INV-IDN-002, INV-IDN-004).
 * - Item settlements transition AVAILABLE -> DELIVERING -> DELIVERED with a single token (INV-CNC-003).
 * - Stale DELIVERING rows are never auto-reissued (INV-CNC-005).
 */
class BazaarService(
    private val db: DatabaseHandle,
    private val pricingConfig: BazaarPricingConfig = BazaarPricingConfig(),
    private val clock: Clock = Clock.systemUTC(),
    private val pricingProvider: () -> BazaarPricingConfig = { pricingConfig }
) {
    suspend fun registerItem(
        itemId: String,
        displayName: String,
        category: String = "GENERAL",
        active: Boolean = true
    ) = db.dbQuery {
        require(itemId.isNotBlank()) { "itemId must not be blank" }
        val conn = jdbc()
        val sql = """
            INSERT INTO bazaar_items (item_id, display_name, category, active)
            VALUES (?, ?, ?, ?)
            ON CONFLICT (item_id) DO UPDATE
                SET display_name = EXCLUDED.display_name,
                    category = EXCLUDED.category,
                    active = EXCLUDED.active
        """.trimIndent()
        conn.prepareStatement(sql).use { stmt ->
            stmt.setString(1, itemId)
            stmt.setString(2, displayName)
            stmt.setString(3, category)
            stmt.setBoolean(4, active)
            stmt.executeUpdate()
        }
    }

    suspend fun creditBalance(userUuid: UUID, amount: Long): Long = db.dbQuery {
        require(amount > 0L) { "credit amount must be positive" }
        val conn = jdbc()
        val current = lockUserBalance(conn, userUuid)
        val updated = Math.addExact(current, amount)
        updateUserBalance(conn, userUuid, updated)
        updated
    }

    suspend fun getBalance(userUuid: UUID): Long = db.dbQuery {
        val conn = jdbc()
        conn.prepareStatement("SELECT balance FROM users WHERE uuid = ?").use { stmt ->
            stmt.setObject(1, userUuid)
            stmt.executeQuery().use { rs ->
                check(rs.next()) { "User not found: $userUuid" }
                rs.getLong("balance")
            }
        }
    }

    /**
     * Places an ACTIVE BUY limit order backed by locked coin escrow (INV-CONS-002, INV-CNC-002).
     * Returns null when the user has insufficient balance.
     */
    suspend fun placeBuyOrder(
        ownerUuid: UUID,
        itemId: String,
        quantity: Int,
        unitPrice: Long
    ): BazaarOrderRecord? = db.dbQuery {
        require(quantity > 0) { "quantity must be positive" }
        require(unitPrice > 0L) { "unitPrice must be positive" }
        val totalEscrow = Math.multiplyExact(quantity.toLong(), unitPrice)
        val conn = jdbc()

        requireActiveItem(conn, itemId)
        val balance = lockUserBalance(conn, ownerUuid)
        if (balance < totalEscrow) {
            return@dbQuery null
        }

        updateUserBalance(conn, ownerUuid, balance - totalEscrow)
        insertOrder(conn, ownerUuid, itemId, OrderSide.BUY, unitPrice, quantity)
    }

    /**
     * Places an ACTIVE SELL limit order along with an explicit bazaar_escrow_ledger entry
     * in the same transaction (INV-CONS-003, Audit A-03).
     * Callers must remove items from the player's inventory on the server thread before invoking.
     */
    suspend fun placeSellOrder(
        ownerUuid: UUID,
        itemId: String,
        quantity: Int,
        unitPrice: Long
    ): BazaarOrderRecord = db.dbQuery {
        require(quantity > 0) { "quantity must be positive" }
        require(unitPrice > 0L) { "unitPrice must be positive" }
        val conn = jdbc()

        requireActiveItem(conn, itemId)
        val order = insertOrder(conn, ownerUuid, itemId, OrderSide.SELL, unitPrice, quantity)
        insertEscrowLedger(conn, order.id, ownerUuid, itemId, quantity)
        order
    }

    /**
     * Executes an instant buy against ACTIVE SELL orders (price-time priority).
     * Uses FOR UPDATE on both taker balance and candidate SELL orders (INV-CNC-001, INV-CNC-002, INV-CONS-004).
     */
    suspend fun instantBuy(
        takerUuid: UUID,
        itemId: String,
        requestedQuantity: Int,
        maxUnitPrice: Long? = null
    ): InstantBuyResult = db.dbQuery {
        require(requestedQuantity > 0) { "requestedQuantity must be positive" }
        val conn = jdbc()
        requireActiveItem(conn, itemId)
        val activePricing = pricingProvider()

        var availableBalance = lockUserBalance(conn, takerUuid)
        val orders = lockActiveOrders(conn, itemId, OrderSide.SELL, maxUnitPrice = maxUnitPrice, minUnitPrice = null)

        var remainingToBuy = requestedQuantity
        var totalFilled = 0
        var totalSpent = 0L
        val trades = mutableListOf<BazaarTradeRecord>()
        val fillTime = clock.instant()

        for (order in orders) {
            if (remainingToBuy <= 0) break
            val orderRemaining = order.remainingAmount
            if (orderRemaining <= 0) continue

            // H-6: Clamp before .toInt() so high balances (>= 2^31) never overflow into negative quantities on 1-coin orders.
            val affordableQty = (availableBalance / order.unitPrice)
                .coerceAtMost(Int.MAX_VALUE.toLong())
                .toInt()
            if (affordableQty <= 0) break

            val fillQty = minOf(remainingToBuy, orderRemaining, affordableQty)
            if (fillQty <= 0) continue

            val grossProceeds = Math.multiplyExact(fillQty.toLong(), order.unitPrice)
            val feeResult = LazyStorageFeeCalculator.calculate(
                grossProceeds = grossProceeds,
                createdAt = order.createdAt,
                filledAt = fillTime,
                feeRatePerHour = activePricing.storageFeeRatePerHour
            )
            val rawTradeTax = kotlin.math.floor(grossProceeds.toDouble() * activePricing.tradeTaxRate).toLong()
                .coerceIn(0L, grossProceeds)
            val effectiveTax = rawTradeTax.coerceAtMost(grossProceeds - feeResult.storageFee)
            val netProceeds = grossProceeds - feeResult.storageFee - effectiveTax

            val newFilled = order.filledAmount + fillQty
            val newStatus = if (newFilled == order.initialAmount) OrderStatus.FILLED else OrderStatus.ACTIVE
            updateOrderFill(conn, order.id, newFilled, newStatus)
            consumeEscrowLedger(conn, order.id, fillQty)

            val trade = insertTrade(
                conn = conn,
                orderId = order.id,
                itemId = itemId,
                makerUuid = order.ownerUuid,
                takerUuid = takerUuid,
                makerSide = OrderSide.SELL,
                quantity = fillQty,
                unitPrice = order.unitPrice,
                totalPrice = grossProceeds,
                storageFee = feeResult.storageFee,
                tradeTax = effectiveTax,
                createdAt = fillTime
            )
            trades += trade

            if (netProceeds > 0L) {
                insertCoinSettlement(
                    conn = conn,
                    ownerUuid = order.ownerUuid,
                    reason = SettlementReason.MAKER_SELL_PROCEEDS,
                    coinAmount = netProceeds,
                    orderId = order.id,
                    tradeId = trade.id
                )
            }

            availableBalance -= grossProceeds
            totalSpent = Math.addExact(totalSpent, grossProceeds)
            totalFilled += fillQty
            remainingToBuy -= fillQty
        }

        if (totalSpent > 0L) {
            updateUserBalance(conn, takerUuid, availableBalance)
        }

        // H-9: Atomically persist a DELIVERING settlement row inside the same DB transaction as coin debit
        // so crash/OOM/shutdown timeout between DB commit and inventory insertion NEVER evaporates buyer coins.
        val deliveryReservation = if (totalFilled > 0) {
            val token = UUID.randomUUID()
            val settlementId = insertDeliveringItemSettlement(
                conn = conn,
                ownerUuid = takerUuid,
                reason = SettlementReason.INSTANT_BUY_REMAINDER,
                itemId = itemId,
                quantity = totalFilled,
                orderId = trades.lastOrNull()?.orderId,
                tradeId = trades.lastOrNull()?.id,
                deliveryToken = token,
                reservedAt = fillTime
            )
            ItemReservation(
                settlementId = settlementId,
                ownerUuid = takerUuid,
                itemId = itemId,
                itemAmount = totalFilled,
                deliveryToken = token
            )
        } else {
            null
        }

        InstantBuyResult(
            filledQuantity = totalFilled,
            totalSpent = totalSpent,
            trades = trades,
            deliveryReservation = deliveryReservation
        )
    }

    /**
     * Executes an instant sell against ACTIVE BUY orders (highest price first, then FIFO).
     * Taker receives coins immediately; makers receive AVAILABLE item settlements (INV-INST-005, INV-IDN-002).
     */
    suspend fun instantSell(
        takerUuid: UUID,
        itemId: String,
        requestedQuantity: Int,
        minUnitPrice: Long? = null
    ): InstantSellResult = db.dbQuery {
        require(requestedQuantity > 0) { "requestedQuantity must be positive" }
        val conn = jdbc()
        requireActiveItem(conn, itemId)
        val activePricing = pricingProvider()

        val currentTakerBalance = lockUserBalance(conn, takerUuid)
        val orders = lockActiveOrders(conn, itemId, OrderSide.BUY, maxUnitPrice = null, minUnitPrice = minUnitPrice)

        var remainingToSell = requestedQuantity
        var totalFilled = 0
        var totalEarned = 0L
        val trades = mutableListOf<BazaarTradeRecord>()
        val fillTime = clock.instant()

        for (order in orders) {
            if (remainingToSell <= 0) break
            val orderRemaining = order.remainingAmount
            if (orderRemaining <= 0) continue

            val fillQty = minOf(remainingToSell, orderRemaining)
            val totalPrice = Math.multiplyExact(fillQty.toLong(), order.unitPrice)
            val tradeTax = kotlin.math.floor(totalPrice.toDouble() * activePricing.tradeTaxRate).toLong()
                .coerceIn(0L, totalPrice)
            val netEarned = totalPrice - tradeTax

            val newFilled = order.filledAmount + fillQty
            val newStatus = if (newFilled == order.initialAmount) OrderStatus.FILLED else OrderStatus.ACTIVE
            updateOrderFill(conn, order.id, newFilled, newStatus)

            val trade = insertTrade(
                conn = conn,
                orderId = order.id,
                itemId = itemId,
                makerUuid = order.ownerUuid,
                takerUuid = takerUuid,
                makerSide = OrderSide.BUY,
                quantity = fillQty,
                unitPrice = order.unitPrice,
                totalPrice = totalPrice,
                storageFee = 0L,
                tradeTax = tradeTax,
                createdAt = fillTime
            )
            trades += trade

            insertItemSettlement(
                conn = conn,
                ownerUuid = order.ownerUuid,
                reason = SettlementReason.MAKER_BUY_ITEMS,
                itemId = itemId,
                quantity = fillQty,
                orderId = order.id,
                tradeId = trade.id,
                parentSettlementId = null
            )

            totalEarned = Math.addExact(totalEarned, netEarned)
            totalFilled += fillQty
            remainingToSell -= fillQty
        }

        if (totalEarned > 0L) {
            updateUserBalance(conn, takerUuid, Math.addExact(currentTakerBalance, totalEarned))
        }

        InstantSellResult(
            filledQuantity = totalFilled,
            totalEarned = totalEarned,
            unfilledQuantity = remainingToSell,
            trades = trades
        )
    }

    /**
     * Cancels an ACTIVE order owned by ownerUuid, serializing against concurrent matches
     * via FOR UPDATE on the exact order row (INV-CNC-001, INV-CNC-004, INV-CONS-002, INV-CONS-003).
     * Returns null if the order does not exist, belongs to another user, or is no longer ACTIVE.
     */
    suspend fun cancelOrder(ownerUuid: UUID, orderId: Long): CancelOrderResult? = db.dbQuery {
        val conn = jdbc()
        val sql = """
            SELECT id, owner_uuid, item_id, side, unit_price, initial_amount, filled_amount, status, created_at, updated_at
            FROM bazaar_orders
            WHERE id = ? AND owner_uuid = ?
            FOR UPDATE
        """.trimIndent()

        val order = conn.prepareStatement(sql).use { stmt ->
            stmt.setLong(1, orderId)
            stmt.setObject(2, ownerUuid)
            stmt.executeQuery().use { rs ->
                if (!rs.next()) null else rs.toOrderRecord()
            }
        } ?: return@dbQuery null

        if (order.status != OrderStatus.ACTIVE) {
            return@dbQuery null
        }

        val remaining = order.remainingAmount
        conn.prepareStatement(
            "UPDATE bazaar_orders SET status = 'CANCELLED', updated_at = NOW() WHERE id = ? AND status = 'ACTIVE'"
        ).use { stmt ->
            stmt.setLong(1, order.id)
            val updated = stmt.executeUpdate()
            if (updated == 0) return@dbQuery null
        }

        if (remaining <= 0) {
            return@dbQuery CancelOrderResult(order.id, order.side, 0, 0L, null)
        }

        when (order.side) {
            OrderSide.BUY -> {
                val refundCoins = Math.multiplyExact(remaining.toLong(), order.unitPrice)
                val settlementId = insertCoinSettlement(
                    conn = conn,
                    ownerUuid = ownerUuid,
                    reason = SettlementReason.CANCEL_BUY_REFUND,
                    coinAmount = refundCoins,
                    orderId = order.id,
                    tradeId = null
                )
                CancelOrderResult(order.id, OrderSide.BUY, remaining, refundCoins, settlementId)
            }

            OrderSide.SELL -> {
                releaseEscrowLedger(conn, order.id, remaining)
                val settlementId = insertItemSettlement(
                    conn = conn,
                    ownerUuid = ownerUuid,
                    reason = SettlementReason.CANCEL_SELL_RETURN,
                    itemId = order.itemId,
                    quantity = remaining,
                    orderId = order.id,
                    tradeId = null,
                    parentSettlementId = null
                )
                CancelOrderResult(order.id, OrderSide.SELL, remaining, 0L, settlementId)
            }
        }
    }

    /**
     * Atomically claims a single AVAILABLE COIN settlement for its owner (INV-CNC-002, INV-CNC-004, INV-CNC-005).
     */
    suspend fun claimCoinSettlement(ownerUuid: UUID, settlementId: Long): Long? = db.dbQuery {
        val conn = jdbc()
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

        val currentBalance = lockUserBalance(conn, ownerUuid)
        updateUserBalance(conn, ownerUuid, Math.addExact(currentBalance, coinAmount))
        coinAmount
    }

    /**
     * Reserves a single AVAILABLE ITEM settlement by transitioning it to DELIVERING with a unique token.
     * Prevents concurrent or non-owner claims (INV-CNC-003, INV-CNC-004, INV-CNC-005).
     */
    suspend fun reserveItemSettlement(ownerUuid: UUID, settlementId: Long): ItemReservation? = db.dbQuery {
        val conn = jdbc()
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
        val conn = jdbc()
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
            insertItemSettlement(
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
        val conn = jdbc()
        ensureUserRow(conn, ownerUuid)
        insertItemSettlement(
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
     * Read-only pre-flight check verifying [itemId] is currently registered and active in `bazaar_items` (`H-8`).
     */
    suspend fun isActiveItem(itemId: String): Boolean = db.dbQuery {
        jdbc().prepareStatement("SELECT active FROM bazaar_items WHERE item_id = ?").use { stmt ->
            stmt.setString(1, itemId)
            stmt.executeQuery().use { rs ->
                rs.next() && rs.getBoolean("active")
            }
        }
    }

    /**
     * Lists DELIVERING settlements older than olderThanMinutes for operator audit (Audit A-01).
     * Never modifies rows automatically (INV-CNC-005).
     */
    suspend fun findStaleDeliveries(olderThanMinutes: Long = 5L): List<BazaarSettlementRecord> = db.dbQuery {
        require(olderThanMinutes >= 0L) { "olderThanMinutes must be non-negative" }
        val cutoff = Timestamp.from(clock.instant().minusSeconds(olderThanMinutes * 60L))
        val sql = """
            SELECT *
            FROM bazaar_settlements
            WHERE status = 'DELIVERING' AND reserved_at IS NOT NULL AND reserved_at < ?
            ORDER BY reserved_at ASC, id ASC
        """.trimIndent()
        jdbc().prepareStatement(sql).use { stmt ->
            stmt.setTimestamp(1, cutoff)
            stmt.executeQuery().use { rs ->
                buildList {
                    while (rs.next()) add(rs.toSettlementRecord())
                }
            }
        }
    }

    /**
     * Explicit operator-only resolution for a stuck DELIVERING settlement (Audit A-01).
     */
    suspend fun resolveStaleDelivery(settlementId: Long, action: StaleResolutionAction): Boolean = db.dbQuery {
        val conn = jdbc()
        val sql = when (action) {
            StaleResolutionAction.CONFIRM_DELIVERED -> """
                UPDATE bazaar_settlements
                SET status = 'DELIVERED', delivered_at = ?
                WHERE id = ? AND status = 'DELIVERING'
            """.trimIndent()

            StaleResolutionAction.REOPEN_AVAILABLE -> """
                UPDATE bazaar_settlements
                SET status = 'AVAILABLE', delivery_token = NULL, reserved_at = NULL
                WHERE id = ? AND status = 'DELIVERING'
            """.trimIndent()
        }

        conn.prepareStatement(sql).use { stmt ->
            when (action) {
                StaleResolutionAction.CONFIRM_DELIVERED -> {
                    stmt.setTimestamp(1, Timestamp.from(clock.instant()))
                    stmt.setLong(2, settlementId)
                }

                StaleResolutionAction.REOPEN_AVAILABLE -> {
                    stmt.setLong(1, settlementId)
                }
            }
            stmt.executeUpdate() > 0
        }
    }

    suspend fun getOrder(orderId: Long): BazaarOrderRecord? = db.dbQuery {
        jdbc().prepareStatement("SELECT * FROM bazaar_orders WHERE id = ?").use { stmt ->
            stmt.setLong(1, orderId)
            stmt.executeQuery().use { rs ->
                if (rs.next()) rs.toOrderRecord() else null
            }
        }
    }

    suspend fun getEscrowForOrder(orderId: Long): BazaarEscrowRecord? = db.dbQuery {
        jdbc().prepareStatement("SELECT * FROM bazaar_escrow_ledger WHERE order_id = ?").use { stmt ->
            stmt.setLong(1, orderId)
            stmt.executeQuery().use { rs ->
                if (!rs.next()) null else BazaarEscrowRecord(
                    id = rs.getLong("id"),
                    orderId = rs.getLong("order_id"),
                    ownerUuid = rs.getObject("owner_uuid", UUID::class.java),
                    itemId = rs.getString("item_id"),
                    initialDepositedQty = rs.getInt("initial_deposited_qty"),
                    remainingQty = rs.getInt("remaining_qty"),
                    status = EscrowStatus.valueOf(rs.getString("status"))
                )
            }
        }
    }

    suspend fun listActiveItems(): List<BazaarItemRecord> = db.dbQuery {
        jdbc().prepareStatement(
            "SELECT item_id, display_name, category, active FROM bazaar_items WHERE active = TRUE ORDER BY category ASC, display_name ASC, item_id ASC"
        ).use { stmt ->
            stmt.executeQuery().use { rs ->
                buildList {
                    while (rs.next()) {
                        add(
                            BazaarItemRecord(
                                itemId = rs.getString("item_id"),
                                displayName = rs.getString("display_name"),
                                category = rs.getString("category"),
                                active = rs.getBoolean("active")
                            )
                        )
                    }
                }
            }
        }
    }

    suspend fun getOrderBookSummary(itemId: String): OrderBookSummary = db.dbQuery {
        val sql = """
            SELECT
                MAX(CASE WHEN side = 'BUY' THEN unit_price END) AS best_buy_price,
                MIN(CASE WHEN side = 'SELL' THEN unit_price END) AS best_sell_price,
                COALESCE(SUM(CASE WHEN side = 'BUY' THEN (initial_amount - filled_amount) ELSE 0 END), 0) AS total_buy_volume,
                COALESCE(SUM(CASE WHEN side = 'SELL' THEN (initial_amount - filled_amount) ELSE 0 END), 0) AS total_sell_volume
            FROM bazaar_orders
            WHERE item_id = ? AND status = 'ACTIVE'
        """.trimIndent()
        jdbc().prepareStatement(sql).use { stmt ->
            stmt.setString(1, itemId)
            stmt.executeQuery().use { rs ->
                if (!rs.next()) {
                    OrderBookSummary(itemId, null, null, 0L, 0L)
                } else {
                    val bestBuy = rs.getObject("best_buy_price")?.let { (it as Number).toLong() }
                    val bestSell = rs.getObject("best_sell_price")?.let { (it as Number).toLong() }
                    // H-7: Read BIGINT SUM(...) via getLong so high aggregate order volume never throws 22003 DoS.
                    OrderBookSummary(
                        itemId = itemId,
                        bestBuyPrice = bestBuy,
                        bestSellPrice = bestSell,
                        totalBuyVolume = rs.getLong("total_buy_volume"),
                        totalSellVolume = rs.getLong("total_sell_volume")
                    )
                }
            }
        }
    }

    suspend fun listActiveOrdersForOwner(ownerUuid: UUID): List<BazaarOrderRecord> = db.dbQuery {
        jdbc().prepareStatement(
            "SELECT * FROM bazaar_orders WHERE owner_uuid = ? AND status = 'ACTIVE' ORDER BY created_at DESC, id DESC"
        ).use { stmt ->
            stmt.setObject(1, ownerUuid)
            stmt.executeQuery().use { rs ->
                buildList {
                    while (rs.next()) add(rs.toOrderRecord())
                }
            }
        }
    }

    suspend fun listSettlementsForOwner(
        ownerUuid: UUID,
        newestFirst: Boolean = false
    ): List<BazaarSettlementRecord> = db.dbQuery {
        val direction = if (newestFirst) "DESC" else "ASC"
        jdbc().prepareStatement(
            "SELECT * FROM bazaar_settlements WHERE owner_uuid = ? ORDER BY created_at $direction, id $direction"
        ).use { stmt ->
            stmt.setObject(1, ownerUuid)
            stmt.executeQuery().use { rs ->
                buildList {
                    while (rs.next()) add(rs.toSettlementRecord())
                }
            }
        }
    }

    suspend fun listTradesForOrder(orderId: Long): List<BazaarTradeRecord> = db.dbQuery {
        jdbc().prepareStatement(
            "SELECT * FROM bazaar_trades WHERE order_id = ? ORDER BY id ASC"
        ).use { stmt ->
            stmt.setLong(1, orderId)
            stmt.executeQuery().use { rs ->
                buildList {
                    while (rs.next()) add(rs.toTradeRecord())
                }
            }
        }
    }

    // --- Internal JDBC helpers (always called inside db.dbQuery transaction) ---

    private fun org.jetbrains.exposed.v1.jdbc.JdbcTransaction.jdbc(): Connection =
        connection.connection as Connection

    private fun requireActiveItem(conn: Connection, itemId: String) {
        conn.prepareStatement("SELECT active FROM bazaar_items WHERE item_id = ?").use { stmt ->
            stmt.setString(1, itemId)
            stmt.executeQuery().use { rs ->
                require(rs.next() && rs.getBoolean("active")) { "Unknown or inactive bazaar item: $itemId" }
            }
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

    private fun insertOrder(
        conn: Connection,
        ownerUuid: UUID,
        itemId: String,
        side: OrderSide,
        unitPrice: Long,
        quantity: Int
    ): BazaarOrderRecord {
        val now = Timestamp.from(clock.instant())
        val sql = """
            INSERT INTO bazaar_orders (owner_uuid, item_id, side, unit_price, initial_amount, filled_amount, status, created_at, updated_at)
            VALUES (?, ?, ?, ?, ?, 0, 'ACTIVE', ?, ?)
            RETURNING *
        """.trimIndent()
        return conn.prepareStatement(sql).use { stmt ->
            stmt.setObject(1, ownerUuid)
            stmt.setString(2, itemId)
            stmt.setString(3, side.name)
            stmt.setLong(4, unitPrice)
            stmt.setInt(5, quantity)
            stmt.setTimestamp(6, now)
            stmt.setTimestamp(7, now)
            stmt.executeQuery().use { rs ->
                check(rs.next()) { "Expected RETURNING row from bazaar_orders insert" }
                rs.toOrderRecord()
            }
        }
    }

    private fun insertEscrowLedger(
        conn: Connection,
        orderId: Long,
        ownerUuid: UUID,
        itemId: String,
        quantity: Int
    ) {
        val now = Timestamp.from(clock.instant())
        val sql = """
            INSERT INTO bazaar_escrow_ledger (order_id, owner_uuid, item_id, initial_deposited_qty, remaining_qty, status, created_at, updated_at)
            VALUES (?, ?, ?, ?, ?, 'LOCKED', ?, ?)
        """.trimIndent()
        conn.prepareStatement(sql).use { stmt ->
            stmt.setLong(1, orderId)
            stmt.setObject(2, ownerUuid)
            stmt.setString(3, itemId)
            stmt.setInt(4, quantity)
            stmt.setInt(5, quantity)
            stmt.setTimestamp(6, now)
            stmt.setTimestamp(7, now)
            stmt.executeUpdate()
        }
    }

    private fun consumeEscrowLedger(conn: Connection, orderId: Long, consumedQty: Int) {
        val selectSql = "SELECT remaining_qty FROM bazaar_escrow_ledger WHERE order_id = ? FOR UPDATE"
        val currentRemaining = conn.prepareStatement(selectSql).use { stmt ->
            stmt.setLong(1, orderId)
            stmt.executeQuery().use { rs ->
                check(rs.next()) { "Missing SELL escrow ledger for order $orderId" }
                rs.getInt("remaining_qty")
            }
        }
        val nextRemaining = currentRemaining - consumedQty
        require(nextRemaining >= 0) { "Escrow underflow for order $orderId" }
        val nextStatus = if (nextRemaining == 0) EscrowStatus.CONSUMED else EscrowStatus.LOCKED
        conn.prepareStatement(
            "UPDATE bazaar_escrow_ledger SET remaining_qty = ?, status = ?, updated_at = NOW() WHERE order_id = ?"
        ).use { stmt ->
            stmt.setInt(1, nextRemaining)
            stmt.setString(2, nextStatus.name)
            stmt.setLong(3, orderId)
            stmt.executeUpdate()
        }
    }

    private fun releaseEscrowLedger(conn: Connection, orderId: Long, expectedRemaining: Int) {
        val selectSql = "SELECT remaining_qty FROM bazaar_escrow_ledger WHERE order_id = ? FOR UPDATE"
        val currentRemaining = conn.prepareStatement(selectSql).use { stmt ->
            stmt.setLong(1, orderId)
            stmt.executeQuery().use { rs ->
                check(rs.next()) { "Missing SELL escrow ledger for order $orderId" }
                rs.getInt("remaining_qty")
            }
        }
        check(currentRemaining == expectedRemaining) {
            "Escrow mismatch on cancel for order $orderId: escrow=$currentRemaining, orderRemaining=$expectedRemaining"
        }
        conn.prepareStatement(
            "UPDATE bazaar_escrow_ledger SET remaining_qty = 0, status = 'RELEASED', updated_at = NOW() WHERE order_id = ?"
        ).use { stmt ->
            stmt.setLong(1, orderId)
            stmt.executeUpdate()
        }
    }

    private fun lockActiveOrders(
        conn: Connection,
        itemId: String,
        side: OrderSide,
        maxUnitPrice: Long?,
        minUnitPrice: Long?
    ): List<BazaarOrderRecord> {
        val priceOrder = if (side == OrderSide.SELL) "ASC" else "DESC"
        val priceClause = buildString {
            if (maxUnitPrice != null) append(" AND unit_price <= ?")
            if (minUnitPrice != null) append(" AND unit_price >= ?")
        }
        val sql = """
            SELECT *
            FROM bazaar_orders
            WHERE item_id = ? AND side = ? AND status = 'ACTIVE'$priceClause
            ORDER BY unit_price $priceOrder, created_at ASC, id ASC
            FOR UPDATE
        """.trimIndent()

        return conn.prepareStatement(sql).use { stmt ->
            var idx = 1
            stmt.setString(idx++, itemId)
            stmt.setString(idx++, side.name)
            if (maxUnitPrice != null) stmt.setLong(idx++, maxUnitPrice)
            if (minUnitPrice != null) stmt.setLong(idx++, minUnitPrice)
            stmt.executeQuery().use { rs ->
                buildList {
                    while (rs.next()) add(rs.toOrderRecord())
                }
            }
        }
    }

    private fun updateOrderFill(conn: Connection, orderId: Long, newFilled: Int, newStatus: OrderStatus) {
        conn.prepareStatement(
            "UPDATE bazaar_orders SET filled_amount = ?, status = ?, updated_at = NOW() WHERE id = ? AND status = 'ACTIVE'"
        ).use { stmt ->
            stmt.setInt(1, newFilled)
            stmt.setString(2, newStatus.name)
            stmt.setLong(3, orderId)
            check(stmt.executeUpdate() == 1) { "Concurrent modification detected on order $orderId" }
        }
    }

    private fun insertTrade(
        conn: Connection,
        orderId: Long,
        itemId: String,
        makerUuid: UUID,
        takerUuid: UUID,
        makerSide: OrderSide,
        quantity: Int,
        unitPrice: Long,
        totalPrice: Long,
        storageFee: Long,
        tradeTax: Long = 0L,
        createdAt: Instant
    ): BazaarTradeRecord {
        val sql = """
            INSERT INTO bazaar_trades (order_id, item_id, maker_uuid, taker_uuid, maker_side, quantity, unit_price, total_price, storage_fee, trade_tax, created_at)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            RETURNING *
        """.trimIndent()
        return conn.prepareStatement(sql).use { stmt ->
            stmt.setLong(1, orderId)
            stmt.setString(2, itemId)
            stmt.setObject(3, makerUuid)
            stmt.setObject(4, takerUuid)
            stmt.setString(5, makerSide.name)
            stmt.setInt(6, quantity)
            stmt.setLong(7, unitPrice)
            stmt.setLong(8, totalPrice)
            stmt.setLong(9, storageFee)
            stmt.setLong(10, tradeTax)
            stmt.setTimestamp(11, Timestamp.from(createdAt))
            stmt.executeQuery().use { rs ->
                check(rs.next()) { "Expected RETURNING row from bazaar_trades insert" }
                rs.toTradeRecord()
            }
        }
    }

    private fun insertCoinSettlement(
        conn: Connection,
        ownerUuid: UUID,
        reason: SettlementReason,
        coinAmount: Long,
        orderId: Long?,
        tradeId: Long?
    ): Long {
        val sql = """
            INSERT INTO bazaar_settlements (owner_uuid, kind, reason, coin_amount, initial_item_amount, item_amount, order_id, trade_id, status, created_at)
            VALUES (?, 'COIN', ?, ?, 0, 0, ?, ?, 'AVAILABLE', ?)
            RETURNING id
        """.trimIndent()
        return conn.prepareStatement(sql).use { stmt ->
            stmt.setObject(1, ownerUuid)
            stmt.setString(2, reason.name)
            stmt.setLong(3, coinAmount)
            if (orderId != null) stmt.setLong(4, orderId) else stmt.setNull(4, Types.BIGINT)
            if (tradeId != null) stmt.setLong(5, tradeId) else stmt.setNull(5, Types.BIGINT)
            stmt.setTimestamp(6, Timestamp.from(clock.instant()))
            stmt.executeQuery().use { rs ->
                check(rs.next()) { "Expected RETURNING id from coin settlement insert" }
                rs.getLong("id")
            }
        }
    }

    private fun ensureUserRow(conn: Connection, userUuid: UUID) {
        conn.prepareStatement(
            """
            INSERT INTO users (uuid, username, balance, first_joined_at, last_seen_at)
            VALUES (?, ?, 0, NOW(), NOW())
            ON CONFLICT (uuid) DO NOTHING
            """.trimIndent()
        ).use { stmt ->
            stmt.setObject(1, userUuid)
            stmt.setString(2, "player_${userUuid.toString().take(8)}")
            stmt.executeUpdate()
        }
    }

    private fun insertDeliveringItemSettlement(
        conn: Connection,
        ownerUuid: UUID,
        reason: SettlementReason,
        itemId: String,
        quantity: Int,
        orderId: Long?,
        tradeId: Long?,
        deliveryToken: UUID,
        reservedAt: Instant
    ): Long {
        val sql = """
            INSERT INTO bazaar_settlements (
                owner_uuid, kind, reason, item_id, coin_amount, initial_item_amount, item_amount,
                order_id, trade_id, parent_settlement_id, status, delivery_token, reserved_at, created_at
            )
            VALUES (?, 'ITEM', ?, ?, 0, ?, ?, ?, ?, NULL, 'DELIVERING', ?, ?, ?)
            RETURNING id
        """.trimIndent()
        val ts = Timestamp.from(reservedAt)
        return conn.prepareStatement(sql).use { stmt ->
            stmt.setObject(1, ownerUuid)
            stmt.setString(2, reason.name)
            stmt.setString(3, itemId)
            stmt.setInt(4, quantity)
            stmt.setInt(5, quantity)
            if (orderId != null) stmt.setLong(6, orderId) else stmt.setNull(6, Types.BIGINT)
            if (tradeId != null) stmt.setLong(7, tradeId) else stmt.setNull(7, Types.BIGINT)
            stmt.setObject(8, deliveryToken)
            stmt.setTimestamp(9, ts)
            stmt.setTimestamp(10, ts)
            stmt.executeQuery().use { rs ->
                check(rs.next()) { "Expected RETURNING id from delivering item settlement insert" }
                rs.getLong("id")
            }
        }
    }

    private fun insertItemSettlement(
        conn: Connection,
        ownerUuid: UUID,
        reason: SettlementReason,
        itemId: String,
        quantity: Int,
        orderId: Long?,
        tradeId: Long?,
        parentSettlementId: Long?
    ): Long {
        val sql = """
            INSERT INTO bazaar_settlements (
                owner_uuid, kind, reason, item_id, coin_amount, initial_item_amount, item_amount,
                order_id, trade_id, parent_settlement_id, status, created_at
            )
            VALUES (?, 'ITEM', ?, ?, 0, ?, ?, ?, ?, ?, 'AVAILABLE', ?)
            RETURNING id
        """.trimIndent()
        return conn.prepareStatement(sql).use { stmt ->
            stmt.setObject(1, ownerUuid)
            stmt.setString(2, reason.name)
            stmt.setString(3, itemId)
            stmt.setInt(4, quantity)
            stmt.setInt(5, quantity)
            if (orderId != null) stmt.setLong(6, orderId) else stmt.setNull(6, Types.BIGINT)
            if (tradeId != null) stmt.setLong(7, tradeId) else stmt.setNull(7, Types.BIGINT)
            if (parentSettlementId != null) stmt.setLong(8, parentSettlementId) else stmt.setNull(8, Types.BIGINT)
            stmt.setTimestamp(9, Timestamp.from(clock.instant()))
            stmt.executeQuery().use { rs ->
                check(rs.next()) { "Expected RETURNING id from item settlement insert" }
                rs.getLong("id")
            }
        }
    }

    private fun ResultSet.toOrderRecord(): BazaarOrderRecord = BazaarOrderRecord(
        id = getLong("id"),
        ownerUuid = getObject("owner_uuid", UUID::class.java),
        itemId = getString("item_id"),
        side = OrderSide.valueOf(getString("side")),
        unitPrice = getLong("unit_price"),
        initialAmount = getInt("initial_amount"),
        filledAmount = getInt("filled_amount"),
        status = OrderStatus.valueOf(getString("status")),
        createdAt = getTimestamp("created_at").toInstant(),
        updatedAt = getTimestamp("updated_at").toInstant()
    )

    private fun ResultSet.toTradeRecord(): BazaarTradeRecord = BazaarTradeRecord(
        id = getLong("id"),
        orderId = getLong("order_id"),
        itemId = getString("item_id"),
        makerUuid = getObject("maker_uuid", UUID::class.java),
        takerUuid = getObject("taker_uuid", UUID::class.java),
        makerSide = OrderSide.valueOf(getString("maker_side")),
        quantity = getInt("quantity"),
        unitPrice = getLong("unit_price"),
        totalPrice = getLong("total_price"),
        storageFee = getLong("storage_fee"),
        tradeTax = getLong("trade_tax"),
        createdAt = getTimestamp("created_at").toInstant()
    )

    private fun ResultSet.toSettlementRecord(): BazaarSettlementRecord = BazaarSettlementRecord(
        id = getLong("id"),
        ownerUuid = getObject("owner_uuid", UUID::class.java),
        kind = SettlementKind.valueOf(getString("kind")),
        reason = SettlementReason.valueOf(getString("reason")),
        itemId = getString("item_id"),
        coinAmount = getLong("coin_amount"),
        initialItemAmount = getInt("initial_item_amount"),
        itemAmount = getInt("item_amount"),
        orderId = getObject("order_id")?.let { (it as Number).toLong() },
        tradeId = getObject("trade_id")?.let { (it as Number).toLong() },
        parentSettlementId = getObject("parent_settlement_id")?.let { (it as Number).toLong() },
        status = SettlementStatus.valueOf(getString("status")),
        deliveryToken = getObject("delivery_token")?.let { it as UUID },
        reservedAt = getTimestamp("reserved_at")?.toInstant(),
        deliveredAt = getTimestamp("delivered_at")?.toInstant(),
        createdAt = getTimestamp("created_at").toInstant()
    )
}

