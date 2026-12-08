package prd.minecraft.suit.bazaar

import prd.minecraft.suit.config.BazaarPricingConfig

import prd.minecraft.suit.core.SuitCoreRuntime
import prd.minecraft.suit.core.module.registerCapability
import prd.minecraft.suit.core.persistence.OpsCircuitBreakerGate
import prd.minecraft.suit.core.persistence.StaleResolutionAction

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import prd.minecraft.suit.database.DatabaseConfig
import prd.minecraft.suit.database.DatabaseHandle
import prd.minecraft.suit.database.UserRepository
import java.sql.DriverManager
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicReference

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class BazaarPostgresConcurrencyIntegrationTest {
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
    private lateinit var users: UserRepository
    private lateinit var service: BazaarService

    @BeforeAll
    fun setupIsolatedSchema() {
        val cfg = DatabaseConfig.fromTestEnv()
        assumeTrue(cfg != null, "SUIT_TEST_DB_* is not set; skipping Bazaar PostgreSQL integration tests (unverified)")
        baseConfig = cfg

        val schemaName = "suit_bazaar_" + UUID.randomUUID().toString().replace("-", "").take(12)
        isolatedSchema = schemaName
        val dbHandle = DatabaseHandle.connect(cfg!!.copy(schema = schemaName), runMigrations = true)
        handle = dbHandle
        users = UserRepository(dbHandle)
        service = BazaarService(dbHandle)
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
        service.registerItem(itemId, "Test $prefix", "TEST")
        return itemId
    }

    @Test
    fun `INV-CONS-004 concurrent fills cannot overfill an order`() = runBlocking {
        val itemId = newItem("overfill")
        val maker = newUser("maker")
        val order = service.placeSellOrder(maker, itemId, quantity = 100, unitPrice = 50L)

        val takers = (1..10).map { idx -> newUser("taker$idx", initialBalance = 10_000L) }
        val startLatch = CountDownLatch(1)

        val results = takers.map { taker ->
            async(Dispatchers.IO) {
                startLatch.await()
                service.instantBuy(taker, itemId, requestedQuantity = 30)
            }
        }
        startLatch.countDown()
        val completed = results.awaitAll()

        val totalFilled = completed.sumOf { it.filledQuantity }
        val totalSpent = completed.sumOf { it.totalSpent }
        assertEquals(100, totalFilled)
        assertEquals(5_000L, totalSpent)

        val finalOrder = requireNotNull(service.getOrder(order.id))
        assertEquals(100, finalOrder.filledAmount)
        assertEquals(OrderStatus.FILLED, finalOrder.status)

        val escrow = requireNotNull(service.getEscrowForOrder(order.id))
        assertEquals(0, escrow.remainingQty)
        assertEquals(EscrowStatus.CONSUMED, escrow.status)

        val trades = service.listTradesForOrder(order.id)
        assertEquals(100, trades.sumOf { it.quantity })
        assertEquals(5_000L, trades.sumOf { it.totalPrice })
    }

    @Test
    fun `INV-CNC-001 match vs cancel serializes escrow exactly once`() = runBlocking {
        // 30 BUY iterations + 30 SELL iterations under tight concurrent race
        repeat(30) { iter ->
            val itemId = newItem("race_buy_$iter")
            val maker = newUser("mb$iter", initialBalance = 5_000L)
            val taker = newUser("tb$iter")
            val order = requireNotNull(service.placeBuyOrder(maker, itemId, quantity = 50, unitPrice = 100L))

            val latch = CountDownLatch(1)
            val matchJob = async(Dispatchers.IO) {
                latch.await()
                service.instantSell(taker, itemId, requestedQuantity = 50)
            }
            val cancelJob = async(Dispatchers.IO) {
                latch.await()
                service.cancelOrder(maker, order.id)
            }
            latch.countDown()

            val sellResult = matchJob.await()
            val cancelResult = cancelJob.await()
            val refundedQty = cancelResult?.refundedQuantity ?: 0

            assertEquals(50, sellResult.filledQuantity + refundedQty, "BUY race iteration $iter violated conservation")
            assertEquals(5_000L, sellResult.totalEarned + (cancelResult?.refundedCoins ?: 0L))
        }

        repeat(30) { iter ->
            val itemId = newItem("race_sell_$iter")
            val maker = newUser("ms$iter")
            val taker = newUser("ts$iter", initialBalance = 5_000L)
            val order = service.placeSellOrder(maker, itemId, quantity = 50, unitPrice = 100L)

            val latch = CountDownLatch(1)
            val matchJob = async(Dispatchers.IO) {
                latch.await()
                service.instantBuy(taker, itemId, requestedQuantity = 50)
            }
            val cancelJob = async(Dispatchers.IO) {
                latch.await()
                service.cancelOrder(maker, order.id)
            }
            latch.countDown()

            val buyResult = matchJob.await()
            val cancelResult = cancelJob.await()
            val refundedQty = cancelResult?.refundedQuantity ?: 0

            assertEquals(50, buyResult.filledQuantity + refundedQty, "SELL race iteration $iter violated conservation")
            val escrow = requireNotNull(service.getEscrowForOrder(order.id))
            assertEquals(0, escrow.remainingQty)
        }
    }

    @Test
    fun `INV-CNC-002 concurrent buy orders across items cannot overspend balance`() = runBlocking {
        val buyer = newUser("whale", initialBalance = 1_000L)
        val items = (1..10).map { idx -> newItem("multi_item_$idx") }
        val latch = CountDownLatch(1)

        val placed = items.map { itemId ->
            async(Dispatchers.IO) {
                latch.await()
                service.placeBuyOrder(buyer, itemId, quantity = 6, unitPrice = 100L)
            }
        }
        latch.countDown()
        val orders = placed.awaitAll().filterNotNull()

        assertEquals(1, orders.size, "Exactly one 600-coin order should succeed from a 1000-coin balance")
        assertEquals(400L, service.getBalance(buyer))
    }

    @Test
    fun `INV-CNC-003 concurrent item settlement claims deliver once and reject non-owners`() = runBlocking {
        val itemId = newItem("item_claim")
        val owner = newUser("owner")
        val intruder = newUser("intruder")
        val settlementId = service.createFallbackItemSettlement(
            ownerUuid = owner,
            itemId = itemId,
            quantity = 64,
            reason = SettlementReason.INSTANT_BUY_REMAINDER
        )

        val latch = CountDownLatch(1)
        val ownerAttempts = (1..20).map {
            async(Dispatchers.IO) {
                latch.await()
                service.reserveItemSettlement(owner, settlementId)
            }
        }
        val intruderAttempts = (1..5).map {
            async(Dispatchers.IO) {
                latch.await()
                service.reserveItemSettlement(intruder, settlementId)
            }
        }
        latch.countDown()

        val ownerReservations = ownerAttempts.awaitAll().filterNotNull()
        val intruderReservations = intruderAttempts.awaitAll().filterNotNull()

        assertEquals(1, ownerReservations.size)
        assertEquals(0, intruderReservations.size)

        // Partial delivery (40 of 64) splits a child AVAILABLE settlement of 24 with parent_settlement_id (INV-CONS-006, A-04)
        val reservation = ownerReservations.single()
        val completion = requireNotNull(
            service.finishItemDelivery(reservation.settlementId, reservation.deliveryToken, deliveredQuantity = 40)
        )
        assertEquals(40, completion.deliveredQuantity)
        assertFalse(completion.releasedToAvailable)
        assertNotNull(completion.remainderSettlementId)

        val allSettlements = service.listSettlementsForOwner(owner)
        assertEquals(2, allSettlements.size)
        val original = allSettlements.first { it.id == settlementId }
        val remainder = allSettlements.first { it.id == completion.remainderSettlementId }

        assertEquals(SettlementStatus.DELIVERED, original.status)
        assertEquals(64, original.initialItemAmount)
        assertEquals(40, original.itemAmount)

        assertEquals(SettlementStatus.AVAILABLE, remainder.status)
        assertEquals(settlementId, remainder.parentSettlementId)
        assertEquals(24, remainder.initialItemAmount)
        assertEquals(24, remainder.itemAmount)
    }

    @Test
    fun `INV-CNC-005 concurrent coin settlement claims credit balance exactly once`() = runBlocking {
        val itemId = newItem("coin_claim")
        val maker = newUser("seller")
        val taker = newUser("buyer", initialBalance = 5_000L)
        service.placeSellOrder(maker, itemId, quantity = 50, unitPrice = 100L)
        service.instantBuy(taker, itemId, requestedQuantity = 50)

        val settlement = service.listSettlementsForOwner(maker).single()
        val intruder = newUser("thief")
        val latch = CountDownLatch(1)

        val ownerClaims = (1..20).map {
            async(Dispatchers.IO) {
                latch.await()
                service.claimCoinSettlement(maker, settlement.id)
            }
        }
        val intruderClaims = (1..5).map {
            async(Dispatchers.IO) {
                latch.await()
                service.claimCoinSettlement(intruder, settlement.id)
            }
        }
        latch.countDown()

        assertEquals(1, ownerClaims.awaitAll().filterNotNull().size)
        assertEquals(0, intruderClaims.awaitAll().filterNotNull().size)
        assertEquals(5_000L, service.getBalance(maker))
    }

    @Test
    fun `INV-CONS-002 partial fill then cancel refunds only remainder`() = runBlocking {
        val buyItem = newItem("partial_buy")
        val buyer = newUser("pbuyer", initialBalance = 10_000L)
        val seller = newUser("pseller")

        val buyOrder = requireNotNull(service.placeBuyOrder(buyer, buyItem, quantity = 10, unitPrice = 1_000L))
        assertEquals(0L, service.getBalance(buyer))

        val sellResult = service.instantSell(seller, buyItem, requestedQuantity = 4)
        assertEquals(4, sellResult.filledQuantity)
        assertEquals(4_000L, sellResult.totalEarned)

        val cancelBuy = requireNotNull(service.cancelOrder(buyer, buyOrder.id))
        assertEquals(6, cancelBuy.refundedQuantity)
        assertEquals(6_000L, cancelBuy.refundedCoins)
        assertEquals(10_000L, sellResult.totalEarned + cancelBuy.refundedCoins)

        // SELL side partial fill then cancel (INV-CONS-003)
        val sellItem = newItem("partial_sell")
        val sellMaker = newUser("smaker")
        val buyTaker = newUser("btaker", initialBalance = 10_000L)
        val sellOrder = service.placeSellOrder(sellMaker, sellItem, quantity = 10, unitPrice = 500L)

        val buyRes = service.instantBuy(buyTaker, sellItem, requestedQuantity = 3)
        assertEquals(3, buyRes.filledQuantity)
        assertEquals(7, service.getEscrowForOrder(sellOrder.id)?.remainingQty)

        val cancelSell = requireNotNull(service.cancelOrder(sellMaker, sellOrder.id))
        assertEquals(7, cancelSell.refundedQuantity)
        assertEquals(EscrowStatus.RELEASED, service.getEscrowForOrder(sellOrder.id)?.status)
        assertEquals(0, service.getEscrowForOrder(sellOrder.id)?.remainingQty)
    }

    @Test
    fun `INV-IDN-002 and INV-IDN-003 active orders survive database reconnect and match offline`() = runBlocking {
        val cfg = requireNotNull(baseConfig)
        val schemaName = requireNotNull(isolatedSchema)
        val itemId = newItem("restart")
        val maker = newUser("offline_maker", initialBalance = 2_000L)
        val taker = newUser("online_taker")
        val buyOrder = requireNotNull(service.placeBuyOrder(maker, itemId, quantity = 20, unitPrice = 100L))

        // Open an independent handle simulating a fresh server process after restart
        DatabaseHandle.connect(cfg.copy(schema = schemaName), runMigrations = false).use { restartedHandle ->
            val restartedService = BazaarService(restartedHandle)
            val persisted = requireNotNull(restartedService.getOrder(buyOrder.id))
            assertEquals(OrderStatus.ACTIVE, persisted.status)

            val sellResult = restartedService.instantSell(taker, itemId, requestedQuantity = 20)
            assertEquals(20, sellResult.filledQuantity)
            assertEquals(2_000L, sellResult.totalEarned)

            val makerSettlement = restartedService.listSettlementsForOwner(maker).single()
            assertEquals(SettlementKind.ITEM, makerSettlement.kind)
            assertEquals(20, makerSettlement.itemAmount)
            assertEquals(SettlementStatus.AVAILABLE, makerSettlement.status)
        }
    }

    @Test
    fun `INV-CNC-005 stale DELIVERING is audited without auto-reissue and resolved explicitly`() = runBlocking {
        val db = requireNotNull(handle)
        val clock = MutableClock(Instant.parse("2026-11-26T12:00:00Z"))
        val clockedService = BazaarService(db, clock = clock)

        val itemId = newItem("stale_item")
        val owner = newUser("stale_owner")
        val settlementId = clockedService.createFallbackItemSettlement(
            ownerUuid = owner,
            itemId = itemId,
            quantity = 16,
            reason = SettlementReason.INSTANT_BUY_REMAINDER
        )

        val reservation = requireNotNull(clockedService.reserveItemSettlement(owner, settlementId))
        assertTrue(clockedService.findStaleDeliveries(olderThanMinutes = 5).none { it.id == settlementId })

        clock.advanceSeconds(10 * 60)
        val stale = clockedService.findStaleDeliveries(olderThanMinutes = 5)
        assertTrue(stale.any { it.id == settlementId })

        // Still cannot be auto-reissued or reserved again
        assertNull(clockedService.reserveItemSettlement(owner, settlementId))

        // Explicit operator recovery: reopen to AVAILABLE invalidates old token and permits fresh claim
        assertTrue(clockedService.resolveStaleDelivery(settlementId, StaleResolutionAction.REOPEN_AVAILABLE))
        assertNull(clockedService.finishItemDelivery(settlementId, reservation.deliveryToken, deliveredQuantity = 16))

        val freshReservation = requireNotNull(clockedService.reserveItemSettlement(owner, settlementId))
        assertTrue(clockedService.resolveStaleDelivery(freshReservation.settlementId, StaleResolutionAction.CONFIRM_DELIVERED))
        val finalRow = clockedService.listSettlementsForOwner(owner).single { it.id == settlementId }
        assertEquals(SettlementStatus.DELIVERED, finalRow.status)
    }

    @Test
    fun `lazy storage fee deducts elapsed hours capped at gross proceeds without eroding balance`() = runBlocking {
        val db = requireNotNull(handle)
        val clock = MutableClock(Instant.parse("2026-11-26T00:00:00Z"))
        val feeService = BazaarService(
            db = db,
            pricingConfig = BazaarPricingConfig(storageFeeRatePerHour = 0.10),
            clock = clock
        )

        val itemId = newItem("storage_fee")
        val maker = newUser("fee_maker", initialBalance = 500L)
        val taker = newUser("fee_taker", initialBalance = 20_000L)
        val order = feeService.placeSellOrder(maker, itemId, quantity = 20, unitPrice = 100L)

        // Fill 10 items after 3 hours -> gross 1,000, fee 300, net 700
        clock.advanceSeconds(3 * 3600)
        feeService.instantBuy(taker, itemId, requestedQuantity = 10)

        // Fill remaining 10 items after 20 total hours -> gross 1,000, fee capped at 1,000, net 0
        clock.advanceSeconds(17 * 3600)
        feeService.instantBuy(taker, itemId, requestedQuantity = 10)

        val trades = feeService.listTradesForOrder(order.id)
        assertEquals(2, trades.size)
        assertEquals(300L, trades[0].storageFee)
        assertEquals(1_000L, trades[1].storageFee)

        val settlements = feeService.listSettlementsForOwner(maker)
        assertEquals(1, settlements.size)
        assertEquals(700L, settlements.single().coinAmount)
        // Maker's existing balance (500) was never eroded by storage fees (INV-CONS-004, INV-IDN-002)
        assertEquals(500L, feeService.getBalance(maker))
    }

    @Test
    fun `A-10 BAZAAR_TRADING gate blocks item settlement reservation and fails open when unregistered`() {
        runBlocking {
            val db = requireNotNull(handle)
            val svc = BazaarService(db)
            val itemId = newItem("gate_settlement")
            val owner = newUser("gate_owner")
            val settlementId = svc.createFallbackItemSettlement(
                ownerUuid = owner,
                itemId = itemId,
                quantity = 8,
                reason = SettlementReason.INSTANT_BUY_REMAINDER
            )

            val trippedGate = object : OpsCircuitBreakerGate {
                override fun isTripped(gateKey: String): Boolean = gateKey == OpsCircuitBreakerGate.GATE_BAZAAR_TRADING
                override fun reasonOf(gateKey: String): String? = if (isTripped(gateKey)) "stale audit" else null
            }
            SuitCoreRuntime.capabilities.registerCapability<OpsCircuitBreakerGate>(trippedGate)
            try {
                assertThrows(IllegalStateException::class.java) {
                    runBlocking { svc.reserveItemSettlement(owner, settlementId) }
                }
                assertThrows(IllegalStateException::class.java) {
                    runBlocking { svc.reserveItemSettlementsBatch(owner, listOf(settlementId)) }
                }
                val stillAvailable = svc.listSettlementsForOwner(owner).single { it.id == settlementId }
                assertEquals(SettlementStatus.AVAILABLE, stillAvailable.status)
            } finally {
                SuitCoreRuntime.capabilities.unregister(OpsCircuitBreakerGate::class.java, trippedGate)
            }

            // Fail-open when OpsCircuitBreakerGate capability is absent
            val reserved = requireNotNull(svc.reserveItemSettlement(owner, settlementId))
            assertEquals(settlementId, reserved.settlementId)
        }
    }
}

