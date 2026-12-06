package prd.minecraft.suit.exosuit

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import prd.minecraft.suit.core.CoreModuleBootstrap
import prd.minecraft.suit.database.DatabaseConfig
import prd.minecraft.suit.database.DatabaseHandle
import java.sql.DriverManager
import java.util.UUID

/**
 * Mandatory PostgreSQL concurrency & ownership integration tests for `suit_loadout_blueprints`
 * (`exosuit V5`, `ADR-022`, `INV-MOD-003`, `INV-CNC-004`).
 */
class SuitLoadoutBlueprintPostgresConcurrencyIntegrationTest {
    companion object {
        private var baseCfg: DatabaseConfig? = null
        private var schema: String? = null
        private var db: DatabaseHandle? = null
        private lateinit var service: SuitLoadoutBlueprintService

        @JvmStatic
        @BeforeAll
        fun setUp() = runBlocking {
            val cfg = DatabaseConfig.fromTestEnv()
            assumeTrue(cfg != null, "PostgreSQL test env (SUIT_TEST_DB_URL) not configured")
            val schemaName = "suit_lbp_${UUID.randomUUID().toString().replace("-", "").take(12)}"
            baseCfg = cfg
            schema = schemaName
            val connected = DatabaseHandle.connect(
                cfg!!.copy(schema = schemaName),
                runMigrations = true,
                migrationSpecs = listOf(CoreModuleBootstrap.MIGRATION_SPEC, ExosuitModule.MIGRATION_SPEC)
            )
            db = connected
            service = SuitLoadoutBlueprintService(connected)
        }

        @JvmStatic
        @AfterAll
        fun tearDown() {
            SuitPartRegistry.resetToDefaults()
            db?.close()
            val cfg = baseCfg ?: return
            val s = schema ?: return
            runCatching {
                DriverManager.getConnection(cfg.jdbcUrl, cfg.username, cfg.password).use { conn ->
                    conn.createStatement().use { st -> st.execute("DROP SCHEMA IF EXISTS \"$s\" CASCADE") }
                }
            }
        }
    }

    @Test
    fun `32 concurrent blueprint saves never exceed 18-slot cap and delete enforces owner isolation`() = runBlocking {
        val owner = UUID.randomUUID()
        val stranger = UUID.randomUUID()
        val gate = CompletableDeferred<Unit>()

        val outcomes = coroutineScope {
            val jobs = (1..32).map { i ->
                async(Dispatchers.IO) {
                    gate.await()
                    val payload = SuitLoadoutBlueprintPayload(
                        name = "로드아웃 #$i",
                        corePartId = SuitPartCatalog.CORE_CRYO_ENDOTHERMIC_ID,
                        armorPartId = SuitPartCatalog.ARMOR_SPACED_HULL_ID,
                        propulsionPartId = SuitPartCatalog.PROP_REAPER_IMPULSE_ID,
                        framePartId = SuitPartCatalog.FRAME_GYRO_DAMPER_ID,
                        activeSlots = mapOf(0 to SuitPartCatalog.MUZZLE_ETC_RAIL_ID),
                        softwarePartIds = listOf(SuitPartCatalog.SOFTWARE_THERMAL_GOVERNOR_ID)
                    )
                    runCatching { service.saveBlueprint(owner, payload.name, payload) }
                }
            }
            gate.complete(Unit)
            jobs.awaitAll()
        }

        val successes = outcomes.count { it.isSuccess }
        assertEquals(SuitLoadoutBlueprintService.MAX_BLUEPRINTS_PER_OWNER, successes)

        val listed = service.listByOwner(owner)
        assertEquals(SuitLoadoutBlueprintService.MAX_BLUEPRINTS_PER_OWNER, listed.size)

        // Stranger cannot delete owner's blueprint (INV-CNC-004)
        val targetId = listed.first().blueprintUuid
        assertFalse(service.deleteBlueprint(stranger, targetId))
        assertTrue(service.deleteBlueprint(owner, targetId))
        assertEquals(SuitLoadoutBlueprintService.MAX_BLUEPRINTS_PER_OWNER - 1, service.listByOwner(owner).size)
    }

    @Test
    fun `exosuit V5 seeds differentiated core, frame, and armor capacities into PostgreSQL`() = runBlocking {
        val handle = requireNotNull(db)
        val res = SuitPartRegistry.loadFromDatabaseOrFallback(handle)
        assertEquals(RegistryLoadSource.DATABASE, res.source)
        assertEquals(0, res.skippedMalformedRows)

        val cryo = requireNotNull(SuitPartRegistry.findPart(SuitPartCatalog.CORE_CRYO_ENDOTHERMIC_ID))
        assertEquals(5, cryo.effectiveActiveSlotCount())
        assertEquals(6, cryo.softwareSlotCount)

        val gyro = requireNotNull(SuitPartRegistry.findPart(SuitPartCatalog.FRAME_GYRO_DAMPER_ID))
        assertEquals(2, gyro.effectiveWeaponHardpointCount())

        val spaced = requireNotNull(SuitPartRegistry.findPart(SuitPartCatalog.ARMOR_SPACED_HULL_ID))
        assertEquals(1, spaced.weaponHardpointModifier)
    }

    @Test
    fun `shared blueprint UUID can be inspected and imported by another player as an independent personal copy`() = runBlocking<Unit> {
        val handle = requireNotNull(db)
        val service = SuitLoadoutBlueprintService(handle)
        val author = UUID.randomUUID()
        val importer = UUID.randomUUID()

        val payload = SuitLoadoutBlueprintPayload(
            name = "디코 공유 중장갑",
            corePartId = SuitPartCatalog.CORE_CRYO_ENDOTHERMIC_ID,
            armorPartId = SuitPartCatalog.ARMOR_SPACED_HULL_ID,
            propulsionPartId = SuitPartCatalog.PROP_TVC_VECTOR_ID,
            framePartId = SuitPartCatalog.FRAME_GYRO_DAMPER_ID,
            activeSlots = mapOf(
                0 to SuitPartCatalog.MUZZLE_ETC_RAIL_ID,
                1 to SuitPartCatalog.MUZZLE_ACOUSTIC_CAVITATION_ID,
                2 to SuitPartCatalog.TACTICAL_PHASE_BLINK_ID
            ),
            softwarePartIds = listOf(SuitPartCatalog.SOFTWARE_THERMAL_GOVERNOR_ID)
        )

        val authorSaved = service.saveBlueprint(author, payload.name, payload)
        val lookedUp = requireNotNull(service.findById(authorSaved.blueprintUuid))
        assertEquals(authorSaved.payload, lookedUp.payload)

        // Another player imports directly by shared UUID (no physical paper needed)
        val imported = service.importById(importer, authorSaved.blueprintUuid)
        assertEquals(importer, imported.ownerUuid)
        assertEquals(authorSaved.payload, imported.payload)
        assertTrue(imported.blueprintUuid != authorSaved.blueprintUuid)

        // Author deleting their original does NOT affect importer's copy
        assertTrue(service.deleteBlueprint(author, authorSaved.blueprintUuid))
        assertEquals(null, service.findById(authorSaved.blueprintUuid))
        assertEquals(1, service.listByOwner(importer).size)
        assertEquals(imported.blueprintUuid, service.listByOwner(importer).first().blueprintUuid)

        // Unknown UUID raises NoSuchElementException
        org.junit.jupiter.api.Assertions.assertThrows(NoSuchElementException::class.java) {
            runBlocking { service.importById(importer, UUID.randomUUID()) }
        }
    }
}
