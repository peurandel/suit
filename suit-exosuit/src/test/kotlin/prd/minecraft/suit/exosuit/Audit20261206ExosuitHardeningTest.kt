package prd.minecraft.suit.exosuit

import net.minecraft.SharedConstants
import net.minecraft.server.Bootstrap
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import java.util.UUID

class Audit20261206ExosuitHardeningTest {

    companion object {
        @JvmStatic
        @BeforeAll
        fun bootstrapMinecraft() {
            SharedConstants.tryDetectVersion()
            Bootstrap.bootStrap()
            net.minecraft.core.registries.BuiltInRegistries.DATA_COMPONENT_INITIALIZERS
                .build(net.minecraft.data.registries.VanillaRegistries.createWorldLookup())
                .forEach { it.apply() }
            SuitPartRegistry.resetToDefaults()
        }
    }

    private fun composeSampleAssembly(coreId: String): ComposedSuitAssembly {
        val core = requireNotNull(SuitPartRegistry.findCore(coreId))
        val armor = requireNotNull(SuitPartRegistry.findPart(SuitPartCatalog.ARMOR_SPACED_HULL_ID))
        val prop = requireNotNull(SuitPartRegistry.findPart(SuitPartCatalog.PROP_REAPER_IMPULSE_ID))
        val frame = requireNotNull(SuitPartRegistry.findPart(SuitPartCatalog.FRAME_STANDARD_ID))
        val muzzle = requireNotNull(SuitPartRegistry.findPart(SuitPartCatalog.MUZZLE_ETC_RAIL_ID))
        return SuitAssemblyComposer.composeFromDefinitions(
            core = core,
            armor = armor,
            propulsion = prop,
            frame = frame,
            muzzle = muzzle,
            armorPieces = emptyMap()
        )
    }

    @Test
    fun `INV-NANO-001 buildCarrierDataFromReservation initializes nanoState for nano cores only`() {
        val nanoAssembly = composeSampleAssembly(SuitPartCatalog.CORE_NANO_MK61_ID)
        val nanoRes = SuitDeliveryReservation(
            suitUuid = UUID.randomUUID(),
            ownerUuid = UUID.randomUUID(),
            modelId = nanoAssembly.modelId,
            deliveryToken = UUID.randomUUID(),
            deploymentMode = nanoAssembly.deploymentMode,
            bakedSpecJson = nanoAssembly.bakedSpec.toJson(),
            loadoutJson = nanoAssembly.loadout.toJson()
        )
        val nanoCarrier = ExosuitCarrierItem.buildCarrierDataFromReservation(nanoRes, nowMs = 1_000L)
        assertNotNull(nanoCarrier.nanoState, "Nano core reservation must initialize nanoState")
        assertEquals(SuitNanoparticleState.DEFAULT_MAX_NANO, nanoCarrier.nanoState!!.nano)

        val stdAssembly = composeSampleAssembly(SuitPartCatalog.CORE_STANDARD_MK1_ID)
        val stdRes = SuitDeliveryReservation(
            suitUuid = UUID.randomUUID(),
            ownerUuid = UUID.randomUUID(),
            modelId = stdAssembly.modelId,
            deliveryToken = UUID.randomUUID(),
            deploymentMode = stdAssembly.deploymentMode,
            bakedSpecJson = stdAssembly.bakedSpec.toJson(),
            loadoutJson = stdAssembly.loadout.toJson()
        )
        val stdCarrier = ExosuitCarrierItem.buildCarrierDataFromReservation(stdRes, nowMs = 1_000L)
        assertNull(stdCarrier.nanoState, "Standard core reservation must not attach nanoState")
    }

    @Test
    fun `INV-NANO-001 fromTunePlan and unpackExistingSuit preserve depleted nanoState without 0-coin refill`() {
        val nanoAssembly = composeSampleAssembly(SuitPartCatalog.CORE_NANO_MK61_ID)
        val depletedNano = SuitNanoparticleState(nano = 42, maxNano = 1_000, deployed = false)
        val suitUuid = UUID.randomUUID()
        val existingCarrier = SuitCarrierData(
            identity = SuitCarrierIdentity(
                suitUuid = suitUuid,
                blueprintId = nanoAssembly.modelId,
                blueprintRevision = 1,
                displayName = nanoAssembly.displayName
            ),
            bakedSpec = nanoAssembly.bakedSpec,
            runtimeState = SuitFlightState.initial(nanoAssembly.bakedSpec, 1_000L),
            cipher = SuitCipherSlot.UNENCRYPTED,
            loadout = nanoAssembly.loadout,
            armorSnapshot = nanoAssembly.armorSnapshot,
            deploymentMode = nanoAssembly.deploymentMode,
            nanoState = depletedNano
        )

        val plan = WorkbenchCommitPlan(
            mode = WorkbenchCommitPlan.Mode.TUNE_EXISTING,
            commitId = UUID.randomUUID(),
            coreUuid = null,
            existingSuitUuid = suitUuid,
            existingCarrier = existingCarrier,
            assembly = nanoAssembly,
            tuningFeeCoins = 0L,
            returnedDetachedParts = emptyList(),
            recoveredPartDefinitions = emptyList(),
            destroyedOnRemovePartIds = emptyList(),
            returnedDetachedArmor = emptyList(),
            recoveredArmorSnbts = emptyMap()
        )
        val payload = ArmoryDeliveryPayload.fromTunePlan(plan)
        val carrierEntry = payload.items.single() as ArmoryDeliveryItemEntry.TunedSuitCarrier
        assertEquals(depletedNano, carrierEntry.nanoState, "fromTunePlan must preserve depleted nanoState")

        val session = ArmoryWorkbenchSession()
        val insertRes = session.insertExistingCarrierData(existingCarrier)
        assertTrue(insertRes is WorkbenchInsertResult.Accepted, "Expected insertExistingCarrierData to succeed: $insertRes")
        val escrowPrimary = session.escrow.primaryEntry as ArmoryDeliveryItemEntry.TunedSuitCarrier
        assertEquals(depletedNano, escrowPrimary.nanoState, "unpackExistingSuit must preserve depleted nanoState in escrow")
    }

    @Test
    fun `WorkbenchEscrow snapshotPayloadJson and markAmbiguousHeld transition to terminal AMBIGUOUS_HELD`() {
        val session = ArmoryWorkbenchSession()
        val core = requireNotNull(SuitPartRegistry.findCore(SuitPartCatalog.CORE_STANDARD_MK1_ID))
        val coreData = PhysicalSuitCoreData(UUID.randomUUID(), core)
        assertTrue(session.insertPhysicalCoreData(coreData) is WorkbenchInsertResult.Accepted)

        val commitId = UUID.randomUUID()
        assertTrue(session.beginCommit(commitId))
        val previewJson = session.snapshotPayloadJson()
        assertTrue(previewJson.contains(coreData.coreUuid.toString()), "Non-destructive snapshot must contain coreUuid")
        assertEquals(WorkbenchSessionState.COMMITTING, session.state)

        val heldJson = session.markAmbiguousHeld()
        assertTrue(heldJson.contains(coreData.coreUuid.toString()))
        assertEquals(WorkbenchSessionState.AMBIGUOUS_HELD, session.state)
        assertTrue(session.onGuiRemovedDetailed().isEmpty)
        assertFalse(session.rollbackCommitToEditing())
        assertTrue(session.rollbackCommitAndDrainDetailed().isEmpty)
    }

    @Test
    fun `SuitUtilityController pure helpers compute ore scan and repair without duplicate advanceState`() {
        val scanner = requireNotNull(SuitPartRegistry.findPart("tac_ore_scanner"))
        val samples = listOf(
            OreScanSample("minecraft:diamond_ore", 10, 20, 10),
            OreScanSample("minecraft:iron_ore", 12, 20, 10),
            OreScanSample("minecraft:diamond_ore", 100, 20, 100)
        )
        val (counts, nearest) = SuitUtilityController.summarizeOreScan(10, 20, 10, scanner.effectRadius, samples)
        assertEquals(mapOf("minecraft:diamond_ore" to 1, "minecraft:iron_ore" to 1), counts)
        assertEquals("minecraft:diamond_ore", nearest?.blockId)

        val repairBeam = requireNotNull(SuitPartRegistry.findPart("tac_repair_beam"))
        assertEquals(0, SuitUtilityController.computeRepairAmount(repairBeam, 0))
        assertTrue(SuitUtilityController.computeRepairAmount(repairBeam, 50) > 0)
        assertTrue(SuitUtilityController.MINING_LASER_MAX_HARDNESS in 30.0f..49.9f)
    }

    @Test
    fun `SuitDeathListener filterVanishingArmor handles empty plan and Mining Laser denylist blocks special blocks`() {
        val emptyPlan = DeathSalvagePlan(
            armorSnbts = emptyMap(),
            recoverableParts = listOf(requireNotNull(SuitPartRegistry.findPart(SuitPartCatalog.FRAME_STANDARD_ID)))
        )
        val (filtered, vanishedCount) = SuitDeathListener.filterVanishingArmor(
            emptyPlan,
            net.minecraft.data.registries.VanillaRegistries.createWorldLookup()
        )
        assertEquals(0, vanishedCount)
        assertTrue(filtered.armorSnbts.isEmpty())
        assertEquals(1, filtered.recoverableParts.size)

        assertTrue(SuitWeaponController.isMiningLaserDeniedBlock(net.minecraft.world.level.block.Blocks.DRAGON_EGG.defaultBlockState()))
        assertTrue(SuitWeaponController.isMiningLaserDeniedBlock(net.minecraft.world.level.block.Blocks.SPAWNER.defaultBlockState()))
        assertTrue(SuitWeaponController.isMiningLaserDeniedBlock(net.minecraft.world.level.block.Blocks.PISTON_HEAD.defaultBlockState()))
        assertTrue(SuitWeaponController.isMiningLaserDeniedBlock(net.minecraft.world.level.block.Blocks.BED.red().defaultBlockState()))
        assertTrue(SuitWeaponController.isMiningLaserDeniedBlock(net.minecraft.world.level.block.Blocks.OAK_DOOR.defaultBlockState()))
        assertTrue(SuitWeaponController.isMiningLaserDeniedBlock(net.minecraft.world.level.block.Blocks.CAMPFIRE.defaultBlockState()))
        assertFalse(SuitWeaponController.isMiningLaserDeniedBlock(net.minecraft.world.level.block.Blocks.STONE.defaultBlockState()))
        assertFalse(SuitWeaponController.isMiningLaserDeniedBlock(net.minecraft.world.level.block.Blocks.DIAMOND_ORE.defaultBlockState()))
    }

    @Test
    fun `S2-01 and S5-05 ExosuitAuctionInspector emits suitUuid and sanitizes color-coded display names in loadoutCode`() {
        assertEquals(
            "Orbital MK-1",
            SuitLoadoutBlueprintPayload.sanitizeName(" §aOrbital\u0007 MK-1§r ", "fallback")
        )
        assertEquals(
            "경매 슈트",
            SuitLoadoutBlueprintPayload.sanitizeName("§k§l\u0000\u007F   ", "경매 슈트")
        )

        val nanoAssembly = composeSampleAssembly(SuitPartCatalog.CORE_NANO_MK61_ID)
        val suitUuid = UUID.randomUUID()
        val carrier = SuitCarrierData(
            identity = SuitCarrierIdentity(
                suitUuid = suitUuid,
                blueprintId = nanoAssembly.modelId,
                blueprintRevision = 1,
                displayName = "§b테스트 §e슈트\u0007"
            ),
            bakedSpec = nanoAssembly.bakedSpec,
            runtimeState = SuitFlightState.initial(nanoAssembly.bakedSpec, 1_000L),
            cipher = SuitCipherSlot.UNENCRYPTED,
            loadout = nanoAssembly.loadout,
            armorSnapshot = nanoAssembly.armorSnapshot,
            deploymentMode = nanoAssembly.deploymentMode,
            nanoState = null
        )
        val stack = net.minecraft.world.item.ItemStack(net.minecraft.world.item.Items.NETHERITE_CHESTPLATE)
        SuitCarrierCodec.writeToStack(stack, carrier)

        val inspection = ExosuitAuctionInspector().inspect("suit:exosuit_carrier", stack)
        assertTrue(inspection.accepted)
        val parsed = com.google.gson.JsonParser.parseString(inspection.specSummaryJson).asJsonObject
        assertEquals(suitUuid.toString(), parsed.get("suitUuid")?.asString)
        assertNotNull(inspection.suitLoadoutCode)
        val decoded = SuitLoadoutBlueprintCodec.decode(inspection.suitLoadoutCode!!)
        assertEquals("테스트 슈트", decoded.name)
    }

    @Test
    fun `repair beam line-of-sight allows visible center or eye and blocks wall-occluded targets`() {
        val eye = net.minecraft.world.phys.Vec3(0.0, 65.62, 0.0)
        val targetCenter = net.minecraft.world.phys.Vec3(5.0, 64.9, 0.0)
        val targetEye = net.minecraft.world.phys.Vec3(5.0, 65.62, 0.0)

        // 1. Solid wall blocking both center and eye rays -> rejected
        assertFalse(SuitWeaponController.hasRepairBeamLineOfSight(eye, targetCenter, targetEye) { _, _ -> false })

        // 2. Center blocked (low cover) but eye unobstructed -> allowed
        assertTrue(
            SuitWeaponController.hasRepairBeamLineOfSight(eye, targetCenter, targetEye) { _, to ->
                to == targetEye
            }
        )

        // 3. Center unobstructed (e.g. helmet behind top slab) -> allowed
        assertTrue(
            SuitWeaponController.hasRepairBeamLineOfSight(eye, targetCenter, targetEye) { _, to ->
                to == targetCenter
            }
        )
    }
}
