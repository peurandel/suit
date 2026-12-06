package prd.minecraft.suit.exosuit

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.UUID

/**
 * Pure unit tests for [ArmoryEditorLock] contention and [PersistedArmoryWorkspace] empty contract (`ADR-023`).
 * Live MC 26.3 persistent Armory block entity load/save, 2-player lock, and drop-on-break tests
 * run in `SuitMixinRegressionGameTest.armoryStationPersistentWorkspaceAndDropOnBreak`.
 */
class ArmoryStationPersistenceTest {

    @Test
    fun `ArmoryEditorLock enforces single active editor and releases cleanly`() {
        val lock = ArmoryEditorLock()
        val alice = UUID.randomUUID()
        val bob = UUID.randomUUID()

        assertTrue(lock.tryAcquire(alice) { true })
        assertFalse(lock.tryAcquire(bob) { it == alice })
        assertTrue(lock.tryAcquire(alice) { true })

        // Non-holder release is ignored
        lock.release(bob)
        assertEquals(alice, lock.activeEditorUuid)

        // Normal release allows bob
        lock.release(alice)
        assertNull(lock.activeEditorUuid)
        assertTrue(lock.tryAcquire(bob) { true })
        assertEquals(bob, lock.activeEditorUuid)

        // forceClear wipes unconditionally on block break
        lock.forceClear()
        assertNull(lock.activeEditorUuid)
    }

    @Test
    fun `EMPTY PersistedArmoryWorkspace reports empty`() {
        assertTrue(PersistedArmoryWorkspace.EMPTY.isEmpty())
    }
}
