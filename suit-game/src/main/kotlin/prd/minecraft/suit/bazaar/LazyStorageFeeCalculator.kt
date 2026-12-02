package prd.minecraft.suit.bazaar

import java.time.Duration
import java.time.Instant
import kotlin.math.floor

data class StorageFeeResult(
    val grossProceeds: Long,
    val storageFee: Long,
    val netProceeds: Long
)

/**
 * Lock-free lazy storage fee evaluation for SELL orders (INV-IDN-002, INV-CONS-004).
 * Evaluated only at fill time; capped at 100% of gross proceeds so user balance is never eroded.
 */
object LazyStorageFeeCalculator {
    private const val MILLIS_PER_HOUR: Double = 3_600_000.0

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

        val elapsedMillis = Duration.between(createdAt, filledAt).toMillis().coerceAtLeast(0L)
        val elapsedHours = elapsedMillis / MILLIS_PER_HOUR
        val rawFee = floor(grossProceeds.toDouble() * feeRatePerHour * elapsedHours).toLong()
        val cappedFee = rawFee.coerceIn(0L, grossProceeds)
        return StorageFeeResult(
            grossProceeds = grossProceeds,
            storageFee = cappedFee,
            netProceeds = grossProceeds - cappedFee
        )
    }
}

