package prd.minecraft.suit.storage

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.UUID

/**
 * Pure unit tests for [SingleBlockEditorLock] contention and recovery (`ADR-023`).
 * Live Minecraft block placement, `INV-STR-003` nesting/64KiB checks, and shulker drop/place roundtrip
 * run in `SuitMixinRegressionGameTest.nbtStorageShulkerDropPlaceAndLockTest`.
 */
class NbtStorageBlockUnitTest {

    @Test
    fun `SingleBlockEditorLock blocks second active player, allows same-player re-entry, and recovers stale locks`() {
        val lock = SingleBlockEditorLock()
        val p1 = UUID.randomUUID()
        val p2 = UUID.randomUUID()

        assertTrue(lock.tryAcquire(p1) { true })
        assertEquals(p1, lock.holderUuid)

        // Same player re-entry allowed
        assertTrue(lock.tryAcquire(p1) { true })

        // Second player rejected while p1 is active
        assertFalse(lock.tryAcquire(p2) { it == p1 })
        assertEquals(p1, lock.holderUuid)

        // Wrong player cannot release p1's lock
        lock.release(p2)
        assertEquals(p1, lock.holderUuid)

        // Stale holder (disconnected/closed) automatically evicted for p2
        assertTrue(lock.tryAcquire(p2) { false })
        assertEquals(p2, lock.holderUuid)

        lock.release(p2)
        assertNull(lock.holderUuid)

        // 29-C1: Token-bound release prevents stale GUI callback from releasing a newer session's lock
        val t1 = lock.tryAcquireToken(p1) { true }!!
        val t2 = lock.tryAcquireToken(p1) { true }!!
        assertTrue(lock.isHeldBy(p1, t2))
        assertFalse(lock.isHeldBy(p1, t1))
        lock.release(p1, t1) // stale callback from prior GUI must be ignored
        assertEquals(p1, lock.holderUuid)
        assertTrue(lock.isHeldBy(p1, t2))
        lock.release(p1, t2)
        assertNull(lock.holderUuid)
    }
}
