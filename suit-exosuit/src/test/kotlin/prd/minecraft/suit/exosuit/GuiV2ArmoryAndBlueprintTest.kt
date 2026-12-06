package prd.minecraft.suit.exosuit

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.util.UUID

class GuiV2ArmoryAndBlueprintTest {

    @BeforeEach
    fun resetRegistry() {
        SuitPartRegistry.resetToDefaults()
        SuitWeaponController.clearAllState()
    }

    @Test
    fun `unarmed 0-weapon suit and multi-weapon suit respect role-based hardpoint limits and sparse hotbar positions`() {
        val core = SuitPartRegistry.findPart(SuitPartCatalog.CORE_CRYO_ENDOTHERMIC_ID)!! // active=5, sw=6
        val armorSpaced = SuitPartRegistry.findPart(SuitPartCatalog.ARMOR_SPACED_HULL_ID)!! // mod=+1
        val prop = SuitPartRegistry.findPart(SuitPartCatalog.PROP_REAPER_IMPULSE_ID)!!
        val frameGyro = SuitPartRegistry.findPart(SuitPartCatalog.FRAME_GYRO_DAMPER_ID)!! // base=2 -> total 3 weapons
        val rail = SuitPartRegistry.findPart(SuitPartCatalog.MUZZLE_ETC_RAIL_ID)!!
        val rotary = SuitPartRegistry.findPart(SuitPartCatalog.MUZZLE_ROTARY_VENTURI_ID)!!
        val blink = SuitPartRegistry.findPart(SuitPartCatalog.TACTICAL_PHASE_BLINK_ID)!!

        // 1. Unarmed (0-weapon) assembly succeeds with only 4 mandatory structural parts
        val unarmedSession = ArmoryWorkbenchSession()
        assertTrue(unarmedSession.insertPhysicalCoreData(PhysicalSuitCoreData(UUID.randomUUID(), core)) is WorkbenchInsertResult.Accepted)
        assertTrue(unarmedSession.insertPartDefinition(armorSpaced) is WorkbenchInsertResult.Accepted)
        assertTrue(unarmedSession.insertPartDefinition(prop) is WorkbenchInsertResult.Accepted)
        assertTrue(unarmedSession.insertPartDefinition(frameGyro) is WorkbenchInsertResult.Accepted)
        assertTrue(unarmedSession.insertPartDefinition(blink, preferredActiveSlot = 4) is WorkbenchInsertResult.Accepted)

        val unarmedPlan = unarmedSession.buildCommitPlan(500L).getOrThrow()
        assertNull(unarmedPlan.assembly.loadout.muzzlePartId)
        assertEquals(0, unarmedPlan.assembly.loadout.equippedWeaponCount())
        assertEquals(mapOf(4 to blink.partId), unarmedPlan.assembly.loadout.activeSlots)
        assertEquals(3, unarmedPlan.assembly.loadout.maxWeapons)

        val unarmedCarrier = SuitCarrierData(
            identity = SuitCarrierIdentity(UUID.randomUUID(), unarmedPlan.assembly.modelId, 1, unarmedPlan.assembly.displayName),
            bakedSpec = unarmedPlan.assembly.bakedSpec,
            runtimeState = SuitFlightState.initial(unarmedPlan.assembly.bakedSpec, 0L),
            loadout = unarmedPlan.assembly.loadout
        )
        val unarmedActions = SuitCombatModeController.resolveAllActions(unarmedCarrier)
        assertEquals(CombatHotbarAction.EmptySlot, unarmedActions[0])
        assertEquals(CombatHotbarAction.ActivateTactical(4), unarmedActions[4])
        assertEquals(CombatHotbarAction.UnequipOrDock, unarmedActions[8])

        // 2. Multi-weapon (including duplicate MUZZLE partId with different revision!) up to maxWeapons=3
        val railRev2 = rail.copy(revision = 2, weaponDamage = rail.weaponDamage + 2.0f)
        val multiSession = ArmoryWorkbenchSession()
        assertTrue(multiSession.insertPhysicalCoreData(PhysicalSuitCoreData(UUID.randomUUID(), core)) is WorkbenchInsertResult.Accepted)
        assertTrue(multiSession.insertPartDefinition(armorSpaced) is WorkbenchInsertResult.Accepted)
        assertTrue(multiSession.insertPartDefinition(prop) is WorkbenchInsertResult.Accepted)
        assertTrue(multiSession.insertPartDefinition(frameGyro) is WorkbenchInsertResult.Accepted)
        assertTrue(multiSession.insertPartDefinition(rail, preferredActiveSlot = 0) is WorkbenchInsertResult.Accepted)
        assertTrue(multiSession.insertPartDefinition(railRev2, preferredActiveSlot = 2) is WorkbenchInsertResult.Accepted)
        assertTrue(multiSession.insertPartDefinition(rotary, preferredActiveSlot = 3) is WorkbenchInsertResult.Accepted)
        // 4th weapon must be rejected by maxWeapons = 3
        assertTrue(multiSession.insertPartDefinition(rotary, preferredActiveSlot = 4) is WorkbenchInsertResult.Rejected)
        // Duplicate tactical still rejected
        assertTrue(multiSession.insertPartDefinition(blink, preferredActiveSlot = 4) is WorkbenchInsertResult.Accepted)
        assertTrue(multiSession.insertPartDefinition(blink, preferredActiveSlot = 1) is WorkbenchInsertResult.Rejected)

        // Swap hotbar slots 2 <-> 1
        assertTrue(multiSession.swapActiveSlots(2, 1))
        val multiPlan = multiSession.buildCommitPlan(500L).getOrThrow()
        val loadout = multiPlan.assembly.loadout
        assertEquals(3, loadout.equippedWeaponCount())
        assertEquals(rail.revision, loadout.resolveActiveSlotPart(0)?.revision)
        assertEquals(railRev2.revision, loadout.resolveActiveSlotPart(1)?.revision)
        assertEquals(rotary.partId, loadout.resolveActiveSlotPart(3)?.partId)
        assertEquals(blink.partId, loadout.resolveActiveSlotPart(4)?.partId)

        // JSON round-trip preserves both revisions of the duplicate MUZZLE partId (INV-SPEC-IMMUTABLE)
        val roundTripped = requireNotNull(SuitPartLoadout.fromJson(loadout.toJson()))
        assertEquals(1, roundTripped.resolveActiveSlotPart(0)?.revision)
        assertEquals(2, roundTripped.resolveActiveSlotPart(1)?.revision)
        assertEquals(railRev2.weaponDamage, roundTripped.resolveActiveSlotPart(1)?.weaponDamage)
        // installedFunctionalParts preserves BOTH duplicate MUZZLE copies for death salvage & detach accounting
        assertEquals(2, roundTripped.installedFunctionalParts().count { it.partId == rail.partId })
    }

    @Test
    fun `shared cooldown applies to identical MUZZLE partIds while distinct MUZZLE partIds track independently`() {
        val pilot = UUID.randomUUID()
        val rail = SuitPartRegistry.findPart(SuitPartCatalog.MUZZLE_ETC_RAIL_ID)!!
        val rotary = SuitPartRegistry.findPart(SuitPartCatalog.MUZZLE_ROTARY_VENTURI_ID)!!

        SuitWeaponController.recordMuzzleFireMs(pilot, rail.partId, 1_000L)
        assertEquals(1_000L, SuitWeaponController.getLastMuzzleFireMs(pilot, rail.partId))
        assertNull(SuitWeaponController.getLastMuzzleFireMs(pilot, rotary.partId))

        val spec = SuitBakedSpec.STANDARD_MK1
        val state = SuitFlightState.initial(spec, 1_100L)
        val railBlocked = SuitWeaponController.evaluateActivation(
            currentState = state,
            bakedSpec = spec,
            fuelCost = rail.weaponFuelCost,
            heatGain = rail.weaponHeatGain,
            cooldownMs = 1_000L,
            lastUsedMs = SuitWeaponController.getLastMuzzleFireMs(pilot, rail.partId),
            nowMs = 1_100L,
            cooldownNowMs = 1_100L
        )
        assertFalse(railBlocked.allowed, "Second mounted copy of same MUZZLE partId must share cooldown")
        assertEquals(WeaponRejectionReason.COOLDOWN, railBlocked.rejectionReason)

        val rotaryAllowed = SuitWeaponController.evaluateActivation(
            currentState = state,
            bakedSpec = spec,
            fuelCost = rotary.weaponFuelCost,
            heatGain = rotary.weaponHeatGain,
            cooldownMs = 1_000L,
            lastUsedMs = SuitWeaponController.getLastMuzzleFireMs(pilot, rotary.partId),
            nowMs = 1_100L,
            cooldownNowMs = 1_100L
        )
        assertTrue(rotaryAllowed.allowed, "Distinct MUZZLE partId must have independent cooldown")
    }

    @Test
    fun `INV-SPEC-IMMUTABLE legacy loadout JSON without active_slots transparently migrates to slot 0 muzzle + tacticals`() {
        val legacyJson = """
            {
              "core_part_id": "core_standard_mk1",
              "armor_part_id": "armor_stf_nanomesh",
              "propulsion_part_id": "prop_reaper_impulse",
              "frame_part_id": "frame_standard",
              "muzzle_part_id": "muzzle_etc_rail",
              "tactical_part_ids": ["tactical_phase_blink", "tactical_nano_coating"],
              "software_part_ids": ["software_thermal_governor"],
              "tactical_slot_capacity": 2,
              "software_slot_capacity": 1,
              "scale_modifier": 1.0,
              "ballistic_mitigation": 0.35,
              "explosion_mitigation": 0.10,
              "recoil_reduction": 0.20
            }
        """.trimIndent()

        val parsed = requireNotNull(SuitPartLoadout.fromJson(legacyJson))
        assertEquals(3, parsed.activeSlotCapacity, "Legacy tactical_slot_count=2 must map to activeSlotCapacity=3 (1 muzzle + 2 tactical)")
        assertEquals(
            mapOf(
                0 to "muzzle_etc_rail",
                1 to "tactical_phase_blink",
                2 to "tactical_nano_coating"
            ),
            parsed.activeSlots
        )
    }

    @Test
    fun `INV-PART-CONSERVATION sub-GUI switch suppresses normal close refund but forceSettle always drains on death or disconnect`() {
        val session = ArmoryWorkbenchSession()
        val core = SuitPartRegistry.findPart(SuitPartCatalog.CORE_STANDARD_MK1_ID)!!
        val armor = SuitPartRegistry.findPart(SuitPartCatalog.ARMOR_STF_NANOMESH_ID)!!
        assertTrue(session.insertPhysicalCoreData(PhysicalSuitCoreData(UUID.randomUUID(), core)) is WorkbenchInsertResult.Accepted)
        assertTrue(session.insertPartDefinition(armor) is WorkbenchInsertResult.Accepted)

        // Switching to Software Bay / Blueprint / SignGui suppresses premature drain
        session.beginSubGuiSwitch()
        assertTrue(session.onGuiRemovedDetailed(forceSettle = false).isEmpty)
        assertEquals(WorkbenchSessionState.EDITING, session.state)

        // Death or disconnect during SignGui / sub-GUI switch ALWAYS settles via forceSettle=true
        val forced = session.onGuiRemovedDetailed(forceSettle = true)
        assertEquals(2, forced.entries.size)
        assertEquals(WorkbenchSessionState.ABORTED, session.state)
        assertTrue(session.onGuiRemovedDetailed(forceSettle = true).isEmpty, "Second drain must be idempotent empty")
    }

    @Test
    fun `SLB1 loadout blueprint codec round-trips payload and rejects tampered CRC32`() {
        val payload = SuitLoadoutBlueprintPayload(
            name = "성채 공성 MK-II",
            corePartId = SuitPartCatalog.CORE_CRYO_ENDOTHERMIC_ID,
            armorPartId = SuitPartCatalog.ARMOR_SPACED_HULL_ID,
            propulsionPartId = SuitPartCatalog.PROP_TVC_VECTOR_ID,
            framePartId = SuitPartCatalog.FRAME_GYRO_DAMPER_ID,
            activeSlots = mapOf(
                0 to SuitPartCatalog.MUZZLE_ETC_RAIL_ID,
                1 to SuitPartCatalog.MUZZLE_ETC_RAIL_ID,
                3 to SuitPartCatalog.TACTICAL_PHASE_BLINK_ID
            ),
            softwarePartIds = listOf(
                SuitPartCatalog.SOFTWARE_THERMAL_GOVERNOR_ID,
                SuitPartCatalog.SOFTWARE_BALLISTIC_COPILOT_ID
            )
        )
        val encoded = SuitLoadoutBlueprintCodec.encode(payload)
        assertTrue(encoded.startsWith(SuitLoadoutBlueprintCodec.PREFIX))
        val decoded = SuitLoadoutBlueprintCodec.decode(encoded)
        assertEquals(payload, decoded)

        // Tamper last char -> CRC32 must fail
        val tampered = encoded.dropLast(1) + if (encoded.last() == 'A') 'B' else 'A'
        assertThrows(IllegalArgumentException::class.java) {
            SuitLoadoutBlueprintCodec.decode(tampered)
        }
    }

    @Test
    fun `ArmorySoftwareGui 27-slot software bay enforces core cap and forbids duplicate chips`() {
        val highCapCore = SuitPartDefinition(
            partId = "core_sw_27",
            slot = SuitPartSlot.CORE,
            displayName = "27슬롯 테스트 코어",
            activeSlotCount = 4,
            softwareSlotCount = SuitSlotLimits.MAX_SOFTWARE_SLOTS
        )
        val session = ArmoryWorkbenchSession()
        assertTrue(session.insertPhysicalCoreData(PhysicalSuitCoreData(UUID.randomUUID(), highCapCore)) is WorkbenchInsertResult.Accepted)
        assertEquals(27, session.softwareCapacity())

        for (i in 1..27) {
            val chip = SuitPartDefinition(
                partId = "sw_chip_$i",
                slot = SuitPartSlot.SOFTWARE,
                displayName = "칩 #$i"
            )
            assertTrue(session.insertPartDefinition(chip) is WorkbenchInsertResult.Accepted)
        }
        assertEquals(27, session.softwareInstalledCount())
        // 28th chip rejected
        val overflowChip = SuitPartDefinition(partId = "sw_chip_28", slot = SuitPartSlot.SOFTWARE, displayName = "칩 #28")
        assertTrue(session.insertPartDefinition(overflowChip) is WorkbenchInsertResult.Rejected)

        // Duplicate chip rejected even with free slots
        val session2 = ArmoryWorkbenchSession()
        assertTrue(session2.insertPhysicalCoreData(PhysicalSuitCoreData(UUID.randomUUID(), highCapCore)) is WorkbenchInsertResult.Accepted)
        val dupChip = SuitPartDefinition(partId = "sw_dup", slot = SuitPartSlot.SOFTWARE, displayName = "중복 칩")
        assertTrue(session2.insertPartDefinition(dupChip) is WorkbenchInsertResult.Accepted)
        assertTrue(session2.insertPartDefinition(dupChip) is WorkbenchInsertResult.Rejected)
        assertNotNull(session2.exportCurrentBlueprintPayload("SW 테스트"))
    }

    @Test
    fun `SuitLoadoutBlueprintPayload fromJson rejects wrong JSON types with IllegalArgumentException and parses UUIDs strictly`() {
        assertThrows(IllegalArgumentException::class.java) {
            SuitLoadoutBlueprintPayload.fromJson("""{"name":{"nested":1}}""")
        }
        assertThrows(IllegalArgumentException::class.java) {
            SuitLoadoutBlueprintPayload.fromJson("""{"name":"ok","active_slots":["bad"]}""")
        }
        assertThrows(IllegalArgumentException::class.java) {
            SuitLoadoutBlueprintPayload.fromJson("""{"name":"ok","software":{"0":"sw_1"}}""")
        }
        assertThrows(IllegalArgumentException::class.java) {
            SuitLoadoutBlueprintPayload.fromJson("""{"name":"ok","core":123}""")
        }

        val validUuid = UUID.randomUUID()
        assertEquals(validUuid, SuitLoadoutBlueprintCodec.parseUuidOrNull("  $validUuid  "))
        assertNull(SuitLoadoutBlueprintCodec.parseUuidOrNull("not-a-uuid"))
        assertNull(SuitLoadoutBlueprintCodec.parseUuidOrNull("SLB1:abc"))
    }
}
