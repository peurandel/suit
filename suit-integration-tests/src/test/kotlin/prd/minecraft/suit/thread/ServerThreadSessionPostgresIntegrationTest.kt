package prd.minecraft.suit.thread

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import prd.minecraft.suit.bazaar.BazaarService
import prd.minecraft.suit.core.inventory.InventoryDelivery
import prd.minecraft.suit.bazaar.SettlementReason
import prd.minecraft.suit.bazaar.SettlementStatus
import prd.minecraft.suit.core.inventory.SlotItemSpec
import prd.minecraft.suit.core.inventory.SlotStack
import prd.minecraft.suit.database.DatabaseConfig
import prd.minecraft.suit.database.DatabaseHandle
import prd.minecraft.suit.database.UserRepository
import prd.minecraft.suit.exosuit.SuitDeliveryStatus
import prd.minecraft.suit.exosuit.SuitMk1Spec
import prd.minecraft.suit.exosuit.SuitService
import java.sql.DriverManager
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ServerThreadSessionPostgresIntegrationTest {
    private class PlayerSession(val uuid: UUID) {
        val inventory: Array<SlotStack?> = arrayOfNulls(InventoryDelivery.MAIN_INVENTORY_SIZE)
    }

    private class HarnessRuntime(
        private val executor: ExecutorService,
        private val serverThreadRef: AtomicReference<Thread?>
    ) : ServerSessionRuntime<PlayerSession> {
        val sessions = ConcurrentHashMap<UUID, PlayerSession>()

        override fun isOnServerThread(): Boolean = Thread.currentThread() === serverThreadRef.get()

        override fun executeOnServer(task: () -> Unit) {
            executor.execute(task)
        }

        override fun activeSession(playerUuid: UUID): PlayerSession? = sessions[playerUuid]
    }

    private var baseConfig: DatabaseConfig? = null
    private var isolatedSchema: String? = null
    private var handle: DatabaseHandle? = null

    private lateinit var serverExecutor: ExecutorService
    private val serverThreadRef = AtomicReference<Thread?>(null)
    private lateinit var runtime: HarnessRuntime

    @BeforeAll
    fun setupIsolatedSchema() {
        val cfg = DatabaseConfig.fromTestEnv()
        assumeTrue(cfg != null, "SUIT_TEST_DB_* is not set; skipping thread/session PostgreSQL integration tests (unverified)")
        baseConfig = cfg

        val schemaName = "suit_thr_" + UUID.randomUUID().toString().replace("-", "").take(12)
        isolatedSchema = schemaName
        handle = DatabaseHandle.connect(cfg!!.copy(schema = schemaName), runMigrations = true)
    }

    @AfterAll
    fun tearDownIsolatedSchema() {
        ServerSessionGuard.clearServerThread()
        handle?.close()
        val cfg = baseConfig ?: return
        val schemaName = isolatedSchema ?: return
        DriverManager.getConnection(cfg.jdbcUrl, cfg.username, cfg.password).use { conn ->
            conn.createStatement().use { stmt ->
                stmt.execute("DROP SCHEMA IF EXISTS \"$schemaName\" CASCADE")
            }
        }
    }

    @BeforeEach
    fun startServerThreadHarness() {
        ServerSessionGuard.clearServerThread()
        serverExecutor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "Test-MC-Server-Thread")
        }
        val ready = CountDownLatch(1)
        serverExecutor.execute {
            val thread = Thread.currentThread()
            serverThreadRef.set(thread)
            ServerSessionGuard.bindServerThread(thread)
            ready.countDown()
        }
        assertTrue(ready.await(5, TimeUnit.SECONDS))
        runtime = HarnessRuntime(serverExecutor, serverThreadRef)
    }

    @AfterEach
    fun stopServerThreadHarness() {
        ServerSessionGuard.clearServerThread()
        serverExecutor.shutdownNow()
        serverExecutor.awaitTermination(5, TimeUnit.SECONDS)
    }

    @Test
    fun `INV-THR-002 and INV-THR-003 async bazaar item delivery mutates inventory only on server thread and reverts to AVAILABLE on session reconnect`() = runBlocking {
        val db = requireNotNull(handle)
        val users = UserRepository(db)
        val bazaar = BazaarService(db)
        val ironSpec = SlotItemSpec("minecraft:iron_ingot", maxStackSize = 64)

        val playerUuid = UUID.randomUUID()
        users.upsertOnJoin(playerUuid, "ThreadBazaar")
        val settlementId = withContext(Dispatchers.IO) {
            bazaar.registerItem("minecraft:iron_ingot", "Iron Ingot", "METALS", active = true)
            bazaar.createFallbackItemSettlement(
                ownerUuid = playerUuid,
                itemId = "minecraft:iron_ingot",
                quantity = 32,
                reason = SettlementReason.MAKER_BUY_ITEMS
            )
        }

        val firstReservation = withContext(Dispatchers.IO) {
            bazaar.reserveItemSettlement(playerUuid, settlementId)
        }
        assertNotNull(firstReservation)

        val oldSession = PlayerSession(playerUuid)
        val reconnectedSession = PlayerSession(playerUuid)
        runtime.sessions[playerUuid] = reconnectedSession

        val firstValid = AtomicBoolean(true)
        val firstInserted = AtomicInteger(-1)
        val firstDone = CountDownLatch(1)

        ServerSessionGuard.runWithSessionCheck(
            runtime = runtime,
            playerUuid = playerUuid,
            expectedSession = oldSession,
            onValidSession = { active ->
                assertTrue(runtime.isOnServerThread())
                InventoryDelivery.insertUpTo(active.inventory, ironSpec, firstReservation!!.itemAmount).inserted
            },
            onInvalidSession = { 0 }
        ) { valid, inserted ->
            firstValid.set(valid)
            firstInserted.set(inserted)
            firstDone.countDown()
        }

        assertTrue(firstDone.await(5, TimeUnit.SECONDS))
        assertFalse(firstValid.get())
        assertEquals(0, firstInserted.get())
        assertEquals(0, InventoryDelivery.countMatching(oldSession.inventory, ironSpec))
        assertEquals(0, InventoryDelivery.countMatching(reconnectedSession.inventory, ironSpec))

        val released = withContext(Dispatchers.IO) {
            bazaar.finishItemDelivery(firstReservation!!.settlementId, firstReservation.deliveryToken, firstInserted.get())
        }
        assertTrue(released?.releasedToAvailable == true)

        val afterRelease = withContext(Dispatchers.IO) {
            bazaar.listSettlementsForOwner(playerUuid).single { it.id == settlementId }
        }
        assertEquals(SettlementStatus.AVAILABLE, afterRelease.status)
        assertEquals(32, afterRelease.itemAmount)

        // Second attempt with the active reconnected session succeeds on server thread.
        val secondReservation = withContext(Dispatchers.IO) {
            bazaar.reserveItemSettlement(playerUuid, settlementId)
        }
        assertNotNull(secondReservation)

        val secondValid = AtomicBoolean(false)
        val secondInserted = AtomicInteger(0)
        val mutatedThreadName = AtomicReference<String?>(null)
        val secondDone = CountDownLatch(1)

        ServerSessionGuard.runWithSessionCheck(
            runtime = runtime,
            playerUuid = playerUuid,
            expectedSession = reconnectedSession,
            onValidSession = { active ->
                assertTrue(runtime.isOnServerThread())
                mutatedThreadName.set(Thread.currentThread().name)
                InventoryDelivery.insertUpTo(active.inventory, ironSpec, secondReservation!!.itemAmount).inserted
            },
            onInvalidSession = { 0 }
        ) { valid, inserted ->
            secondValid.set(valid)
            secondInserted.set(inserted)
            secondDone.countDown()
        }

        assertTrue(secondDone.await(5, TimeUnit.SECONDS))
        assertTrue(secondValid.get())
        assertEquals(32, secondInserted.get())
        assertEquals("Test-MC-Server-Thread", mutatedThreadName.get())
        assertEquals(32, InventoryDelivery.countMatching(reconnectedSession.inventory, ironSpec))

        val completed = withContext(Dispatchers.IO) {
            bazaar.finishItemDelivery(secondReservation!!.settlementId, secondReservation.deliveryToken, secondInserted.get())
        }
        assertFalse(completed?.releasedToAvailable ?: true)

        val afterComplete = withContext(Dispatchers.IO) {
            bazaar.listSettlementsForOwner(playerUuid).single { it.id == settlementId }
        }
        assertEquals(SettlementStatus.DELIVERED, afterComplete.status)
        assertEquals(32, afterComplete.itemAmount)
    }

    @Test
    fun `INV-THR-001 and INV-THR-002 and INV-THR-003 async suit delivery preserves AVAILABLE suit on session change and rejects dbQuery on bound server thread`() = runBlocking {
        val db = requireNotNull(handle)
        val users = UserRepository(db)
        val bazaar = BazaarService(db)
        val suits = SuitService(db)

        // INV-THR-001: calling db.dbQuery directly on the bound server thread fails fast.
        val serverDbViolation = AtomicReference<Throwable?>(null)
        val violationLatch = CountDownLatch(1)
        serverExecutor.execute {
            try {
                runBlocking {
                    db.dbQuery { }
                }
            } catch (t: Throwable) {
                serverDbViolation.set(t)
            } finally {
                violationLatch.countDown()
            }
        }
        assertTrue(violationLatch.await(5, TimeUnit.SECONDS))
        assertTrue(serverDbViolation.get() is IllegalStateException)
        assertTrue(serverDbViolation.get()?.message?.contains("INV-THR-001") == true)

        val buyerUuid = UUID.randomUUID()
        users.upsertOnJoin(buyerUuid, "ThreadSuit")
        withContext(Dispatchers.IO) {
            bazaar.creditBalance(buyerUuid, SuitMk1Spec.DEFAULT.purchasePrice * 2)
        }

        val suit = withContext(Dispatchers.IO) {
            suits.purchaseSuit(buyerUuid, SuitMk1Spec.DEFAULT)
        }
        assertNotNull(suit)
        val suitSpec = SlotItemSpec("suit:standard_mk1", componentKey = "suit_uuid=${suit!!.suitUuid}", maxStackSize = 1)

        val firstReservation = withContext(Dispatchers.IO) {
            suits.reserveSuitDelivery(buyerUuid, suit.suitUuid)
        }
        assertNotNull(firstReservation)

        val oldSession = PlayerSession(buyerUuid)
        val newSession = PlayerSession(buyerUuid)
        runtime.sessions[buyerUuid] = newSession

        val firstValid = AtomicBoolean(true)
        val firstDelivered = AtomicBoolean(true)
        val firstDone = CountDownLatch(1)

        ServerSessionGuard.runWithSessionCheck(
            runtime = runtime,
            playerUuid = buyerUuid,
            expectedSession = oldSession,
            onValidSession = { active ->
                assertTrue(runtime.isOnServerThread())
                InventoryDelivery.insertUpTo(active.inventory, suitSpec, 1).inserted == 1
            },
            onInvalidSession = { false }
        ) { valid, delivered ->
            firstValid.set(valid)
            firstDelivered.set(delivered)
            firstDone.countDown()
        }

        assertTrue(firstDone.await(5, TimeUnit.SECONDS))
        assertFalse(firstValid.get())
        assertFalse(firstDelivered.get())
        assertEquals(0, InventoryDelivery.countMatching(oldSession.inventory, suitSpec))
        assertEquals(0, InventoryDelivery.countMatching(newSession.inventory, suitSpec))

        val released = withContext(Dispatchers.IO) {
            suits.finishSuitDelivery(firstReservation!!.suitUuid, firstReservation.deliveryToken, firstDelivered.get())
        }
        assertTrue(released)
        assertEquals(
            SuitDeliveryStatus.AVAILABLE,
            withContext(Dispatchers.IO) { suits.getSuit(suit.suitUuid)?.deliveryStatus }
        )

        // Active reconnected session claims the suit cleanly on server thread.
        val secondReservation = withContext(Dispatchers.IO) {
            suits.reserveSuitDelivery(buyerUuid, suit.suitUuid)
        }
        assertNotNull(secondReservation)

        val secondValid = AtomicBoolean(false)
        val secondDelivered = AtomicBoolean(false)
        val secondDone = CountDownLatch(1)

        ServerSessionGuard.runWithSessionCheck(
            runtime = runtime,
            playerUuid = buyerUuid,
            expectedSession = newSession,
            onValidSession = { active ->
                assertTrue(runtime.isOnServerThread())
                InventoryDelivery.insertUpTo(active.inventory, suitSpec, 1).inserted == 1
            },
            onInvalidSession = { false }
        ) { valid, delivered ->
            secondValid.set(valid)
            secondDelivered.set(delivered)
            secondDone.countDown()
        }

        assertTrue(secondDone.await(5, TimeUnit.SECONDS))
        assertTrue(secondValid.get())
        assertTrue(secondDelivered.get())
        assertEquals(1, InventoryDelivery.countMatching(newSession.inventory, suitSpec))

        val completed = withContext(Dispatchers.IO) {
            suits.finishSuitDelivery(secondReservation!!.suitUuid, secondReservation.deliveryToken, secondDelivered.get())
        }
        assertTrue(completed)
        assertEquals(
            SuitDeliveryStatus.DELIVERED,
            withContext(Dispatchers.IO) { suits.getSuit(suit.suitUuid)?.deliveryStatus }
        )
    }
}

