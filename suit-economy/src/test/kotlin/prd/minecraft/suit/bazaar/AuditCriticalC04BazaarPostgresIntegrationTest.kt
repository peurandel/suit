package prd.minecraft.suit.bazaar

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import prd.minecraft.suit.database.DatabaseConfig
import prd.minecraft.suit.database.DatabaseHandle
import prd.minecraft.suit.database.UserRepository
import java.sql.DriverManager
import java.util.UUID
import java.util.concurrent.CountDownLatch

class AuditCriticalC04BazaarPostgresIntegrationTest {
    companion object {
        private var baseConfig: DatabaseConfig? = null
        private var isolatedSchema: String? = null
        private var handle: DatabaseHandle? = null
        private lateinit var users: UserRepository
        private lateinit var bazaar: BazaarService

        @JvmStatic
        @BeforeAll
        fun setUpDatabase() = runBlocking {
            val cfg = DatabaseConfig.fromTestEnv()
            assumeTrue(cfg != null, "PostgreSQL test env (SUIT_TEST_DB_URL) not configured")
            val schemaName = "suit_c04_${UUID.randomUUID().toString().replace("-", "").take(12)}"
            baseConfig = cfg
            isolatedSchema = schemaName
            val connected = DatabaseHandle.connect(cfg!!.copy(schema = schemaName), runMigrations = true)
            handle = connected
            users = UserRepository(connected)
            bazaar = BazaarService(connected)
        }

        @JvmStatic
        @AfterAll
        fun tearDownDatabase() {
            handle?.close()
            val cfg = baseConfig ?: return
            val schemaName = isolatedSchema ?: return
            runCatching {
                DriverManager.getConnection(cfg.jdbcUrl, cfg.username, cfg.password).use { conn ->
                    conn.createStatement().use { st ->
                        st.execute("DROP SCHEMA IF EXISTS \"$schemaName\" CASCADE")
                    }
                }
            }
        }
    }

    private suspend fun newUser(prefix: String, balance: Long = 0L): UUID {
        val id = UUID.randomUUID()
        users.upsertOnJoin(id, "${prefix}_${id.toString().take(6)}")
        if (balance > 0L) bazaar.creditBalance(id, balance)
        return id
    }

    private suspend fun newItem(prefix: String): String {
        val id = "minecraft:${prefix}_${UUID.randomUUID().toString().take(8)}"
        bazaar.registerItem(id, "Item $prefix", "TEST", active = true)
        return id
    }

    @Test
    fun `C-04 INV-CONS-006 INV-INST-005 concurrent instantSell atomically persists DELIVERING return settlements and conserves all items`() = runBlocking {
        val itemId = newItem("atomic_sell")
        val buyer = newUser("buyer", balance = 4_000L)
        assertNotNull(bazaar.placeBuyOrder(buyer, itemId, quantity = 40, unitPrice = 100L))

        val sellers = (1..10).map { idx -> newUser("seller_$idx") }
        val latch = CountDownLatch(1)
        val results = sellers.map { seller ->
            async(Dispatchers.IO) {
                latch.await()
                seller to bazaar.instantSell(
                    takerUuid = seller,
                    itemId = itemId,
                    requestedQuantity = 10,
                    idempotencyKey = UUID.randomUUID()
                )
            }
        }
        latch.countDown()
        val completed = results.awaitAll()

        val totalFilled = completed.sumOf { it.second.filledQuantity }
        val totalUnfilled = completed.sumOf { it.second.unfilledQuantity }
        assertEquals(40, totalFilled, "Total filled must match exact BUY order depth")
        assertEquals(60, totalUnfilled, "Total unfilled must conserve remaining submitted items")
        assertEquals(100, totalFilled + totalUnfilled)

        // Every seller with unfilled > 0 MUST already have a durable DELIVERING INSTANT_SELL_RETURN row in PostgreSQL!
        for ((sellerUuid, sellRes) in completed) {
            if (sellRes.unfilledQuantity > 0) {
                val res = requireNotNull(sellRes.returnReservation) {
                    "Unfilled instantSell (${sellRes.unfilledQuantity}) must atomically persist DELIVERING returnReservation"
                }
                assertEquals(sellRes.unfilledQuantity, res.itemAmount)
                val row = bazaar.listSettlementsForOwner(sellerUuid).single { it.id == res.settlementId }
                assertEquals(SettlementReason.INSTANT_SELL_RETURN, row.reason)
                assertEquals(SettlementStatus.DELIVERING, row.status)
                assertEquals(res.deliveryToken, row.deliveryToken)
            } else {
                assertNull(sellRes.returnReservation)
            }
        }

        // Simulate shutdown/disconnect on first unfilled seller (delivered = 0 -> released to AVAILABLE -> recoverable)
        val (dcSeller, dcRes) = completed.first { it.second.unfilledQuantity > 0 }
        val dcReservation = requireNotNull(dcRes.returnReservation)
        val released = requireNotNull(
            bazaar.finishItemDelivery(dcReservation.settlementId, dcReservation.deliveryToken, deliveredQuantity = 0)
        )
        assertTrue(released.releasedToAvailable)
        val reclaimed = requireNotNull(bazaar.reserveItemSettlement(dcSeller, dcReservation.settlementId))
        val done = requireNotNull(
            bazaar.finishItemDelivery(reclaimed.settlementId, reclaimed.deliveryToken, deliveredQuantity = reclaimed.itemAmount)
        )
        assertEquals(dcRes.unfilledQuantity, done.deliveredQuantity)

        // Simulate partial return on another unfilled seller -> remainder preserved as child AVAILABLE row
        val (partialSeller, partialRes) = completed.last { it.second.unfilledQuantity >= 2 && it.first != dcSeller }
        val partialReservation = requireNotNull(partialRes.returnReservation)
        val partialDelivered = 1
        val expectedRemainder = partialRes.unfilledQuantity - partialDelivered
        val splitDone = requireNotNull(
            bazaar.finishItemDelivery(partialReservation.settlementId, partialReservation.deliveryToken, deliveredQuantity = partialDelivered)
        )
        assertEquals(partialDelivered, splitDone.deliveredQuantity)
        val childId = requireNotNull(splitDone.remainderSettlementId)
        val childRow = bazaar.listSettlementsForOwner(partialSeller).single { it.id == childId }
        assertEquals(SettlementStatus.AVAILABLE, childRow.status)
        assertEquals(expectedRemainder, childRow.itemAmount)
    }

    @Test
    fun `C-04 INV-CNC-005 INV-CONS-001 concurrent idempotent instantSell and placeSellOrder retries execute exactly once`() = runBlocking {
        // 1. Concurrent idempotent instantSell retries with the same idempotencyKey
        val sellItem = newItem("idem_sell")
        val buyer = newUser("buyer_idem", balance = 10_000L)
        val seller = newUser("seller_idem")
        assertNotNull(bazaar.placeBuyOrder(buyer, sellItem, quantity = 100, unitPrice = 50L))

        val instantSellKey = UUID.randomUUID()
        val sellLatch = CountDownLatch(1)
        val sellAttempts = (1..8).map {
            async(Dispatchers.IO) {
                sellLatch.await()
                bazaar.instantSell(seller, sellItem, requestedQuantity = 10, idempotencyKey = instantSellKey)
            }
        }
        sellLatch.countDown()
        val sellResults = sellAttempts.awaitAll()

        assertTrue(sellResults.all { it.filledQuantity == 10 && it.totalEarned == 500L && it.unfilledQuantity == 0 })
        assertEquals(500L, bazaar.getBalance(seller), "Seller must be credited exactly once across 8 idempotent retries")
        assertEquals(
            10,
            bazaar.listSettlementsForOwner(buyer).sumOf { it.itemAmount },
            "Buyer must receive exactly 10 items across 8 idempotent retries"
        )

        // 2. Concurrent idempotent placeSellOrder retries with the same idempotencyKey
        val orderItem = newItem("idem_order")
        val orderSeller = newUser("order_seller_idem")
        val orderKey = UUID.randomUUID()
        val orderLatch = CountDownLatch(1)
        val orderAttempts = (1..8).map {
            async(Dispatchers.IO) {
                orderLatch.await()
                bazaar.placeSellOrder(orderSeller, orderItem, quantity = 15, unitPrice = 200L, idempotencyKey = orderKey)
            }
        }
        orderLatch.countDown()
        val orderResults = orderAttempts.awaitAll()

        val distinctOrderIds = orderResults.map { it.id }.toSet()
        assertEquals(1, distinctOrderIds.size, "Concurrent retries with same idempotencyKey must create exactly 1 SELL order")
        assertEquals(1, bazaar.listActiveOrdersForOwner(orderSeller).size)
        assertEquals(15, bazaar.getEscrowForOrder(distinctOrderIds.single())?.remainingQty)
    }

    @Test
    fun `C-04 INV-CNC-005 probeSellErrorOutcome distinguishes committed vs rolled-back vs unreachable DB`() = runBlocking {
        val itemId = newItem("probe_item")
        val buyer = newUser("probe_buyer", balance = 500L)
        val seller = newUser("probe_seller")
        assertNotNull(bazaar.placeBuyOrder(buyer, itemId, quantity = 5, unitPrice = 100L))

        // Case A: Committed instantSell with partial fill (5 filled, 3 unfilled) -> AlreadyCommitted with returnReservation
        val committedSellKey = UUID.randomUUID()
        val res = bazaar.instantSell(seller, itemId, requestedQuantity = 8, idempotencyKey = committedSellKey)
        assertEquals(5, res.filledQuantity)
        assertEquals(3, res.unfilledQuantity)

        val committedProbe = BazaarCoordinator.probeSellErrorOutcome(bazaar, seller, committedSellKey)
        assertTrue(committedProbe is BazaarCoordinator.SellErrorProbeOutcome.AlreadyCommitted)
        val committed = (committedProbe as BazaarCoordinator.SellErrorProbeOutcome.AlreadyCommitted).committed
        assertEquals(BazaarSellOperationKind.INSTANT_SELL, committed.operation)
        assertEquals(5, committed.filledQuantity)
        assertEquals(3, committed.unfilledQuantity)
        assertEquals(res.returnReservation?.settlementId, committed.returnReservation?.settlementId)

        // Case B: Committed placeSellOrder -> AlreadyCommitted with orderId
        val committedOrderKey = UUID.randomUUID()
        val placed = bazaar.placeSellOrder(seller, itemId, quantity = 4, unitPrice = 120L, idempotencyKey = committedOrderKey)
        val orderProbe = BazaarCoordinator.probeSellErrorOutcome(bazaar, seller, committedOrderKey)
        assertTrue(orderProbe is BazaarCoordinator.SellErrorProbeOutcome.AlreadyCommitted)
        assertEquals(placed.id, (orderProbe as BazaarCoordinator.SellErrorProbeOutcome.AlreadyCommitted).committed.orderId)

        // Case C: Never-committed / rolled-back key -> ConfirmedRolledBack (safe to refund)
        val rolledBackKey = UUID.randomUUID()
        val rollbackProbe = BazaarCoordinator.probeSellErrorOutcome(bazaar, seller, rolledBackKey)
        assertEquals(BazaarCoordinator.SellErrorProbeOutcome.ConfirmedRolledBack, rollbackProbe)

        // Case D: Unreachable/closed DB handle -> IndeterminateDbUnreachable (MUST NOT auto-refund)
        val cfg = requireNotNull(baseConfig)
        val schemaName = requireNotNull(isolatedSchema)
        val tempHandle = DatabaseHandle.connect(cfg.copy(schema = schemaName), runMigrations = false)
        tempHandle.close()
        val closedService = BazaarService(tempHandle)
        val unreachableProbe = BazaarCoordinator.probeSellErrorOutcome(closedService, seller, committedSellKey)
        assertTrue(
            unreachableProbe is BazaarCoordinator.SellErrorProbeOutcome.IndeterminateDbUnreachable,
            "Unreachable DB must return IndeterminateDbUnreachable to suppress duplicate refund"
        )
    }

    @Test
    fun `C-04 V8_1 rollback SQL cleanly drops bazaar_idempotency_keys and forward SQL re-applies cleanly`() = runBlocking {
        val db = requireNotNull(handle)
        val cl = Thread.currentThread().contextClassLoader
        val rollbackSql = requireNotNull(cl.getResourceAsStream("db/rollback/economy/V2__rollback_bazaar_sell_idempotency_and_indexes.sql"))
            .bufferedReader().use { it.readText() }
        val forwardSql = requireNotNull(cl.getResourceAsStream("db/migration/economy/V2__bazaar_sell_idempotency_and_indexes.sql"))
            .bufferedReader().use { it.readText() }

        db.dbQuery {
            val jdbc = connection.connection as java.sql.Connection
            jdbc.createStatement().use { stmt ->
                stmt.execute(rollbackSql)
                stmt.execute(forwardSql)
            }
        }

        val itemId = newItem("v8_1_reapply")
        val seller = newUser("v8_1_seller")
        val key = UUID.randomUUID()
        val order = bazaar.placeSellOrder(seller, itemId, quantity = 3, unitPrice = 50L, idempotencyKey = key)
        val probed = requireNotNull(bazaar.findCommittedSellOperation(seller, key))
        assertEquals(order.id, probed.orderId)
    }
}
