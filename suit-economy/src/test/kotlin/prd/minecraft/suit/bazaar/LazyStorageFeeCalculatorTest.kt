package prd.minecraft.suit.bazaar

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.time.Instant

class LazyStorageFeeCalculatorTest {
    @Test
    fun `zero fee rate or zero elapsed time charges zero storage fee`() {
        val t0 = Instant.parse("2026-11-26T00:00:00Z")
        val t1 = t0.plusSeconds(7200)

        val zeroRate = LazyStorageFeeCalculator.calculate(10_000L, t0, t1, 0.0)
        assertEquals(0L, zeroRate.storageFee)
        assertEquals(10_000L, zeroRate.netProceeds)

        val zeroTime = LazyStorageFeeCalculator.calculate(10_000L, t0, t0, 0.05)
        assertEquals(0L, zeroTime.storageFee)
        assertEquals(10_000L, zeroTime.netProceeds)
    }

    @Test
    fun `elapsed hours deduct floored fee and cap at 100 percent of gross proceeds`() {
        val t0 = Instant.parse("2026-11-26T00:00:00Z")

        val threeHours = LazyStorageFeeCalculator.calculate(1_000L, t0, t0.plusSeconds(3 * 3600), 0.10)
        assertEquals(300L, threeHours.storageFee)
        assertEquals(700L, threeHours.netProceeds)

        val twentyHours = LazyStorageFeeCalculator.calculate(1_000L, t0, t0.plusSeconds(20 * 3600), 0.10)
        assertEquals(1_000L, twentyHours.storageFee)
        assertEquals(0L, twentyHours.netProceeds)
    }
}

