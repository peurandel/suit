package prd.minecraft.suit.mothership

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import prd.minecraft.suit.config.DynamicParameterRegistry
import prd.minecraft.suit.core.CoreModuleBootstrap
import prd.minecraft.suit.core.persistence.ShowcaseAuctionEntry
import prd.minecraft.suit.database.DatabaseConfig
import prd.minecraft.suit.database.DatabaseHandle
import prd.minecraft.suit.database.UserRepository
import prd.minecraft.suit.vessel.VesselCoreModule
import java.sql.DriverManager
import java.time.Instant
import java.util.UUID

/**
 * PostgreSQL tests for `:suit-mothership` V5 Luxury & Trend Suit Showroom (`INV-SHW-001`)
 * and real [MothershipTreasuryService] auction/bazaar sweep deposits (`INV-AUC-004`).
 */
class ShowroomPostgresIntegrationTest {

    private val schemasToDrop = mutableListOf<String>()

    @AfterEach
    fun tearDown() {
        DynamicParameterRegistry.resetToDefaults()
        val base = DatabaseConfig.fromTestEnv() ?: return
        DriverManager.getConnection(base.jdbcUrl, base.username, base.password).use { conn ->
            conn.createStatement().use { st ->
                for (schema in schemasToDrop) {
                    runCatching { st.execute("DROP SCHEMA IF EXISTS \"$schema\" CASCADE") }
                }
            }
        }
        schemasToDrop.clear()
    }

    @Test
    fun `INV-SHW-001 V5 schema, showroom parameters, slot and curated CRUD, deterministic rotation, and real treasury deposit source tags`() = runBlocking {
        val base = DatabaseConfig.fromTestEnv()
        assumeTrue(base != null, "SUIT_TEST_DB_* must be set")
        val schema = "suit_shw_${UUID.randomUUID().toString().replace("-", "").take(10)}"
        schemasToDrop.add(schema)

        val specs = listOf(
            CoreModuleBootstrap.MIGRATION_SPEC,
            VesselCoreModule.MIGRATION_SPEC,
            MothershipModule.MIGRATION_SPEC
        )
        DatabaseHandle.connect(base!!.copy(schema = schema, maxPoolSize = 8), runMigrations = true, migrationSpecs = specs).use { db ->
            DynamicParameterRegistry.loadFromDatabase(db)
            val cfg = MothershipShowroomService.currentConfig()
            assertEquals(50_000L, cfg.suitMinPrice)
            assertEquals(2_500L, cfg.suitListingFee)
            assertEquals(60, cfg.rotationIntervalSec)
            assertEquals(8, cfg.maxSlots)
            assertTrue(cfg.enabled)

            val users = UserRepository(db)
            val curator = UUID.randomUUID()
            users.upsertOnJoin(curator, "ShowCurator")

            val showroom = MothershipShowroomService(db)
            val slot1 = showroom.upsertSlot(1, "minecraft:overworld", 10.5, 100.0, 20.5, 90.0f, ShowroomZoneKind.LUXURY, curator)
            val slot2 = showroom.upsertSlot(2, "minecraft:overworld", 14.5, 100.0, 20.5, 90.0f, ShowroomZoneKind.LUXURY, curator)
            val slot3 = showroom.upsertSlot(3, "minecraft:overworld", 18.5, 100.0, 20.5, 180.0f, ShowroomZoneKind.CURATED, curator)
            assertEquals(ShowroomZoneKind.LUXURY, slot1.zoneKind)
            assertEquals(ShowroomZoneKind.CURATED, slot3.zoneKind)
            assertEquals(3, showroom.listEnabledSlots().size)

            val c1 = showroom.addCurated("명예 Mk.I", "큐레이터 픽", "SLB1:curated1", """{"tintRgb":255}""", 10, curator)
            val c2 = showroom.addCurated("명예 Mk.II", "초고속 기체", "SLB1:curated2", """{"tintRgb":16711680}""", 20, curator)
            assertEquals(2, showroom.listActiveCurated().size)

            // Verify deterministic rotation across steps when candidates exceed booth capacity
            val slots = listOf(slot1, slot2, slot3)
            val luxuryPool = (1L..3L).map { id ->
                ShowcaseAuctionEntry(
                    listingId = id,
                    sellerUuid = curator,
                    title = "슈트 #$id",
                    category = "SUIT",
                    listingMode = "BIN",
                    currentPrice = 50_000L + id * 1_000L,
                    binPrice = 50_000L + id * 1_000L,
                    bidCount = 0,
                    expiresAt = Instant.parse("2026-12-20T00:00:00Z"),
                    specSummaryJson = "{}",
                    suitLoadoutCode = null,
                    cosmeticHintJson = "{}"
                )
            }
            val curatedActive = showroom.listActiveCurated()
            val trending = listOf("인기 기체" to "SLB1:trend1")

            val step0 = MothershipShowroomService.selectDisplayEntriesForSlotTick(
                slots = slots,
                luxuryListings = luxuryPool,
                curatedList = curatedActive,
                trendingLoadouts = trending,
                rotationStep = 0L,
                maxSlots = 8
            )
            assertEquals(3, step0.size)
            assertEquals(1L, (step0[0].target as ShowroomDisplayTarget.LuxuryAuction).entry.listingId)
            assertEquals(2L, (step0[1].target as ShowroomDisplayTarget.LuxuryAuction).entry.listingId)
            assertEquals("SLB1:curated1", (step0[2].target as ShowroomDisplayTarget.CuratedOrTrend).loadoutCode)

            val step1 = MothershipShowroomService.selectDisplayEntriesForSlotTick(
                slots = slots,
                luxuryListings = luxuryPool,
                curatedList = curatedActive,
                trendingLoadouts = trending,
                rotationStep = 1L,
                maxSlots = 8
            )
            assertEquals(2L, (step1[0].target as ShowroomDisplayTarget.LuxuryAuction).entry.listingId)
            assertEquals(3L, (step1[1].target as ShowroomDisplayTarget.LuxuryAuction).entry.listingId)
            assertEquals("SLB1:curated2", (step1[2].target as ShowroomDisplayTarget.CuratedOrTrend).loadoutCode)

            assertTrue(showroom.deactivateCurated(c1.curatedId))
            assertFalse(showroom.deactivateCurated(c1.curatedId))
            assertEquals(listOf(c2.curatedId), showroom.listActiveCurated().map { it.curatedId })
            assertTrue(showroom.removeSlot(slot2.slotIndex))
            assertEquals(2, showroom.listEnabledSlots().size)

            // Verify real MothershipTreasuryService accepts BAZAAR_SWEEP, AUCTION_FEE, AUCTION_TAX, and SHOWROOM_FEE
            val treasury = MothershipTreasuryService(db)
            treasury.deposit("BAZAAR_SWEEP", 200L, null, null, "Bazaar sweep")
            treasury.deposit("AUCTION_FEE", 150L, curator, UUID.randomUUID(), "Listing fee")
            treasury.deposit("AUCTION_TAX", 1_000L, curator, UUID.randomUUID(), "Sales tax")
            treasury.deposit("SHOWROOM_FEE", 2_500L, curator, UUID.randomUUID(), "Showroom fee")
            assertEquals(3_850L, treasury.balance())

            // Unregistered actor UUID must auto-provision users row without FK violation
            val unregisteredCurator = UUID.randomUUID()
            val slot4 = showroom.upsertSlot(4, "minecraft:overworld", 22.5, 100.0, 20.5, 180.0f, ShowroomZoneKind.CURATED, unregisteredCurator)
            assertEquals(4, slot4.slotIndex)
            val c3 = showroom.addCurated("브랜드뉴 기체", "미등록 큐레이터", "SLB1:newactor", "{}", 30, unregisteredCurator)
            assertTrue(showroom.listActiveCurated().any { it.curatedId == c3.curatedId })
        }
    }
}
