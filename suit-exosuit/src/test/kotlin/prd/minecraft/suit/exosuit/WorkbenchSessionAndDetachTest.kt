package prd.minecraft.suit.exosuit

import net.minecraft.SharedConstants
import net.minecraft.server.Bootstrap
import net.minecraft.world.entity.EquipmentSlot
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.Items
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import prd.minecraft.suit.config.DynamicParameterRegistry
import java.lang.classfile.AnnotationValue
import java.lang.classfile.Attributes
import java.lang.classfile.ClassFile
import java.util.UUID

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class WorkbenchSessionAndDetachTest {

    @BeforeAll
    fun bootstrapMinecraft() {
        SharedConstants.tryDetectVersion()
        Bootstrap.bootStrap()
        SuitPartRegistry.resetToDefaults()
        DynamicParameterRegistry.resetToDefaults()
    }

    @Test
    fun `INV-PART-CONSERVATION WorkbenchDetachAccounting operates purely without GUI or session`() {
        val era = SuitPartRegistry.findPart(SuitPartCatalog.ARMOR_ERA_CASSETTE_ID)!! // DESTROY_ON_REMOVE
        val vintageRail = SuitPartRegistry.findPart(SuitPartCatalog.MUZZLE_ETC_RAIL_ID)!!
            .copy(revision = 5, weaponDamage = 15.5f)
        val prop = SuitPartRegistry.findPart(SuitPartCatalog.PROP_REAPER_IMPULSE_ID)!!
        val frame = SuitPartRegistry.findPart(SuitPartCatalog.FRAME_STANDARD_ID)!!
        val blink = SuitPartRegistry.findPart(SuitPartCatalog.TACTICAL_PHASE_BLINK_ID)!!

        val result = WorkbenchDetachAccounting.compute(
            originalParts = listOf(era, prop, frame, vintageRail, blink),
            retainedOriginalParts = listOf(prop, frame),
            originalArmorSlots = setOf(EquipmentSlot.HEAD, EquipmentSlot.CHEST, EquipmentSlot.FEET),
            retainedOriginalArmorSlots = setOf(EquipmentSlot.CHEST)
        )

        assertEquals(listOf(SuitPartCatalog.ARMOR_ERA_CASSETTE_ID), result.destroyedPartIds)
        assertEquals(listOf(vintageRail, blink), result.recoveredParts)
        assertEquals(15.5f, result.recoveredParts.first().weaponDamage, 1e-6f)
        assertEquals(setOf(EquipmentSlot.HEAD, EquipmentSlot.FEET), result.recoveredArmorSlots)
    }

    @Test
    fun `REQ-HARD-03 WorkbenchEscrow blocks onGuiRemoved drain during COMMITTING and enforces idempotent state transitions`() {
        val coreDef = SuitPartRegistry.findCore(SuitPartCatalog.CORE_STANDARD_MK1_ID)!!
        val armorDef = SuitPartRegistry.findPart(SuitPartCatalog.ARMOR_STF_NANOMESH_ID)!!

        // Scenario 1: GUI closes while COMMITTING -> DB succeeds -> zero escrow returned
        val commitSession = ArmoryWorkbenchSession()
        assertTrue(commitSession.insertPhysicalCoreData(PhysicalSuitCoreData(UUID.randomUUID(), coreDef)) is WorkbenchInsertResult.Accepted)
        assertTrue(commitSession.insertPartDefinition(armorDef) is WorkbenchInsertResult.Accepted)

        val commitId = UUID.randomUUID()
        assertTrue(commitSession.beginCommit(commitId))
        assertEquals(WorkbenchSessionState.COMMITTING, commitSession.state)
        assertFalse(commitSession.beginCommit(UUID.randomUUID()), "Double commit must be rejected")

        // Closing GUI while COMMITTING must return EMPTY and remember guiClosedDuringCommit
        assertTrue(commitSession.onGuiRemovedDetailed().isEmpty, "Must NOT drain escrow while DB commit is in-flight")
        assertTrue(commitSession.guiClosedDuringCommit)
        assertTrue(commitSession.drainAllEscrowedItems().isEmpty(), "drainAllEscrowedItems must refuse while COMMITTING")

        // DB confirms commit -> escrow purged forever
        commitSession.markCommitted()
        assertEquals(WorkbenchSessionState.COMMITTED, commitSession.state)
        assertTrue(commitSession.onGuiRemovedDetailed().isEmpty)
        assertTrue(commitSession.rollbackCommitAndDrainDetailed().isEmpty)

        // Scenario 2: GUI closes while COMMITTING -> DB rolls back -> escrow drained exactly ONCE
        val rollbackSession = ArmoryWorkbenchSession()
        assertTrue(rollbackSession.insertPhysicalCoreData(PhysicalSuitCoreData(UUID.randomUUID(), coreDef)) is WorkbenchInsertResult.Accepted)
        assertTrue(rollbackSession.insertPartDefinition(armorDef) is WorkbenchInsertResult.Accepted)
        assertTrue(rollbackSession.beginCommit(UUID.randomUUID()))
        assertTrue(rollbackSession.onGuiRemovedDetailed().isEmpty)
        assertFalse(rollbackSession.rollbackCommitToEditing(), "Cannot resume editing after GUI closed")

        val firstDrain = rollbackSession.rollbackCommitAndDrainDetailed()
        assertEquals(2, firstDrain.entries.size, "Both core and part must be returned once after confirmed rollback")
        assertEquals(WorkbenchSessionState.ABORTED, rollbackSession.state)
        assertTrue(rollbackSession.rollbackCommitAndDrainDetailed().isEmpty, "Second drain must be idempotent empty")

        // Scenario 3: Normal EDITING close returns items once and blocks further edits
        val editCancelSession = ArmoryWorkbenchSession()
        assertTrue(editCancelSession.insertPhysicalCoreData(PhysicalSuitCoreData(UUID.randomUUID(), coreDef)) is WorkbenchInsertResult.Accepted)
        assertEquals(1, editCancelSession.onGuiRemovedDetailed().entries.size)
        assertEquals(WorkbenchSessionState.ABORTED, editCancelSession.state)
        assertTrue(editCancelSession.onGuiRemovedDetailed().isEmpty)
        assertTrue(editCancelSession.insertPartDefinition(armorDef) is WorkbenchInsertResult.Rejected)
    }

    @Test
    fun `REQ-HARD-08 data-driven 4-slot and 6-slot tactical cores align across composer, slot limits, and combat HUD`() {
        // Out-of-bounds slot counts above SuitSlotLimits must fail fast
        assertThrows(IllegalArgumentException::class.java) {
            SuitPartDefinition(
                partId = "core_invalid_tac",
                slot = SuitPartSlot.CORE,
                displayName = "초과 전술 코어",
                tacticalSlotCount = SuitSlotLimits.MAX_TACTICAL_SLOTS + 1
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            SuitPartDefinition(
                partId = "core_invalid_sw",
                slot = SuitPartSlot.CORE,
                displayName = "초과 SW 코어",
                softwareSlotCount = SuitSlotLimits.MAX_SOFTWARE_SLOTS + 1
            )
        }

        // Data-driven 4-tactical-slot core works end-to-end without code edits
        val core4Tac = SuitPartDefinition(
            partId = "core_tactical_quad",
            slot = SuitPartSlot.CORE,
            displayName = "4슬롯 전술 코어",
            tacticalSlotCount = 4,
            softwareSlotCount = 2
        )
        val tacticals4 = listOf(
            SuitPartRegistry.findPart(SuitPartCatalog.TACTICAL_PHASE_BLINK_ID)!!,
            SuitPartRegistry.findPart(SuitPartCatalog.TACTICAL_NANO_COATING_ID)!!,
            SuitPartRegistry.findPart(SuitPartCatalog.TACTICAL_CORROSIVE_SHELL_ID)!!,
            SuitPartRegistry.findPart(SuitPartCatalog.TACTICAL_THERMAL_FEEDBACK_ID)!!
        )
        val assembled4 = SuitAssemblyComposer.composeFromDefinitions(
            core = core4Tac,
            armor = SuitPartRegistry.findPart(SuitPartCatalog.ARMOR_STF_NANOMESH_ID)!!,
            propulsion = SuitPartRegistry.findPart(SuitPartCatalog.PROP_REAPER_IMPULSE_ID)!!,
            frame = SuitPartRegistry.findPart(SuitPartCatalog.FRAME_STANDARD_ID)!!,
            muzzle = SuitPartRegistry.findPart(SuitPartCatalog.MUZZLE_ETC_RAIL_ID)!!,
            tacticals = tacticals4
        )
        assertEquals(4, assembled4.loadout.tacticalSlotCapacity)
        assertEquals(4, assembled4.loadout.tacticalPartIds.size)

        val carrier4 = SuitCarrierData(
            identity = SuitCarrierIdentity(UUID.randomUUID(), assembled4.modelId, 1, assembled4.displayName),
            bakedSpec = assembled4.bakedSpec,
            runtimeState = SuitFlightState.initial(assembled4.bakedSpec, 0L),
            loadout = assembled4.loadout
        )
        val actions4 = SuitCombatModeController.resolveAllActions(carrier4)
        assertEquals(9, actions4.size)
        assertEquals(CombatHotbarAction.FireMuzzle(0), actions4[0])
        assertEquals(CombatHotbarAction.ActivateTactical(1), actions4[1])
        assertEquals(CombatHotbarAction.ActivateTactical(2), actions4[2])
        assertEquals(CombatHotbarAction.ActivateTactical(3), actions4[3])
        assertEquals(CombatHotbarAction.ActivateTactical(4), actions4[4])
        assertEquals(CombatHotbarAction.EmptySlot, actions4[5])
        assertEquals(CombatHotbarAction.EmptySlot, actions4[6])
        assertEquals(CombatHotbarAction.EmptySlot, actions4[7])
        assertEquals(CombatHotbarAction.UnequipOrDock, actions4[8])

        // Maximum 8-slot active core maps hotbar 0..7 cleanly and keeps slot 8 fixed to UnequipOrDock
        val core8Active = core4Tac.copy(
            partId = "core_active_octo",
            tacticalSlotCount = 7,
            activeSlotCount = SuitSlotLimits.MAX_ACTIVE_SLOTS
        )
        val tacticals7 = (1..7).map { i ->
            SuitPartDefinition(
                partId = "tac_custom_$i",
                slot = SuitPartSlot.TACTICAL,
                displayName = "커스텀 전술 #$i",
                behaviorKey = SuitWeaponController.BEHAVIOR_NANO_COATING
            )
        }
        val assembled8 = SuitAssemblyComposer.composeFromDefinitions(
            core = core8Active,
            armor = SuitPartRegistry.findPart(SuitPartCatalog.ARMOR_STF_NANOMESH_ID)!!,
            propulsion = SuitPartRegistry.findPart(SuitPartCatalog.PROP_REAPER_IMPULSE_ID)!!,
            frame = SuitPartRegistry.findPart(SuitPartCatalog.FRAME_STANDARD_ID)!!,
            muzzle = SuitPartRegistry.findPart(SuitPartCatalog.MUZZLE_ETC_RAIL_ID)!!,
            tacticals = tacticals7
        )
        val carrier8 = carrier4.copy(loadout = assembled8.loadout)
        val actions8 = SuitCombatModeController.resolveAllActions(carrier8)
        assertEquals(CombatHotbarAction.FireMuzzle(0), actions8[0])
        for (slot in 1..7) {
            assertEquals(CombatHotbarAction.ActivateTactical(slot), actions8[slot])
        }
        assertEquals(CombatHotbarAction.UnequipOrDock, actions8[8])
    }

    @Test
    fun `REQ-ALIGN-02 SuitDefenseMitigation and SuitBehaviorRegistry enforce armor mitigation, acoustic bypass, recoil, and utility separation`() {
        val heavy = SuitAssemblyComposer.composePreset(SuitPartCatalog.PRESET_HEAVY)
        // Spaced Hull: ballistic 0.45, explosion 0.60; Gyro Damper: recoil 0.85
        assertEquals(5.5f, SuitDefenseMitigation.applyBallisticMitigation(10.0f, heavy.loadout, bypassArmor = false), 1e-4f)
        assertEquals(10.0f, SuitDefenseMitigation.applyBallisticMitigation(10.0f, heavy.loadout, bypassArmor = true), 1e-4f)
        assertEquals(4.0f, SuitDefenseMitigation.applyExplosionMitigation(10.0f, heavy.loadout), 1e-4f)
        assertEquals(0.15, SuitDefenseMitigation.computeRecoilVelocityScale(1.0, heavy.loadout), 1e-6)

        // Combat muzzles are classified offensive; non-offensive utility tools are safezone-friendly (ADR-012)
        val rail = SuitPartRegistry.findPart(SuitPartCatalog.MUZZLE_ETC_RAIL_ID)!!
        assertTrue(SuitBehaviorRegistry.isOffensivePart(rail))
        assertTrue(SuitBehaviorRegistry.isRegisteredBehavior(rail.behaviorKey))

        val utilityTool = SuitPartDefinition(
            partId = "muzzle_utility_scanner",
            slot = SuitPartSlot.MUZZLE,
            displayName = "비전투 광맥 스캐너",
            behaviorKey = "PASSIVE_COOLING",
            weaponOffensive = false,
            weaponDamage = 0.0f
        )
        assertFalse(SuitBehaviorRegistry.isOffensivePart(utilityTool))
        assertFalse(SuitBehaviorRegistry.isRegisteredBehavior("TYPO_NON_EXISTENT_BEHAVIOR"))

        // V6 default dynamic parameter safety gates
        val defaults = DynamicParameterRegistry.snapshot()
        assertFalse(defaults.legacyDirectBuyEnabled)
        assertFalse(defaults.booleanOr("mothership.safezone.protect_blocks", false))
    }

    @Test
    fun `REQ-HARD-04 ArmoryDeliveryPayload preserves tuned carrier, cipher, physical core, vintage part, and armor SNBT across JSON`() {
        val assembly = SuitAssemblyComposer.composePreset(SuitPartCatalog.PRESET_MOBILITY)
        val suitUuid = UUID.randomUUID()
        val coreUuid = UUID.randomUUID()
        val encUuid = UUID.randomUUID()
        val cipher = SuitCipherSlot(encryptionUuid = encUuid, encryptionStrength = 100L, decryptionProgress = 35L)
        val coreDef = SuitPartRegistry.findCore(SuitPartCatalog.CORE_STANDARD_MK1_ID)!!
        val vintagePart = SuitPartRegistry.findPart(SuitPartCatalog.MUZZLE_ETC_RAIL_ID)!!.copy(revision = 9, weaponDamage = 18.0f)

        val payload = ArmoryDeliveryPayload(
            items = listOf(
                ArmoryDeliveryItemEntry.TunedSuitCarrier(
                    suitUuid = suitUuid,
                    modelId = assembly.modelId,
                    displayName = assembly.displayName,
                    projectionItemId = assembly.projectionItemId,
                    tintRgb = assembly.tintRgb,
                    bakedSpec = assembly.bakedSpec,
                    loadout = assembly.loadout,
                    armorSnapshot = SuitArmorSnapshot(headSnbt = "{id:\"minecraft:diamond_helmet\",count:1}"),
                    deploymentMode = assembly.deploymentMode,
                    sealed = assembly.sealed,
                    tuningCount = 3,
                    cipher = cipher
                ),
                ArmoryDeliveryItemEntry.PhysicalCore(coreUuid, coreDef),
                ArmoryDeliveryItemEntry.PhysicalPart(vintagePart, 2),
                ArmoryDeliveryItemEntry.RawItemSnbt("{id:\"minecraft:netherite_boots\",count:1}", "탈착 갑옷(부츠)")
            )
        )

        val decoded = ArmoryDeliveryPayload.fromJson(payload.toJson())
        assertNotNull(decoded)
        assertEquals(4, decoded!!.items.size)
        val carrierEntry = decoded.items[0] as ArmoryDeliveryItemEntry.TunedSuitCarrier
        assertEquals(suitUuid, carrierEntry.suitUuid)
        assertEquals(3, carrierEntry.tuningCount)
        assertEquals(cipher, carrierEntry.cipher)
        val coreEntry = decoded.items[1] as ArmoryDeliveryItemEntry.PhysicalCore
        assertEquals(coreUuid, coreEntry.coreUuid)
        val partEntry = decoded.items[2] as ArmoryDeliveryItemEntry.PhysicalPart
        assertEquals(9, partEntry.definition.revision)
        assertEquals(18.0f, partEntry.definition.weaponDamage, 1e-6f)
        assertEquals(2, partEntry.count)
    }

    @Test
    fun `INV-CIPHER-KEY workbench rejects encrypted suit re-tuning without matching cipher key and accepts with active key`() {
        val assembly = SuitAssemblyComposer.composePreset(SuitPartCatalog.PRESET_MOBILITY)
        val keyUuid = UUID.randomUUID()
        val wrongKeyUuid = UUID.randomUUID()
        val encryptedCarrier = SuitCarrierData(
            identity = SuitCarrierIdentity(UUID.randomUUID(), assembly.modelId, 1, assembly.displayName),
            bakedSpec = assembly.bakedSpec,
            runtimeState = SuitFlightState.initial(assembly.bakedSpec, 0L),
            cipher = SuitCipherSlot(encryptionUuid = keyUuid, encryptionStrength = 100L, decryptionProgress = 0L),
            loadout = assembly.loadout,
            sealed = false,
            tuningCount = 0
        )

        val blockedSession = ArmoryWorkbenchSession()
        val noKeyRes = blockedSession.insertExistingCarrierData(encryptedCarrier, heldKeyUuids = emptySet())
        assertTrue(noKeyRes is WorkbenchInsertResult.Rejected, "Encrypted suit must be rejected without key")
        assertFalse(blockedSession.isEditingExistingSuit())

        val wrongKeyRes = blockedSession.insertExistingCarrierData(encryptedCarrier, heldKeyUuids = setOf(wrongKeyUuid))
        assertTrue(wrongKeyRes is WorkbenchInsertResult.Rejected, "Encrypted suit must be rejected with wrong key")
        assertFalse(blockedSession.isEditingExistingSuit())

        val authorizedSession = ArmoryWorkbenchSession()
        val okRes = authorizedSession.insertExistingCarrierData(encryptedCarrier, heldKeyUuids = setOf(keyUuid))
        assertTrue(okRes is WorkbenchInsertResult.Accepted, "Encrypted suit must be accepted when holding active key")
        assertTrue(authorizedSession.isEditingExistingSuit())
    }

    @Test
    fun `INV-CORE-ONCE INV-CIPHER-KEY SuitDefenseMitigation rejects mitigation for duplicate or cipher-locked carriers`() {
        val heavy = SuitAssemblyComposer.composePreset(SuitPartCatalog.PRESET_HEAVY)
        val keyUuid = UUID.randomUUID()
        val encryptedCarrier = SuitCarrierData(
            identity = SuitCarrierIdentity(UUID.randomUUID(), heavy.modelId, 1, heavy.displayName),
            bakedSpec = heavy.bakedSpec,
            runtimeState = SuitFlightState.initial(heavy.bakedSpec, 0L),
            cipher = SuitCipherSlot(encryptionUuid = keyUuid, encryptionStrength = 100L, decryptionProgress = 0L),
            loadout = heavy.loadout
        )

        // Unauthorized duplicate wearer receives zero mitigation
        assertNull(
            SuitDefenseMitigation.resolveMitigationLoadout(
                carrier = encryptedCarrier,
                isAuthorizedWearer = false,
                heldKeyUuids = setOf(keyUuid)
            )
        )
        // Authorized wearer without cipher key receives zero mitigation
        assertNull(
            SuitDefenseMitigation.resolveMitigationLoadout(
                carrier = encryptedCarrier,
                isAuthorizedWearer = true,
                heldKeyUuids = emptySet()
            )
        )
        // Authorized wearer holding matching cipher key receives full loadout mitigation
        val resolved = SuitDefenseMitigation.resolveMitigationLoadout(
            carrier = encryptedCarrier,
            isAuthorizedWearer = true,
            heldKeyUuids = setOf(keyUuid)
        )
        assertNotNull(resolved)
        assertEquals(5.5f, SuitDefenseMitigation.applyBallisticMitigation(10.0f, resolved), 1e-4f)
    }

    @Test
    fun `INV-THR-002 ServerGamePacketListenerCombatMixin injects strictly after ensureRunningOnSameThread on all 4 packet handlers`() {
        val classBytes = javaClass.classLoader
            .getResourceAsStream("prd/minecraft/suit/exosuit/mixin/ServerGamePacketListenerCombatMixin.class")
            ?.use { it.readAllBytes() }
        assertNotNull(classBytes, "Compiled ServerGamePacketListenerCombatMixin.class must exist on test classpath")

        val model = ClassFile.of().parse(classBytes!!)
        val expectedHandlers = setOf(
            "suitOnPlayerAction",
            "suitOnUseItem",
            "suitOnUseItemOn",
            "suitOnContainerClick"
        )
        val verifiedHandlers = mutableSetOf<String>()

        for (method in model.methods()) {
            val name = method.methodName().stringValue()
            if (name !in expectedHandlers) continue
            val allAnns = buildList {
                method.findAttribute(Attributes.runtimeVisibleAnnotations()).ifPresent { addAll(it.annotations()) }
                method.findAttribute(Attributes.runtimeInvisibleAnnotations()).ifPresent { addAll(it.annotations()) }
            }
            val injectAnn = allAnns.firstOrNull {
                it.className().stringValue() == "Lorg/spongepowered/asm/mixin/injection/Inject;"
            }
            assertNotNull(injectAnn, "$name must be annotated with @Inject")

            val atArray = injectAnn!!.elements()
                .first { it.name().stringValue() == "at" }
                .value() as AnnotationValue.OfArray
            assertTrue(atArray.values().isNotEmpty())
            for (el in atArray.values()) {
                val atAnn = (el as AnnotationValue.OfAnnotation).annotation()
                val elements = atAnn.elements().associate { it.name().stringValue() to it.value() }
                val atValue = (elements["value"] as AnnotationValue.OfString).stringValue()
                val target = (elements["target"] as? AnnotationValue.OfString)?.stringValue() ?: ""
                val shift = (elements["shift"] as? AnnotationValue.OfEnum)?.constantName()?.stringValue() ?: "NONE"

                assertEquals("INVOKE", atValue, "$name must NOT inject at HEAD (Netty I/O thread)")
                assertTrue(
                    target.contains("PacketUtils;ensureRunningOnSameThread"),
                    "$name must target PacketUtils.ensureRunningOnSameThread, got: $target"
                )
                assertEquals("AFTER", shift, "$name must inject AFTER ensureRunningOnSameThread")
            }
            verifiedHandlers += name
        }

        assertEquals(expectedHandlers, verifiedHandlers)
    }
}
