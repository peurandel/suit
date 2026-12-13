package prd.minecraft.suit.exosuit

import net.minecraft.SharedConstants
import net.minecraft.server.Bootstrap
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import prd.minecraft.suit.config.DynamicParameterRegistry
import java.util.UUID

/**
 * Pure unit tests for [ArmoryEditorLock] contention and [PersistedArmoryWorkspace] empty contract (`ADR-023`).
 * Live MC 26.3 persistent Armory block entity load/save, 2-player lock, and drop-on-break tests
 * run in `SuitMixinRegressionGameTest.armoryStationPersistentWorkspaceAndDropOnBreak`.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ArmoryStationPersistenceTest {

    @BeforeAll
    fun bootstrap() {
        SharedConstants.tryDetectVersion()
        Bootstrap.bootStrap()
        SuitPartRegistry.resetToDefaults()
        DynamicParameterRegistry.resetToDefaults()
    }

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
    fun `EMPTY PersistedArmoryWorkspace reports empty and token lock ignores stale release`() {
        assertTrue(PersistedArmoryWorkspace.EMPTY.isEmpty())
        val lock = ArmoryEditorLock()
        val alice = UUID.randomUUID()
        val t1 = lock.tryAcquireToken(alice) { true }!!
        val t2 = lock.tryAcquireToken(alice) { true }!!
        lock.release(alice, t1)
        assertTrue(lock.isHeldBy(alice, t2))
        lock.release(alice, t2)
        assertNull(lock.activeEditorUuid)
    }

    @Test
    fun `moved virtual active slots and removed virtual software slots survive workspace roundtrip without duplication`() {
        val core = SuitPartRegistry.findPart(SuitPartCatalog.CORE_CRYO_ENDOTHERMIC_ID)!!
        val armor = SuitPartRegistry.findPart(SuitPartCatalog.ARMOR_SPACED_HULL_ID)!!
        val prop = SuitPartRegistry.findPart(SuitPartCatalog.PROP_REAPER_IMPULSE_ID)!!
        val frame = SuitPartRegistry.findPart(SuitPartCatalog.FRAME_GYRO_DAMPER_ID)!!
        val rail = SuitPartRegistry.findPart(SuitPartCatalog.MUZZLE_ETC_RAIL_ID)!!
        val blink = SuitPartRegistry.findPart(SuitPartCatalog.TACTICAL_PHASE_BLINK_ID)!!
        val swGov = SuitPartRegistry.findPart(SuitPartCatalog.SOFTWARE_THERMAL_GOVERNOR_ID)!!
        val swCopilot = SuitPartRegistry.findPart(SuitPartCatalog.SOFTWARE_BALLISTIC_COPILOT_ID)!!

        val buildSession = ArmoryWorkbenchSession()
        assertTrue(buildSession.insertPhysicalCoreData(PhysicalSuitCoreData(UUID.randomUUID(), core)) is WorkbenchInsertResult.Accepted)
        assertTrue(buildSession.insertPartDefinition(armor) is WorkbenchInsertResult.Accepted)
        assertTrue(buildSession.insertPartDefinition(prop) is WorkbenchInsertResult.Accepted)
        assertTrue(buildSession.insertPartDefinition(frame) is WorkbenchInsertResult.Accepted)
        assertTrue(buildSession.insertPartDefinition(rail, preferredActiveSlot = 0) is WorkbenchInsertResult.Accepted)
        assertTrue(buildSession.insertPartDefinition(blink, preferredActiveSlot = 1) is WorkbenchInsertResult.Accepted)
        assertTrue(buildSession.insertPartDefinition(swGov) is WorkbenchInsertResult.Accepted)
        assertTrue(buildSession.insertPartDefinition(swCopilot) is WorkbenchInsertResult.Accepted)

        val plan = buildSession.buildCommitPlan(100L).getOrThrow()
        val carrier = SuitCarrierData(
            identity = SuitCarrierIdentity(UUID.randomUUID(), plan.assembly.modelId, 1, plan.assembly.displayName),
            bakedSpec = plan.assembly.bakedSpec,
            runtimeState = SuitFlightState.initial(plan.assembly.bakedSpec, 100L),
            loadout = plan.assembly.loadout,
            sealed = false,
            tuningCount = 0
        )

        val session1 = ArmoryWorkbenchSession()
        assertTrue(session1.insertExistingCarrierData(carrier, emptySet()) is WorkbenchInsertResult.Accepted)
        assertTrue(session1.swapActiveSlots(0, 3))
        assertTrue(session1.removeSoftware(0).isEmpty)

        val workspace = PersistedArmoryWorkspace.captureFromEscrow(session1.escrow)
        assertEquals(mapOf(3 to 0), workspace.movedVirtualActiveIndices)
        assertEquals(setOf(0), workspace.clearedVirtualSoftwareIndices)

        val roundtripped = PersistedArmoryWorkspace.fromCompoundTag(workspace.toCompoundTag(null), null)
        assertEquals(mapOf(3 to 0), roundtripped.movedVirtualActiveIndices)
        assertEquals(setOf(0), roundtripped.clearedVirtualSoftwareIndices)

        val session2 = ArmoryWorkbenchSession()
        assertTrue(session2.insertExistingCarrierData(carrier, emptySet()) is WorkbenchInsertResult.Accepted)
        val err = PersistedArmoryWorkspace.restoreIntoSession(roundtripped, session2, emptySet())
        assertNull(err)
        assertNull(session2.activeSlotEntry(0))
        assertEquals(rail.partId, session2.activeSlotEntry(3)?.partDef?.partId)
        assertEquals(blink.partId, session2.activeSlotEntry(1)?.partDef?.partId)
        assertEquals(listOf(0), session2.escrow.softwareSlots.keys.sorted())
        assertEquals(swCopilot.partId, session2.escrow.softwareSlots[0]?.partDef?.partId)
    }
}
