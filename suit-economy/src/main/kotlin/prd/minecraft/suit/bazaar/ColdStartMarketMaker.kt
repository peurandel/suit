package prd.minecraft.suit.bazaar

import prd.minecraft.suit.database.UserRepository
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.ceil
import kotlin.math.floor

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
        get() = floor(referencePrice * (10_000 - spreadBps) / 10_000.0).toLong().coerceAtLeast(1L)

    val askPrice: Long
        get() = ceil(referencePrice * (10_000 + spreadBps) / 10_000.0).toLong().coerceAtLeast(bidPrice + 1L)
}

data class MarketMakerCycleReport(
    val buyOrdersPlaced: Int,
    val sellOrdersPlaced: Int,
    val buyCoinsCommitted: Long,
    val sellUnitsPosted: Int
)

/**
 * Simple rule-based Cold-Start Factory AI market maker for CBT liquidity (`ADR-020` M5-2).
 *
 * Uses [BazaarService] directly under a fixed system UUID so every order obeys full PostgreSQL
 * escrow, row locking, and conservation invariants (`INV-CONS-001 ~ 006`, `INV-CNC-001 ~ 005`).
 */
class ColdStartMarketMaker(
    private val bazaar: BazaarService,
    private val users: UserRepository,
    val rules: List<MarketMakerRule>,
    val systemUuid: UUID = FACTORY_AI_UUID
) {
    companion object {
        val FACTORY_AI_UUID: UUID = UUID.fromString("00000000-0000-4000-8000-00000000f001")
        const val FACTORY_AI_NAME: String = "FactoryAI_MarketMaker"
    }

    // shortcut: in-memory daily spend tracker resets on restart; upgrade to DB ledger when Hermes LLM Factory AI launches in Phase 4.
    private val budgetDate = AtomicReference(LocalDate.now(ZoneOffset.UTC))
    private val dailySpentCoins = AtomicLong(0L)

    suspend fun runCycle(todayUtc: LocalDate = LocalDate.now(ZoneOffset.UTC)): MarketMakerCycleReport {
        if (budgetDate.getAndSet(todayUtc) != todayUtc) {
            dailySpentCoins.set(0L)
        }
        users.upsertOnJoin(systemUuid, FACTORY_AI_NAME)

        val totalDailyCap = rules.fold(0L) { acc, r ->
            runCatching { Math.addExact(acc, r.dailyBuyCoinBudget) }.getOrDefault(Long.MAX_VALUE)
        }
        val activeOrders = bazaar.listActiveOrdersForOwner(systemUuid)
        var buysPlaced = 0
        var sellsPlaced = 0
        var buyCoinsCommitted = 0L
        var sellUnitsPosted = 0

        for (rule in rules) {
            if (!bazaar.isActiveItem(rule.itemId)) continue

            val ownBuyDepth = activeOrders
                .filter { it.itemId == rule.itemId && it.side == OrderSide.BUY }
                .sumOf { it.remainingAmount }
            val ownSellDepth = activeOrders
                .filter { it.itemId == rule.itemId && it.side == OrderSide.SELL }
                .sumOf { it.remainingAmount }

            // 1. Top up BUY liquidity within hard daily coin budget
            val buyDeficit = (rule.targetDepth - ownBuyDepth).coerceAtLeast(0)
            if (buyDeficit > 0) {
                val remainingGlobalBudget = (totalDailyCap - dailySpentCoins.get()).coerceAtLeast(0L)
                val maxAffordableQty = minOf(
                    buyDeficit.toLong(),
                    minOf(rule.dailyBuyCoinBudget, remainingGlobalBudget) / rule.bidPrice
                ).toInt()
                if (maxAffordableQty > 0) {
                    val neededCoins = Math.multiplyExact(maxAffordableQty.toLong(), rule.bidPrice)
                    val currentBalance = bazaar.getBalance(systemUuid)
                    if (currentBalance < neededCoins) {
                        bazaar.creditBalance(systemUuid, neededCoins - currentBalance)
                    }
                    val placed = bazaar.placeBuyOrder(systemUuid, rule.itemId, maxAffordableQty, rule.bidPrice)
                    if (placed != null) {
                        dailySpentCoins.addAndGet(neededCoins)
                        buyCoinsCommitted += neededCoins
                        buysPlaced++
                    }
                }
            }

            // 2. Top up SELL liquidity up to targetDepth
            val sellDeficit = (rule.targetDepth - ownSellDepth).coerceAtLeast(0)
            if (sellDeficit > 0) {
                bazaar.placeSellOrder(systemUuid, rule.itemId, sellDeficit, rule.askPrice)
                sellUnitsPosted += sellDeficit
                sellsPlaced++
            }
        }

        return MarketMakerCycleReport(
            buyOrdersPlaced = buysPlaced,
            sellOrdersPlaced = sellsPlaced,
            buyCoinsCommitted = buyCoinsCommitted,
            sellUnitsPosted = sellUnitsPosted
        )
    }
}
