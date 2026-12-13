package prd.minecraft.suit.bazaar

import prd.minecraft.suit.database.DatabaseHandle
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.Clock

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
 * Operations are organized as extension functions across `BazaarOrderMatchingService.kt`,
 * `BazaarSettlementService.kt`, `BazaarQueryService.kt`, and `BazaarSqlSupport.kt`.
 */
class BazaarService(
    internal val db: DatabaseHandle,
    pricingConfig: BazaarPricingConfig = BazaarPricingConfig(),
    internal val clock: Clock = Clock.systemUTC(),
    internal val pricingProvider: () -> BazaarPricingConfig = { pricingConfig }
) {
    internal val sqlSupport: BazaarSqlSupport = BazaarSqlSupport(clock)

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
}
