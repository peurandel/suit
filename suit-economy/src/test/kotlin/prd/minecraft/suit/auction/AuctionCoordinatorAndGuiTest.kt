package prd.minecraft.suit.auction

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import prd.minecraft.suit.bazaar.BazaarService
import prd.minecraft.suit.bazaar.EconomyModule
import prd.minecraft.suit.bazaar.creditBalance
import prd.minecraft.suit.config.DynamicParameterRegistry
import prd.minecraft.suit.core.CoreModuleBootstrap
import prd.minecraft.suit.database.DatabaseConfig
import prd.minecraft.suit.database.DatabaseHandle
import prd.minecraft.suit.database.UserRepository
import java.sql.DriverManager
import java.time.Instant
import java.util.UUID

class AuctionCoordinatorAndGuiTest {

    @Test
    fun `AuctionCoordinator single-flight lock, duration formatting, and sorting query behavior`() {
        AuctionCoordinator.clearInFlightForShutdown()
        val player = UUID.randomUUID()
        assertFalse(AuctionCoordinator.isPlayerInFlight(player))
        assertTrue(AuctionCoordinator.tryAcquireInFlight(player))
        assertFalse(AuctionCoordinator.tryAcquireInFlight(player))
        AuctionCoordinator.releaseInFlight(player)
        assertFalse(AuctionCoordinator.isPlayerInFlight(player))

        val now = Instant.parse("2026-12-13T10:00:00Z")
        assertEquals("만료 처리 대기", prd.minecraft.suit.auction.gui.AuctionHouseGui.formatRemaining(now, now.minusSeconds(1)))
        assertEquals("45초", prd.minecraft.suit.auction.gui.AuctionHouseGui.formatRemaining(now, now.plusSeconds(45)))
        assertEquals("5분 10초", prd.minecraft.suit.auction.gui.AuctionHouseGui.formatRemaining(now, now.plusSeconds(310)))
        assertEquals("2시간 1분", prd.minecraft.suit.auction.gui.AuctionHouseGui.formatRemaining(now, now.plusSeconds(7265)))
    }

    @Test
    fun `AuctionCoordinator 3-branch idempotency probe and queryListings category, mode, search, and sort orders`() = runBlocking {
        val base = DatabaseConfig.fromTestEnv()
        assumeTrue(base != null, "SUIT_TEST_DB_* must be set")
        val schema = "suit_auccord_${UUID.randomUUID().toString().replace("-", "").take(10)}"
        val specs = listOf(CoreModuleBootstrap.MIGRATION_SPEC, EconomyModule.MIGRATION_SPEC)
        try {
            DatabaseHandle.connect(base!!.copy(schema = schema, maxPoolSize = 8), runMigrations = true, migrationSpecs = specs).use { db ->
                DynamicParameterRegistry.loadFromDatabase(db)
                val users = UserRepository(db)
                val seller = UUID.randomUUID()
                users.upsertOnJoin(seller, "GuiSeller")
                BazaarService(db).creditBalance(seller, 50_000L)

                val svc = AuctionService(
                    db = db,
                    isSanctionedChecker = { false },
                    circuitBreakerTrippedChecker = { false to null }
                )

                val missingKey = UUID.randomUUID()
                assertTrue(
                    AuctionCoordinator.probeListErrorOutcome(svc, seller, missingKey) is AuctionCoordinator.ListErrorProbeOutcome.ConfirmedRolledBack
                )

                val committedKey = UUID.randomUUID()
                val res = svc.listItem(
                    AuctionListRequest(
                        sellerUuid = seller,
                        idempotencyKey = committedKey,
                        category = AuctionCategory.SUIT,
                        listingMode = AuctionListingMode.BIN,
                        itemId = "suit:exosuit_carrier",
                        itemCount = 1,
                        itemDisplayName = "마크7 아크 슈트",
                        itemPayloadBytes = """{id:"suit:exosuit_carrier",count:1}""".toByteArray(),
                        suitLoadoutCode = "SLB1:mk7",
                        startingPrice = 60_000L,
                        binPrice = 60_000L,
                        duration = AuctionDurationBucket.H24,
                        requestShowroom = true
                    )
                )
                assertTrue(res.success, res.message)
                svc.listItem(
                    AuctionListRequest(
                        sellerUuid = seller,
                        idempotencyKey = UUID.randomUUID(),
                        category = AuctionCategory.WEAPON,
                        listingMode = AuctionListingMode.AUCTION,
                        itemId = "suit:sf_weapon",
                        itemCount = 1,
                        itemDisplayName = "레일건 Mk.II",
                        itemPayloadBytes = """{id:"suit:sf_weapon",count:1}""".toByteArray(),
                        startingPrice = 5_000L,
                        binPrice = null,
                        duration = AuctionDurationBucket.H12,
                        requestShowroom = false
                    )
                )

                val probe = AuctionCoordinator.probeListErrorOutcome(svc, seller, committedKey)
                assertTrue(probe is AuctionCoordinator.ListErrorProbeOutcome.AlreadyCommitted)

                val suitShowroomPage = svc.queryListings(
                    AuctionQueryFilter(category = AuctionCategory.SUIT, onlyPromotedShowroom = true, searchQuery = "아크")
                )
                assertEquals(1, suitShowroomPage.totalCount)
                assertEquals("마크7 아크 슈트", suitShowroomPage.items.single().itemDisplayName)

                val priceDesc = svc.queryListings(AuctionQueryFilter(sortOrder = AuctionSortOrder.PRICE_DESC))
                assertEquals(listOf(60_000L, 5_000L), priceDesc.items.map { it.displayCurrentPrice })
            }
        } finally {
            DynamicParameterRegistry.resetToDefaults()
            DriverManager.getConnection(base!!.jdbcUrl, base.username, base.password).use { conn ->
                conn.createStatement().use { st ->
                    runCatching { st.execute("DROP SCHEMA IF EXISTS \"$schema\" CASCADE") }
                }
            }
        }
    }
}
