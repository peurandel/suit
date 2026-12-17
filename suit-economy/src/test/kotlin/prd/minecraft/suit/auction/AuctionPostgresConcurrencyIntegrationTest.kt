package prd.minecraft.suit.auction

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import prd.minecraft.suit.bazaar.BazaarService
import prd.minecraft.suit.bazaar.EconomyModule
import prd.minecraft.suit.bazaar.creditBalance
import prd.minecraft.suit.config.DynamicParameterRegistry
import prd.minecraft.suit.core.CoreModuleBootstrap
import prd.minecraft.suit.core.module.CapabilityRegistry
import prd.minecraft.suit.core.module.registerCapability
import prd.minecraft.suit.core.persistence.MothershipTreasuryPort
import prd.minecraft.suit.core.persistence.StaleResolutionAction
import prd.minecraft.suit.database.DatabaseConfig
import prd.minecraft.suit.database.DatabaseHandle
import prd.minecraft.suit.database.UserRepository
import prd.minecraft.suit.database.jdbcConnection
import java.sql.Connection
import java.sql.DriverManager
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

/**
 * PostgreSQL concurrency & coin/item conservation tests for [AuctionService] (`INV-AUC-001 ~ 004`, `INV-CNC-002 ~ 005`).
 * Uses a transactional in-schema [MothershipTreasuryPort] test stub inside `:suit-economy` to preserve strict 3-tier DAG;
 * full cross-module wiring with `:suit-mothership`'s `MothershipTreasuryService` is verified in `:suit-integration-tests`.
 */
class AuctionPostgresConcurrencyIntegrationTest {

    private val schemasToDrop = mutableListOf<String>()

    private class SqlBackedTreasuryPort(private val db: DatabaseHandle) : MothershipTreasuryPort {
        val committedDeposits = mutableListOf<Pair<String, Long>>()

        suspend fun initTable() {
            db.dbQuery {
                jdbcConnection().createStatement().use { st ->
                    st.execute(
                        """
                        CREATE TABLE IF NOT EXISTS test_treasury (
                            id VARCHAR(16) PRIMARY KEY,
                            balance BIGINT NOT NULL DEFAULT 0
                        )
                        """.trimIndent()
                    )
                    st.execute(
                        """
                        INSERT INTO test_treasury (id, balance)
                        VALUES ('MAIN', 0)
                        ON CONFLICT (id) DO NOTHING
                        """.trimIndent()
                    )
                }
            }
        }

        override suspend fun balance(): Long = db.readOnlyJdbc { conn ->
            conn.prepareStatement("SELECT balance FROM test_treasury WHERE id = 'MAIN'").use { st ->
                st.executeQuery().use { rs -> if (rs.next()) rs.getLong(1) else 0L }
            }
        }

        override fun lockMainTreasuryInConnection(conn: Connection): Long =
            conn.prepareStatement("SELECT balance FROM test_treasury WHERE id = 'MAIN' FOR UPDATE").use { st ->
                st.executeQuery().use { rs -> if (rs.next()) rs.getLong(1) else 0L }
            }

        override fun depositInConnection(
            conn: Connection,
            sourceTag: String,
            amount: Long,
            actorUuid: UUID?,
            referenceId: UUID?,
            reason: String
        ): Long {
            val next = conn.prepareStatement(
                "UPDATE test_treasury SET balance = balance + ? WHERE id = 'MAIN' RETURNING balance"
            ).use { st ->
                st.setLong(1, amount)
                st.executeQuery().use { rs -> rs.next(); rs.getLong(1) }
            }
            synchronized(committedDeposits) {
                committedDeposits.add(sourceTag to amount)
            }
            return next
        }

        override suspend fun deposit(sourceTag: String, amount: Long, actorUuid: UUID?, referenceId: UUID?, reason: String): Long =
            db.dbQuery { depositInConnection(jdbcConnection(), sourceTag, amount, actorUuid, referenceId, reason) }

        override suspend fun escrowForEvent(amount: Long, actorUuid: UUID?, eventId: UUID, reason: String) = false
        override fun escrowForEventInConnection(conn: Connection, amount: Long, actorUuid: UUID?, eventId: UUID, reason: String) = false
        override suspend fun refundFromEvent(amount: Long, eventId: UUID, reason: String) = 0L
        override fun refundFromEventInConnection(conn: Connection, amount: Long, eventId: UUID, reason: String) = 0L
    }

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

    private fun openEconomyDb(prefix: String): DatabaseHandle {
        val base = DatabaseConfig.fromTestEnv()
        assumeTrue(base != null, "SUIT_TEST_DB_* must be set")
        val schema = "${prefix}_${UUID.randomUUID().toString().replace("-", "").take(10)}"
        schemasToDrop.add(schema)
        val specs = listOf(CoreModuleBootstrap.MIGRATION_SPEC, EconomyModule.MIGRATION_SPEC)
        return DatabaseHandle.connect(
            base!!.copy(schema = schema, maxPoolSize = 16),
            runMigrations = true,
            migrationSpecs = specs
        )
    }

    private fun newReq(
        seller: UUID,
        mode: AuctionListingMode = AuctionListingMode.BOTH,
        start: Long = 1_000L,
        bin: Long? = 10_000L,
        duration: AuctionDurationBucket = AuctionDurationBucket.H12,
        category: AuctionCategory = AuctionCategory.TOOL_ARMOR,
        showroom: Boolean = false
    ) = AuctionListRequest(
        sellerUuid = seller,
        idempotencyKey = UUID.randomUUID(),
        category = category,
        listingMode = mode,
        itemId = if (category == AuctionCategory.SUIT) "suit:exosuit_carrier" else "minecraft:netherite_sword",
        itemCount = 1,
        itemDisplayName = "테스트 장비",
        itemPayloadBytes = """{id:"minecraft:netherite_sword",count:1}""".toByteArray(Charsets.UTF_8),
        startingPrice = start,
        binPrice = bin,
        duration = duration,
        requestShowroom = showroom
    )

    @Test
    fun `INV-AUC-002 simultaneous cancel vs buyNow and bid vs buyNow and buyNow vs expireDueListings serialize cleanly`() = runBlocking {
        openEconomyDb("suit_auc_race").use { db ->
            DynamicParameterRegistry.loadFromDatabase(db)
            val caps = CapabilityRegistry()
            val treasury = SqlBackedTreasuryPort(db).also { it.initTable() }
            caps.registerCapability<MothershipTreasuryPort>(treasury)

            val users = UserRepository(db)
            val bazaar = BazaarService(db)
            val auction = AuctionService(
                db = db,
                capabilities = caps,
                isSanctionedChecker = { false },
                circuitBreakerTrippedChecker = { false to null }
            )

            // Scenario 1: cancelListing vs buyNow race (only 1 wins; item never duplicated)
            val seller1 = UUID.randomUUID()
            val buyer1 = UUID.randomUUID()
            users.upsertOnJoin(seller1, "Seller1")
            users.upsertOnJoin(buyer1, "Buyer1")
            bazaar.creditBalance(seller1, 1_000L)
            bazaar.creditBalance(buyer1, 20_000L)

            val listing1 = auction.listItem(newReq(seller1, AuctionListingMode.BIN, 5_000L, 5_000L)).data!!
            assertEquals(900L, users.findByUuid(seller1)!!.balance)
            assertEquals(100L, treasury.balance())

            val gate1 = CountDownLatch(1)
            val pool1 = Executors.newFixedThreadPool(2)
            try {
                val fCancel = pool1.submit<AuctionActionResult<AuctionListingRecord>> {
                    gate1.await()
                    runBlocking { auction.cancelListing(listing1.listingId, seller1) }
                }
                val fBuy = pool1.submit<AuctionActionResult<AuctionListingRecord>> {
                    gate1.await()
                    runBlocking { auction.buyNow(listing1.listingId, buyer1) }
                }
                gate1.countDown()
                val rCancel = fCancel.get()
                val rBuy = fBuy.get()
                assertEquals(1, listOf(rCancel.success, rBuy.success).count { it }, "Exactly one of cancel or buyNow must win")

                if (rBuy.success) {
                    assertEquals(15_000L, users.findByUuid(buyer1)!!.balance)
                    assertEquals(200L, treasury.balance())
                    val (coinsClaimed, coinAmount) = auction.claimAllCoinDeliveries(seller1)
                    assertEquals(1, coinsClaimed)
                    assertEquals(4_900L, coinAmount)
                    assertEquals(1, auction.listAvailableItemDeliveries(buyer1).size)
                    assertEquals(0, auction.listAvailableItemDeliveries(seller1).size)
                } else {
                    assertEquals(20_000L, users.findByUuid(buyer1)!!.balance)
                    assertEquals(900L, users.findByUuid(seller1)!!.balance)
                    assertEquals(100L, treasury.balance())
                    assertEquals(1, auction.listAvailableItemDeliveries(seller1).size)
                }
            } finally {
                pool1.shutdownNow()
            }

            // Scenario 2: placeBid vs buyNow on BOTH mode -> zero double debit, outbid buyer refunded cleanly
            val seller2 = UUID.randomUUID()
            val bidder2 = UUID.randomUUID()
            val buyer2 = UUID.randomUUID()
            users.upsertOnJoin(seller2, "Seller2")
            users.upsertOnJoin(bidder2, "Bidder2")
            users.upsertOnJoin(buyer2, "Buyer2")
            bazaar.creditBalance(seller2, 500L)
            bazaar.creditBalance(bidder2, 10_000L)
            bazaar.creditBalance(buyer2, 10_000L)

            val listing2 = auction.listItem(newReq(seller2, AuctionListingMode.BOTH, 1_000L, 5_000L)).data!!
            val gate2 = CountDownLatch(1)
            val pool2 = Executors.newFixedThreadPool(2)
            try {
                val fBid = pool2.submit<AuctionActionResult<AuctionListingRecord>> {
                    gate2.await()
                    runBlocking { auction.placeBid(listing2.listingId, bidder2, 2_000L) }
                }
                val fBuy2 = pool2.submit<AuctionActionResult<AuctionListingRecord>> {
                    gate2.await()
                    runBlocking { auction.buyNow(listing2.listingId, buyer2) }
                }
                gate2.countDown()
                fBid.get()
                val resBuy2 = fBuy2.get()
                assertTrue(resBuy2.success, "buyNow must succeed whether before or after a 2,000 bid on BIN=5,000")
                assertEquals(10_000L, users.findByUuid(bidder2)!!.balance, "Outbid bidder balance must be completely conserved")
                assertEquals(5_000L, users.findByUuid(buyer2)!!.balance)
                assertEquals(1, auction.listAvailableItemDeliveries(buyer2).size)
            } finally {
                pool2.shutdownNow()
            }

            // Scenario 3: buyNow vs expireDueListings at expiration boundary
            val seller3 = UUID.randomUUID()
            val buyer3 = UUID.randomUUID()
            users.upsertOnJoin(seller3, "Seller3")
            users.upsertOnJoin(buyer3, "Buyer3")
            bazaar.creditBalance(seller3, 500L)
            bazaar.creditBalance(buyer3, 10_000L)
            val createdAt = Instant.parse("2026-12-01T00:00:00Z")
            val listing3 = auction.listItem(newReq(seller3, AuctionListingMode.BIN, 4_000L, 4_000L), nowOverride = createdAt).data!!
            val expireTime = listing3.expiresAt.plusSeconds(1)

            val gate3 = CountDownLatch(1)
            val pool3 = Executors.newFixedThreadPool(2)
            try {
                val fExpire = pool3.submit<Int> {
                    gate3.await()
                    runBlocking { auction.expireDueListings(batchSize = 20, nowOverride = expireTime) }
                }
                val fBuyLate = pool3.submit<AuctionActionResult<AuctionListingRecord>> {
                    gate3.await()
                    runBlocking { auction.buyNow(listing3.listingId, buyer3, nowOverride = expireTime) }
                }
                gate3.countDown()
                val expiredCnt = fExpire.get()
                val lateBuy = fBuyLate.get()
                assertFalse(lateBuy.success)
                assertEquals(1, expiredCnt)
                assertEquals(10_000L, users.findByUuid(buyer3)!!.balance)
                val sellerItems = auction.listAvailableItemDeliveries(seller3)
                assertEquals(1, sellerItems.size)
                assertEquals(AuctionDeliveryReason.AUCTION_EXPIRED_RETURN, sellerItems.single().reason)
            } finally {
                pool3.shutdownNow()
            }
        }
    }

    @Test
    fun `INV-AUC-001 8-way cross-bidding produces zero 40P01 deadlocks and strictly conserves outbid refunds`() = runBlocking {
        openEconomyDb("suit_auc_crossbid").use { db ->
            DynamicParameterRegistry.loadFromDatabase(db)
            val users = UserRepository(db)
            val bazaar = BazaarService(db)
            val auction = AuctionService(
                db = db,
                isSanctionedChecker = { false },
                circuitBreakerTrippedChecker = { false to null }
            )

            val seller = UUID.randomUUID()
            users.upsertOnJoin(seller, "CrossSeller")
            bazaar.creditBalance(seller, 1_000L)
            val listing = auction.listItem(newReq(seller, AuctionListingMode.AUCTION, 1_000L, null)).data!!

            val bidders = List(4) { idx ->
                val id = UUID.randomUUID()
                runBlocking {
                    users.upsertOnJoin(id, "Bidder$idx")
                    bazaar.creditBalance(id, 50_000L)
                }
                id
            }

            val bidAmounts = listOf(1_200L, 1_400L, 1_600L, 1_800L, 2_100L, 2_400L, 2_800L, 3_200L)
            val startLatch = CountDownLatch(1)
            val pool = Executors.newFixedThreadPool(8)
            val results = try {
                val futures = bidAmounts.mapIndexed { idx, amt ->
                    pool.submit<AuctionActionResult<AuctionListingRecord>> {
                        startLatch.await()
                        runBlocking { auction.placeBid(listing.listingId, bidders[idx % bidders.size], amt) }
                    }
                }
                startLatch.countDown()
                futures.map { it.get() }
            } finally {
                pool.shutdownNow()
            }

            assertTrue(results.any { it.success }, "At least highest bids must succeed without 40P01 deadlock")
            val finalListing = auction.getListing(listing.listingId)!!
            assertNotNull(finalListing.highestBidderUuid)
            val winningBid = finalListing.highestBid!!
            val winnerUuid = finalListing.highestBidderUuid!!

            val sumBidderBalances = bidders.sumOf { users.findByUuid(it)!!.balance }
            assertEquals(4L * 50_000L - winningBid, sumBidderBalances, "Total coin conservation failed across concurrent outbid refunds")
            assertEquals(50_000L - winningBid, users.findByUuid(winnerUuid)!!.balance)
        }
    }

    @Test
    fun `INV-AUC-002 INV-AUC-003 active slot cap, 24h daily cap, anti-sniping max cap, and AVAILABLE-DELIVERING-DELIVERED race`() = runBlocking {
        openEconomyDb("suit_auc_caps").use { db ->
            DynamicParameterRegistry.loadFromDatabase(db)
            val caps = CapabilityRegistry()
            val treasury = SqlBackedTreasuryPort(db).also { it.initTable() }
            caps.registerCapability<MothershipTreasuryPort>(treasury)
            val users = UserRepository(db)
            val bazaar = BazaarService(db)
            val auction = AuctionService(
                db = db,
                capabilities = caps,
                isSanctionedChecker = { false },
                circuitBreakerTrippedChecker = { false to null }
            )

            // 1. Concurrent active 5-slot cap: launch 8 simultaneous listItem calls
            val spammer = UUID.randomUUID()
            users.upsertOnJoin(spammer, "Spammer")
            bazaar.creditBalance(spammer, 50_000L)
            val gate = CountDownLatch(1)
            val pool = Executors.newFixedThreadPool(8)
            val activeAttempts = try {
                val futures = (1..8).map {
                    pool.submit<AuctionActionResult<AuctionListingRecord>> {
                        gate.await()
                        runBlocking { auction.listItem(newReq(spammer, AuctionListingMode.BIN, 1_000L, 1_000L)) }
                    }
                }
                gate.countDown()
                futures.map { it.get() }
            } finally {
                pool.shutdownNow()
            }
            val succeeded = activeAttempts.filter { it.success }.map { it.data!! }
            assertEquals(5, succeeded.size, "Concurrent active cap must strictly permit at most 5 active listings")
            assertEquals(500L, treasury.balance())

            // Cancelling 1 active slot keeps listing fee & counts toward 24h cap (20/24h)
            assertTrue(auction.cancelListing(succeeded.first().listingId, spammer).success)
            assertEquals(500L, treasury.balance())

            val createdSoFar = succeeded.size
            for (i in createdSoFar until 20) {
                val r = auction.listItem(newReq(spammer, AuctionListingMode.BIN, 1_000L, 1_000L))
                assertTrue(r.success, "Expected success at daily count ${i + 1}/20: ${r.message}")
                assertTrue(auction.cancelListing(r.data!!.listingId, spammer).success)
            }
            val daily21 = auction.listItem(newReq(spammer, AuctionListingMode.BIN, 1_000L, 1_000L))
            assertFalse(daily21.success, "21st listing within 24h must fail rolling daily cap (20)")

            // 2. Anti-sniping extends inside 60s window
            val snipeSeller = UUID.randomUUID()
            val snipeBidder1 = UUID.randomUUID()
            users.upsertOnJoin(snipeSeller, "SnipeS")
            users.upsertOnJoin(snipeBidder1, "SnipeB1")
            bazaar.creditBalance(snipeSeller, 1_000L)
            bazaar.creditBalance(snipeBidder1, 50_000L)

            val t0 = Instant.parse("2026-12-01T00:00:00Z")
            val snipeListing = auction.listItem(newReq(snipeSeller, AuctionListingMode.AUCTION, 1_000L, null), nowOverride = t0).data!!
            val nearExpiry = snipeListing.expiresAt.minusSeconds(10)
            val snipeBid1 = auction.placeBid(snipeListing.listingId, snipeBidder1, 1_000L, nowOverride = nearExpiry)
            assertTrue(snipeBid1.success)
            assertEquals(60, snipeBid1.data!!.extendedSeconds)
            assertEquals(snipeListing.expiresAt.plusSeconds(60), snipeBid1.data.expiresAt)

            // 3. AVAILABLE -> DELIVERING -> DELIVERED single-delivery race & stale non-reissue
            val deliveryId = auction.listAvailableItemDeliveries(spammer).first().deliveryId
            val claimGate = CountDownLatch(1)
            val poolClaim = Executors.newFixedThreadPool(6)
            val claimRace = try {
                val futures = (1..6).map {
                    poolClaim.submit<AuctionItemDeliveryReservation?> {
                        claimGate.await()
                        runBlocking { auction.reserveItemDelivery(spammer, deliveryId) }
                    }
                }
                claimGate.countDown()
                futures.map { it.get() }
            } finally {
                poolClaim.shutdownNow()
            }
            val winners = claimRace.filterNotNull()
            assertEquals(1, winners.size, "Only 1 thread may transition AVAILABLE -> DELIVERING")
            val token = winners.single().deliveryToken
            assertTrue(auction.findStaleDeliveries(0L).any { it.recordKey == deliveryId.toString() })
            assertTrue(auction.finishItemDelivery(deliveryId, token, delivered = true))
            assertFalse(auction.finishItemDelivery(deliveryId, token, delivered = true))
            assertFalse(auction.resolveStaleDelivery(deliveryId, StaleResolutionAction.REOPEN_AVAILABLE, 0L))

            // 4. Showroom restricts BUILDING_BPC; BOTH highest-bidder buyNow settles net delta; fallback cancel-return skips 24h cap
            val bpcShowroom = auction.listItem(
                newReq(snipeSeller, AuctionListingMode.BIN, 100_000L, 100_000L, category = AuctionCategory.BUILDING_BPC, showroom = true)
            )
            assertFalse(bpcShowroom.success, "BUILDING_BPC must be rejected for Luxury Showroom")

            val netSeller = UUID.randomUUID()
            val netBuyer = UUID.randomUUID()
            users.upsertOnJoin(netSeller, "NetS")
            users.upsertOnJoin(netBuyer, "NetB")
            bazaar.creditBalance(netSeller, 1_000L)
            bazaar.creditBalance(netBuyer, 10_000L)
            val netListing = auction.listItem(newReq(netSeller, AuctionListingMode.BOTH, 1_000L, 5_000L)).data!!
            assertEquals(900L, users.findByUuid(netSeller)!!.balance)
            assertTrue(auction.placeBid(netListing.listingId, netBuyer, 2_000L).success)
            assertEquals(8_000L, users.findByUuid(netBuyer)!!.balance)
            val netBuyRes = auction.buyNow(netListing.listingId, netBuyer)
            assertTrue(netBuyRes.success, netBuyRes.message)
            assertEquals(5_000L, users.findByUuid(netBuyer)!!.balance, "Existing highest bidder must pay net delta (5000 - 2000 = 3000)")
            val netTax = DynamicParameterRegistry.snapshot().auctionConfig.computeSalesTax(5_000L)
            val (coinsClaimed, coinAmount) = auction.claimAllCoinDeliveries(netSeller)
            assertEquals(1, coinsClaimed)
            assertEquals(5_000L - netTax, coinAmount)
            assertEquals(900L + 5_000L - netTax, users.findByUuid(netSeller)!!.balance)

            val fallbackSeller = UUID.randomUUID()
            users.upsertOnJoin(fallbackSeller, "FallbackS")
            bazaar.creditBalance(fallbackSeller, 50_000L)
            val fbDeliveryId = auction.persistFallbackCancelReturn(
                newReq(fallbackSeller, AuctionListingMode.BIN, 1_000L, 1_000L),
                UUID.randomUUID()
            )
            assertTrue(fbDeliveryId > 0L)
            val fbDeliveries = auction.listAvailableItemDeliveries(fallbackSeller)
            assertEquals(1, fbDeliveries.size)
            assertEquals(AuctionDeliveryReason.AUCTION_CANCEL_RETURN, fbDeliveries.single().reason)
            for (i in 1..20) {
                val r = auction.listItem(newReq(fallbackSeller, AuctionListingMode.BIN, 1_000L, 1_000L))
                assertTrue(r.success, "Fallback cancel-return row must not consume 24h cap (at $i/20): ${r.message}")
                assertTrue(auction.cancelListing(r.data!!.listingId, fallbackSeller).success)
            }
            assertFalse(auction.listItem(newReq(fallbackSeller, AuctionListingMode.BIN, 1_000L, 1_000L)).success)
        }
    }

    @Test
    fun `M-10 custom isSanctionedChecker isolates seller blocking without falling through to defaultIsSanctioned`() = runBlocking {
        openEconomyDb("suit_auc_sanc").use { handle ->
            val users = UserRepository(handle)
            val bazaar = BazaarService(handle)
            val treasury = SqlBackedTreasuryPort(handle).also { it.initTable() }
            val caps = CapabilityRegistry().also {
                it.registerCapability<MothershipTreasuryPort>(treasury)
            }

            val blockedSeller = UUID.randomUUID()
            val cleanSeller = UUID.randomUUID()
            users.upsertOnJoin(blockedSeller, "CustomBlocked")
            users.upsertOnJoin(cleanSeller, "CustomClean")
            bazaar.creditBalance(blockedSeller, 50_000L)
            bazaar.creditBalance(cleanSeller, 50_000L)

            val customAuction = AuctionService(
                db = handle,
                capabilities = caps,
                isSanctionedChecker = { uuid -> uuid == blockedSeller },
                circuitBreakerTrippedChecker = { false to null }
            )
            assertFalse(customAuction.listItem(newReq(blockedSeller, AuctionListingMode.BIN, 1_000L, 1_000L)).success)
            assertTrue(customAuction.listItem(newReq(cleanSeller, AuctionListingMode.BIN, 1_000L, 1_000L)).success)
        }
    }
}
