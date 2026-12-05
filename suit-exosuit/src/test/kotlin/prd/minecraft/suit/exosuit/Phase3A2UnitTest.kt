package prd.minecraft.suit.exosuit

import net.minecraft.nbt.CompoundTag
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.UUID

class Phase3A2UnitTest {

    private fun sampleCarrier(
        mode: SuitDeploymentMode,
        cipher: SuitCipherSlot = SuitCipherSlot.UNENCRYPTED,
        nanoState: SuitNanoparticleState? = null
    ): SuitCarrierData = SuitCarrierData(
        identity = SuitCarrierIdentity(
            suitUuid = UUID.randomUUID(),
            blueprintId = "standard_mk1",
            blueprintRevision = 1,
            displayName = "Test Suit"
        ),
        bakedSpec = SuitBakedSpec.STANDARD_MK1,
        runtimeState = SuitFlightState(fuel = 1_000, heat = 0.0, charges = 2, lastUpdatedMs = 1_000L, lastChargeRegenMs = 1_000L),
        cipher = cipher,
        deploymentMode = mode,
        nanoState = nanoState
    )

    @Test
    fun `REQ-3A2-001 REQ-3A2-002 nanoparticle dial, cartridge recharge, deploy, retract conservation, and NBT round-trip`() {
        var dial = ArmorDurabilityDial()
        dial = SuitNanoparticleEngine.adjustDial(dial, NanoArmorPiece.CHEST, +30) // 80
        dial = SuitNanoparticleEngine.adjustDial(dial, NanoArmorPiece.FEET, -20)  // 30
        dial = SuitNanoparticleEngine.adjustDial(dial, NanoArmorPiece.HEAD, +999) // clamped to 100
        assertEquals(100, dial.headCost)
        assertEquals(80, dial.chestCost)
        assertEquals(50, dial.legsCost)
        assertEquals(30, dial.feetCost)
        assertEquals(260, dial.totalDeployCost)
        assertEquals(600, dial.durabilityFor(NanoArmorPiece.HEAD))

        // Non-nano core is rejected
        val initial = SuitNanoparticleState(nano = 500, maxNano = 1_000, dial = dial, deployed = false)
        assertEquals(
            NanoOpFailure.CORE_NOT_NANOPARTICLE_CAPABLE,
            SuitNanoparticleEngine.deployNanoArmor(initial, usesNanoparticles = false).failure
        )

        // Deploy spends exact totalDeployCost
        val deployed = SuitNanoparticleEngine.deployNanoArmor(initial, usesNanoparticles = true)
        assertTrue(deployed.success)
        assertEquals(260, deployed.spentNano)
        assertEquals(240, deployed.nextState.nano)
        assertTrue(deployed.nextState.deployed)
        assertEquals(13, deployed.deployDelayTicks)

        // Field repair spends nano proportionally to missing durability
        val repaired = SuitNanoparticleEngine.fieldRepairPiece(deployed.nextState, true, NanoArmorPiece.HEAD, 0.5)
        assertTrue(repaired.success)
        assertEquals(50, repaired.spentNano)
        assertEquals(190, repaired.nextState.nano)

        // Retract refunds floor(pieceCost * remainingRatio) strictly bounded by totalDeployCost
        val retracted = SuitNanoparticleEngine.retractNanoArmor(
            repaired.nextState,
            usesNanoparticles = true,
            remainingDurabilityRatios = mapOf(
                NanoArmorPiece.HEAD to 1.0,  // 100
                NanoArmorPiece.CHEST to 0.5, // 40
                NanoArmorPiece.LEGS to 0.0,  // 0
                NanoArmorPiece.FEET to 1.5   // clamped to 1.0 -> 30
            )
        )
        assertTrue(retracted.success)
        assertEquals(170, retracted.refundedNano)
        assertEquals(360, retracted.nextState.nano)
        assertFalse(retracted.nextState.deployed)

        // Cartridge recharge caps at maxNano
        val recharged = SuitNanoparticleEngine.rechargeFromCartridge(retracted.nextState, true, 800)
        assertTrue(recharged.success)
        assertEquals(640, recharged.addedNano)
        assertEquals(1_000, recharged.nextState.nano)

        // NBT round-trip preserves nanoState
        val carrier = sampleCarrier(SuitDeploymentMode.NANO_DEPLOY, nanoState = recharged.nextState)
        val root = CompoundTag()
        SuitCarrierCodec.writeToRootTag(root, carrier)
        val decoded = SuitCarrierCodec.readFromRootTag(root)
        assertNotNull(decoded)
        assertEquals(recharged.nextState, decoded!!.nanoState)
    }

    @Test
    fun `REQ-3A2-003 REQ-3A2-004 REQ-3A2-005 4-mode deployment authorization and Mk42 summon rollback`() {
        val actor = UUID.randomUUID()
        val keyUuid = UUID.randomUUID()
        val encrypted = SuitCipherSlot.locked(CipherCodeSpec(keyUuid, 1_000L))

        // ARMORY_GANTRY blocked outdoors, allowed in armory with cipher key
        val gantry = sampleCarrier(SuitDeploymentMode.ARMORY_GANTRY, cipher = encrypted)
        val outdoor = SuitDeploymentController.evaluateEquipOrUnequip(gantry, actor, inArmoryStation = false, setOf(keyUuid))
        assertFalse(outdoor.allowed)
        assertEquals(DeploymentRejection.REQUIRES_ARMORY_STATION, outdoor.rejection)

        val noKey = SuitDeploymentController.evaluateEquipOrUnequip(gantry, actor, inArmoryStation = true, emptySet())
        assertFalse(noKey.allowed)
        assertEquals(DeploymentRejection.CIPHER_KEY_REQUIRED, noKey.rejection)

        assertTrue(SuitDeploymentController.evaluateEquipOrUnequip(gantry, actor, inArmoryStation = true, setOf(keyUuid)).allowed)

        // ARMOR_STAND_DOCK safezone & cipher rules (AUD-32: isDecrypted=true never bypasses physical cipher key)
        assertFalse(SuitDeploymentController.evaluateDockCapture(inSafezone = true).allowed)
        assertTrue(SuitDeploymentController.evaluateDockCapture(inSafezone = false).allowed)
        assertFalse(SuitDeploymentController.evaluateDockReclaim(keyUuid, isDecrypted = false, emptySet()).allowed)
        assertTrue(SuitDeploymentController.evaluateDockReclaim(keyUuid, isDecrypted = false, setOf(keyUuid)).allowed)
        assertFalse(SuitDeploymentController.evaluateDockReclaim(keyUuid, isDecrypted = true, emptySet()).allowed)

        // REMOTE_PARTS_SUMMON (Mk.42) 4-piece arrival & safe abort rollback
        val mk42 = sampleCarrier(SuitDeploymentMode.REMOTE_PARTS_SUMMON, cipher = encrypted)
        val started = SuitDeploymentController.startRemoteSummon(mk42, actor, setOf(keyUuid), nowMs = 1_000L)
        assertTrue(started.allowed)
        var s = started.nextState
        assertEquals(RemoteSummonPhase.SUMMONING, s.phase)

        s = SuitDeploymentController.onRemotePartArrived(s, NanoArmorPiece.HEAD, 1_500L).nextState
        s = SuitDeploymentController.onRemotePartArrived(s, NanoArmorPiece.CHEST, 2_000L).nextState
        assertEquals(2, s.arrivedCount)
        assertEquals(RemoteSummonPhase.SUMMONING, s.phase)

        // Abort mid-flight returns intact carrier without item loss, and double-abort never duplicates return
        val aborted = SuitDeploymentController.abortRemoteSummon(s)
        assertTrue(aborted.allowed)
        assertTrue(aborted.returnedCarrierToInventory)
        assertEquals(RemoteSummonPhase.ABORTED, aborted.nextState.phase)
        assertEquals(0, aborted.nextState.arrivedCount)
        val doubleAbort = SuitDeploymentController.abortRemoteSummon(aborted.nextState)
        assertFalse(doubleAbort.allowed)
        assertFalse(doubleAbort.returnedCarrierToInventory)

        // Full 4-part arrival completes to EQUIPPED
        var s2 = SuitDeploymentController.startRemoteSummon(mk42, actor, setOf(keyUuid), nowMs = 5_000L).nextState
        for (piece in NanoArmorPiece.entries) {
            s2 = SuitDeploymentController.onRemotePartArrived(s2, piece, 5_500L).nextState
        }
        assertEquals(RemoteSummonPhase.EQUIPPED, s2.phase)
        assertTrue(s2.allArrived)
        assertFalse(SuitDeploymentController.abortRemoteSummon(s2).allowed)
    }

    @Test
    fun `REQ-3A2-006 non-combat utility modules enforce zone boundaries, IFF, and resource budgets`() {
        val spec = SuitBakedSpec.STANDARD_MK1
        val state = SuitFlightState(fuel = 500, heat = 0.0, charges = 2, lastUpdatedMs = 10_000L, lastChargeRegenMs = 10_000L)

        val laser = requireNotNull(SuitPartRegistry.findPart("muzzle_mining_laser"))
        val scanner = requireNotNull(SuitPartRegistry.findPart("tac_ore_scanner"))
        val hover = requireNotNull(SuitPartRegistry.findPart("tac_precision_hover"))
        val repair = requireNotNull(SuitPartRegistry.findPart("tac_repair_beam"))

        assertFalse(laser.weaponOffensive)
        assertTrue(SuitUtilityController.isUtilityBehavior(laser.behaviorKey))

        // Mining laser blocked in protected zone, succeeds where allowed
        val zoneDenied = SuitUtilityController.executeMiningLaser(laser, state, spec, 8.0, canBreakInZone = false, blockBreakable = true, null, 10_000L)
        assertFalse(zoneDenied.allowed)
        assertEquals("ZONE_BREAK_DENIED", zoneDenied.rejectionReason)

        val mined = SuitUtilityController.executeMiningLaser(laser, state, spec, 8.0, canBreakInZone = true, blockBreakable = true, null, 10_000L)
        assertTrue(mined.allowed)
        assertTrue(mined.blockBroken)
        assertEquals(500 - laser.weaponFuelCost, mined.nextState.fuel)

        // Ore scanner filters by radius and picks nearest
        val scan = SuitUtilityController.executeOreScanner(
            part = scanner,
            currentState = mined.nextState,
            bakedSpec = spec,
            originX = 0, originY = 64, originZ = 0,
            candidates = listOf(
                OreScanSample("minecraft:diamond_ore", 5, 64, 0),
                OreScanSample("minecraft:diamond_ore", 10, 64, 0),
                OreScanSample("minecraft:iron_ore", 50, 64, 0) // out of 16-block radius
            ),
            lastUsedMs = null,
            nowMs = 10_500L
        )
        assertTrue(scan.allowed)
        assertEquals(mapOf("minecraft:diamond_ore" to 2), scan.countsByOre)
        assertEquals(5, scan.nearestOre?.x)

        // Precision hover respects zone flight flag
        assertFalse(SuitUtilityController.executePrecisionHover(hover, state, spec, flightAllowedInZone = false, null, 11_000L).allowed)
        val hovered = SuitUtilityController.executePrecisionHover(hover, state, spec, flightAllowedInZone = true, null, 11_000L)
        assertTrue(hovered.allowed)
        assertEquals(200, hovered.hoverDurationTicks)
        assertTrue(hovered.reachBonusBlocks > 0.0)

        // Repair beam blocks hostile targets and caps restored durability
        assertFalse(SuitUtilityController.executeRepairBeam(repair, state, spec, 4.0, isFriendlyOrSelf = false, currentTargetDamage = 20, null, 12_000L).allowed)
        val rep = SuitUtilityController.executeRepairBeam(repair, state, spec, 4.0, isFriendlyOrSelf = true, currentTargetDamage = 10, null, 12_000L)
        assertTrue(rep.allowed)
        assertEquals(10, rep.durabilityRestored)
        assertNull(rep.rejectionReason)
    }
}
