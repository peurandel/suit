package prd.minecraft.suit.bazaar

import prd.minecraft.suit.core.SuitCoreRuntime
import prd.minecraft.suit.core.authz.AuthzSubject
import prd.minecraft.suit.core.authz.SuitAuthzEngine
import prd.minecraft.suit.core.economy.SuitEconomyApi
import prd.minecraft.suit.core.module.getCapability
import prd.minecraft.suit.core.persistence.OpsCircuitBreakerGate
import prd.minecraft.suit.core.persistence.PlanetarySecurityPolicyPort
import prd.minecraft.suit.database.jdbcConnection
import java.math.BigDecimal
import java.sql.Timestamp
import java.time.Instant
import java.util.UUID

/**
 * Limit order placement, instant buy/sell matching, order cancellation, and TTL expiry extensions for [BazaarService].
 */
internal fun isBazaarSanctioned(actorUuid: UUID): Boolean {
    val subj = AuthzSubject.user(actorUuid)
    if (SuitAuthzEngine.check(subj, "server", "global", "banned") ||
        SuitAuthzEngine.check(subj, "server", "global", "trade_frozen") ||
        SuitAuthzEngine.check(subj, "mothership", "main", "exiled")
    ) {
        return true
    }
    val secPort = SuitCoreRuntime.capabilities.getCapability<PlanetarySecurityPolicyPort>()
    return secPort != null && secPort.isOrbitalSecurityActive() && secPort.isTradeSanctioned(actorUuid)
}

internal fun enforceTradingAllowed(actorUuid: UUID) {
    if (OpsCircuitBreakerGate.isTrippedGlobal(OpsCircuitBreakerGate.GATE_BAZAAR_TRADING)) {
        val reason = OpsCircuitBreakerGate.reasonGlobal(OpsCircuitBreakerGate.GATE_BAZAAR_TRADING).orEmpty()
        throw IllegalStateException("바자 거래가 일시 중단되었습니다${if (reason.isNotBlank()) ": $reason" else "."}")
    }
    val subj = AuthzSubject.user(actorUuid)
    if (SuitAuthzEngine.check(subj, "server", "global", "banned")) {
        throw IllegalStateException("서비스 이용 제한 상태에서는 바자를 이용할 수 없습니다.")
    }
    if (SuitAuthzEngine.check(subj, "server", "global", "trade_frozen")) {
        throw IllegalStateException("거래 제한 상태에서는 바자를 이용할 수 없습니다.")
    }
    if (SuitAuthzEngine.check(subj, "mothership", "main", "exiled")) {
        throw IllegalStateException("모선 추방 상태에서는 바자를 이용할 수 없습니다.")
    }
    val secPort = SuitCoreRuntime.capabilities.getCapability<PlanetarySecurityPolicyPort>()
    if (secPort != null && secPort.isOrbitalSecurityActive() && secPort.isTradeSanctioned(actorUuid)) {
        throw IllegalStateException("보안 등급 제재 상태에서는 모선 바자를 이용할 수 없습니다.")
    }
}

/**
 * Places an ACTIVE BUY limit order backed by locked coin escrow (INV-CONS-002, INV-CNC-002).
 * Returns null when the user has insufficient balance.
 */
suspend fun BazaarService.placeBuyOrder(
    ownerUuid: UUID,
    itemId: String,
    quantity: Int,
    unitPrice: Long
): BazaarOrderRecord? {
    enforceTradingAllowed(ownerUuid)
    return db.dbQuery {
    require(quantity > 0) { "quantity must be positive" }
    require(unitPrice > 0L) { "unitPrice must be positive" }
    val totalEscrow = Math.multiplyExact(quantity.toLong(), unitPrice)
    val conn = jdbcConnection()

    sqlSupport.requireActiveItem(conn, itemId)
    sqlSupport.ensureUserRow(conn, ownerUuid)
    val balance = sqlSupport.lockUserBalance(conn, ownerUuid)
    val activeCount = sqlSupport.countActiveOrdersForOwner(conn, ownerUuid)
    require(activeCount < BazaarService.MAX_ACTIVE_ORDERS_PER_PLAYER) {
        "Active order limit (${BazaarService.MAX_ACTIVE_ORDERS_PER_PLAYER}) reached"
    }
    if (balance < totalEscrow) {
        return@dbQuery null
    }

    SuitEconomyApi.tryDebitLocked(conn, ownerUuid, totalEscrow) ?: return@dbQuery null
    sqlSupport.insertOrder(conn, ownerUuid, itemId, OrderSide.BUY, unitPrice, quantity)
    }
}

/**
 * Places an ACTIVE SELL limit order along with an explicit bazaar_escrow_ledger entry
 * in the same transaction (INV-CONS-003, Audit A-03).
 * Callers must remove items from the player's inventory on the server thread before invoking.
 */
suspend fun BazaarService.placeSellOrder(
    ownerUuid: UUID,
    itemId: String,
    quantity: Int,
    unitPrice: Long,
    idempotencyKey: UUID? = null
): BazaarOrderRecord {
    enforceTradingAllowed(ownerUuid)
    return db.dbQuery {
    require(quantity > 0) { "quantity must be positive" }
    require(unitPrice > 0L) { "unitPrice must be positive" }
    // M-8: Prevent notional value Long overflow on future match/trade recording.
    Math.multiplyExact(quantity.toLong(), unitPrice)
    val conn = jdbcConnection()

    sqlSupport.requireActiveItem(conn, itemId)
    sqlSupport.ensureUserRow(conn, ownerUuid)
    sqlSupport.lockUserBalance(conn, ownerUuid)

    // C-04: Return already-committed order if the same idempotencyKey is retried.
    if (idempotencyKey != null) {
        val existing = sqlSupport.findCommittedSellOperationTx(conn, ownerUuid, idempotencyKey)
        if (existing != null) {
            check(existing.operation == BazaarSellOperationKind.PLACE_SELL_ORDER && existing.orderId != null) {
                "Idempotency key $idempotencyKey already used for ${existing.operation}"
            }
            return@dbQuery requireNotNull(sqlSupport.getOrderTx(conn, existing.orderId)) {
                "Committed order ${existing.orderId} missing for idempotency key $idempotencyKey"
            }
        }
    }

    val activeCount = sqlSupport.countActiveOrdersForOwner(conn, ownerUuid)
    require(activeCount < BazaarService.MAX_ACTIVE_ORDERS_PER_PLAYER) {
        "Active order limit (${BazaarService.MAX_ACTIVE_ORDERS_PER_PLAYER}) reached"
    }
    val order = sqlSupport.insertOrder(conn, ownerUuid, itemId, OrderSide.SELL, unitPrice, quantity)
    sqlSupport.insertEscrowLedger(conn, order.id, ownerUuid, itemId, quantity)
    if (idempotencyKey != null) {
        sqlSupport.insertSellIdempotencyKey(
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
}

/**
 * Executes an instant buy against ACTIVE SELL orders (price-time priority).
 * Uses FOR UPDATE on both taker balance and candidate SELL orders in bounded batches
 * (INV-CNC-001, INV-CNC-002, INV-CONS-004, M-8).
 */
suspend fun BazaarService.instantBuy(
    takerUuid: UUID,
    itemId: String,
    requestedQuantity: Int,
    maxUnitPrice: Long? = null
): InstantBuyResult {
    enforceTradingAllowed(takerUuid)
    return db.dbQuery {
    require(requestedQuantity > 0) { "requestedQuantity must be positive" }
    val conn = jdbcConnection()
    sqlSupport.requireActiveItem(conn, itemId)
    val activePricing = pricingProvider()

    sqlSupport.ensureUserRow(conn, takerUuid)
    var availableBalance = sqlSupport.lockUserBalance(conn, takerUuid)

    var remainingToBuy = requestedQuantity
    var totalFilled = 0
    var totalSpent = 0L
    val trades = mutableListOf<BazaarTradeRecord>()
    val fillTime = clock.instant()
    var stoppedByBalance = false
    var lastBatchOrder: BazaarOrderRecord? = null
    var scannedBatches = 0

    while (remainingToBuy > 0 && !stoppedByBalance) {
        val orders = sqlSupport.lockActiveOrders(
            conn = conn,
            itemId = itemId,
            side = OrderSide.SELL,
            maxUnitPrice = maxUnitPrice,
            minUnitPrice = null,
            excludeOwnerUuid = takerUuid,
            afterOrder = lastBatchOrder,
            limit = BazaarService.ORDER_MATCH_BATCH_SIZE
        )
        if (orders.isEmpty()) break
        lastBatchOrder = orders.last()

        var batchFilled = 0
        var skippedSanctioned = 0
        val pendingFills = ArrayList<BazaarSqlSupport.PendingOrderFill>(orders.size)
        for (order in orders) {
            if (remainingToBuy <= 0) break
            if (isBazaarSanctioned(order.ownerUuid)) {
                skippedSanctioned++
                continue
            }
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
            val rawTradeTax = BazaarService.computeTradeTax(grossProceeds, activePricing.tradeTaxRateBd)
            val effectiveTax = rawTradeTax.coerceAtMost(grossProceeds - feeResult.storageFee)
            val netProceeds = grossProceeds - feeResult.storageFee - effectiveTax

            val newFilled = order.filledAmount + fillQty
            val newStatus = if (newFilled == order.initialAmount) OrderStatus.FILLED else OrderStatus.ACTIVE
            pendingFills.add(
                BazaarSqlSupport.PendingOrderFill(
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
            sqlSupport.batchUpdateOrderFills(conn, pendingFills)
            sqlSupport.batchConsumeEscrowLedgers(conn, pendingFills)
            val batchTrades = sqlSupport.insertTradesBatch(
                conn = conn,
                itemId = itemId,
                takerUuid = takerUuid,
                makerSide = OrderSide.SELL,
                fills = pendingFills,
                createdAt = fillTime
            )
            trades.addAll(batchTrades)
            sqlSupport.batchInsertCoinSettlements(conn, pendingFills, batchTrades, fillTime)
        }
        scannedBatches++
        if (batchFilled == 0 && (skippedSanctioned == 0 || orders.size < BazaarService.ORDER_MATCH_BATCH_SIZE || scannedBatches >= 32)) break
    }

    if (totalSpent > 0L) {
        SuitEconomyApi.tryDebitLocked(conn, takerUuid, totalSpent)
            ?: error("Failed to debit locked buyer balance for $takerUuid")
    }

    // H-9: Atomically persist a DELIVERING settlement row inside the same DB transaction as coin debit
    // so crash/OOM/shutdown timeout between DB commit and inventory insertion NEVER evaporates buyer coins.
    val deliveryReservation = if (totalFilled > 0) {
        val token = UUID.randomUUID()
        val settlementId = sqlSupport.insertDeliveringItemSettlement(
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
}

/**
 * Executes an instant sell against ACTIVE BUY orders (highest price first, then FIFO).
 * Taker receives coins immediately; makers receive AVAILABLE item settlements (INV-INST-005, INV-IDN-002).
 */
suspend fun BazaarService.instantSell(
    takerUuid: UUID,
    itemId: String,
    requestedQuantity: Int,
    minUnitPrice: Long? = null,
    idempotencyKey: UUID? = null
): InstantSellResult {
    enforceTradingAllowed(takerUuid)
    return db.dbQuery {
    require(requestedQuantity > 0) { "requestedQuantity must be positive" }
    val conn = jdbcConnection()
    sqlSupport.requireActiveItem(conn, itemId)
    val activePricing = pricingProvider()

    sqlSupport.ensureUserRow(conn, takerUuid)
    val currentTakerBalance = sqlSupport.lockUserBalance(conn, takerUuid)

    // C-04: Return already-committed result if the same idempotencyKey is retried.
    if (idempotencyKey != null) {
        val existing = sqlSupport.findCommittedSellOperationTx(conn, takerUuid, idempotencyKey)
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
    var scannedBatches = 0

    while (remainingToSell > 0) {
        val orders = sqlSupport.lockActiveOrders(
            conn = conn,
            itemId = itemId,
            side = OrderSide.BUY,
            maxUnitPrice = null,
            minUnitPrice = minUnitPrice,
            excludeOwnerUuid = takerUuid,
            afterOrder = lastBatchOrder,
            limit = BazaarService.ORDER_MATCH_BATCH_SIZE
        )
        if (orders.isEmpty()) break
        lastBatchOrder = orders.last()

        var batchFilled = 0
        var skippedSanctioned = 0
        val pendingFills = ArrayList<BazaarSqlSupport.PendingOrderFill>(orders.size)
        for (order in orders) {
            if (remainingToSell <= 0) break
            if (isBazaarSanctioned(order.ownerUuid)) {
                skippedSanctioned++
                continue
            }
            val orderRemaining = order.remainingAmount
            if (orderRemaining <= 0) continue

            val fillQty = minOf(remainingToSell, orderRemaining)
            val totalPrice = Math.multiplyExact(fillQty.toLong(), order.unitPrice)
            val tradeTax = BazaarService.computeTradeTax(totalPrice, activePricing.tradeTaxRateBd)
            val netEarned = totalPrice - tradeTax

            val newFilled = order.filledAmount + fillQty
            val newStatus = if (newFilled == order.initialAmount) OrderStatus.FILLED else OrderStatus.ACTIVE
            pendingFills.add(
                BazaarSqlSupport.PendingOrderFill(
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
            sqlSupport.batchUpdateOrderFills(conn, pendingFills)
            val batchTrades = sqlSupport.insertTradesBatch(
                conn = conn,
                itemId = itemId,
                takerUuid = takerUuid,
                makerSide = OrderSide.BUY,
                fills = pendingFills,
                createdAt = fillTime
            )
            trades.addAll(batchTrades)
            sqlSupport.batchInsertItemSettlements(conn, itemId, pendingFills, batchTrades, fillTime)
        }
        scannedBatches++
        if (batchFilled == 0 && (skippedSanctioned == 0 || orders.size < BazaarService.ORDER_MATCH_BATCH_SIZE || scannedBatches >= 32)) break
    }

    if (totalEarned > 0L) {
        Math.addExact(currentTakerBalance, totalEarned)
        SuitEconomyApi.creditLocked(conn, takerUuid, totalEarned) ?: error("User not found: $takerUuid")
    }

    // C-04: Atomically persist a DELIVERING return settlement inside the same DB transaction
    // so crash/OOM/shutdown between DB commit and inventory return NEVER loses unfilled items.
    val returnReservation = if (remainingToSell > 0) {
        val token = UUID.randomUUID()
        val settlementId = sqlSupport.insertDeliveringItemSettlement(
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
        sqlSupport.insertSellIdempotencyKey(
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
}

/**
 * Probes PostgreSQL for a previously committed sell operation by its client-generated [idempotencyKey] (`C-04`).
 * Used after indeterminate JDBC/socket exceptions to distinguish committed vs rolled-back transactions
 * so items are NEVER double-refunded after a post-commit network failure.
 */
suspend fun BazaarService.findCommittedSellOperation(
    ownerUuid: UUID,
    idempotencyKey: UUID
): CommittedSellOperation? = db.readOnlyJdbc { conn ->
    sqlSupport.findCommittedSellOperationTx(conn, ownerUuid, idempotencyKey)
}

/**
 * Cancels an ACTIVE order owned by ownerUuid, serializing against concurrent matches
 * via FOR UPDATE on the exact order row (INV-CNC-001, INV-CNC-004, INV-CONS-002, INV-CONS-003).
 * Returns null if the order does not exist, belongs to another user, or is no longer ACTIVE.
 */
suspend fun BazaarService.cancelOrder(ownerUuid: UUID, orderId: Long): CancelOrderResult? {
    enforceTradingAllowed(ownerUuid)
    return db.dbQuery {
    val conn = jdbcConnection()
    val sql = """
        SELECT *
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
            val settlementId = sqlSupport.insertCoinSettlement(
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
            sqlSupport.releaseEscrowLedger(conn, order.id, remaining)
            val settlementId = sqlSupport.insertItemSettlement(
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
}

/**
 * Expires due ACTIVE limit orders (`expires_at <= now`) in bounded batches under `FOR UPDATE SKIP LOCKED` (`A-06`, `INV-BAZ-TTL`).
 * Never locks `users` rows so it cannot deadlock against concurrent `instantBuy`/`instantSell`/`cancelOrder`.
 * Refunds remaining BUY coins (`EXPIRE_BUY_REFUND`) or releases remaining SELL escrow (`EXPIRE_SELL_RETURN`) with zero storage fee.
 */
suspend fun BazaarService.expireDueOrders(
    batchLimit: Int = 50,
    nowOverride: Instant? = null
): Int {
    val expiredCount = db.dbQuery {
        val safeLimit = batchLimit.coerceIn(1, 500)
        val cutoff = Timestamp.from(nowOverride ?: clock.instant())
        val conn = jdbcConnection()
        val dueOrders = conn.prepareStatement(
            """
            SELECT *
            FROM bazaar_orders
            WHERE status = 'ACTIVE' AND expires_at <= ?
            ORDER BY id ASC
            LIMIT ?
            FOR UPDATE SKIP LOCKED
            """.trimIndent()
        ).use { stmt ->
            stmt.setTimestamp(1, cutoff)
            stmt.setInt(2, safeLimit)
            stmt.executeQuery().use { rs ->
                buildList {
                    while (rs.next()) add(rs.toOrderRecord())
                }
            }
        }
        if (dueOrders.isEmpty()) return@dbQuery 0

        var count = 0
        for (order in dueOrders) {
            val updated = conn.prepareStatement(
                "UPDATE bazaar_orders SET status = 'EXPIRED', updated_at = NOW() WHERE id = ? AND status = 'ACTIVE'"
            ).use { stmt ->
                stmt.setLong(1, order.id)
                stmt.executeUpdate()
            }
            if (updated != 1) continue
            count++
            val remaining = order.remainingAmount
            if (remaining <= 0) continue

            when (order.side) {
                OrderSide.BUY -> {
                    val refundCoins = Math.multiplyExact(remaining.toLong(), order.unitPrice)
                    sqlSupport.insertCoinSettlement(
                        conn = conn,
                        ownerUuid = order.ownerUuid,
                        reason = SettlementReason.EXPIRE_BUY_REFUND,
                        coinAmount = refundCoins,
                        orderId = order.id,
                        tradeId = null
                    )
                }
                OrderSide.SELL -> {
                    sqlSupport.releaseEscrowLedger(conn, order.id, remaining)
                    sqlSupport.insertItemSettlement(
                        conn = conn,
                        ownerUuid = order.ownerUuid,
                        reason = SettlementReason.EXPIRE_SELL_RETURN,
                        itemId = order.itemId,
                        quantity = remaining,
                        orderId = order.id,
                        tradeId = null,
                        parentSettlementId = null
                    )
                }
            }
        }
        count
    }
    if (expiredCount > 0) {
        BazaarReadGuard.invalidateMarketCache()
    }
    return expiredCount
}
