package prd.minecraft.suit.bazaar

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import prd.minecraft.suit.core.CoreModuleBootstrap
import prd.minecraft.suit.database.DatabaseConfig
import prd.minecraft.suit.database.DatabaseHandle
import prd.minecraft.suit.database.UserRepository
import prd.minecraft.suit.database.jdbcConnection
import java.sql.DriverManager
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicReference

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class BazaarOrderTtlConcurrencyPostgresIntegrationTest {
    private class MutableClock(initial: Instant) : Clock() {
        private val current = AtomicReference(initial)
        override fun getZone() = ZoneOffset.UTC
        override fun withZone(zone: java.time.ZoneId) = this
        override fun instant(): Instant = current.get()
        fun advanceDays(days: Long) {
            current.updateAndGet { it.plus(Duration.ofDays(days)) }
        }
    }

    private var baseConfig: DatabaseConfig? = null
    private var isolatedSchema: String? = null
    private var handle: DatabaseHandle? = null
    private lateinit var clock: MutableClock
    private lateinit var users: UserRepository
    private lateinit var service: BazaarService

    @BeforeAll
    fun setupIsolatedSchema() {
        val cfg = DatabaseConfig.fromTestEnv()
        assumeTrue(cfg != null, "SUIT_TEST_DB_* is not set; skipping Bazaar TTL PostgreSQL concurrency tests")
        baseConfig = cfg

        val schemaName = "suit_baz_ttl_" + UUID.randomUUID().toString().replace("-", "").take(10)
        isolatedSchema = schemaName
        val dbHandle = DatabaseHandle.connect(
            cfg!!.copy(schema = schemaName),
            runMigrations = true,
            migrationSpecs = listOf(
                CoreModuleBootstrap.MIGRATION_SPEC,
                EconomyModule.MIGRATION_SPEC
            )
        )
        handle = dbHandle
        clock = MutableClock(Instant.parse("2026-12-01T00:00:00Z"))
        users = UserRepository(dbHandle)
        service = BazaarService(dbHandle, clock = clock)
    }

    @AfterAll
    fun tearDownIsolatedSchema() {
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
            service.creditBalance(uuid, initialBalance)
        }
        return uuid
    }

    private suspend fun newItem(prefix: String): String {
        val itemId = "suit:${prefix}_${UUID.randomUUID().toString().take(8)}"
        service.registerItem(itemId, "TTL Test $prefix", "TEST")
        return itemId
    }

    @Test
    fun `INV-BAZ-TTL 8-way concurrent expireDueOrders settles BUY and SELL orders once with zero storage fee`() = runBlocking {
        val itemId = newItem("expire_only")
        val buyer = newUser("expBuyer", initialBalance = 10_000L)
        val seller = newUser("expSeller", initialBalance = 0L)

        val buyOrder = service.placeBuyOrder(buyer, itemId, quantity = 100, unitPrice = 50L)!!
        val sellOrder = service.placeSellOrder(seller, itemId, quantity = 100, unitPrice = 60L)
        assertEquals(5_000L, service.getBalance(buyer))

        val farFuture = clock.instant().plus(Duration.ofDays(30))
        val barrier = CountDownLatch(1)
        val expiredCounts = (1..8).map {
            async(Dispatchers.IO) {
                barrier.await()
                service.expireDueOrders(batchLimit = 50, nowOverride = farFuture)
            }
        }.also { barrier.countDown() }.awaitAll()

        assertEquals(2, expiredCounts.sum(), "Exactly 2 due orders must be expired once across 8 concurrent sweepers")

        val finalBuy = service.getOrder(buyOrder.id)!!
        val finalSell = service.getOrder(sellOrder.id)!!
        assertEquals(OrderStatus.EXPIRED, finalBuy.status)
        assertEquals(OrderStatus.EXPIRED, finalSell.status)

        val buySettlements = service.listSettlementsForOwner(buyer)
        assertEquals(1, buySettlements.size)
        assertEquals(SettlementReason.EXPIRE_BUY_REFUND, buySettlements.first().reason)
        assertEquals(5_000L, buySettlements.first().coinAmount, "EXPIRE_BUY_REFUND must refund 100% with zero fee")

        val sellSettlements = service.listSettlementsForOwner(seller)
        assertEquals(1, sellSettlements.size)
        assertEquals(SettlementReason.EXPIRE_SELL_RETURN, sellSettlements.first().reason)
        assertEquals(100, sellSettlements.first().itemAmount, "EXPIRE_SELL_RETURN must return 100% with zero storage fee")

        val escrow = service.getEscrowForOrder(sellOrder.id)!!
        assertEquals(0, escrow.remainingQty)
        assertEquals(EscrowStatus.RELEASED, escrow.status)
    }

    @Test
    fun `INV-BAZ-TTL and INV-CONS-001 12-way race between expireDueOrders, cancelOrder, and instantBuy-instantSell preserves strict conservation`() = runBlocking {
        val itemId = newItem("expire_race")
        val initialBuyerCoins = 10_000L
        val buyer = newUser("raceBuyer", initialBalance = initialBuyerCoins)
        val seller = newUser("raceSeller", initialBalance = 0L)
        val taker = newUser("raceTaker", initialBalance = 50_000L)

        val buyOrder = service.placeBuyOrder(buyer, itemId, quantity = 100, unitPrice = 50L)!!
        val sellOrder = service.placeSellOrder(seller, itemId, quantity = 100, unitPrice = 60L)
        val farFuture = clock.instant().plus(Duration.ofDays(30))

        val barrier = CountDownLatch(1)
        val expiryJobs = (1..4).map {
            async(Dispatchers.IO) {
                barrier.await()
                service.expireDueOrders(batchLimit = 50, nowOverride = farFuture)
            }
        }
        val cancelBuyJobs = (1..2).map {
            async(Dispatchers.IO) {
                barrier.await()
                service.cancelOrder(buyer, buyOrder.id)
            }
        }
        val cancelSellJobs = (1..2).map {
            async(Dispatchers.IO) {
                barrier.await()
                service.cancelOrder(seller, sellOrder.id)
            }
        }
        val instantSellJobs = (1..2).map {
            async(Dispatchers.IO) {
                barrier.await()
                service.instantSell(taker, itemId, requestedQuantity = 20)
            }
        }
        val instantBuyJobs = (1..2).map {
            async(Dispatchers.IO) {
                barrier.await()
                service.instantBuy(taker, itemId, requestedQuantity = 20)
            }
        }

        barrier.countDown()
        expiryJobs.awaitAll()
        val cancelBuyResults = cancelBuyJobs.awaitAll().filterNotNull()
        val cancelSellResults = cancelSellJobs.awaitAll().filterNotNull()
        val instantSellResults = instantSellJobs.awaitAll()
        val instantBuyResults = instantBuyJobs.awaitAll()

        val finalBuy = service.getOrder(buyOrder.id)!!
        val finalSell = service.getOrder(sellOrder.id)!!
        assertTrue(finalBuy.status != OrderStatus.ACTIVE, "Expired/cancelled/filled BUY order must not remain ACTIVE")
        assertTrue(finalSell.status != OrderStatus.ACTIVE, "Expired/cancelled/filled SELL order must not remain ACTIVE")

        // Never allow duplicate cancel victories
        assertTrue(cancelBuyResults.size <= 1, "At most one cancelOrder can win on BUY order")
        assertTrue(cancelSellResults.size <= 1, "At most one cancelOrder can win on SELL order")

        // Verify BUY settlement uniqueness & exact coin conservation
        val buySettlements = service.listSettlementsForOwner(buyer)
        val terminalBuyRefunds = buySettlements.filter {
            it.reason == SettlementReason.EXPIRE_BUY_REFUND || it.reason == SettlementReason.CANCEL_BUY_REFUND
        }
        val expectedRemainingBuy = 100 - finalBuy.filledAmount
        if (expectedRemainingBuy > 0) {
            assertEquals(1, terminalBuyRefunds.size, "Remaining BUY coins must produce exactly 1 terminal refund settlement")
            assertEquals(expectedRemainingBuy * 50L, terminalBuyRefunds.first().coinAmount)
        } else {
            assertEquals(0, terminalBuyRefunds.size)
        }
        val buyerItemsSettled = buySettlements.filter { it.reason == SettlementReason.MAKER_BUY_ITEMS }.sumOf { it.itemAmount }
        val takerSoldTotal = instantSellResults.sumOf { it.filledQuantity }
        assertEquals(finalBuy.filledAmount, takerSoldTotal)
        assertEquals(finalBuy.filledAmount, buyerItemsSettled)
        assertEquals(
            initialBuyerCoins,
            service.getBalance(buyer) + terminalBuyRefunds.sumOf { it.coinAmount } + finalBuy.filledAmount * 50L
        )

        // Verify SELL escrow & item conservation
        val escrow = service.getEscrowForOrder(sellOrder.id)
        assertNotNull(escrow)
        assertEquals(0, escrow!!.remainingQty)
        assertEquals(EscrowStatus.RELEASED, escrow.status)

        val sellSettlements = service.listSettlementsForOwner(seller)
        val terminalSellReturns = sellSettlements.filter {
            it.reason == SettlementReason.EXPIRE_SELL_RETURN || it.reason == SettlementReason.CANCEL_SELL_RETURN
        }
        val expectedRemainingSell = 100 - finalSell.filledAmount
        if (expectedRemainingSell > 0) {
            assertEquals(1, terminalSellReturns.size, "Remaining SELL items must produce exactly 1 terminal return settlement")
            assertEquals(expectedRemainingSell, terminalSellReturns.first().itemAmount)
        } else {
            assertEquals(0, terminalSellReturns.size)
        }
        val takerBoughtTotal = instantBuyResults.sumOf { it.filledQuantity }
        assertEquals(finalSell.filledAmount, takerBoughtTotal)
        assertEquals(100, finalSell.filledAmount + terminalSellReturns.sumOf { it.itemAmount })

        // Sanity check: confirm database rows match total order count with zero orphaned locks
        handle!!.readOnlyJdbc { conn ->
            conn.prepareStatement("SELECT COUNT(*) FROM bazaar_escrow_ledger WHERE order_id = ? AND remaining_qty <> 0").use { st ->
                st.setLong(1, sellOrder.id)
                st.executeQuery().use { rs ->
                    assertTrue(rs.next())
                    assertEquals(0, rs.getInt(1))
                }
            }
        }

        // L-08: expiring due orders invalidates BazaarReadGuard market cache
        val expBuyer = UUID.randomUUID()
        users.upsertOnJoin(expBuyer, "ExpireCacheBuyer")
        service.creditBalance(expBuyer, 10_000L)
        service.registerItem("minecraft:gold_ingot", "Gold", "METALS", active = true)
        service.placeBuyOrder(expBuyer, "minecraft:gold_ingot", 10, 50L)!!
        BazaarReadGuard.invalidateMarketCache()
        var cacheHits = 0
        BazaarReadGuard.loadOrFetchMarketSnapshot(bypassCache = false, { 1_000L }) {
            cacheHits++
            emptyList()
        }
        BazaarReadGuard.loadOrFetchMarketSnapshot(bypassCache = false, { 1_000L }) {
            cacheHits++
            emptyList()
        }
        assertEquals(1, cacheHits)

        clock.advanceDays(15)
        val expiredCount = service.expireDueOrders(batchLimit = 20)
        assertTrue(expiredCount >= 1)
        BazaarReadGuard.loadOrFetchMarketSnapshot(bypassCache = false, { 1_000L }) {
            cacheHits++
            emptyList()
        }
        assertEquals(2, cacheHits, "expireDueOrders must invalidate BazaarReadGuard market cache when orders expire")
    }
}
