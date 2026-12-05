package prd.minecraft.suit.bazaar

import prd.minecraft.suit.config.BazaarPricingConfig
import prd.minecraft.suit.core.persistence.StaleResolutionAction
import prd.minecraft.suit.database.DatabaseHandle
import java.math.BigDecimal
import java.math.RoundingMode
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
    companion object {
        const val MAX_ACTIVE_ORDERS_PER_PLAYER: Int = 100
        const val ORDER_MATCH_BATCH_SIZE: Int = 64
        const val MAX_STALE_MINUTES: Long = 525_600L

        /**
         * Computes trade tax using [BigDecimal] + [RoundingMode.CEILING] (`M-8`, `BUG-07`) with overflow-safe
         * saturation to [grossProceeds] so misconfigured rates `>= 1.0` can never wrap `toLong()` into 0% tax.
         */
        fun computeTradeTax(grossProceeds: Long, tradeTaxRate: Double): Long {
            if (grossProceeds <= 0L || tradeTaxRate <= 0.0 || !tradeTaxRate.isFinite()) return 0L
            if (tradeTaxRate >= 1.0) return grossProceeds
            return computeTradeTax(grossProceeds, BigDecimal.valueOf(tradeTaxRate))
        }

        fun computeTradeTax(grossProceeds: Long, tradeTaxRateBd: BigDecimal): Long {
            if (grossProceeds <= 0L || tradeTaxRateBd.signum() <= 0) return 0L
            if (tradeTaxRateBd >= BigDecimal.ONE) return grossProceeds
            val grossBd = BigDecimal.valueOf(grossProceeds)
            val rounded = grossBd.multiply(tradeTaxRateBd).setScale(0, RoundingMode.CEILING)
            return if (rounded >= grossBd) grossProceeds else rounded.toLong().coerceIn(0L, grossProceeds)
        }
    }

    suspend fun registerItem(
        itemId: String,
        displayName: String,
        category: String = "GENERAL",
        active: Boolean = true
    ) {
        db.dbQuery {
            require(itemId.isNotBlank() && itemId.length <= 128) { "itemId must be 1..128 characters" }
            require(displayName.isNotBlank() && displayName.length <= 128) { "displayName must be 1..128 characters" }
            require(category.isNotBlank() && category.length <= 64) { "category must be 1..64 characters" }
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
        BazaarReadGuard.invalidateActiveItemCache(itemId)
        BazaarReadGuard.invalidateMarketCache()
    }

    suspend fun creditBalance(userUuid: UUID, amount: Long): Long = db.dbQuery {
        require(amount > 0L) { "credit amount must be positive" }
        val conn = jdbc()
        val current = lockUserBalance(conn, userUuid)
        val updated = Math.addExact(current, amount)
        updateUserBalance(conn, userUuid, updated)
        updated
    }

    suspend fun getBalance(userUuid: UUID): Long = db.readOnlyJdbc { conn ->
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
        ensureUserRow(conn, ownerUuid)
        val balance = lockUserBalance(conn, ownerUuid)
        val activeCount = countActiveOrdersForOwner(conn, ownerUuid)
        require(activeCount < MAX_ACTIVE_ORDERS_PER_PLAYER) {
            "Active order limit ($MAX_ACTIVE_ORDERS_PER_PLAYER) reached"
        }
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
        unitPrice: Long,
        idempotencyKey: UUID? = null
    ): BazaarOrderRecord = db.dbQuery {
        require(quantity > 0) { "quantity must be positive" }
        require(unitPrice > 0L) { "unitPrice must be positive" }
        // M-8: Prevent notional value Long overflow on future match/trade recording.
        Math.multiplyExact(quantity.toLong(), unitPrice)
        val conn = jdbc()

        requireActiveItem(conn, itemId)
        ensureUserRow(conn, ownerUuid)
        lockUserBalance(conn, ownerUuid)

        // C-04: Return already-committed order if the same idempotencyKey is retried.
        if (idempotencyKey != null) {
            val existing = findCommittedSellOperationTx(conn, ownerUuid, idempotencyKey)
            if (existing != null) {
                check(existing.operation == BazaarSellOperationKind.PLACE_SELL_ORDER && existing.orderId != null) {
                    "Idempotency key $idempotencyKey already used for ${existing.operation}"
                }
                return@dbQuery requireNotNull(getOrderTx(conn, existing.orderId)) {
                    "Committed order ${existing.orderId} missing for idempotency key $idempotencyKey"
                }
            }
        }

        val activeCount = countActiveOrdersForOwner(conn, ownerUuid)
        require(activeCount < MAX_ACTIVE_ORDERS_PER_PLAYER) {
            "Active order limit ($MAX_ACTIVE_ORDERS_PER_PLAYER) reached"
        }
        val order = insertOrder(conn, ownerUuid, itemId, OrderSide.SELL, unitPrice, quantity)
        insertEscrowLedger(conn, order.id, ownerUuid, itemId, quantity)
        if (idempotencyKey != null) {
            insertSellIdempotencyKey(
                conn = conn,
                idempotencyKey = idempotencyKey,
                ownerUuid = ownerUuid,
                operation = BazaarSellOperationKind.PLACE_SELL_ORDER,
                itemId = itemId,
                requestedQuantity = quantity,
                filledQuantity = 0,
                totalEarned = 0L,
                unfilledQuantity = 0,
                orderId = order.id,
                returnSettlementId = null,
                createdAt = order.createdAt
            )
        }
        order
    }

    /**
     * Executes an instant buy against ACTIVE SELL orders (price-time priority).
     * Uses FOR UPDATE on both taker balance and candidate SELL orders in bounded batches
     * (INV-CNC-001, INV-CNC-002, INV-CONS-004, M-8).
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

        ensureUserRow(conn, takerUuid)
        var availableBalance = lockUserBalance(conn, takerUuid)

        var remainingToBuy = requestedQuantity
        var totalFilled = 0
        var totalSpent = 0L
        val trades = mutableListOf<BazaarTradeRecord>()
        val fillTime = clock.instant()
        var stoppedByBalance = false
        var lastBatchOrder: BazaarOrderRecord? = null

        while (remainingToBuy > 0 && !stoppedByBalance) {
            val orders = lockActiveOrders(
                conn = conn,
                itemId = itemId,
                side = OrderSide.SELL,
                maxUnitPrice = maxUnitPrice,
                minUnitPrice = null,
                excludeOwnerUuid = takerUuid,
                afterOrder = lastBatchOrder,
                limit = ORDER_MATCH_BATCH_SIZE
            )
            if (orders.isEmpty()) break
            lastBatchOrder = orders.last()

            var batchFilled = 0
            val pendingFills = ArrayList<PendingOrderFill>(orders.size)
            for (order in orders) {
                if (remainingToBuy <= 0) break
                val orderRemaining = order.remainingAmount
                if (orderRemaining <= 0) continue

                // H-6: Clamp before .toInt() so high balances (>= 2^31) never overflow into negative quantities on 1-coin orders.
                val affordableQty = (availableBalance / order.unitPrice)
                    .coerceAtMost(Int.MAX_VALUE.toLong())
                    .toInt()
                if (affordableQty <= 0) {
                    stoppedByBalance = true
                    break
                }

                val fillQty = minOf(remainingToBuy, orderRemaining, affordableQty)
                if (fillQty <= 0) continue

                val grossProceeds = Math.multiplyExact(fillQty.toLong(), order.unitPrice)
                val feeResult = LazyStorageFeeCalculator.calculate(
                    grossProceeds = grossProceeds,
                    createdAt = order.createdAt,
                    filledAt = fillTime,
                    feeRatePerHourBd = activePricing.storageFeeRatePerHourBd
                )
                val rawTradeTax = computeTradeTax(grossProceeds, activePricing.tradeTaxRateBd)
                val effectiveTax = rawTradeTax.coerceAtMost(grossProceeds - feeResult.storageFee)
                val netProceeds = grossProceeds - feeResult.storageFee - effectiveTax

                val newFilled = order.filledAmount + fillQty
                val newStatus = if (newFilled == order.initialAmount) OrderStatus.FILLED else OrderStatus.ACTIVE
                pendingFills.add(
                    PendingOrderFill(
                        order = order,
                        fillQty = fillQty,
                        newFilled = newFilled,
                        newStatus = newStatus,
                        totalPrice = grossProceeds,
                        storageFee = feeResult.storageFee,
                        tradeTax = effectiveTax,
                        netProceeds = netProceeds
                    )
                )

                availableBalance -= grossProceeds
                totalSpent = Math.addExact(totalSpent, grossProceeds)
                totalFilled += fillQty
                batchFilled += fillQty
                remainingToBuy -= fillQty
                // O-05: Break immediately when balance is exhausted to avoid an extra lockActiveOrders batch round-trip.
                if (availableBalance <= 0L) {
                    stoppedByBalance = true
                    break
                }
            }
            if (pendingFills.isNotEmpty()) {
                batchUpdateOrderFills(conn, pendingFills)
                batchConsumeEscrowLedgers(conn, pendingFills)
                val batchTrades = insertTradesBatch(
                    conn = conn,
                    itemId = itemId,
                    takerUuid = takerUuid,
                    makerSide = OrderSide.SELL,
                    fills = pendingFills,
                    createdAt = fillTime
                )
                trades.addAll(batchTrades)
                batchInsertCoinSettlements(conn, pendingFills, batchTrades, fillTime)
            }
            if (batchFilled == 0) break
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
        minUnitPrice: Long? = null,
        idempotencyKey: UUID? = null
    ): InstantSellResult = db.dbQuery {
        require(requestedQuantity > 0) { "requestedQuantity must be positive" }
        val conn = jdbc()
        requireActiveItem(conn, itemId)
        val activePricing = pricingProvider()

        ensureUserRow(conn, takerUuid)
        val currentTakerBalance = lockUserBalance(conn, takerUuid)

        // C-04: Return already-committed result if the same idempotencyKey is retried.
        if (idempotencyKey != null) {
            val existing = findCommittedSellOperationTx(conn, takerUuid, idempotencyKey)
            if (existing != null) {
                check(existing.operation == BazaarSellOperationKind.INSTANT_SELL) {
                    "Idempotency key $idempotencyKey already used for ${existing.operation}"
                }
                return@dbQuery InstantSellResult(
                    filledQuantity = existing.filledQuantity,
                    totalEarned = existing.totalEarned,
                    unfilledQuantity = existing.unfilledQuantity,
                    trades = emptyList(),
                    returnReservation = existing.returnReservation
                )
            }
        }

        var remainingToSell = requestedQuantity
        var totalFilled = 0
        var totalEarned = 0L
        val trades = mutableListOf<BazaarTradeRecord>()
        val fillTime = clock.instant()
        var lastBatchOrder: BazaarOrderRecord? = null

        while (remainingToSell > 0) {
            val orders = lockActiveOrders(
                conn = conn,
                itemId = itemId,
                side = OrderSide.BUY,
                maxUnitPrice = null,
                minUnitPrice = minUnitPrice,
                excludeOwnerUuid = takerUuid,
                afterOrder = lastBatchOrder,
                limit = ORDER_MATCH_BATCH_SIZE
            )
            if (orders.isEmpty()) break
            lastBatchOrder = orders.last()

            var batchFilled = 0
            val pendingFills = ArrayList<PendingOrderFill>(orders.size)
            for (order in orders) {
                if (remainingToSell <= 0) break
                val orderRemaining = order.remainingAmount
                if (orderRemaining <= 0) continue

                val fillQty = minOf(remainingToSell, orderRemaining)
                val totalPrice = Math.multiplyExact(fillQty.toLong(), order.unitPrice)
                val tradeTax = computeTradeTax(totalPrice, activePricing.tradeTaxRateBd)
                val netEarned = totalPrice - tradeTax

                val newFilled = order.filledAmount + fillQty
                val newStatus = if (newFilled == order.initialAmount) OrderStatus.FILLED else OrderStatus.ACTIVE
                pendingFills.add(
                    PendingOrderFill(
                        order = order,
                        fillQty = fillQty,
                        newFilled = newFilled,
                        newStatus = newStatus,
                        totalPrice = totalPrice,
                        storageFee = 0L,
                        tradeTax = tradeTax,
                        netProceeds = netEarned
                    )
                )

                totalEarned = Math.addExact(totalEarned, netEarned)
                totalFilled += fillQty
                batchFilled += fillQty
                remainingToSell -= fillQty
            }
            if (pendingFills.isNotEmpty()) {
                batchUpdateOrderFills(conn, pendingFills)
                val batchTrades = insertTradesBatch(
                    conn = conn,
                    itemId = itemId,
                    takerUuid = takerUuid,
                    makerSide = OrderSide.BUY,
                    fills = pendingFills,
                    createdAt = fillTime
                )
                trades.addAll(batchTrades)
                batchInsertItemSettlements(conn, itemId, pendingFills, batchTrades, fillTime)
            }
            if (batchFilled == 0) break
        }

        if (totalEarned > 0L) {
            updateUserBalance(conn, takerUuid, Math.addExact(currentTakerBalance, totalEarned))
        }

        // C-04: Atomically persist a DELIVERING return settlement inside the same DB transaction
        // so crash/OOM/shutdown between DB commit and inventory return NEVER loses unfilled items.
        val returnReservation = if (remainingToSell > 0) {
            val token = UUID.randomUUID()
            val settlementId = insertDeliveringItemSettlement(
                conn = conn,
                ownerUuid = takerUuid,
                reason = SettlementReason.INSTANT_SELL_RETURN,
                itemId = itemId,
                quantity = remainingToSell,
                orderId = trades.lastOrNull()?.orderId,
                tradeId = trades.lastOrNull()?.id,
                deliveryToken = token,
                reservedAt = fillTime
            )
            ItemReservation(
                settlementId = settlementId,
                ownerUuid = takerUuid,
                itemId = itemId,
                itemAmount = remainingToSell,
                deliveryToken = token
            )
        } else {
            null
        }

        if (idempotencyKey != null) {
            insertSellIdempotencyKey(
                conn = conn,
                idempotencyKey = idempotencyKey,
                ownerUuid = takerUuid,
                operation = BazaarSellOperationKind.INSTANT_SELL,
                itemId = itemId,
                requestedQuantity = requestedQuantity,
                filledQuantity = totalFilled,
                totalEarned = totalEarned,
                unfilledQuantity = remainingToSell,
                orderId = trades.lastOrNull()?.orderId,
                returnSettlementId = returnReservation?.settlementId,
                createdAt = fillTime
            )
        }

        InstantSellResult(
            filledQuantity = totalFilled,
            totalEarned = totalEarned,
            unfilledQuantity = remainingToSell,
            trades = trades,
            returnReservation = returnReservation
        )
    }

    /**
     * Probes PostgreSQL for a previously committed sell operation by its client-generated [idempotencyKey] (`C-04`).
     * Used after indeterminate JDBC/socket exceptions to distinguish committed vs rolled-back transactions
     * so items are NEVER double-refunded after a post-commit network failure.
     */
    suspend fun findCommittedSellOperation(
        ownerUuid: UUID,
        idempotencyKey: UUID
    ): CommittedSellOperation? = db.dbQuery {
        findCommittedSellOperationTx(jdbc(), ownerUuid, idempotencyKey)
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
     * Atomically reserves a batch of AVAILABLE ITEM settlements for [ownerUuid] in one transaction (`OPT-04`, `INV-CNC-003 ~ 004`).
     */
    suspend fun reserveItemSettlementsBatch(
        ownerUuid: UUID,
        settlementIds: List<Long>
    ): List<ItemReservation> {
        val uniqueIds = settlementIds.distinct()
        if (uniqueIds.isEmpty()) return emptyList()
        return db.dbQuery {
            val conn = jdbc()
            val idArray = conn.createArrayOf("bigint", uniqueIds.toTypedArray())
            val rows = conn.prepareStatement(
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
        val ordered = completions.sortedBy { it.first }
        return db.dbQuery {
            val conn = jdbc()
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
                                    insertItemSettlement(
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
                        if (releaseBatched > 0) releaseStmt.executeBatch()
                        if (deliverBatched > 0) deliverStmt.executeBatch()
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
    suspend fun isActiveItem(itemId: String): Boolean = db.readOnlyJdbc { conn ->
        conn.prepareStatement("SELECT active FROM bazaar_items WHERE item_id = ?").use { stmt ->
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
    suspend fun findStaleDeliveries(
        olderThanMinutes: Long = 5L,
        limit: Int = 200
    ): List<BazaarSettlementRecord> = db.readOnlyJdbc { conn ->
        require(olderThanMinutes in 0L..MAX_STALE_MINUTES) {
            "olderThanMinutes must be in 0..$MAX_STALE_MINUTES"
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
            require(minAgeMinutes in 0L..MAX_STALE_MINUTES) {
                "minAgeMinutes must be in 0..$MAX_STALE_MINUTES"
            }
        }
        val conn = jdbc()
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

    suspend fun getOrder(orderId: Long): BazaarOrderRecord? = db.readOnlyJdbc { conn ->
        conn.prepareStatement("SELECT * FROM bazaar_orders WHERE id = ?").use { stmt ->
            stmt.setLong(1, orderId)
            stmt.executeQuery().use { rs ->
                if (rs.next()) rs.toOrderRecord() else null
            }
        }
    }

    suspend fun getEscrowForOrder(orderId: Long): BazaarEscrowRecord? = db.readOnlyJdbc { conn ->
        conn.prepareStatement("SELECT * FROM bazaar_escrow_ledger WHERE order_id = ?").use { stmt ->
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

    suspend fun listActiveItems(): List<BazaarItemRecord> = db.readOnlyJdbc { conn ->
        conn.prepareStatement(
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

    /**
     * Single read-only `LEFT JOIN + GROUP BY` market catalog query (`OPT-04`), replacing the
     * two separate `listActiveItems()` + `getAllOrderBookSummaries()` transactions.
     */
    suspend fun listActiveItemsWithOrderBookSummaries(): List<Pair<BazaarItemRecord, OrderBookSummary>> =
        db.readOnlyJdbc { conn ->
            val sql = """
                SELECT
                    bi.item_id,
                    bi.display_name,
                    bi.category,
                    bi.active,
                    MAX(CASE WHEN bo.side = 'BUY' THEN bo.unit_price END) AS best_buy_price,
                    MIN(CASE WHEN bo.side = 'SELL' THEN bo.unit_price END) AS best_sell_price,
                    COALESCE(SUM(CASE WHEN bo.side = 'BUY' THEN (bo.initial_amount - bo.filled_amount) ELSE 0 END), 0) AS total_buy_volume,
                    COALESCE(SUM(CASE WHEN bo.side = 'SELL' THEN (bo.initial_amount - bo.filled_amount) ELSE 0 END), 0) AS total_sell_volume
                FROM bazaar_items bi
                LEFT JOIN bazaar_orders bo ON bo.item_id = bi.item_id AND bo.status = 'ACTIVE'
                WHERE bi.active = TRUE
                GROUP BY bi.item_id, bi.display_name, bi.category, bi.active
                ORDER BY bi.category ASC, bi.display_name ASC, bi.item_id ASC
            """.trimIndent()
            conn.prepareStatement(sql).use { stmt ->
                stmt.executeQuery().use { rs ->
                    buildList {
                        while (rs.next()) {
                            val itemId = rs.getString("item_id")
                            val item = BazaarItemRecord(
                                itemId = itemId,
                                displayName = rs.getString("display_name"),
                                category = rs.getString("category"),
                                active = rs.getBoolean("active")
                            )
                            val summary = OrderBookSummary(
                                itemId = itemId,
                                bestBuyPrice = rs.getObject("best_buy_price")?.let { (it as Number).toLong() },
                                bestSellPrice = rs.getObject("best_sell_price")?.let { (it as Number).toLong() },
                                totalBuyVolume = rs.getLong("total_buy_volume"),
                                totalSellVolume = rs.getLong("total_sell_volume")
                            )
                            add(item to summary)
                        }
                    }
                }
            }
        }

    suspend fun getOrderBookSummary(itemId: String): OrderBookSummary = db.readOnlyJdbc { conn ->
        val sql = """
            SELECT
                MAX(CASE WHEN side = 'BUY' THEN unit_price END) AS best_buy_price,
                MIN(CASE WHEN side = 'SELL' THEN unit_price END) AS best_sell_price,
                COALESCE(SUM(CASE WHEN side = 'BUY' THEN (initial_amount - filled_amount) ELSE 0 END), 0) AS total_buy_volume,
                COALESCE(SUM(CASE WHEN side = 'SELL' THEN (initial_amount - filled_amount) ELSE 0 END), 0) AS total_sell_volume
            FROM bazaar_orders
            WHERE item_id = ? AND status = 'ACTIVE'
        """.trimIndent()
        conn.prepareStatement(sql).use { stmt ->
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

    /**
     * Batched single-query order book summary for all active items (`M-8`, eliminates N+1 GUI queries).
     */
    suspend fun getAllOrderBookSummaries(): Map<String, OrderBookSummary> = db.readOnlyJdbc { conn ->
        val sql = """
            SELECT
                item_id,
                MAX(CASE WHEN side = 'BUY' THEN unit_price END) AS best_buy_price,
                MIN(CASE WHEN side = 'SELL' THEN unit_price END) AS best_sell_price,
                COALESCE(SUM(CASE WHEN side = 'BUY' THEN (initial_amount - filled_amount) ELSE 0 END), 0) AS total_buy_volume,
                COALESCE(SUM(CASE WHEN side = 'SELL' THEN (initial_amount - filled_amount) ELSE 0 END), 0) AS total_sell_volume
            FROM bazaar_orders
            WHERE status = 'ACTIVE'
            GROUP BY item_id
        """.trimIndent()
        conn.prepareStatement(sql).use { stmt ->
            stmt.executeQuery().use { rs ->
                buildMap {
                    while (rs.next()) {
                        val itemId = rs.getString("item_id")
                        val bestBuy = rs.getObject("best_buy_price")?.let { (it as Number).toLong() }
                        val bestSell = rs.getObject("best_sell_price")?.let { (it as Number).toLong() }
                        put(
                            itemId,
                            OrderBookSummary(
                                itemId = itemId,
                                bestBuyPrice = bestBuy,
                                bestSellPrice = bestSell,
                                totalBuyVolume = rs.getLong("total_buy_volume"),
                                totalSellVolume = rs.getLong("total_sell_volume")
                            )
                        )
                    }
                }
            }
        }
    }

    suspend fun getSettlementById(ownerUuid: UUID, settlementId: Long): BazaarSettlementRecord? = db.readOnlyJdbc { conn ->
        conn.prepareStatement(
            "SELECT * FROM bazaar_settlements WHERE id = ? AND owner_uuid = ?"
        ).use { stmt ->
            stmt.setLong(1, settlementId)
            stmt.setObject(2, ownerUuid)
            stmt.executeQuery().use { rs ->
                if (rs.next()) rs.toSettlementRecord() else null
            }
        }
    }

    suspend fun listAvailableSettlementsForOwner(
        ownerUuid: UUID,
        limit: Int = 200
    ): List<BazaarSettlementRecord> = db.dbQuery {
        val safeLimit = limit.coerceIn(1, 1_000)
        jdbc().prepareStatement(
            "SELECT * FROM bazaar_settlements WHERE owner_uuid = ? AND status = 'AVAILABLE' ORDER BY created_at ASC, id ASC LIMIT ?"
        ).use { stmt ->
            stmt.setObject(1, ownerUuid)
            stmt.setInt(2, safeLimit)
            stmt.executeQuery().use { rs ->
                buildList {
                    while (rs.next()) add(rs.toSettlementRecord())
                }
            }
        }
    }

    /**
     * Atomically claims all AVAILABLE COIN settlements for [ownerUuid] in one transaction
     * following lock order `bazaar_settlements (id ASC) -> users` (`M-8`, `INV-CNC-002`, `INV-CNC-005`).
     */
    suspend fun claimAllAvailableCoinSettlements(ownerUuid: UUID): Pair<Int, Long> = db.dbQuery {
        val conn = jdbc()
        val selectSql = """
            SELECT id, coin_amount
            FROM bazaar_settlements
            WHERE owner_uuid = ? AND kind = 'COIN' AND status = 'AVAILABLE'
            ORDER BY id ASC
            FOR UPDATE
        """.trimIndent()
        val claimedIds = mutableListOf<Long>()
        var totalCoins = 0L
        conn.prepareStatement(selectSql).use { stmt ->
            stmt.setObject(1, ownerUuid)
            stmt.executeQuery().use { rs ->
                while (rs.next()) {
                    claimedIds += rs.getLong("id")
                    totalCoins = Math.addExact(totalCoins, rs.getLong("coin_amount"))
                }
            }
        }
        if (claimedIds.isEmpty()) return@dbQuery (0 to 0L)

        conn.prepareStatement(
            "UPDATE bazaar_settlements SET status = 'DELIVERED', delivered_at = NOW() WHERE id = ANY(?) AND status = 'AVAILABLE'"
        ).use { stmt ->
            val sqlArray = conn.createArrayOf("bigint", claimedIds.toTypedArray())
            stmt.setArray(1, sqlArray)
            stmt.executeUpdate()
        }
        ensureUserRow(conn, ownerUuid)
        val currentBalance = lockUserBalance(conn, ownerUuid)
        updateUserBalance(conn, ownerUuid, Math.addExact(currentBalance, totalCoins))
        claimedIds.size to totalCoins
    }

    suspend fun listActiveOrdersForOwner(
        ownerUuid: UUID,
        limit: Int = 200
    ): List<BazaarOrderRecord> = db.dbQuery {
        val safeLimit = limit.coerceIn(1, 1_000)
        jdbc().prepareStatement(
            "SELECT * FROM bazaar_orders WHERE owner_uuid = ? AND status = 'ACTIVE' ORDER BY created_at DESC, id DESC LIMIT ?"
        ).use { stmt ->
            stmt.setObject(1, ownerUuid)
            stmt.setInt(2, safeLimit)
            stmt.executeQuery().use { rs ->
                buildList {
                    while (rs.next()) add(rs.toOrderRecord())
                }
            }
        }
    }

    suspend fun listSettlementsForOwner(
        ownerUuid: UUID,
        newestFirst: Boolean = false,
        limit: Int = 500
    ): List<BazaarSettlementRecord> = db.dbQuery {
        val direction = if (newestFirst) "DESC" else "ASC"
        val safeLimit = limit.coerceIn(1, 2_000)
        jdbc().prepareStatement(
            "SELECT * FROM bazaar_settlements WHERE owner_uuid = ? ORDER BY created_at $direction, id $direction LIMIT ?"
        ).use { stmt ->
            stmt.setObject(1, ownerUuid)
            stmt.setInt(2, safeLimit)
            stmt.executeQuery().use { rs ->
                buildList {
                    while (rs.next()) add(rs.toSettlementRecord())
                }
            }
        }
    }

    /**
     * Loads settlements for the player's inbox GUI (`M-06`):
     * always sorts `AVAILABLE` and `DELIVERING` ahead of `DELIVERED` history so unclaimed items/coins
     * are never truncated behind >225 historical `DELIVERED` rows, and returns the exact `COUNT(*)`
     * of `AVAILABLE` settlements in PostgreSQL.
     */
    suspend fun listSettlementsForInbox(
        ownerUuid: UUID,
        limit: Int = 225
    ): Pair<List<BazaarSettlementRecord>, Int> = db.dbQuery {
        val conn = jdbc()
        val safeLimit = limit.coerceIn(1, 2_000)
        val totalAvailable = conn.prepareStatement(
            "SELECT COUNT(*) FROM bazaar_settlements WHERE owner_uuid = ? AND status = 'AVAILABLE'"
        ).use { stmt ->
            stmt.setObject(1, ownerUuid)
            stmt.executeQuery().use { rs ->
                if (rs.next()) rs.getInt(1) else 0
            }
        }
        val rows = conn.prepareStatement(
            """
            SELECT *
            FROM bazaar_settlements
            WHERE owner_uuid = ?
            ORDER BY CASE status
                WHEN 'AVAILABLE' THEN 0
                WHEN 'DELIVERING' THEN 1
                ELSE 2
            END ASC, created_at DESC, id DESC
            LIMIT ?
            """.trimIndent()
        ).use { stmt ->
            stmt.setObject(1, ownerUuid)
            stmt.setInt(2, safeLimit)
            stmt.executeQuery().use { rs ->
                buildList {
                    while (rs.next()) add(rs.toSettlementRecord())
                }
            }
        }
        rows to totalAvailable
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

    private data class PendingOrderFill(
        val order: BazaarOrderRecord,
        val fillQty: Int,
        val newFilled: Int,
        val newStatus: OrderStatus,
        val totalPrice: Long,
        val storageFee: Long,
        val tradeTax: Long,
        val netProceeds: Long
    )

    private fun consumeEscrowLedger(conn: Connection, orderId: Long, consumedQty: Int) {
        // O-05: Parent order row is already locked FOR UPDATE; collapse SELECT+UPDATE to 1 conditional UPDATE.
        val sql = """
            UPDATE bazaar_escrow_ledger
            SET remaining_qty = remaining_qty - ?,
                status = CASE WHEN remaining_qty - ? = 0 THEN 'CONSUMED' ELSE 'LOCKED' END,
                updated_at = NOW()
            WHERE order_id = ? AND remaining_qty >= ?
        """.trimIndent()
        conn.prepareStatement(sql).use { stmt ->
            stmt.setInt(1, consumedQty)
            stmt.setInt(2, consumedQty)
            stmt.setLong(3, orderId)
            stmt.setInt(4, consumedQty)
            check(stmt.executeUpdate() == 1) {
                "Escrow underflow or missing SELL escrow ledger for order $orderId (consumedQty=$consumedQty)"
            }
        }
    }

    private fun releaseEscrowLedger(conn: Connection, orderId: Long, expectedRemaining: Int) {
        // O-05: Parent order row is already locked FOR UPDATE; collapse SELECT+UPDATE to 1 conditional UPDATE.
        val sql = """
            UPDATE bazaar_escrow_ledger
            SET remaining_qty = 0, status = 'RELEASED', updated_at = NOW()
            WHERE order_id = ? AND remaining_qty = ?
        """.trimIndent()
        conn.prepareStatement(sql).use { stmt ->
            stmt.setLong(1, orderId)
            stmt.setInt(2, expectedRemaining)
            check(stmt.executeUpdate() == 1) {
                "Escrow mismatch or missing SELL escrow ledger on cancel for order $orderId (expected=$expectedRemaining)"
            }
        }
    }

    private fun batchUpdateOrderFills(conn: Connection, fills: List<PendingOrderFill>) {
        if (fills.size == 1) {
            val f = fills[0]
            updateOrderFill(conn, f.order.id, f.newFilled, f.newStatus)
            return
        }
        conn.prepareStatement(
            "UPDATE bazaar_orders SET filled_amount = ?, status = ?, updated_at = NOW() WHERE id = ? AND status = 'ACTIVE'"
        ).use { stmt ->
            for (f in fills) {
                stmt.setInt(1, f.newFilled)
                stmt.setString(2, f.newStatus.name)
                stmt.setLong(3, f.order.id)
                stmt.addBatch()
            }
            val counts = stmt.executeBatch()
            for (i in counts.indices) {
                check(counts[i] == 1) { "Concurrent modification detected on order ${fills[i].order.id}" }
            }
        }
    }

    private fun batchConsumeEscrowLedgers(conn: Connection, fills: List<PendingOrderFill>) {
        if (fills.size == 1) {
            val f = fills[0]
            consumeEscrowLedger(conn, f.order.id, f.fillQty)
            return
        }
        val sql = """
            UPDATE bazaar_escrow_ledger
            SET remaining_qty = remaining_qty - ?,
                status = CASE WHEN remaining_qty - ? = 0 THEN 'CONSUMED' ELSE 'LOCKED' END,
                updated_at = NOW()
            WHERE order_id = ? AND remaining_qty >= ?
        """.trimIndent()
        conn.prepareStatement(sql).use { stmt ->
            for (f in fills) {
                stmt.setInt(1, f.fillQty)
                stmt.setInt(2, f.fillQty)
                stmt.setLong(3, f.order.id)
                stmt.setInt(4, f.fillQty)
                stmt.addBatch()
            }
            val counts = stmt.executeBatch()
            for (i in counts.indices) {
                check(counts[i] == 1) { "Escrow underflow or missing SELL escrow ledger for order ${fills[i].order.id}" }
            }
        }
    }

    private fun insertTradesBatch(
        conn: Connection,
        itemId: String,
        takerUuid: UUID,
        makerSide: OrderSide,
        fills: List<PendingOrderFill>,
        createdAt: Instant
    ): List<BazaarTradeRecord> {
        if (fills.size == 1) {
            val f = fills[0]
            return listOf(
                insertTrade(
                    conn = conn,
                    orderId = f.order.id,
                    itemId = itemId,
                    makerUuid = f.order.ownerUuid,
                    takerUuid = takerUuid,
                    makerSide = makerSide,
                    quantity = f.fillQty,
                    unitPrice = f.order.unitPrice,
                    totalPrice = f.totalPrice,
                    storageFee = f.storageFee,
                    tradeTax = f.tradeTax,
                    createdAt = createdAt
                )
            )
        }
        val n = fills.size
        val orderIds = Array<Any>(n) { fills[it].order.id }
        val makerUuids = Array<Any>(n) { fills[it].order.ownerUuid }
        val quantities = Array<Any>(n) { fills[it].fillQty }
        val unitPrices = Array<Any>(n) { fills[it].order.unitPrice }
        val totalPrices = Array<Any>(n) { fills[it].totalPrice }
        val storageFees = Array<Any>(n) { fills[it].storageFee }
        val tradeTaxes = Array<Any>(n) { fills[it].tradeTax }

        val sql = """
            INSERT INTO bazaar_trades (
                order_id, item_id, maker_uuid, taker_uuid, maker_side,
                quantity, unit_price, total_price, storage_fee, trade_tax, created_at
            )
            SELECT t.order_id, ?, t.maker_uuid, ?, ?, t.quantity, t.unit_price, t.total_price, t.storage_fee, t.trade_tax, ?
            FROM UNNEST(?::bigint[], ?::uuid[], ?::int4[], ?::bigint[], ?::bigint[], ?::bigint[], ?::bigint[])
                 WITH ORDINALITY AS t(order_id, maker_uuid, quantity, unit_price, total_price, storage_fee, trade_tax, ord)
            ORDER BY t.ord
            RETURNING *
        """.trimIndent()

        return conn.prepareStatement(sql).use { stmt ->
            stmt.setString(1, itemId)
            stmt.setObject(2, takerUuid)
            stmt.setString(3, makerSide.name)
            stmt.setTimestamp(4, Timestamp.from(createdAt))
            stmt.setArray(5, conn.createArrayOf("bigint", orderIds))
            stmt.setArray(6, conn.createArrayOf("uuid", makerUuids))
            stmt.setArray(7, conn.createArrayOf("int4", quantities))
            stmt.setArray(8, conn.createArrayOf("bigint", unitPrices))
            stmt.setArray(9, conn.createArrayOf("bigint", totalPrices))
            stmt.setArray(10, conn.createArrayOf("bigint", storageFees))
            stmt.setArray(11, conn.createArrayOf("bigint", tradeTaxes))
            stmt.executeQuery().use { rs ->
                val out = ArrayList<BazaarTradeRecord>(n)
                while (rs.next()) out.add(rs.toTradeRecord())
                check(out.size == n) { "Expected $n trade rows from UNNEST batch insert, got ${out.size}" }
                out
            }
        }
    }

    private fun batchInsertCoinSettlements(
        conn: Connection,
        fills: List<PendingOrderFill>,
        batchTrades: List<BazaarTradeRecord>,
        createdAt: Instant
    ) {
        val sql = """
            INSERT INTO bazaar_settlements (owner_uuid, kind, reason, coin_amount, initial_item_amount, item_amount, order_id, trade_id, status, created_at)
            VALUES (?, 'COIN', ?, ?, 0, 0, ?, ?, 'AVAILABLE', ?)
        """.trimIndent()
        val ts = Timestamp.from(createdAt)
        var added = 0
        conn.prepareStatement(sql).use { stmt ->
            for (i in fills.indices) {
                val f = fills[i]
                if (f.netProceeds <= 0L) continue
                stmt.setObject(1, f.order.ownerUuid)
                stmt.setString(2, SettlementReason.MAKER_SELL_PROCEEDS.name)
                stmt.setLong(3, f.netProceeds)
                stmt.setLong(4, f.order.id)
                stmt.setLong(5, batchTrades[i].id)
                stmt.setTimestamp(6, ts)
                stmt.addBatch()
                added++
            }
            if (added > 0) stmt.executeBatch()
        }
    }

    private fun batchInsertItemSettlements(
        conn: Connection,
        itemId: String,
        fills: List<PendingOrderFill>,
        batchTrades: List<BazaarTradeRecord>,
        createdAt: Instant
    ) {
        val sql = """
            INSERT INTO bazaar_settlements (
                owner_uuid, kind, reason, item_id, coin_amount, initial_item_amount, item_amount,
                order_id, trade_id, parent_settlement_id, status, created_at
            )
            VALUES (?, 'ITEM', ?, ?, 0, ?, ?, ?, ?, NULL, 'AVAILABLE', ?)
        """.trimIndent()
        val ts = Timestamp.from(createdAt)
        conn.prepareStatement(sql).use { stmt ->
            for (i in fills.indices) {
                val f = fills[i]
                stmt.setObject(1, f.order.ownerUuid)
                stmt.setString(2, SettlementReason.MAKER_BUY_ITEMS.name)
                stmt.setString(3, itemId)
                stmt.setInt(4, f.fillQty)
                stmt.setInt(5, f.fillQty)
                stmt.setLong(6, f.order.id)
                stmt.setLong(7, batchTrades[i].id)
                stmt.setTimestamp(8, ts)
                stmt.addBatch()
            }
            stmt.executeBatch()
        }
    }

    private fun countActiveOrdersForOwner(conn: Connection, ownerUuid: UUID): Int =
        conn.prepareStatement(
            "SELECT COUNT(*) FROM bazaar_orders WHERE owner_uuid = ? AND status = 'ACTIVE'"
        ).use { stmt ->
            stmt.setObject(1, ownerUuid)
            stmt.executeQuery().use { rs ->
                if (rs.next()) rs.getInt(1) else 0
            }
        }

    private fun lockActiveOrders(
        conn: Connection,
        itemId: String,
        side: OrderSide,
        maxUnitPrice: Long?,
        minUnitPrice: Long?,
        excludeOwnerUuid: UUID? = null,
        afterOrder: BazaarOrderRecord? = null,
        limit: Int = ORDER_MATCH_BATCH_SIZE
    ): List<BazaarOrderRecord> {
        val priceOrder = if (side == OrderSide.SELL) "ASC" else "DESC"
        val priceCmp = if (side == OrderSide.SELL) ">" else "<"
        val filterClause = buildString {
            if (excludeOwnerUuid != null) append(" AND owner_uuid <> ?")
            if (maxUnitPrice != null) append(" AND unit_price <= ?")
            if (minUnitPrice != null) append(" AND unit_price >= ?")
            if (afterOrder != null) {
                // H-03: Strictly monotonic keyset cursor eliminates multi-batch AB-BA deadlocks (40P01)
                append(" AND (unit_price $priceCmp ? OR (unit_price = ? AND (created_at > ? OR (created_at = ? AND id > ?))))")
            }
        }
        val sql = """
            SELECT *
            FROM bazaar_orders
            WHERE item_id = ? AND side = ? AND status = 'ACTIVE'$filterClause
            ORDER BY unit_price $priceOrder, created_at ASC, id ASC
            LIMIT ?
            FOR UPDATE
        """.trimIndent()

        return conn.prepareStatement(sql).use { stmt ->
            var idx = 1
            stmt.setString(idx++, itemId)
            stmt.setString(idx++, side.name)
            if (excludeOwnerUuid != null) stmt.setObject(idx++, excludeOwnerUuid)
            if (maxUnitPrice != null) stmt.setLong(idx++, maxUnitPrice)
            if (minUnitPrice != null) stmt.setLong(idx++, minUnitPrice)
            if (afterOrder != null) {
                val ts = Timestamp.from(afterOrder.createdAt)
                stmt.setLong(idx++, afterOrder.unitPrice)
                stmt.setLong(idx++, afterOrder.unitPrice)
                stmt.setTimestamp(idx++, ts)
                stmt.setTimestamp(idx++, ts)
                stmt.setLong(idx++, afterOrder.id)
            }
            stmt.setInt(idx, limit.coerceAtLeast(1))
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

    private fun insertSellIdempotencyKey(
        conn: Connection,
        idempotencyKey: UUID,
        ownerUuid: UUID,
        operation: BazaarSellOperationKind,
        itemId: String,
        requestedQuantity: Int,
        filledQuantity: Int,
        totalEarned: Long,
        unfilledQuantity: Int,
        orderId: Long?,
        returnSettlementId: Long?,
        createdAt: Instant
    ) {
        val sql = """
            INSERT INTO bazaar_idempotency_keys (
                idempotency_key, owner_uuid, operation, item_id,
                requested_quantity, filled_quantity, total_earned, unfilled_quantity,
                order_id, return_settlement_id, created_at
            )
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
        """.trimIndent()
        conn.prepareStatement(sql).use { stmt ->
            stmt.setObject(1, idempotencyKey)
            stmt.setObject(2, ownerUuid)
            stmt.setString(3, operation.name)
            stmt.setString(4, itemId)
            stmt.setInt(5, requestedQuantity)
            stmt.setInt(6, filledQuantity)
            stmt.setLong(7, totalEarned)
            stmt.setInt(8, unfilledQuantity)
            if (orderId != null) stmt.setLong(9, orderId) else stmt.setNull(9, Types.BIGINT)
            if (returnSettlementId != null) stmt.setLong(10, returnSettlementId) else stmt.setNull(10, Types.BIGINT)
            stmt.setTimestamp(11, Timestamp.from(createdAt))
            stmt.executeUpdate()
        }
    }

    private fun findCommittedSellOperationTx(
        conn: Connection,
        ownerUuid: UUID,
        idempotencyKey: UUID
    ): CommittedSellOperation? {
        val sql = """
            SELECT k.idempotency_key, k.owner_uuid, k.operation, k.item_id,
                   k.requested_quantity, k.filled_quantity, k.total_earned, k.unfilled_quantity,
                   k.order_id, k.return_settlement_id,
                   s.status AS settlement_status, s.item_amount AS settlement_item_amount,
                   s.delivery_token AS settlement_delivery_token
            FROM bazaar_idempotency_keys k
            LEFT JOIN bazaar_settlements s ON s.id = k.return_settlement_id
            WHERE k.idempotency_key = ? AND k.owner_uuid = ?
        """.trimIndent()
        return conn.prepareStatement(sql).use { stmt ->
            stmt.setObject(1, idempotencyKey)
            stmt.setObject(2, ownerUuid)
            stmt.executeQuery().use { rs ->
                if (!rs.next()) return null
                val itemId = rs.getString("item_id")
                val returnSettlementId = rs.getObject("return_settlement_id")?.let { (it as Number).toLong() }
                val settlementStatus = rs.getString("settlement_status")
                val deliveryToken = rs.getObject("settlement_delivery_token")?.let { it as UUID }
                val reservation = if (
                    returnSettlementId != null &&
                    settlementStatus == SettlementStatus.DELIVERING.name &&
                    deliveryToken != null
                ) {
                    ItemReservation(
                        settlementId = returnSettlementId,
                        ownerUuid = ownerUuid,
                        itemId = itemId,
                        itemAmount = rs.getInt("settlement_item_amount"),
                        deliveryToken = deliveryToken
                    )
                } else {
                    null
                }
                CommittedSellOperation(
                    idempotencyKey = rs.getObject("idempotency_key", UUID::class.java),
                    ownerUuid = rs.getObject("owner_uuid", UUID::class.java),
                    operation = BazaarSellOperationKind.valueOf(rs.getString("operation")),
                    itemId = itemId,
                    requestedQuantity = rs.getInt("requested_quantity"),
                    filledQuantity = rs.getInt("filled_quantity"),
                    totalEarned = rs.getLong("total_earned"),
                    unfilledQuantity = rs.getInt("unfilled_quantity"),
                    orderId = rs.getObject("order_id")?.let { (it as Number).toLong() },
                    returnReservation = reservation
                )
            }
        }
    }

    private fun getOrderTx(conn: Connection, orderId: Long): BazaarOrderRecord? =
        conn.prepareStatement("SELECT * FROM bazaar_orders WHERE id = ?").use { stmt ->
            stmt.setLong(1, orderId)
            stmt.executeQuery().use { rs ->
                if (rs.next()) rs.toOrderRecord() else null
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

