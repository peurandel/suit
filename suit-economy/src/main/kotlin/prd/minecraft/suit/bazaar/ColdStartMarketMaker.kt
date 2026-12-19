package prd.minecraft.suit.bazaar

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import prd.minecraft.suit.database.UserRepository
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID

data class MarketMakerRule(
    val itemId: String,
    val referencePrice: Long,
    val spreadBps: Int = 500, // 5.00% half-spread around referencePrice
    val targetDepth: Int = 64,
    val dailyBuyCoinBudget: Long = 100_000L
) {
    init {
        require(itemId.isNotBlank()) { "itemId must not be blank" }
        require(referencePrice > 0L) { "referencePrice must be positive" }
        require(spreadBps in 10..5_000) { "spreadBps must be in 10..5000" }
        require(targetDepth > 0) { "targetDepth must be positive" }
        require(dailyBuyCoinBudget > 0L) { "dailyBuyCoinBudget must be positive" }
    }

    val bidPrice: Long
        get() {
            val raw = BigDecimal.valueOf(referencePrice)
                .multiply(BigDecimal.valueOf((10_000 - spreadBps).toLong()))
                .divide(BPS_DENOMINATOR, 0, RoundingMode.FLOOR)
            return if (raw > MAX_LONG_BD) Long.MAX_VALUE else raw.toLong().coerceAtLeast(1L)
        }

    val askPrice: Long
        get() {
            val bid = bidPrice
            val minAsk = if (bid == Long.MAX_VALUE) Long.MAX_VALUE else bid + 1L
            val raw = BigDecimal.valueOf(referencePrice)
                .multiply(BigDecimal.valueOf((10_000 + spreadBps).toLong()))
                .divide(BPS_DENOMINATOR, 0, RoundingMode.CEILING)
            return if (raw > MAX_LONG_BD) Long.MAX_VALUE else raw.toLong().coerceAtLeast(minAsk)
        }

    companion object {
        private val BPS_DENOMINATOR: BigDecimal = BigDecimal.valueOf(10_000L)
        private val MAX_LONG_BD: BigDecimal = BigDecimal.valueOf(Long.MAX_VALUE)
    }
}

data class MarketMakerCycleReport(
    val buyOrdersPlaced: Int,
    val sellOrdersPlaced: Int,
    val buyCoinsCommitted: Long,
    val sellUnitsPosted: Int
)

/**
 * Simple rule-based Cold-Start Factory AI market maker for CBT liquidity (`ADR-020` M5-2, `INV-MM-001`).
 *
 * Uses [BazaarService] directly under a fixed system UUID so every order obeys full PostgreSQL
 * escrow, row locking, and conservation invariants (`INV-CONS-001 ~ 006`, `INV-CNC-001 ~ 005`).
 * Hardened against concurrent `runCycle()`, restart budget reset, per-item budget overflow,
 * uncollected SELL proceeds faucet, and `MAX_ACTIVE_ORDERS_PER_PLAYER` exhaustion (`AUD-04`, `AUD-39`).
 */
class ColdStartMarketMaker(
    private val bazaar: BazaarService,
    private val users: UserRepository,
    val rules: List<MarketMakerRule>,
    val systemUuid: UUID = FACTORY_AI_UUID
) {
    init {
        require(rules.map { it.itemId }.distinct().size == rules.size) {
            "MarketMakerRule itemId entries must be unique"
        }
    }

    companion object {
        val FACTORY_AI_UUID: UUID = UUID.fromString("00000000-0000-4000-8000-00000000f001")
        const val FACTORY_AI_NAME: String = "FactoryAI_MarketMaker"
        const val ITEM_DRAIN_BATCH_SIZE: Int = 500
        const val MAX_ITEM_DRAIN_BATCHES_PER_CYCLE: Int = 10

        private fun saturatingAdd(a: Long, b: Long): Long =
            if (b > 0L && a > Long.MAX_VALUE - b) Long.MAX_VALUE else a + b
    }

    private val cycleMutex = Mutex()
    private var systemUserEnsured: Boolean = false
    private var lastObservedDateUtc: LocalDate? = null
    private val memSpentByItemForDay = HashMap<String, Long>()

    suspend fun runCycle(todayUtc: LocalDate = LocalDate.now(ZoneOffset.UTC)): MarketMakerCycleReport = cycleMutex.withLock {
        val effectiveDate = lastObservedDateUtc?.let { prev ->
            if (todayUtc.isBefore(prev)) prev else todayUtc
        } ?: todayUtc
        if (lastObservedDateUtc != effectiveDate) {
            lastObservedDateUtc = effectiveDate
            memSpentByItemForDay.clear()
        }

        if (!systemUserEnsured) {
            users.ensureSystemUserExists(systemUuid, FACTORY_AI_NAME)
            systemUserEnsured = true
        }
        // Recycle SELL proceeds & cancelled-order refunds back into system balance before any minting
        // Only open a write-pool FOR UPDATE transaction when AVAILABLE COIN settlements exist (`ADR-029`, `D-4`).
        if (bazaar.hasAvailableSettlements(systemUuid, "COIN")) {
            bazaar.claimAllAvailableCoinSettlements(systemUuid)
        }

        val totalDailyCap = rules.fold(0L) { acc, r -> saturatingAdd(acc, r.dailyBuyCoinBudget) }
        val dayStart = effectiveDate.atStartOfDay().toInstant(ZoneOffset.UTC)
        val dayEnd = effectiveDate.plusDays(1).atStartOfDay().toInstant(ZoneOffset.UTC)
        val dbSpentByItem = bazaar.sumCommittedBuyCoinsByItem(systemUuid, dayStart, dayEnd)

        val spentByItem = HashMap<String, Long>(rules.size)
        for (rule in rules) {
            val dbVal = dbSpentByItem[rule.itemId] ?: 0L
            val memVal = memSpentByItemForDay[rule.itemId] ?: 0L
            val reconciled = maxOf(dbVal, memVal)
            spentByItem[rule.itemId] = reconciled
            memSpentByItemForDay[rule.itemId] = reconciled
        }
        var globalSpent = spentByItem.values.fold(0L) { acc, v -> saturatingAdd(acc, v) }

        val activeItemIds = bazaar.getActiveItemIds(rules.map { it.itemId })
        val activeOrders = bazaar.listActiveOrdersForOwner(systemUuid, limit = BazaarService.MAX_ACTIVE_ORDERS_PER_PLAYER + 10)
        var currentActiveOrderCount = activeOrders.size
        var buysPlaced = 0
        var sellsPlaced = 0
        var buyCoinsCommitted = 0L
        var sellUnitsPosted = 0

        for (rule in rules) {
            if (rule.itemId !in activeItemIds) continue

            val ownBuyOrders = activeOrders.filter { it.itemId == rule.itemId && it.side == OrderSide.BUY }
            val ownSellOrders = activeOrders.filter { it.itemId == rule.itemId && it.side == OrderSide.SELL }
            val ownBuyDepth = ownBuyOrders.sumOf { it.remainingAmount }
            val ownSellDepth = ownSellOrders.sumOf { it.remainingAmount }

            // 1. Top up BUY liquidity within hard per-item & global daily coin budgets, consolidating partial orders
            val buyDeficit = (rule.targetDepth - ownBuyDepth).coerceAtLeast(0)
            if (buyDeficit > 0) {
                val itemSpent = spentByItem[rule.itemId] ?: 0L
                val remainingItemBudget = (rule.dailyBuyCoinBudget - itemSpent).coerceAtLeast(0L)
                val remainingGlobalBudget = (totalDailyCap - globalSpent).coerceAtLeast(0L)
                val effectiveBudget = minOf(remainingItemBudget, remainingGlobalBudget)
                val maxAffordableNewQty = minOf(
                    buyDeficit.toLong(),
                    effectiveBudget / rule.bidPrice
                ).toInt()

                if (maxAffordableNewQty > 0) {
                    // Ensure order slot headroom BEFORE crediting any coins so failed placement never leaks coins
                    val slotsFreedByCancel = ownBuyOrders.size
                    val projectedOrdersAfterReplace = currentActiveOrderCount - slotsFreedByCancel + 1
                    if (projectedOrdersAfterReplace <= BazaarService.MAX_ACTIVE_ORDERS_PER_PLAYER) {
                        var carriedQty = 0
                        for (oldOrder in ownBuyOrders) {
                            val cancelRes = bazaar.cancelOrder(systemUuid, oldOrder.id)
                            // oldOrder was snapshotted as ACTIVE; whether cancelled here or concurrently filled/closed,
                            // its active order slot is now free, preventing currentActiveOrderCount drift past 100.
                            currentActiveOrderCount = (currentActiveOrderCount - 1).coerceAtLeast(0)
                            if (cancelRes != null) {
                                carriedQty = (carriedQty + cancelRes.refundedQuantity).coerceAtMost(rule.targetDepth)
                            }
                        }
                        if (ownBuyOrders.isNotEmpty()) {
                            // Reclaim refunded escrow coins immediately into systemUuid balance
                            bazaar.claimAllAvailableCoinSettlements(systemUuid)
                        }

                        val totalOrderQty = minOf(
                            rule.targetDepth.toLong(),
                            carriedQty.toLong() + maxAffordableNewQty.toLong()
                        ).toInt()
                        val netNewQty = (totalOrderQty - carriedQty).coerceAtLeast(0)
                        val totalEscrowNeeded = runCatching { Math.multiplyExact(totalOrderQty.toLong(), rule.bidPrice) }.getOrNull()
                        if (totalOrderQty > 0 && totalEscrowNeeded != null) {
                            val currentBalance = bazaar.getBalance(systemUuid)
                            if (currentBalance < totalEscrowNeeded) {
                                bazaar.creditBalance(systemUuid, totalEscrowNeeded - currentBalance)
                            }
                            val placed = bazaar.placeBuyOrder(systemUuid, rule.itemId, totalOrderQty, rule.bidPrice)
                            if (placed != null) {
                                currentActiveOrderCount++
                                val netNewCoins = Math.multiplyExact(netNewQty.toLong(), rule.bidPrice)
                                val nextItemSpent = saturatingAdd(itemSpent, netNewCoins)
                                spentByItem[rule.itemId] = nextItemSpent
                                memSpentByItemForDay[rule.itemId] = nextItemSpent
                                globalSpent = saturatingAdd(globalSpent, netNewCoins)
                                buyCoinsCommitted = saturatingAdd(buyCoinsCommitted, netNewCoins)
                                buysPlaced++
                            }
                        }
                    }
                }
            }

            // 2. Top up SELL liquidity up to targetDepth, consolidating partial orders to stay below 100 active cap
            val sellDeficit = (rule.targetDepth - ownSellDepth).coerceAtLeast(0)
            if (sellDeficit > 0) {
                val projectedOrdersAfterReplace = currentActiveOrderCount - ownSellOrders.size + 1
                if (projectedOrdersAfterReplace <= BazaarService.MAX_ACTIVE_ORDERS_PER_PLAYER) {
                    for (oldOrder in ownSellOrders) {
                        bazaar.cancelOrder(systemUuid, oldOrder.id)
                        // oldOrder is no longer ACTIVE whether cancelled here or concurrently filled.
                        currentActiveOrderCount = (currentActiveOrderCount - 1).coerceAtLeast(0)
                    }
                    bazaar.placeSellOrder(systemUuid, rule.itemId, rule.targetDepth, rule.askPrice)
                    currentActiveOrderCount++
                    sellUnitsPosted += sellDeficit
                    sellsPlaced++
                }
            }
        }

        // Drain headless system account's AVAILABLE ITEM settlements (CANCEL_SELL_RETURN & MAKER_BUY_ITEMS)
        // in bounded batches so bazaar_settlements does not grow unboundedly across consolidation cycles.
        drainSystemItemSettlements()

        MarketMakerCycleReport(
            buyOrdersPlaced = buysPlaced,
            sellOrdersPlaced = sellsPlaced,
            buyCoinsCommitted = buyCoinsCommitted,
            sellUnitsPosted = sellUnitsPosted
        )
    }

    private suspend fun drainSystemItemSettlements() {
        if (!bazaar.hasAvailableSettlements(systemUuid, "ITEM")) return
        repeat(MAX_ITEM_DRAIN_BATCHES_PER_CYCLE) {
            val drained = bazaar.consumeAvailableItemSettlements(systemUuid, ITEM_DRAIN_BATCH_SIZE)
            if (drained < ITEM_DRAIN_BATCH_SIZE) return
        }
    }
}
