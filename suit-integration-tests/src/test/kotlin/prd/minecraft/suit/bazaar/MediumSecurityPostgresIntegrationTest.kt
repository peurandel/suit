package prd.minecraft.suit.bazaar

import prd.minecraft.suit.config.BazaarPricingConfig

import prd.minecraft.suit.core.persistence.StaleResolutionAction

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import net.minecraft.SharedConstants
import net.minecraft.server.Bootstrap
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import prd.minecraft.suit.config.DynamicParameterRegistry
import prd.minecraft.suit.config.ParameterAccessTier
import prd.minecraft.suit.database.DatabaseConfig
import prd.minecraft.suit.database.DatabaseHandle
import prd.minecraft.suit.database.UserRepository
import prd.minecraft.suit.exosuit.ExosuitCarrierItem
import prd.minecraft.suit.exosuit.SuitBakedSpec
import prd.minecraft.suit.exosuit.SuitBlueprint
import prd.minecraft.suit.exosuit.SuitBlueprintRegistry
import prd.minecraft.suit.exosuit.SuitService
import java.sql.DriverManager
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicReference

/**
 * Isolated PostgreSQL 16 (`SUIT_TEST_DB_*`) integration & concurrency tests for Medium Security Hardening
 * (`M-8` Bazaar anti-wash/tax/order-cap/batched-summary/single-TX-coin-claim/stale-age-guard,
 *  `M-9` DynamicParameterRegistry concurrent snapshot consistency + tier enforcement,
 *  `M-4/M-9` SuitService persisted `baked_spec_json` immutability across blueprint updates).
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class MediumSecurityPostgresIntegrationTest {
    private class MutableClock(initial: Instant) : Clock() {
        private val current = AtomicReference(initial)
        override fun getZone(): ZoneId = ZoneOffset.UTC
        override fun withZone(zone: ZoneId): Clock = this
        override fun instant(): Instant = current.get()
        fun advanceSeconds(seconds: Long) {
            current.updateAndGet { it.plusSeconds(seconds) }
        }
    }

    private var baseConfig: DatabaseConfig? = null
    private var isolatedSchema: String? = null
    private var handle: DatabaseHandle? = null
    private lateinit var clock: MutableClock
    private lateinit var users: UserRepository
    private lateinit var bazaar: BazaarService
    private lateinit var suits: SuitService

    @BeforeAll
    fun setupIsolatedSchema() {
        SharedConstants.tryDetectVersion()
        Bootstrap.bootStrap()
        val cfg = DatabaseConfig.fromTestEnv()
        assumeTrue(cfg != null, "SUIT_TEST_DB_* is not set; skipping MediumSecurityPostgresIntegrationTest (unverified)")
        baseConfig = cfg

        val schemaName = "suit_med_" + UUID.randomUUID().toString().replace("-", "").take(12)
        isolatedSchema = schemaName
        val dbHandle = DatabaseHandle.connect(cfg!!.copy(schema = schemaName), runMigrations = true)
        handle = dbHandle
        clock = MutableClock(Instant.parse("2026-12-01T00:00:00Z"))
        users = UserRepository(dbHandle)
        bazaar = BazaarService(dbHandle, clock = clock)
        suits = SuitService(dbHandle, clock = clock)
        runBlocking {
            DynamicParameterRegistry.loadFromDatabase(dbHandle)
            SuitBlueprintRegistry.loadFromDatabase(dbHandle)
        }
    }

    @AfterAll
    fun tearDownIsolatedSchema() {
        DynamicParameterRegistry.resetToDefaults()
        SuitBlueprintRegistry.resetToDefaults()
        handle?.close()
        val cfg = baseConfig ?: return
        val schemaName = isolatedSchema ?: return
        DriverManager.getConnection(cfg.jdbcUrl, cfg.username, cfg.password).use { conn ->
            conn.createStatement().use { stmt ->
                stmt.execute("DROP SCHEMA IF EXISTS \"$schemaName\" CASCADE")
            }
        }
    }

    private suspend fun newUser(prefix: String, initialBalance: Long = 0L): UUID {
        val uuid = UUID.randomUUID()
        users.upsertOnJoin(uuid, "${prefix}_${uuid.toString().take(6)}")
        if (initialBalance > 0L) {
            bazaar.creditBalance(uuid, initialBalance)
        }
        return uuid
    }

    private suspend fun newItem(prefix: String): String {
        val itemId = "minecraft:${prefix}_${UUID.randomUUID().toString().take(8)}"
        bazaar.registerItem(itemId, "Test $prefix", "TEST")
        return itemId
    }

    @Test
    fun `M-8 instantBuy and instantSell exclude taker own orders to prevent wash trading`() = runBlocking {
        val itemId = newItem("wash")
        val selfTrader = newUser("self", initialBalance = 5_000L)
        val counterparty = newUser("other", initialBalance = 5_000L)

        // Self-trader posts cheaper SELL @ 10; counterparty posts SELL @ 20
        bazaar.placeSellOrder(selfTrader, itemId, quantity = 5, unitPrice = 10L)
        bazaar.placeSellOrder(counterparty, itemId, quantity = 5, unitPrice = 20L)

        val buyRes = bazaar.instantBuy(selfTrader, itemId, requestedQuantity = 5)
        assertEquals(5, buyRes.filledQuantity)
        assertEquals(100L, buyRes.totalSpent, "Must match counterparty @ 20 and skip own order @ 10")

        // Self-trader posts higher BUY @ 50; counterparty posts BUY @ 30
        bazaar.placeBuyOrder(selfTrader, itemId, quantity = 3, unitPrice = 50L)
        bazaar.placeBuyOrder(counterparty, itemId, quantity = 3, unitPrice = 30L)

        val sellRes = bazaar.instantSell(selfTrader, itemId, requestedQuantity = 3)
        assertEquals(3, sellRes.filledQuantity)
        assertEquals(90L, sellRes.trades.sumOf { it.totalPrice }, "Must match counterparty BUY @ 30 and skip own BUY @ 50")
    }

    @Test
    fun `M-8 CEILING trade tax charges minimum 1 coin on penny trades and preserves conservation`() = runBlocking {
        val taxedBazaar = BazaarService(
            db = requireNotNull(handle),
            clock = clock,
            pricingProvider = { BazaarPricingConfig(storageFeeRatePerHour = 0.0, tradeTaxRate = 0.05) }
        )
        val itemId = newItem("penny")
        val buyer = newUser("buyer", initialBalance = 1_000L)
        val seller = newUser("seller", initialBalance = 0L)

        taxedBazaar.placeBuyOrder(buyer, itemId, quantity = 1, unitPrice = 10L)
        val sellRes = taxedBazaar.instantSell(seller, itemId, requestedQuantity = 1)
        assertEquals(1, sellRes.filledQuantity)
        assertEquals(10L, sellRes.trades.sumOf { it.totalPrice })
        assertEquals(1L, sellRes.trades.sumOf { it.tradeTax }, "5% of 10 coins with CEILING rounding must be 1 coin (no 0-tax bypass)")
        assertEquals(9L, sellRes.totalEarned)
        assertEquals(9L, taxedBazaar.getBalance(seller))
    }

    @Test
    fun `M-8 active order cap prevents unbounded order spam per player`() = runBlocking {
        val itemId = newItem("cap")
        val spammer = newUser("spam", initialBalance = 10_000L)

        val placed = mutableListOf<Long>()
        repeat(BazaarService.MAX_ACTIVE_ORDERS_PER_PLAYER) {
            val order = bazaar.placeSellOrder(spammer, itemId, quantity = 1, unitPrice = 10L)
            placed += order.id
        }

        assertThrows(IllegalArgumentException::class.java) {
            runBlocking {
                bazaar.placeSellOrder(spammer, itemId, quantity = 1, unitPrice = 10L)
            }
        }

        // Cancelling one order frees a slot
        assertNotNull(bazaar.cancelOrder(spammer, placed.first()))
        val replacement = bazaar.placeSellOrder(spammer, itemId, quantity = 1, unitPrice = 10L)
        assertTrue(replacement.id > 0L)
    }

    @Test
    fun `M-8 batched order book summaries and concurrent single-TX claimAllAvailableCoinSettlements`() = runBlocking {
        val itemA = newItem("sum_a")
        val itemB = newItem("sum_b")
        val maker = newUser("maker", initialBalance = 5_000L)
        val taker = newUser("taker", initialBalance = 5_000L)

        bazaar.placeSellOrder(maker, itemA, quantity = 4, unitPrice = 25L)
        bazaar.placeBuyOrder(maker, itemB, quantity = 3, unitPrice = 40L)

        val summaries = bazaar.getAllOrderBookSummaries()
        assertEquals(25L, summaries[itemA]?.bestSellPrice)
        assertEquals(4L, summaries[itemA]?.totalSellVolume)
        assertEquals(40L, summaries[itemB]?.bestBuyPrice)
        assertEquals(3L, summaries[itemB]?.totalBuyVolume)

        // Generate 2 coin settlements for maker by having taker instant-buy itemA twice
        bazaar.instantBuy(taker, itemA, requestedQuantity = 2)
        bazaar.instantBuy(taker, itemA, requestedQuantity = 2)
        val expectedCoins = bazaar.listAvailableSettlementsForOwner(maker)
            .filter { it.kind == SettlementKind.COIN }
            .sumOf { it.coinAmount }
        assertTrue(expectedCoins > 0L)
        val beforeBal = bazaar.getBalance(maker)

        // Race 8 concurrent claimAllAvailableCoinSettlements calls — exact payout must occur once
        val gate = CountDownLatch(1)
        val results = (1..8).map {
            async(Dispatchers.IO) {
                gate.await()
                bazaar.claimAllAvailableCoinSettlements(maker)
            }
        }
        gate.countDown()
        val outcomes = results.awaitAll()
        assertEquals(expectedCoins, outcomes.sumOf { it.second }, "Concurrent coin claim-all must pay exact total once")
        assertEquals(beforeBal + expectedCoins, bazaar.getBalance(maker))
    }

    @Test
    fun `M-8 resolveStaleDelivery enforces minAgeMinutes guard against live DELIVERING rows`() = runBlocking {
        val itemId = newItem("stale_guard")
        val seller = newUser("seller", initialBalance = 0L)
        val order = bazaar.placeSellOrder(seller, itemId, quantity = 2, unitPrice = 50L)
        val cancelRes = requireNotNull(bazaar.cancelOrder(seller, order.id))
        val settlementId = requireNotNull(cancelRes.settlementId)

        val reserved = requireNotNull(bazaar.reserveItemSettlement(seller, settlementId))
        assertEquals(settlementId, reserved.settlementId)

        // Freshly reserved (age 0m): minAgeMinutes=5 must refuse resolution
        assertFalse(
            bazaar.resolveStaleDelivery(settlementId, StaleResolutionAction.REOPEN_AVAILABLE, minAgeMinutes = 5L),
            "Fresh DELIVERING settlement must not be reopened before minAgeMinutes elapses"
        )

        // Advance clock past 5 minutes -> now operator resolution succeeds
        clock.advanceSeconds(360L)
        assertTrue(
            bazaar.resolveStaleDelivery(settlementId, StaleResolutionAction.REOPEN_AVAILABLE, minAgeMinutes = 5L)
        )
    }

    @Test
    fun `M-9 concurrent DynamicParameterRegistry updates preserve both changes in snapshot and enforce tiers`() = runBlocking {
        val db = requireNotNull(handle)
        val actor = newUser("council")

        // Tier enforcement: COUNCIL cannot mutate DEV_DEBUG parameters
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking {
                DynamicParameterRegistry.updateParameter(
                    db = db,
                    paramKey = "physics.flight.hud_interval_ticks",
                    newValue = "5",
                    actorUuid = actor,
                    reason = "unauthorized tier test",
                    allowedTiers = setOf(ParameterAccessTier.COUNCIL)
                )
            }
        }

        // Concurrent updates to two distinct parameters must NOT drop either update in live snapshot
        val gate = CountDownLatch(1)
        val job1 = async(Dispatchers.IO) {
            gate.await()
            DynamicParameterRegistry.updateParameter(
                db = db,
                paramKey = "bazaar.trade_tax_rate",
                newValue = "0.08",
                actorUuid = actor,
                reason = "concurrent-1"
            )
        }
        val job2 = async(Dispatchers.IO) {
            gate.await()
            DynamicParameterRegistry.updateParameter(
                db = db,
                paramKey = "bazaar.storage_fee_rate_per_hour",
                newValue = "0.02",
                actorUuid = actor,
                reason = "concurrent-2"
            )
        }
        gate.countDown()
        awaitAll(job1, job2)

        val live = DynamicParameterRegistry.snapshot()
        assertEquals(0.08, live.bazaarPricing.tradeTaxRate, 1e-9, "Concurrent update 1 must remain visible in snapshot")
        assertEquals(0.02, live.bazaarPricing.storageFeeRatePerHour, 1e-9, "Concurrent update 2 must remain visible in snapshot")
    }

    @Test
    fun `M-4 and M-9 SuitService persists mint-time baked_spec_json across blueprint updates on claim`() = runBlocking {
        val db = requireNotNull(handle)
        val owner = newUser("pilot")

        val bpV1 = SuitBlueprint(
            blueprintId = "vintage_test_bp",
            revision = 1,
            displayName = "Vintage Prototype V1",
            purchasePrice = 10_000L,
            bakedSpec = SuitBakedSpec.STANDARD_MK1.copy(maxFuel = 4_200, maxImpulseCharges = 4)
        )
        val savedV1 = SuitBlueprintRegistry.registerOrUpdateBlueprint(db, bpV1)
        val minted = suits.mintSuitFromBlueprint(owner, savedV1)

        // Update/nerf the blueprint to rev 2 BEFORE the player claims their pending suit
        val bpV2 = bpV1.copy(
            displayName = "Nerfed Prototype V2",
            bakedSpec = SuitBakedSpec.STANDARD_MK1.copy(maxFuel = 900, maxImpulseCharges = 1)
        )
        SuitBlueprintRegistry.registerOrUpdateBlueprint(db, bpV2)

        val reservation = requireNotNull(suits.reserveSuitDelivery(owner, minted.suitUuid))
        val claimedData = ExosuitCarrierItem.buildCarrierDataFromReservation(reservation)

        assertEquals(1, claimedData.identity.blueprintRevision)
        assertEquals("Vintage Prototype V1", claimedData.identity.displayName)
        assertEquals(4_200, claimedData.bakedSpec.maxFuel, "Claimed suit must preserve mint-time baked_spec_json (INV-SPEC-IMMUTABLE)")
        assertEquals(4, claimedData.bakedSpec.maxImpulseCharges)
    }
}
