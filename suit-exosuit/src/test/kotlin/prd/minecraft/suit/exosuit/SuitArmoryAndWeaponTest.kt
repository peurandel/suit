package prd.minecraft.suit.exosuit

import com.mojang.brigadier.CommandDispatcher
import net.minecraft.SharedConstants
import net.minecraft.commands.CommandSourceStack
import net.minecraft.nbt.CompoundTag
import net.minecraft.server.Bootstrap
import net.minecraft.world.entity.EquipmentSlot
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import prd.minecraft.suit.exosuit.command.SuitCommand
import java.util.UUID

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class SuitArmoryAndWeaponTest {

    @BeforeAll
    fun bootstrapMinecraft() {
        SharedConstants.tryDetectVersion()
        Bootstrap.bootStrap()
        SuitPartRegistry.resetToDefaults()
    }

    @Test
    fun `REQ-3A1-003 and REQ-3A1-004 composer enforces variable core slots and armor constraints`() {
        val heavy = SuitAssemblyComposer.composePreset(SuitPartCatalog.PRESET_HEAVY)
        val mobility = SuitAssemblyComposer.composePreset(SuitPartCatalog.PRESET_MOBILITY)

        // Heavy preset: Spaced Hull (scale 1.35, ballistic 0.45, explosion 0.60) + MHD Plasma (+400 fuel)
        assertEquals(1.35, heavy.loadout.scaleModifier, 1e-6)
        assertEquals(0.45, heavy.loadout.ballisticMitigation, 1e-6)
        assertEquals(0.60, heavy.loadout.explosionMitigation, 1e-6)
        assertEquals(1_400, heavy.bakedSpec.maxFuel)
        assertEquals(SuitDeploymentMode.ARMORY_GANTRY, heavy.deploymentMode)
        assertFalse(heavy.sealed)

        // Mobility preset: STF Nanomesh (scale 1.0) + TVC Vector (3 impulse charges)
        assertEquals(1.0, mobility.loadout.scaleModifier, 1e-6)
        assertEquals(3, mobility.bakedSpec.maxImpulseCharges)
        assertTrue(mobility.bakedSpec.baseThrustSpeed > heavy.bakedSpec.baseThrustSpeed)

        // Cryo Core supports 3 tactical + 2 software slots
        val cryoWith3Tacticals = SuitAssemblyComposer.compose(
            corePartId = SuitPartCatalog.CORE_CRYO_ENDOTHERMIC_ID,
            armorPartId = SuitPartCatalog.ARMOR_STF_NANOMESH_ID,
            propulsionPartId = SuitPartCatalog.PROP_REAPER_IMPULSE_ID,
            framePartId = SuitPartCatalog.FRAME_STANDARD_ID,
            muzzlePartId = SuitPartCatalog.MUZZLE_ETC_RAIL_ID,
            tacticalPartIds = listOf(
                SuitPartCatalog.TACTICAL_PHASE_BLINK_ID,
                SuitPartCatalog.TACTICAL_NANO_COATING_ID,
                SuitPartCatalog.TACTICAL_CORROSIVE_SHELL_ID
            ),
            softwarePartIds = listOf(
                SuitPartCatalog.SOFTWARE_THERMAL_GOVERNOR_ID,
                SuitPartCatalog.SOFTWARE_BALLISTIC_COPILOT_ID
            )
        )
        assertEquals(3, cryoWith3Tacticals.loadout.tacticalPartIds.size)
        assertEquals(2, cryoWith3Tacticals.loadout.softwarePartIds.size)
        assertEquals(SuitDeploymentMode.ARMOR_STAND_DOCK, cryoWith3Tacticals.deploymentMode)

        // Standard core only allows 2 tactical slots -> 3rd rejected
        assertThrows(IllegalArgumentException::class.java) {
            SuitAssemblyComposer.compose(
                corePartId = SuitPartCatalog.CORE_STANDARD_MK1_ID,
                armorPartId = SuitPartCatalog.ARMOR_STF_NANOMESH_ID,
                propulsionPartId = SuitPartCatalog.PROP_REAPER_IMPULSE_ID,
                framePartId = SuitPartCatalog.FRAME_STANDARD_ID,
                muzzlePartId = SuitPartCatalog.MUZZLE_ETC_RAIL_ID,
                tacticalPartIds = listOf(
                    SuitPartCatalog.TACTICAL_PHASE_BLINK_ID,
                    SuitPartCatalog.TACTICAL_NANO_COATING_ID,
                    SuitPartCatalog.TACTICAL_CORROSIVE_SHELL_ID
                )
            )
        }

        // MHD core requires diamond/netherite armor -> iron chestplate rejected, netherite & player head accepted
        val mhdCore = SuitPartRegistry.findCore(SuitPartCatalog.CORE_MHD_PLASMA_ID)!!
        assertFalse(
            ArmorConstraintValidator.validateItemId(
                mhdCore.armorConstraint,
                EquipmentSlot.CHEST,
                "minecraft:iron_chestplate"
            ).valid
        )
        assertTrue(
            ArmorConstraintValidator.validateItemId(
                mhdCore.armorConstraint,
                EquipmentSlot.CHEST,
                "minecraft:netherite_chestplate"
            ).valid
        )
        assertTrue(
            ArmorConstraintValidator.validateItemId(
                mhdCore.armorConstraint,
                EquipmentSlot.HEAD,
                "minecraft:player_head"
            ).valid
        )
        // Wrong slot (boots in head slot) rejected
        assertFalse(
            ArmorConstraintValidator.validateItemId(
                ArmorConstraint.ANY,
                EquipmentSlot.HEAD,
                "minecraft:netherite_boots"
            ).valid
        )

        // Sealed prototype core marks assembled suit as sealed = true
        val sealedAssembly = SuitAssemblyComposer.compose(
            corePartId = SuitPartCatalog.CORE_SEALED_PROTOTYPE_ID,
            armorPartId = SuitPartCatalog.ARMOR_STF_NANOMESH_ID,
            propulsionPartId = SuitPartCatalog.PROP_REAPER_IMPULSE_ID,
            framePartId = SuitPartCatalog.FRAME_STANDARD_ID,
            muzzlePartId = SuitPartCatalog.MUZZLE_ETC_RAIL_ID
        )
        assertTrue(sealedAssembly.sealed)
        assertEquals(SuitDeploymentMode.REMOTE_PARTS_SUMMON, sealedAssembly.deploymentMode)
    }

    @Test
    fun `INV-SPEC-IMMUTABLE carrier codec and physical part NBT preserve vintage baked specs and armor snapshots`() {
        val armorSnapshot = SuitArmorSnapshot(
            headSnbt = "{id:\"minecraft:diamond_helmet\",count:1}",
            chestSnbt = "{id:\"minecraft:netherite_chestplate\",count:1}",
            legsSnbt = "{id:\"minecraft:diamond_leggings\",count:1}",
            feetSnbt = "{id:\"minecraft:netherite_boots\",count:1}"
        )
        val assembled = SuitAssemblyComposer.composeFromDefinitions(
            core = SuitPartRegistry.findCore(SuitPartCatalog.CORE_MHD_PLASMA_ID)!!,
            armor = SuitPartRegistry.findPart(SuitPartCatalog.ARMOR_SPACED_HULL_ID)!!,
            propulsion = SuitPartRegistry.findPart(SuitPartCatalog.PROP_REAPER_IMPULSE_ID)!!,
            frame = SuitPartRegistry.findPart(SuitPartCatalog.FRAME_GYRO_DAMPER_ID)!!,
            muzzle = SuitPartRegistry.findPart(SuitPartCatalog.MUZZLE_ETC_RAIL_ID)!!,
            tacticals = listOf(SuitPartRegistry.findPart(SuitPartCatalog.TACTICAL_NANO_COATING_ID)!!),
            softwares = listOf(SuitPartRegistry.findPart(SuitPartCatalog.SOFTWARE_THERMAL_GOVERNOR_ID)!!),
            armorSnapshotOverride = armorSnapshot,
            tuningCount = 2
        )

        val suitUuid = UUID.randomUUID()
        val withLoadout = SuitCarrierData(
            identity = SuitCarrierIdentity(
                suitUuid = suitUuid,
                blueprintId = assembled.modelId,
                blueprintRevision = 1,
                displayName = assembled.displayName,
                projectionItemId = assembled.projectionItemId
            ),
            bakedSpec = assembled.bakedSpec,
            runtimeState = SuitFlightState.initial(assembled.bakedSpec, 1_000L),
            cipher = SuitCipherSlot.UNENCRYPTED,
            destroyed = false,
            loadout = assembled.loadout,
            armorSnapshot = assembled.armorSnapshot,
            deploymentMode = assembled.deploymentMode,
            sealed = assembled.sealed,
            tuningCount = 2
        )

        val rootWithLoadout = CompoundTag()
        SuitCarrierCodec.writeToRootTag(rootWithLoadout, withLoadout)
        val decoded = SuitCarrierCodec.readFromRootTag(rootWithLoadout)
        assertNotNull(decoded)
        assertEquals(assembled.loadout, decoded!!.loadout)
        assertEquals(assembled.bakedSpec, decoded.bakedSpec)
        assertEquals(assembled.deploymentMode, decoded.deploymentMode)
        assertEquals(2, decoded.tuningCount)
        assertEquals(armorSnapshot, decoded.armorSnapshot)

        // JSON round-trip for PostgreSQL suits.baked_spec_json / loadout_json / armor_snapshot_json
        assertEquals(assembled.bakedSpec, SuitBakedSpec.fromJson(assembled.bakedSpec.toJson()))
        assertEquals(assembled.loadout, SuitPartLoadout.fromJson(assembled.loadout.toJson()))
        assertEquals(armorSnapshot, SuitArmorSnapshot.fromJson(armorSnapshot.toJson()))

        // Physical part vintage NBT preserves custom vintage stats independently of live registry
        val vintageMuzzle = SuitPartRegistry.findPart(SuitPartCatalog.MUZZLE_ETC_RAIL_ID)!!
            .copy(revision = 99, weaponDamage = 19.5f)
        val partRoot = CompoundTag()
        SuitPartItem.writePartToRootTag(partRoot, vintageMuzzle)
        val readBack = SuitPartItem.readPartDefinitionFromRootTag(partRoot)
        assertNotNull(readBack)
        assertEquals(99, readBack!!.revision)
        assertEquals(19.5f, readBack.weaponDamage, 1e-6f)

        // Backward compatibility: Phase 2.5 carrier without loadout/armor still decodes cleanly
        val legacyRoot = CompoundTag()
        SuitCarrierCodec.writeToRootTag(
            legacyRoot,
            withLoadout.copy(loadout = null, armorSnapshot = null, tuningCount = 0)
        )
        val legacyDecoded = SuitCarrierCodec.readFromRootTag(legacyRoot)
        assertNotNull(legacyDecoded)
        assertNull(legacyDecoded!!.loadout)
    }

    @Test
    fun `INV-PART-CONSERVATION detach accounting recovers RECOVERABLE vintage parts and incinerates DESTROY_ON_REMOVE`() {
        val eraArmor = SuitPartRegistry.findPart(SuitPartCatalog.ARMOR_ERA_CASSETTE_ID)!! // DESTROY_ON_REMOVE
        val prop = SuitPartRegistry.findPart(SuitPartCatalog.PROP_REAPER_IMPULSE_ID)!! // RECOVERABLE
        val frame = SuitPartRegistry.findPart(SuitPartCatalog.FRAME_STANDARD_ID)!! // RECOVERABLE
        val vintageRail = SuitPartRegistry.findPart(SuitPartCatalog.MUZZLE_ETC_RAIL_ID)!!
            .copy(revision = 7, weaponDamage = 14.0f) // RECOVERABLE vintage

        val originalParts = listOf(eraArmor, prop, frame, vintageRail)
        // Player kept prop + frame, replaced ERA armor and vintage ETC Rail, and removed HEAD armor
        val accounting = ArmoryWorkbenchSession.computeDetachAccounting(
            originalParts = originalParts,
            retainedOriginalParts = listOf(prop, frame),
            originalArmorSlots = setOf(EquipmentSlot.HEAD, EquipmentSlot.CHEST),
            retainedOriginalArmorSlots = setOf(EquipmentSlot.CHEST)
        )

        assertEquals(listOf(SuitPartCatalog.ARMOR_ERA_CASSETTE_ID), accounting.destroyedPartIds)
        assertEquals(1, accounting.recoveredParts.size)
        assertEquals(vintageRail, accounting.recoveredParts.single(), "Vintage spec must be preserved on detach")
        assertEquals(setOf(EquipmentSlot.HEAD), accounting.recoveredArmorSlots)

        // Empty session drain is idempotent
        val emptySession = ArmoryWorkbenchSession()
        assertTrue(emptySession.drainAllEscrowedItems().isEmpty())
    }

    @Test
    fun `INV-COMBAT-HUD-SAFE virtual hotbar maps muzzle, variable tacticals, and unequip without inventory mutation`() {
        val cryoAssembly = SuitAssemblyComposer.compose(
            corePartId = SuitPartCatalog.CORE_CRYO_ENDOTHERMIC_ID,
            armorPartId = SuitPartCatalog.ARMOR_STF_NANOMESH_ID,
            propulsionPartId = SuitPartCatalog.PROP_REAPER_IMPULSE_ID,
            framePartId = SuitPartCatalog.FRAME_STANDARD_ID,
            muzzlePartId = SuitPartCatalog.MUZZLE_ETC_RAIL_ID,
            tacticalPartIds = listOf(
                SuitPartCatalog.TACTICAL_PHASE_BLINK_ID,
                SuitPartCatalog.TACTICAL_NANO_COATING_ID,
                SuitPartCatalog.TACTICAL_CORROSIVE_SHELL_ID
            )
        )
        val carrier = SuitCarrierData(
            identity = SuitCarrierIdentity(UUID.randomUUID(), cryoAssembly.modelId, 1, cryoAssembly.displayName),
            bakedSpec = cryoAssembly.bakedSpec,
            runtimeState = SuitFlightState.initial(cryoAssembly.bakedSpec, 0L),
            loadout = cryoAssembly.loadout,
            deploymentMode = cryoAssembly.deploymentMode
        )

        val actions = SuitCombatModeController.resolveAllActions(carrier)
        assertEquals(9, actions.size)
        assertEquals(CombatHotbarAction.FireMuzzle(0), actions[0])
        assertEquals(CombatHotbarAction.ActivateTactical(1), actions[1])
        assertEquals(CombatHotbarAction.ActivateTactical(2), actions[2])
        assertEquals(CombatHotbarAction.ActivateTactical(3), actions[3])
        assertEquals(CombatHotbarAction.EmptySlot, actions[4])
        assertEquals(CombatHotbarAction.UnequipOrDock, actions[8])
    }

    @Test
    fun `INV-DEATH-LOOT-ONCE confirmed death drops 4-piece armor and RECOVERABLE parts once, never core or DESTROY_ON_REMOVE`() {
        val armorSnapshot = SuitArmorSnapshot(
            headSnbt = "{id:\"minecraft:diamond_helmet\",count:1}",
            chestSnbt = "{id:\"minecraft:diamond_chestplate\",count:1}",
            legsSnbt = "{id:\"minecraft:diamond_leggings\",count:1}",
            feetSnbt = "{id:\"minecraft:diamond_boots\",count:1}"
        )
        val assembly = SuitAssemblyComposer.composeFromDefinitions(
            core = SuitPartRegistry.findCore(SuitPartCatalog.CORE_STANDARD_MK1_ID)!!,
            armor = SuitPartRegistry.findPart(SuitPartCatalog.ARMOR_ERA_CASSETTE_ID)!!, // DESTROY_ON_REMOVE
            propulsion = SuitPartRegistry.findPart(SuitPartCatalog.PROP_REAPER_IMPULSE_ID)!!,
            frame = SuitPartRegistry.findPart(SuitPartCatalog.FRAME_STANDARD_ID)!!,
            muzzle = SuitPartRegistry.findPart(SuitPartCatalog.MUZZLE_ETC_RAIL_ID)!!,
            tacticals = listOf(SuitPartRegistry.findPart(SuitPartCatalog.TACTICAL_PHASE_BLINK_ID)!!),
            softwares = listOf(SuitPartRegistry.findPart(SuitPartCatalog.SOFTWARE_THERMAL_GOVERNOR_ID)!!),
            armorSnapshotOverride = armorSnapshot
        )
        val carrier = SuitCarrierData(
            identity = SuitCarrierIdentity(UUID.randomUUID(), assembly.modelId, 1, assembly.displayName),
            bakedSpec = assembly.bakedSpec,
            runtimeState = SuitFlightState.initial(assembly.bakedSpec, 0L),
            loadout = assembly.loadout,
            armorSnapshot = assembly.armorSnapshot
        )

        val fullPlan = SuitDeathListener.computeSalvagePlan(carrier, partDropRate = 1.0)
        assertEquals(4, fullPlan.armorSnbts.size)
        // 5 RECOVERABLE parts (prop, frame, muzzle, tactical, software); ERA is DESTROY_ON_REMOVE; core never drops
        assertEquals(5, fullPlan.recoverableParts.size)
        assertTrue(fullPlan.recoverableParts.none { it.slot == SuitPartSlot.CORE })
        val droppedIds = fullPlan.recoverableParts.map { it.partId }.toSet()
        assertFalse(SuitPartCatalog.ARMOR_ERA_CASSETTE_ID in droppedIds)
        assertTrue(SuitPartCatalog.PROP_REAPER_IMPULSE_ID in droppedIds)
        assertTrue(SuitPartCatalog.MUZZLE_ETC_RAIL_ID in droppedIds)
        assertTrue(SuitPartCatalog.SOFTWARE_THERMAL_GOVERNOR_ID in droppedIds)

        // When partDropRate = 0.0, only the 4 real armor pieces drop
        val armorOnlyPlan = SuitDeathListener.computeSalvagePlan(carrier, partDropRate = 0.0)
        assertEquals(4, armorOnlyPlan.armorSnbts.size)
        assertTrue(armorOnlyPlan.recoverableParts.isEmpty())
    }

    @Test
    fun `weapon activation enforces cooldown, fuel, and overheat thresholds from data-driven part definitions`() {
        val spec = SuitBakedSpec.STANDARD_MK1
        val rail = SuitPartRegistry.findPart(SuitPartCatalog.MUZZLE_ETC_RAIL_ID)!!
        val initial = SuitFlightState.initial(spec, 10_000L)

        val first = SuitWeaponController.evaluateActivation(
            currentState = initial,
            bakedSpec = spec,
            fuelCost = rail.weaponFuelCost,
            heatGain = rail.weaponHeatGain,
            cooldownMs = rail.weaponCooldownMs,
            lastUsedMs = null,
            nowMs = 10_000L
        )
        assertTrue(first.allowed)
        assertEquals(spec.maxFuel - rail.weaponFuelCost, first.nextState.fuel)
        assertEquals(rail.weaponHeatGain, first.nextState.heat, 1e-6)

        val cooldownBlocked = SuitWeaponController.evaluateActivation(
            currentState = first.nextState,
            bakedSpec = spec,
            fuelCost = rail.weaponFuelCost,
            heatGain = rail.weaponHeatGain,
            cooldownMs = rail.weaponCooldownMs,
            lastUsedMs = 10_000L,
            nowMs = 10_500L
        )
        assertFalse(cooldownBlocked.allowed)
        assertEquals(WeaponRejectionReason.COOLDOWN, cooldownBlocked.rejectionReason)

        val overheatBlocked = SuitWeaponController.evaluateActivation(
            currentState = initial.copy(heat = spec.maxHeat - 5.0),
            bakedSpec = spec,
            fuelCost = rail.weaponFuelCost,
            heatGain = rail.weaponHeatGain,
            cooldownMs = rail.weaponCooldownMs,
            lastUsedMs = null,
            nowMs = 10_000L
        )
        assertFalse(overheatBlocked.allowed)
        assertEquals(WeaponRejectionReason.OVERHEATED, overheatBlocked.rejectionReason)

        val fuelBlocked = SuitWeaponController.evaluateActivation(
            currentState = initial.copy(fuel = rail.weaponFuelCost - 1),
            bakedSpec = spec,
            fuelCost = rail.weaponFuelCost,
            heatGain = rail.weaponHeatGain,
            cooldownMs = rail.weaponCooldownMs,
            lastUsedMs = null,
            nowMs = 10_000L
        )
        assertFalse(fuelBlocked.allowed)
        assertEquals(WeaponRejectionReason.INSUFFICIENT_FUEL, fuelBlocked.rejectionReason)
    }

    @Test
    fun `suit command registers 3-tier core, part, ops suit, and suitdev suit trees cleanly`() {
        val dispatcher = CommandDispatcher<CommandSourceStack>()
        prd.minecraft.suit.core.command.SuitCommandRegistry.beginRegistration()
        SuitCommand.register(dispatcher)
        prd.minecraft.suit.core.command.SuitCommandRegistry.flushRoots(dispatcher, prodMode = false)

        val suitNode = dispatcher.root.getChild("suit")
        assertNotNull(suitNode)
        assertNotNull(suitNode.getChild("core"))
        assertNotNull(suitNode.getChild("core").getChild("buy"))
        assertNotNull(suitNode.getChild("core").getChild("list"))
        assertNotNull(suitNode.getChild("part"))
        assertNotNull(suitNode.getChild("part").getChild("list"))
        // Legacy duplicates removed from player /suit root
        assertNull(suitNode.getChild("armory"))
        assertNull(suitNode.getChild("fire"))
        assertNull(suitNode.getChild("tactical"))
        assertNull(suitNode.getChild("impulse"))
        assertNull(suitNode.getChild("admin"))
        assertNull(suitNode.getChild("config"))

        val opsSuit = dispatcher.root.getChild("ops").getChild("suit")
        assertNotNull(opsSuit)
        assertNotNull(opsSuit.getChild("armory").getChild("give"))
        assertNotNull(opsSuit.getChild("core"))
        assertNotNull(opsSuit.getChild("part").getChild("reload"))
        assertNotNull(opsSuit.getChild("part").getChild("export"))
        assertNotNull(opsSuit.getChild("part").getChild("import"))
        assertNotNull(opsSuit.getChild("stale").getChild("split")) // Armory partial split preserved (INV-CNC-005)
        assertNull(opsSuit.getChild("stale").getChild("list")) // Unified under /ops stale
        assertNull(opsSuit.getChild("stale").getChild("resolve")) // Unified under /ops stale

        val devSuit = dispatcher.root.getChild("suitdev").getChild("suit")
        assertNotNull(devSuit)
        assertNotNull(devSuit.getChild("armory"))
        assertNotNull(devSuit.getChild("fire"))
        assertNotNull(devSuit.getChild("tactical"))
        assertNotNull(devSuit.getChild("impulse"))
    }
}
