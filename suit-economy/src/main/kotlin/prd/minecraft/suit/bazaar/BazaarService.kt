package prd.minecraft.suit.bazaar

import prd.minecraft.suit.config.BazaarPricingConfig
import prd.minecraft.suit.core.persistence.StaleResolutionAction
import prd.minecraft.suit.database.DatabaseHandle
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.Clock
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
 *
 * Domain implementations are decomposed into [BazaarOrderMatchingService], [BazaarSettlementService],
 * [BazaarQueryService], and [BazaarSqlSupport] (`ADR-020` M1).
 */
class BazaarService(
    private val db: DatabaseHandle,
    private val pricingConfig: BazaarPricingConfig = BazaarPricingConfig(),
    private val clock: Clock = Clock.systemUTC(),
    private val pricingProvider: () -> BazaarPricingConfig = { pricingConfig }
) {
    private val sql = BazaarSqlSupport(clock)
    private val queries = BazaarQueryService(db, sql)
    private val matching = BazaarOrderMatchingService(db, pricingProvider, clock, sql)
    private val settlements = BazaarSettlementService(db, clock, sql)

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

    // Catalog & Balances
    suspend fun registerItem(
        itemId: String,
        displayName: String,
        category: String = "GENERAL",
        active: Boolean = true
    ) = queries.registerItem(itemId, displayName, category, active)

    suspend fun creditBalance(userUuid: UUID, amount: Long): Long =
        queries.creditBalance(userUuid, amount)

    suspend fun getBalance(userUuid: UUID): Long =
        queries.getBalance(userUuid)

    suspend fun isActiveItem(itemId: String): Boolean =
        queries.isActiveItem(itemId)

    // Orders & Instant Matching
    suspend fun placeBuyOrder(
        ownerUuid: UUID,
        itemId: String,
        quantity: Int,
        unitPrice: Long
    ): BazaarOrderRecord? = matching.placeBuyOrder(ownerUuid, itemId, quantity, unitPrice)

    suspend fun placeSellOrder(
        ownerUuid: UUID,
        itemId: String,
        quantity: Int,
        unitPrice: Long,
        idempotencyKey: UUID? = null
    ): BazaarOrderRecord = matching.placeSellOrder(ownerUuid, itemId, quantity, unitPrice, idempotencyKey)

    suspend fun instantBuy(
        takerUuid: UUID,
        itemId: String,
        requestedQuantity: Int,
        maxUnitPrice: Long? = null
    ): InstantBuyResult = matching.instantBuy(takerUuid, itemId, requestedQuantity, maxUnitPrice)

    suspend fun instantSell(
        takerUuid: UUID,
        itemId: String,
        requestedQuantity: Int,
        minUnitPrice: Long? = null,
        idempotencyKey: UUID? = null
    ): InstantSellResult = matching.instantSell(takerUuid, itemId, requestedQuantity, minUnitPrice, idempotencyKey)

    suspend fun findCommittedSellOperation(
        ownerUuid: UUID,
        idempotencyKey: UUID
    ): CommittedSellOperation? = matching.findCommittedSellOperation(ownerUuid, idempotencyKey)

    suspend fun cancelOrder(ownerUuid: UUID, orderId: Long): CancelOrderResult? =
        matching.cancelOrder(ownerUuid, orderId)

    // Settlements & Stale Delivery Audit
    suspend fun claimCoinSettlement(ownerUuid: UUID, settlementId: Long): Long? =
        settlements.claimCoinSettlement(ownerUuid, settlementId)

    suspend fun claimAllAvailableCoinSettlements(ownerUuid: UUID, batchLimit: Int = 500): Pair<Int, Long> =
        settlements.claimAllAvailableCoinSettlements(ownerUuid, batchLimit)

    suspend fun consumeAvailableItemSettlements(ownerUuid: UUID, batchLimit: Int = 500): Int =
        settlements.consumeAvailableItemSettlements(ownerUuid, batchLimit)

    suspend fun reserveItemSettlement(ownerUuid: UUID, settlementId: Long): ItemReservation? =
        settlements.reserveItemSettlement(ownerUuid, settlementId)

    suspend fun finishItemDelivery(
        settlementId: Long,
        deliveryToken: UUID,
        deliveredQuantity: Int
    ): DeliveryCompletionResult? = settlements.finishItemDelivery(settlementId, deliveryToken, deliveredQuantity)

    suspend fun reserveItemSettlementsBatch(
        ownerUuid: UUID,
        settlementIds: List<Long>
    ): List<ItemReservation> = settlements.reserveItemSettlementsBatch(ownerUuid, settlementIds)

    suspend fun finishItemDeliveriesBatch(
        completions: List<Triple<Long, UUID, Int>>
    ): List<DeliveryCompletionResult> = settlements.finishItemDeliveriesBatch(completions)

    suspend fun createFallbackItemSettlement(
        ownerUuid: UUID,
        itemId: String,
        quantity: Int,
        reason: SettlementReason,
        orderId: Long? = null,
        tradeId: Long? = null
    ): Long = settlements.createFallbackItemSettlement(ownerUuid, itemId, quantity, reason, orderId, tradeId)

    suspend fun findStaleDeliveries(
        olderThanMinutes: Long = 5L,
        limit: Int = 200
    ): List<BazaarSettlementRecord> = settlements.findStaleDeliveries(olderThanMinutes, limit)

    suspend fun resolveStaleDelivery(
        settlementId: Long,
        action: StaleResolutionAction,
        minAgeMinutes: Long? = null
    ): Boolean = settlements.resolveStaleDelivery(settlementId, action, minAgeMinutes)

    // Read Queries
    suspend fun getOrder(orderId: Long): BazaarOrderRecord? =
        queries.getOrder(orderId)

    suspend fun getEscrowForOrder(orderId: Long): BazaarEscrowRecord? =
        queries.getEscrowForOrder(orderId)

    suspend fun listActiveItems(): List<BazaarItemRecord> =
        queries.listActiveItems()

    suspend fun listActiveItemsWithOrderBookSummaries(): List<Pair<BazaarItemRecord, OrderBookSummary>> =
        queries.listActiveItemsWithOrderBookSummaries()

    suspend fun getOrderBookSummary(itemId: String): OrderBookSummary =
        queries.getOrderBookSummary(itemId)

    suspend fun getAllOrderBookSummaries(): Map<String, OrderBookSummary> =
        queries.getAllOrderBookSummaries()

    suspend fun getSettlementById(ownerUuid: UUID, settlementId: Long): BazaarSettlementRecord? =
        queries.getSettlementById(ownerUuid, settlementId)

    suspend fun listAvailableSettlementsForOwner(
        ownerUuid: UUID,
        limit: Int = 200
    ): List<BazaarSettlementRecord> = queries.listAvailableSettlementsForOwner(ownerUuid, limit)

    suspend fun listActiveOrdersForOwner(
        ownerUuid: UUID,
        limit: Int = 200
    ): List<BazaarOrderRecord> = queries.listActiveOrdersForOwner(ownerUuid, limit)

    suspend fun listSettlementsForOwner(
        ownerUuid: UUID,
        newestFirst: Boolean = false,
        limit: Int = 500
    ): List<BazaarSettlementRecord> = queries.listSettlementsForOwner(ownerUuid, newestFirst, limit)

    suspend fun listSettlementsForInbox(
        ownerUuid: UUID,
        limit: Int = 225
    ): Pair<List<BazaarSettlementRecord>, Int> = queries.listSettlementsForInbox(ownerUuid, limit)

    suspend fun listTradesForOrder(orderId: Long): List<BazaarTradeRecord> =
        queries.listTradesForOrder(orderId)

    suspend fun sumCommittedBuyCoinsByItem(
        ownerUuid: UUID,
        sinceInclusive: java.time.Instant,
        untilExclusive: java.time.Instant
    ): Map<String, Long> = queries.sumCommittedBuyCoinsByItem(ownerUuid, sinceInclusive, untilExclusive)
}
