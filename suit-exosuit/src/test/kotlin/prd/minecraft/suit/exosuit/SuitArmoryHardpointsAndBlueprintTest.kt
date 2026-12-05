package prd.minecraft.suit.exosuit

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import prd.minecraft.suit.core.CoreModuleBootstrap
import prd.minecraft.suit.database.DatabaseConfig
import prd.minecraft.suit.database.DatabaseHandle
import prd.minecraft.suit.database.UserRepository
import java.sql.DriverManager
import java.util.UUID

class SuitArmoryHardpointsAndBlueprintTest {

    @BeforeEach
    fun resetRegistry() {
        SuitPartRegistry.resetToDefaults()
    }

    @Test
    fun `unarmed 0-muzzle suit assembles cleanly with only 4 core functional slots`() {
        val session = ArmoryWorkbenchSession()
        val core = SuitPartRegistry.findCore(SuitPartCatalog.CORE_STANDARD_MK1_ID)!!
        val armor = SuitPartRegistry.findPart(SuitPartCatalog.ARMOR_STF_NANOMESH_ID)!!
        val prop = SuitPartRegistry.findPart(SuitPartCatalog.PROP_TVC_VECTOR_ID)!!
        val frame = SuitPartRegistry.findPart(SuitPartCatalog.FRAME_STANDARD_ID)!!

        assertTrue(session.insertPhysicalCoreData(PhysicalSuitCoreData(UUID.randomUUID(), core)) is WorkbenchInsertResult.Accepted)
        assertTrue(session.insertPartDefinition(armor) is WorkbenchInsertResult.Accepted)
        assertTrue(session.insertPartDefinition(prop) is WorkbenchInsertResult.Accepted)
        assertTrue(session.insertPartDefinition(frame) is WorkbenchInsertResult.Accepted)

        val plan = session.buildCommitPlan(defaultTuningFeeCoins = 500L).getOrThrow()
        assertEquals(0, plan.assembly.loadout.muzzlePartIds.size)
        assertNull(plan.assembly.loadout.muzzlePartId)
        assertTrue(plan.assembly.loadout.hotbarSlots.isEmpty())

        val carrier = SuitCarrierData(
            identity = SuitCarrierIdentity(UUID.randomUUID(), plan.assembly.modelId, 1, plan.assembly.displayName),
            bakedSpec = plan.assembly.bakedSpec,
            runtimeState = SuitFlightState.initial(plan.assembly.bakedSpec, 0L),
            loadout = plan.assembly.loadout
        )
        val actions = SuitCombatModeController.resolveAllActions(carrier)
        for (i in 0..7) {
            assertEquals(CombatHotbarAction.EmptySlot, actions[i])
        }
        assertEquals(CombatHotbarAction.UnequipOrDock, actions[8])
    }

    @Test
    fun `frame governs multi-muzzle capacity, permits duplicate muzzles with distinct vintage revisions, and maps arbitrary hotbar slots`() {
        val core = SuitPartRegistry.findCore(SuitPartCatalog.CORE_NANO_MK61_ID)!!
        val armor = SuitPartRegistry.findPart(SuitPartCatalog.ARMOR_SPACED_HULL_ID)!!
        val prop = SuitPartRegistry.findPart(SuitPartCatalog.PROP_REAPER_IMPULSE_ID)!!
        val dualFrame = SuitPartRegistry.findPart(SuitPartCatalog.FRAME_GYRO_DAMPER_ID)!! // muzzleSlotCount = 2
        val singleFrame = SuitPartRegistry.findPart(SuitPartCatalog.FRAME_STANDARD_ID)!! // muzzleSlotCount = 1
        val rotaryRev1 = SuitPartRegistry.findPart(SuitPartCatalog.MUZZLE_ROTARY_VENTURI_ID)!!.copy(revision = 1, weaponDamage = 4.5f)
        val rotaryRev2 = rotaryRev1.copy(revision = 2, weaponDamage = 6.0f)
        val blink = SuitPartRegistry.findPart(SuitPartCatalog.TACTICAL_PHASE_BLINK_ID)!!

        val session = ArmoryWorkbenchSession()
        assertTrue(session.insertPhysicalCoreData(PhysicalSuitCoreData(UUID.randomUUID(), core)) is WorkbenchInsertResult.Accepted)
        assertTrue(session.insertPartDefinition(armor) is WorkbenchInsertResult.Accepted)
        assertTrue(session.insertPartDefinition(prop) is WorkbenchInsertResult.Accepted)
        assertTrue(session.insertPartDefinition(dualFrame) is WorkbenchInsertResult.Accepted)

        // Dual identical MUZZLEs mounted to slots 0 and 4, TACTICAL to slot 2
        assertTrue(session.insertPartDefinition(rotaryRev1, preferredHotbarIndex = 0) is WorkbenchInsertResult.Accepted)
        assertTrue(session.insertPartDefinition(rotaryRev2, preferredHotbarIndex = 4) is WorkbenchInsertResult.Accepted)
        // 3rd muzzle exceeds dualFrame capacity (2)
        assertTrue(session.insertPartDefinition(rotaryRev1) is WorkbenchInsertResult.Rejected)

        // Tactical duplicates are still forbidden
        assertTrue(session.insertPartDefinition(blink, preferredHotbarIndex = 2) is WorkbenchInsertResult.Accepted)
        assertTrue(session.insertPartDefinition(blink) is WorkbenchInsertResult.Rejected)

        // Swapping frame down to 1-hardpoint frame while 2 muzzles are mounted is rejected
        session.removeFunctionalPart(SuitPartSlot.FRAME)
        assertTrue(session.insertPartDefinition(singleFrame) is WorkbenchInsertResult.Rejected)
        assertTrue(session.insertPartDefinition(dualFrame) is WorkbenchInsertResult.Accepted)

        // Swap hotbar slots 2 <-> 6
        assertTrue(session.moveOrSwapHotbarSlot(2, 6))

        val plan = session.buildCommitPlan(defaultTuningFeeCoins = 500L).getOrThrow()
        val loadout = plan.assembly.loadout
        assertEquals(2, loadout.muzzleSlotCapacity)
        assertEquals(listOf(rotaryRev1.partId, rotaryRev2.partId), loadout.muzzlePartIds)
        assertEquals(mapOf(0 to rotaryRev1.partId, 4 to rotaryRev2.partId, 6 to blink.partId), loadout.hotbarSlots)

        // Per-slot vintage snapshots survive JSON round-trip (INV-SPEC-IMMUTABLE)
        val roundTripped = SuitPartLoadout.fromJson(loadout.toJson())!!
        assertEquals(1, roundTripped.resolveHotbarPart(0)?.revision)
        assertEquals(4.5f, roundTripped.resolveHotbarPart(0)?.weaponDamage)
        assertEquals(2, roundTripped.resolveHotbarPart(4)?.revision)
        assertEquals(6.0f, roundTripped.resolveHotbarPart(4)?.weaponDamage)
        assertEquals(blink.partId, roundTripped.resolveHotbarPart(6)?.partId)

        // Virtual combat hotbar reflects exact player placement
        val carrier = SuitCarrierData(
            identity = SuitCarrierIdentity(UUID.randomUUID(), plan.assembly.modelId, 1, plan.assembly.displayName),
            bakedSpec = plan.assembly.bakedSpec,
            runtimeState = SuitFlightState.initial(plan.assembly.bakedSpec, 0L),
            loadout = roundTripped
        )
        val actions = SuitCombatModeController.resolveAllActions(carrier)
        assertEquals(CombatHotbarAction.FireMuzzle(0), actions[0])
        assertEquals(CombatHotbarAction.EmptySlot, actions[1])
        assertEquals(CombatHotbarAction.FireMuzzle(4), actions[4])
        assertEquals(CombatHotbarAction.ActivateTactical(6), actions[6])
        assertEquals(CombatHotbarAction.UnequipOrDock, actions[8])

        // Death loot / installedFunctionalParts preserves BOTH duplicate muzzles
        val installedMuzzles = roundTripped.installedFunctionalParts().filter { it.slot == SuitPartSlot.MUZZLE }
        assertEquals(2, installedMuzzles.size)
        assertEquals(listOf(1, 2), installedMuzzles.map { it.revision })
    }

    @Test
    fun `legacy single-muzzle loadout_json deserializes cleanly into hotbar slot 0 and sequential tacticals`() {
        val legacyJson = """
            {
              "core_part_id": "core_standard_mk1",
              "armor_part_id": "armor_stf_nanomesh",
              "propulsion_part_id": "prop_tvc_vector",
              "frame_part_id": "frame_standard",
              "muzzle_part_id": "muzzle_etc_rail",
              "tactical_part_ids": ["tactical_phase_blink", "tactical_nano_coating"],
              "software_part_ids": ["software_thermal_governor"],
              "tactical_slot_capacity": 2,
              "software_slot_capacity": 1
            }
        """.trimIndent()
        val parsed = SuitPartLoadout.fromJson(legacyJson)
        assertNotNull(parsed)
        assertEquals("muzzle_etc_rail", parsed!!.muzzlePartId)
        assertEquals(listOf("muzzle_etc_rail"), parsed.muzzlePartIds)
        assertEquals(
            mapOf(0 to "muzzle_etc_rail", 1 to "tactical_phase_blink", 2 to "tactical_nano_coating"),
            parsed.hotbarSlots
        )
    }

    @Test
    fun `per-core expanded software capacity supports up to 36 distinct chips without breaking limits`() {
        val bigCore = SuitPartDefinition(
            partId = "core_sw_36",
            slot = SuitPartSlot.CORE,
            displayName = "초고집적 SW 코어",
            softwareSlotCount = SuitSlotLimits.MAX_SOFTWARE_SLOTS
        )
        val session = ArmoryWorkbenchSession()
        assertTrue(session.insertPhysicalCoreData(PhysicalSuitCoreData(UUID.randomUUID(), bigCore)) is WorkbenchInsertResult.Accepted)
        assertEquals(36, session.softwareCapacity())
        for (i in 1..10) {
            val chip = SuitPartDefinition(
                partId = "sw_chip_$i",
                slot = SuitPartSlot.SOFTWARE,
                displayName = "칩 #$i"
            )
            assertTrue(session.insertPartDefinition(chip) is WorkbenchInsertResult.Accepted)
        }
        assertEquals(10, session.mountedSoftwareCount())
    }

    @Test
    fun `SBP2 loadout blueprint codec round-trips recipe and rejects CRC32 tampering`() {
        val recipe = SuitLoadoutRecipe(
            corePartId = SuitPartCatalog.CORE_NANO_MK61_ID,
            armorPartId = SuitPartCatalog.ARMOR_STF_NANOMESH_ID,
            propulsionPartId = SuitPartCatalog.PROP_TVC_VECTOR_ID,
            framePartId = SuitPartCatalog.FRAME_GYRO_DAMPER_ID,
            hotbarSlots = mapOf(
                0 to SuitPartCatalog.MUZZLE_ROTARY_VENTURI_ID,
                1 to SuitPartCatalog.MUZZLE_ROTARY_VENTURI_ID,
                5 to SuitPartCatalog.TACTICAL_PHASE_BLINK_ID
            ),
            softwarePartIds = listOf(SuitPartCatalog.SOFTWARE_THERMAL_GOVERNOR_ID)
        )
        val encoded = SuitLoadoutBlueprintCodec.encode("쌍포 기동형", "로터리 쌍포 + 6번 점멸", recipe)
        assertTrue(encoded.startsWith(SuitLoadoutBlueprintCodec.PREFIX))

        val decoded = SuitLoadoutBlueprintCodec.decode(encoded)
        assertEquals("쌍포 기동형", decoded.name)
        assertEquals("로터리 쌍포 + 6번 점멸", decoded.description)
        assertEquals(recipe, decoded.recipe)

        // Flip last character -> CRC32 mismatch must fail loudly
        val tampered = encoded.dropLast(1) + if (encoded.last() == 'A') 'B' else 'A'
        assertThrows(IllegalArgumentException::class.java) {
            SuitLoadoutBlueprintCodec.decode(tampered)
        }
    }

    @Test
    fun `exosuit V5 migration seeds frame hardpoints, core software capacities, official blueprints, and enforces ownership in Postgres`() = runBlocking {
        val base = DatabaseConfig.fromTestEnv()
        assumeTrue(base != null, "SUIT_TEST_DB_* not configured")

        val schema = "suit_v5bp_${UUID.randomUUID().toString().replace("-", "").take(12)}"
        val cfg = base!!.copy(schema = schema)
        val specs = listOf(CoreModuleBootstrap.MIGRATION_SPEC, ExosuitModule.MIGRATION_SPEC)
        try {
            DatabaseHandle.connect(cfg, runMigrations = true, migrationSpecs = specs).use { handle ->
                SuitPartRegistry.loadFromDatabase(handle)
                assertEquals(1, SuitPartRegistry.findPart(SuitPartCatalog.FRAME_STANDARD_ID)!!.muzzleSlotCount)
                assertEquals(2, SuitPartRegistry.findPart(SuitPartCatalog.FRAME_GYRO_DAMPER_ID)!!.muzzleSlotCount)
                assertEquals(2, SuitPartRegistry.findPart(SuitPartCatalog.FRAME_SERVO_STABILIZER_ID)!!.muzzleSlotCount)
                assertEquals(4, SuitPartRegistry.findCore(SuitPartCatalog.CORE_STANDARD_MK1_ID)!!.softwareSlotCount)
                assertEquals(12, SuitPartRegistry.findCore(SuitPartCatalog.CORE_NANO_MK61_ID)!!.softwareSlotCount)

                val svc = SuitLoadoutBlueprintService(handle)
                val initialPublic = svc.listPublicBlueprints()
                assertTrue(initialPublic.count { it.isOfficial } >= 3, "V5 must seed 3 official blueprints")

                val alice = UUID.randomUUID()
                val bob = UUID.randomUUID()
                val users = UserRepository(handle)
                users.upsertOnJoin(alice, "Alice")
                users.upsertOnJoin(bob, "Bob")

                val created = svc.createBlueprint(
                    ownerUuid = alice,
                    name = "앨리스 쌍포",
                    description = "테스트용",
                    recipe = SuitPartCatalog.PRESET_HEAVY.toRecipe(),
                    isPublic = false
                )
                assertEquals(1, svc.listOwnedBlueprints(alice).size)
                assertTrue(svc.listPublicBlueprints().none { it.blueprintId == created.blueprintId })

                // Ownership predicate (INV-CNC-004): Bob cannot toggle or delete Alice's blueprint
                assertNull(svc.togglePublic(bob, created.blueprintId))
                assertFalse(svc.deleteBlueprint(bob, created.blueprintId))
                assertNull(svc.findAccessibleBlueprint(bob, created.blueprintId.toString()))

                // Alice publishes -> Bob can now inspect/export it, still cannot delete
                assertEquals(true, svc.togglePublic(alice, created.blueprintId))
                assertNotNull(svc.findAccessibleBlueprint(bob, created.blueprintId.toString()))
                assertFalse(svc.deleteBlueprint(bob, created.blueprintId))

                // Alice deletes her own blueprint; official blueprints cannot be deleted
                assertTrue(svc.deleteBlueprint(alice, created.blueprintId))
                assertFalse(svc.deleteBlueprint(alice, initialPublic.first { it.isOfficial }.blueprintId))
            }
        } finally {
            SuitPartRegistry.resetToDefaults()
            DriverManager.getConnection(base.jdbcUrl, base.username, base.password).use { conn ->
                conn.createStatement().use { stmt ->
                    stmt.execute("DROP SCHEMA IF EXISTS \"$schema\" CASCADE")
                }
            }
        }
    }
}
