package prd.minecraft.suit

import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.concurrent.atomic.AtomicReference

/**
 * Thread-safe mutable UTC [Clock] for deterministic expiry/timeout integration tests.
 */
class MutableClock(initial: Instant) : Clock() {
    private val current = AtomicReference(initial)

    override fun getZone(): ZoneId = ZoneOffset.UTC

    override fun withZone(zone: ZoneId): Clock = this

    override fun instant(): Instant = current.get()

    fun advanceSeconds(seconds: Long) {
        current.updateAndGet { it.plusSeconds(seconds) }
    }
}
