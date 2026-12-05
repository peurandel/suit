package prd.minecraft.suit.bazaar

import java.math.BigDecimal
import java.math.RoundingMode
import java.time.Duration
import java.time.Instant

data class StorageFeeResult(
    val grossProceeds: Long,
    val storageFee: Long,
    val netProceeds: Long
)

/**
 * Lock-free lazy storage fee evaluation for SELL orders (INV-IDN-002, INV-CONS-004).
 * Evaluated only at fill time using exact [BigDecimal] arithmetic with [RoundingMode.CEILING] (`M-08`);
 * capped at 100% of gross proceeds so user balance is never eroded.
 */
object LazyStorageFeeCalculator {
    private val MILLIS_PER_HOUR_BD: BigDecimal = BigDecimal.valueOf(3_600_000L)

    fun calculate(
        grossProceeds: Long,
        createdAt: Instant,
        filledAt: Instant,
        feeRatePerHour: Double
    ): StorageFeeResult {
        require(grossProceeds >= 0L) { "grossProceeds must be non-negative" }
        require(feeRatePerHour >= 0.0 && feeRatePerHour.isFinite()) { "feeRatePerHour must be finite and non-negative" }
        if (grossProceeds == 0L || feeRatePerHour == 0.0) {
            return StorageFeeResult(grossProceeds, 0L, grossProceeds)
        }
        return calculate(grossProceeds, createdAt, filledAt, BigDecimal.valueOf(feeRatePerHour))
    }

    fun calculate(
        grossProceeds: Long,
        createdAt: Instant,
        filledAt: Instant,
        feeRatePerHourBd: BigDecimal
    ): StorageFeeResult {
        require(grossProceeds >= 0L) { "grossProceeds must be non-negative" }
        require(feeRatePerHourBd >= BigDecimal.ZERO) { "feeRatePerHour must be non-negative" }

        if (grossProceeds == 0L || feeRatePerHourBd.signum() == 0) {
            return StorageFeeResult(grossProceeds, 0L, grossProceeds)
        }

        val elapsedMillis = Duration.between(createdAt, filledAt).toMillis().coerceAtLeast(0L)
        if (elapsedMillis == 0L) {
            return StorageFeeResult(grossProceeds, 0L, grossProceeds)
        }

        val grossBd = BigDecimal.valueOf(grossProceeds)
        val exactFee = grossBd
            .multiply(feeRatePerHourBd)
            .multiply(BigDecimal.valueOf(elapsedMillis))
            .divide(MILLIS_PER_HOUR_BD, 0, RoundingMode.CEILING)

        val cappedFee = if (exactFee >= grossBd) {
            grossProceeds
        } else {
            exactFee.toLong().coerceIn(0L, grossProceeds)
        }
        return StorageFeeResult(
            grossProceeds = grossProceeds,
            storageFee = cappedFee,
            netProceeds = grossProceeds - cappedFee
        )
    }
}

