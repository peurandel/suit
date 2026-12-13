package prd.minecraft.suit.exosuit

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import prd.minecraft.suit.IsolatedPostgresSchema
import prd.minecraft.suit.MutableClock
import prd.minecraft.suit.bazaar.BazaarPricingConfig
import prd.minecraft.suit.bazaar.BazaarService
import prd.minecraft.suit.core.module.registerCapability
import prd.minecraft.suit.core.persistence.StaleResolutionAction
import prd.minecraft.suit.database.DatabaseHandle
import prd.minecraft.suit.database.UserRepository
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicReference
import prd.minecraft.suit.bazaar.creditBalance
import prd.minecraft.suit.bazaar.getBalance
import prd.minecraft.suit.bazaar.instantBuy
import prd.minecraft.suit.bazaar.instantSell
import prd.minecraft.suit.bazaar.listSettlementsForOwner
import prd.minecraft.suit.bazaar.placeBuyOrder
import prd.minecraft.suit.bazaar.placeSellOrder
import prd.minecraft.suit.bazaar.registerItem

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class SuitPostgresConcurrencyIntegrationTest {
    private var isolated: IsolatedPostgresSchema? = null
    private var handle: DatabaseHandle? = null

    @BeforeAll
    fun setUp() {
        val env = IsolatedPostgresSchema.openOrSkip("suit_p2")
        isolated = env
        handle = env.handle
    }

    @AfterAll
    fun tearDown() {
        isolated?.close()
    }

    @Test
    fun `INV-CNC-002 and INV-CONS-004 concurrent suit purchases cannot overdraw user balance`() = runBlocking {
        val db = requireNotNull(handle)
        val users = UserRepository(db)
        val bazaar = BazaarService(db)
        val suits = SuitService(db)

        val buyer = UUID.randomUUID()
        users.upsertOnJoin(buyer, "PilotBuyer")
        bazaar.creditBalance(buyer, 25_000L) // Enough for exactly 2 suits at 10,000 each

        val threads = 15
        val ready = CountDownLatch(threads)
        val start = CountDownLatch(1)

        val results = (1..threads).map {
            async(Dispatchers.IO) {
                ready.countDown()
                start.await()
                suits.purchaseSuit(buyer, SuitMk1Spec.DEFAULT, price = 10_000L)
            }
        }
        ready.await()
        start.countDown()
        val purchased = results.awaitAll().filterNotNull()

        assertEquals(2, purchased.size)
        assertEquals(5_000L, bazaar.getBalance(buyer))
        val ownedSuits = suits.listSuitsForOwner(buyer)
        assertEquals(2, ownedSuits.size)
        for (suit in ownedSuits) {
            assertEquals(SuitDeliveryStatus.AVAILABLE, suit.deliveryStatus)
            val events = suits.listEventsForSuit(suit.suitUuid)
            assertEquals(listOf(SuitEventType.PURCHASED), events.map { it.eventType })
        }
    }

    @Test
    fun `INV-CNC-003 and INV-CNC-004 and INV-CNC-005 concurrent suit delivery reservation issues single token, blocks non-owner, and releases zero-delivery fallback`() =
        runBlocking {
            val db = requireNotNull(handle)
            val users = UserRepository(db)
            val bazaar = BazaarService(db)
            val suits = SuitService(db)

            val owner = UUID.randomUUID()
            val outsider = UUID.randomUUID()
            users.upsertOnJoin(owner, "SuitOwner")
            users.upsertOnJoin(outsider, "SuitOutsider")
            bazaar.creditBalance(owner, 10_000L)

            val purchased = requireNotNull(suits.purchaseSuit(owner, SuitMk1Spec.DEFAULT))
            assertEquals(SuitDeliveryStatus.AVAILABLE, purchased.deliveryStatus)

            // INV-CNC-004: non-owner reservation attempt must be blocked.
            assertNull(suits.reserveSuitDelivery(outsider, purchased.suitUuid))

            // INV-CNC-003 & INV-CNC-005: 25 concurrent reservation attempts issue exactly 1 token.
            val threads = 25
            val ready = CountDownLatch(threads)
            val start = CountDownLatch(1)
            val reservations = (1..threads).map {
                async(Dispatchers.IO) {
                    ready.countDown()
                    start.await()
                    suits.reserveSuitDelivery(owner, purchased.suitUuid)
                }
            }
            ready.await()
            start.countDown()
            val won = reservations.awaitAll().filterNotNull()
            assertEquals(1, won.size)
            val firstRes = won.single()

            val duringDelivery = requireNotNull(suits.getSuit(purchased.suitUuid))
            assertEquals(SuitDeliveryStatus.DELIVERING, duringDelivery.deliveryStatus)
            assertEquals(firstRes.deliveryToken, duringDelivery.deliveryToken)
            assertNotNull(duringDelivery.deliveryReservedAt)

            // INV-INST-004 & INV-CNC-003: failed insert (delivered = false) releases back to AVAILABLE.
            assertTrue(suits.finishSuitDelivery(purchased.suitUuid, firstRes.deliveryToken, delivered = false))
            val released = requireNotNull(suits.getSuit(purchased.suitUuid))
            assertEquals(SuitDeliveryStatus.AVAILABLE, released.deliveryStatus)
            assertNull(released.deliveryToken)
            assertNull(released.deliveryReservedAt)
            assertEquals(listOf(purchased.suitUuid), suits.listClaimableSuitsForOwner(owner).map { it.suitUuid })

            // Re-reserve and complete delivery; wrong token must fail, valid token succeeds once.
            val secondRes = requireNotNull(suits.reserveSuitDelivery(owner, purchased.suitUuid))
            assertFalse(suits.finishSuitDelivery(purchased.suitUuid, UUID.randomUUID(), delivered = true))
            assertTrue(suits.finishSuitDelivery(purchased.suitUuid, secondRes.deliveryToken, delivered = true))
            assertFalse(suits.finishSuitDelivery(purchased.suitUuid, secondRes.deliveryToken, delivered = true))
            assertNull(suits.reserveSuitDelivery(owner, purchased.suitUuid))

            val delivered = requireNotNull(suits.getSuit(purchased.suitUuid))
            assertEquals(SuitDeliveryStatus.DELIVERED, delivered.deliveryStatus)
            assertNotNull(delivered.deliveredAt)
            assertEquals(
                listOf(SuitEventType.PURCHASED, SuitEventType.DELIVERED),
                suits.listEventsForSuit(purchased.suitUuid).map { it.eventType }
            )
        }

    @Test
    fun `INV-CNC-005 stale suit DELIVERING is detected without auto-reissue and resolved manually`() = runBlocking {
        val db = requireNotNull(handle)
        val users = UserRepository(db)
        val clock = MutableClock(Instant.parse("2026-11-27T00:00:00Z"))
        val suits = SuitService(db, clock)

        val owner = UUID.randomUUID()
        users.upsertOnJoin(owner, "StalePilot")
        val s1 = suits.mintSuit(owner)
        val s2 = suits.mintSuit(owner)

        assertNotNull(suits.reserveSuitDelivery(owner, s1.suitUuid))
        assertNotNull(suits.reserveSuitDelivery(owner, s2.suitUuid))
        assertTrue(suits.findStaleSuitDeliveries(olderThanMinutes = 5).isEmpty())

        clock.advanceSeconds(10 * 60L)
        val stale = suits.findStaleSuitDeliveries(olderThanMinutes = 5)
        assertEquals(setOf(s1.suitUuid, s2.suitUuid), stale.map { it.suitUuid }.toSet())
        // Detection must be strictly read-only (no automatic reissue).
        assertEquals(SuitDeliveryStatus.DELIVERING, requireNotNull(suits.getSuit(s1.suitUuid)).deliveryStatus)
        assertEquals(SuitDeliveryStatus.DELIVERING, requireNotNull(suits.getSuit(s2.suitUuid)).deliveryStatus)

        // Manual reopen -> AVAILABLE
        assertTrue(suits.resolveStaleSuitDelivery(s1.suitUuid, StaleResolutionAction.REOPEN_AVAILABLE))
        val s1After = requireNotNull(suits.getSuit(s1.suitUuid))
        assertEquals(SuitDeliveryStatus.AVAILABLE, s1After.deliveryStatus)
        assertNull(s1After.deliveryToken)
        assertNull(s1After.deliveryReservedAt)

        // Manual confirm -> DELIVERED + DELIVERED audit event
        assertTrue(suits.resolveStaleSuitDelivery(s2.suitUuid, StaleResolutionAction.CONFIRM_DELIVERED))
        val s2After = requireNotNull(suits.getSuit(s2.suitUuid))
        assertEquals(SuitDeliveryStatus.DELIVERED, s2After.deliveryStatus)
        assertNotNull(s2After.deliveredAt)
        assertEquals(
            listOf(SuitEventType.MINTED, SuitEventType.DELIVERED),
            suits.listEventsForSuit(s2.suitUuid).map { it.eventType }
        )
        assertTrue(suits.findStaleSuitDeliveries(olderThanMinutes = 5).isEmpty())
    }

    @Test
    fun `INV-CONS-001 concurrent permadeath triggers transition ACTIVE to DESTROYED at most once`() = runBlocking {
        val db = requireNotNull(handle)
        val users = UserRepository(db)
        val suits = SuitService(db)

        val pilot = UUID.randomUUID()
        users.upsertOnJoin(pilot, "DoomedPilot")
        val suit = suits.mintSuit(pilot)

        val threads = 20
        val ready = CountDownLatch(threads)
        val start = CountDownLatch(1)

        val results = (1..threads).map {
            async(Dispatchers.IO) {
                ready.countDown()
                start.await()
                suits.destroySuitOnDeath(suit.suitUuid, pilot, "outOfWorld")
            }
        }
        ready.await()
        start.countDown()
        val transitions = results.awaitAll().count { it }

        assertEquals(1, transitions)
        val after = requireNotNull(suits.getSuit(suit.suitUuid))
        assertEquals(SuitStatus.DESTROYED, after.status)
        assertNotNull(after.destroyedAt)
        assertEquals("outOfWorld", after.destructionCause)

        val events = suits.listEventsForSuit(suit.suitUuid)
        assertEquals(listOf(SuitEventType.MINTED, SuitEventType.DESTROYED), events.map { it.eventType })
    }

    @Test
    fun `INV-CONS-005 Phase 2 vertical slice loop - 2 percent trade tax, fee cap, suit purchase, delivery, and permadeath`() =
        runBlocking {
            val db = requireNotNull(handle)
            val users = UserRepository(db)
            val clock = MutableClock(Instant.parse("2026-11-27T01:00:00Z"))
            val taxedPricing = BazaarPricingConfig(storageFeeRatePerHour = 0.25, tradeTaxRate = 0.02)
            val bazaar = BazaarService(db, taxedPricing, clock)
            val suits = SuitService(db, clock)

            val miner = UUID.randomUUID()
            val factoryBuyer = UUID.randomUUID()
            val seller = UUID.randomUUID()
            users.upsertOnJoin(miner, "MinerOne")
            users.upsertOnJoin(factoryBuyer, "FactoryBuyer")
            users.upsertOnJoin(seller, "PartSeller")
            bazaar.creditBalance(factoryBuyer, 100_000L)
            bazaar.registerItem("minecraft:raw_iron", "Raw Iron", "ORE", active = true)
            bazaar.registerItem("minecraft:copper_ingot", "Copper Ingot", "INGOT", active = true)

            // 1) Instant sell -> 2% trade tax separated into tradeTax, storageFee remains 0
            assertNotNull(bazaar.placeBuyOrder(factoryBuyer, "minecraft:raw_iron", 100, 150L))
            val sellResult = bazaar.instantSell(miner, "minecraft:raw_iron", 100)
            assertEquals(100, sellResult.filledQuantity)
            assertEquals(14_700L, sellResult.totalEarned)
            val sellTrade = sellResult.trades.single()
            assertEquals(0L, sellTrade.storageFee)
            assertEquals(300L, sellTrade.tradeTax)
            assertEquals(14_700L, bazaar.getBalance(miner))

            // 2) Instant buy fee cap check: storageFee + tradeTax <= totalPrice
            bazaar.placeSellOrder(seller, "minecraft:copper_ingot", 100, 100L) // gross 10,000
            clock.advanceSeconds(3600L) // 1 hour -> 2,500 storageFee + 200 tradeTax = 2,700; net = 7,300
            val buyResult = bazaar.instantBuy(factoryBuyer, "minecraft:copper_ingot", 100)
            assertEquals(100, buyResult.filledQuantity)
            val buyTrade = buyResult.trades.single()
            assertEquals(2_500L, buyTrade.storageFee)
            assertEquals(200L, buyTrade.tradeTax)
            assertTrue(buyTrade.storageFee + buyTrade.tradeTax <= buyTrade.totalPrice)
            val sellerSettlement = bazaar.listSettlementsForOwner(seller).single()
            assertEquals(7_300L, sellerSettlement.coinAmount)

            // High storage fee exceeding 100% gross: storageFee capped at totalPrice, tradeTax = 0
            bazaar.placeSellOrder(seller, "minecraft:copper_ingot", 10, 100L) // gross 1,000
            clock.advanceSeconds(5 * 3600L) // 5 hours -> raw fee 1,250 -> capped 1,000, tax 0
            val cappedBuy = bazaar.instantBuy(factoryBuyer, "minecraft:copper_ingot", 10)
            val cappedTrade = cappedBuy.trades.single()
            assertEquals(1_000L, cappedTrade.storageFee)
            assertEquals(0L, cappedTrade.tradeTax)
            assertEquals(1_000L, cappedTrade.storageFee + cappedTrade.tradeTax)

            // 3) Miner buys Standard Suit Mk.1 -> reserves & delivers -> dies wearing suit -> DESTROYED
            val suit = requireNotNull(suits.purchaseSuit(miner, SuitMk1Spec.DEFAULT))
            assertEquals(SuitStatus.ACTIVE, suit.status)
            assertEquals(SuitDeliveryStatus.AVAILABLE, suit.deliveryStatus)
            assertEquals(4_700L, bazaar.getBalance(miner))

            val reservation = requireNotNull(suits.reserveSuitDelivery(miner, suit.suitUuid))
            assertTrue(suits.finishSuitDelivery(suit.suitUuid, reservation.deliveryToken, delivered = true))
            assertEquals(SuitDeliveryStatus.DELIVERED, requireNotNull(suits.getSuit(suit.suitUuid)).deliveryStatus)

            assertTrue(suits.destroySuitOnDeath(suit.suitUuid, miner, "fall"))
            val destroyed = requireNotNull(suits.getSuit(suit.suitUuid))
            assertEquals(SuitStatus.DESTROYED, destroyed.status)
            assertEquals("fall", destroyed.destructionCause)
        }

    @Test
    fun `INV-AUC-001 suit auction buyNow atomically transfers suit owner_uuid and appends DELIVERED suit_event`() =
        runBlocking {
            IsolatedPostgresSchema.openOrSkip("suit_auc_xfer").use { schema ->
                val db = schema.handle
                prd.minecraft.suit.config.DynamicParameterRegistry.loadFromDatabase(db)

                val caps = prd.minecraft.suit.core.module.CapabilityRegistry()
                val ctx = object : prd.minecraft.suit.core.module.SuitModuleContext {
                    override val registry = prd.minecraft.suit.core.module.SuitModuleRegistry()
                    override val capabilities = caps
                    override val events = prd.minecraft.suit.core.event.SuitEventBus {
                        prd.minecraft.suit.core.SuitCoreRuntime.ioScope
                    }
                    override val content = prd.minecraft.suit.core.registry.SuitContentRegistry()
                }
                ExosuitModuleBootstrap().onInitialize(ctx)
                caps.registerCapability<prd.minecraft.suit.core.persistence.MothershipTreasuryPort>(
                    prd.minecraft.suit.mothership.MothershipTreasuryService(db)
                )

                val users = UserRepository(db)
                val bazaar = BazaarService(db)
                val suits = SuitService(db)
                val auction = prd.minecraft.suit.auction.AuctionService(
                    db = db,
                    capabilities = caps,
                    isSanctionedChecker = { false },
                    circuitBreakerTrippedChecker = { false to null }
                )

                val seller = UUID.randomUUID()
                val buyer = UUID.randomUUID()
                users.upsertOnJoin(seller, "SuitSeller")
                users.upsertOnJoin(buyer, "SuitBuyer")
                bazaar.creditBalance(seller, 50_000L)
                bazaar.creditBalance(buyer, 50_000L)

                val suit = requireNotNull(suits.purchaseSuit(seller, SuitMk1Spec.DEFAULT))
                val res = requireNotNull(suits.reserveSuitDelivery(seller, suit.suitUuid))
                assertTrue(suits.finishSuitDelivery(suit.suitUuid, res.deliveryToken, delivered = true))

                val listOutcome = auction.listItem(
                    prd.minecraft.suit.auction.AuctionListRequest(
                        sellerUuid = seller,
                        idempotencyKey = UUID.randomUUID(),
                        category = prd.minecraft.suit.auction.AuctionCategory.SUIT,
                        listingMode = prd.minecraft.suit.auction.AuctionListingMode.BIN,
                        itemId = "suit:exosuit_carrier",
                        itemCount = 1,
                        itemDisplayName = "판매용 Mk.1",
                        itemPayloadBytes = """{id:"suit:exosuit_carrier",count:1}""".toByteArray(),
                        specSummaryJson = """{"suitUuid":"${suit.suitUuid}"}""",
                        startingPrice = 10_000L,
                        binPrice = 10_000L,
                        duration = prd.minecraft.suit.auction.AuctionDurationBucket.H12
                    )
                )
                assertTrue(listOutcome.success, listOutcome.message)

                val buyOutcome = auction.buyNow(listOutcome.data!!.listingId, buyer)
                assertTrue(buyOutcome.success, buyOutcome.message)

                val transferred = requireNotNull(suits.getSuit(suit.suitUuid))
                assertEquals(buyer, transferred.ownerUuid)
                val events = suits.listEventsForSuit(suit.suitUuid)
                assertEquals(SuitEventType.DELIVERED, events.last().eventType)
                assertEquals(buyer, events.last().actorUuid)
            }
        }
}
