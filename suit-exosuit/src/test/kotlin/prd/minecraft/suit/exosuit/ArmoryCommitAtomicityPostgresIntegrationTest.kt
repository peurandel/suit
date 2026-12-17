package prd.minecraft.suit.exosuit

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import net.minecraft.SharedConstants
import net.minecraft.server.Bootstrap
import net.minecraft.world.item.ItemStack
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import prd.minecraft.suit.core.SuitCoreRuntime
import prd.minecraft.suit.core.inventory.InventoryDelivery
import prd.minecraft.suit.core.inventory.SlotItemSpec
import prd.minecraft.suit.core.inventory.SlotStack
import prd.minecraft.suit.core.module.getCapabilities
import prd.minecraft.suit.core.module.getCapability
import prd.minecraft.suit.core.module.registerCapability
import prd.minecraft.suit.core.persistence.OpsCircuitBreakerGate
import prd.minecraft.suit.core.persistence.StaleResolutionAction
import prd.minecraft.suit.database.DatabaseConfig
import prd.minecraft.suit.database.DatabaseHandle
import prd.minecraft.suit.database.UserRepository
import prd.minecraft.suit.thread.ServerSessionGuard
import prd.minecraft.suit.thread.ServerSessionRuntime
import java.nio.file.Files
import java.nio.file.Path
import java.sql.DriverManager
import java.sql.SQLException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Isolated PostgreSQL 16 (`SUIT_TEST_DB_*`) + deterministic Server-Thread harness verifying all 6 critical
 * Armory atomicity/failure scenarios (`REQ-HARD-01 ~ 06`), `V6` DB bidirectional/DESTROYED integrity (`REQ-HARD-07`),
 * and 3-step `/suit core buy` preservation (`REQ-ALIGN-01`).
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ArmoryCommitAtomicityPostgresIntegrationTest {

    private class TestPlayerSession(val uuid: UUID) {
        val inventory: Array<SlotStack?> = arrayOfNulls(InventoryDelivery.MAIN_INVENTORY_SIZE)
        val receivedSuits = CopyOnWriteArrayList<SuitDeliveryReservation>()
        val receivedEntries = CopyOnWriteArrayList<ArmoryDeliveryItemEntry>()
        val returnedEscrow = CopyOnWriteArrayList<ArmoryDeliveryItemEntry>()
        val messages = CopyOnWriteArrayList<String>()
        val closedGui = AtomicBoolean(false)
        val commitFinishedCount = AtomicInteger(0)

        fun fillSlots(count: Int) {
            val filler = SlotItemSpec("minecraft:cobblestone", maxStackSize = 64)
            for (i in 0 until count.coerceAtMost(InventoryDelivery.MAIN_INVENTORY_SIZE)) {
                inventory[i] = SlotStack(filler, 64)
            }
        }

        fun clearSlots() {
            for (i in inventory.indices) inventory[i] = null
        }

        fun freeSlotCount(): Int = inventory.count { it == null }
    }

    private class HarnessRuntime(
        private val executor: ExecutorService,
        private val serverThreadRef: AtomicReference<Thread?>
    ) : ServerSessionRuntime<TestPlayerSession> {
        val sessions = ConcurrentHashMap<UUID, TestPlayerSession>()

        override fun isOnServerThread(): Boolean = Thread.currentThread() === serverThreadRef.get()

        override fun executeOnServer(task: () -> Unit) {
            executor.execute(task)
        }

        override fun activeSession(playerUuid: UUID): TestPlayerSession? = sessions[playerUuid]
    }

    private class HarnessDeliveryAdapter : ArmorySessionDeliveryAdapter<TestPlayerSession> {
        override fun insertSuitReservation(session: TestPlayerSession, reservation: SuitDeliveryReservation): Boolean {
            val spec = SlotItemSpec("suit:exosuit_carrier", componentKey = "suit=${reservation.suitUuid}", maxStackSize = 1)
            val inserted = InventoryDelivery.insertUpTo(session.inventory, spec, 1).inserted == 1
            if (inserted) session.receivedSuits += reservation
            return inserted
        }

        override fun insertDeliveryPayload(
            session: TestPlayerSession,
            payload: ArmoryDeliveryPayload
        ): PayloadInsertOutcome {
            var inserted = 0
            val remaining = mutableListOf<ArmoryDeliveryItemEntry>()
            for (entry in payload.items) {
                val spec = when (entry) {
                    is ArmoryDeliveryItemEntry.TunedSuitCarrier ->
                        SlotItemSpec("suit:exosuit_carrier", componentKey = "tuned=${entry.suitUuid}#${entry.tuningCount}", maxStackSize = 1)
                    is ArmoryDeliveryItemEntry.PhysicalCore ->
                        SlotItemSpec("suit:suit_core", componentKey = "core=${entry.coreUuid}", maxStackSize = 1)
                    is ArmoryDeliveryItemEntry.PhysicalPart ->
                        SlotItemSpec("suit:suit_part", componentKey = "part=${entry.definition.partId}@${entry.definition.revision}", maxStackSize = 16)
                    is ArmoryDeliveryItemEntry.RawItemSnbt ->
                        SlotItemSpec("minecraft:armor", componentKey = "snbt=${entry.snbt}", maxStackSize = 1)
                }
                val qty = if (entry is ArmoryDeliveryItemEntry.PhysicalPart) entry.count else 1
                val res = InventoryDelivery.insertUpTo(session.inventory, spec, qty)
                if (res.inserted > 0) {
                    inserted++
                    session.receivedEntries += entry
                }
                if (res.remainder > 0) {
                    remaining += when (entry) {
                        is ArmoryDeliveryItemEntry.PhysicalPart -> entry.copy(count = res.remainder)
                        else -> entry
                    }
                }
            }
            return PayloadInsertOutcome(insertedEntries = inserted, remainingEntries = remaining)
        }

        override fun returnEscrowedItems(
            session: TestPlayerSession,
            drained: EscrowDrainResult
        ): ArmoryDeliveryPayload {
            val overflow = mutableListOf<ArmoryDeliveryItemEntry>()
            for (entry in drained.entries) {
                val spec = SlotItemSpec("suit:escrow", componentKey = "entry=${entry.hashCode()}:${System.nanoTime()}", maxStackSize = 1)
                val res = InventoryDelivery.insertUpTo(session.inventory, spec, 1)
                if (res.inserted == 1) {
                    session.returnedEscrow += entry
                } else {
                    overflow += entry
                }
            }
            return ArmoryDeliveryPayload(overflow)
        }

        override fun onUiFeedback(session: TestPlayerSession, message: String, isError: Boolean, isWarning: Boolean) {
            session.messages += message
        }

        override fun onCommitFinished(session: TestPlayerSession, shouldCloseGui: Boolean) {
            if (shouldCloseGui) session.closedGui.set(true)
            session.commitFinishedCount.incrementAndGet()
        }
    }

    private var baseConfig: DatabaseConfig? = null
    private var isolatedSchema: String? = null
    private var handle: DatabaseHandle? = null

    private lateinit var serverExecutor: ExecutorService
    private val serverThreadRef = AtomicReference<Thread?>(null)
    private lateinit var runtime: HarnessRuntime
    private lateinit var ioScope: CoroutineScope

    @BeforeAll
    fun setUpDatabase() {
        SharedConstants.tryDetectVersion()
        Bootstrap.bootStrap()

        val cfg = DatabaseConfig.fromTestEnv()
        assumeTrue(cfg != null, "SUIT_TEST_DB_* is not set; skipping Armory Atomicity PostgreSQL integration tests (unverified)")
        baseConfig = cfg

        val schemaName = "suit_hard_${UUID.randomUUID().toString().replace("-", "").take(12)}"
        isolatedSchema = schemaName
        handle = DatabaseHandle.connect(cfg!!.copy(schema = schemaName), runMigrations = true)
        runBlocking {
            SuitPartRegistry.loadFromDatabaseOrFallback(handle!!)
        }
    }

    @AfterAll
    fun tearDownDatabase() {
        ServerSessionGuard.clearServerThread()
        SuitPartRegistry.resetToDefaults()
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
    fun startHarness() {
        ServerSessionGuard.clearServerThread()
        serverExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "Test-Armory-Server-Thread") }
        val ready = CountDownLatch(1)
        serverExecutor.execute {
            val t = Thread.currentThread()
            serverThreadRef.set(t)
            ServerSessionGuard.bindServerThread(t)
            ready.countDown()
        }
        assertTrue(ready.await(5, TimeUnit.SECONDS))
        runtime = HarnessRuntime(serverExecutor, serverThreadRef)
        ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }

    @AfterEach
    fun stopHarness() {
        ServerSessionGuard.clearServerThread()
        ioScope.cancel()
        serverExecutor.shutdownNow()
        serverExecutor.awaitTermination(5, TimeUnit.SECONDS)
        runBlocking {
            handle?.let { SuitPartRegistry.loadFromDatabaseOrFallback(it) }
        }
    }

    private fun buildNewAssemblyWorkbench(core: SuitCoreRecord): Pair<ArmoryWorkbenchSession, WorkbenchCommitPlan> {
        val coreDef = SuitPartDefinition.fromFullJson(core.bakedCoreSpecJson)!!
        val wb = ArmoryWorkbenchSession()
        assertTrue(wb.insertPhysicalCoreData(PhysicalSuitCoreData(core.coreUuid, coreDef)) is WorkbenchInsertResult.Accepted)
        assertTrue(wb.insertPartDefinition(SuitPartRegistry.findPart(SuitPartCatalog.ARMOR_STF_NANOMESH_ID)!!) is WorkbenchInsertResult.Accepted)
        assertTrue(wb.insertPartDefinition(SuitPartRegistry.findPart(SuitPartCatalog.PROP_REAPER_IMPULSE_ID)!!) is WorkbenchInsertResult.Accepted)
        assertTrue(wb.insertPartDefinition(SuitPartRegistry.findPart(SuitPartCatalog.FRAME_STANDARD_ID)!!) is WorkbenchInsertResult.Accepted)
        assertTrue(wb.insertPartDefinition(SuitPartRegistry.findPart(SuitPartCatalog.MUZZLE_ETC_RAIL_ID)!!) is WorkbenchInsertResult.Accepted)
        val plan = wb.buildCommitPlan(500L).getOrThrow()
        return wb to plan
    }

    private fun buildCarrierData(
        suitUuid: UUID,
        assembly: ComposedSuitAssembly,
        cipher: SuitCipherSlot = SuitCipherSlot.UNENCRYPTED
    ): SuitCarrierData = SuitCarrierData(
        identity = SuitCarrierIdentity(
            suitUuid = suitUuid,
            blueprintId = assembly.modelId,
            blueprintRevision = 1,
            displayName = assembly.displayName,
            projectionItemId = assembly.projectionItemId,
            tintRgb = assembly.tintRgb
        ),
        bakedSpec = assembly.bakedSpec,
        runtimeState = SuitFlightState.initial(assembly.bakedSpec, 0L),
        cipher = cipher,
        loadout = assembly.loadout,
        armorSnapshot = assembly.armorSnapshot,
        deploymentMode = assembly.deploymentMode,
        sealed = assembly.sealed,
        tuningCount = assembly.tuningCount
    )

    private fun runOnServerBlocking(block: () -> Unit) {
        val done = CountDownLatch(1)
        val err = AtomicReference<Throwable?>(null)
        serverExecutor.execute {
            try {
                block()
            } catch (t: Throwable) {
                err.set(t)
            } finally {
                done.countDown()
            }
        }
        assertTrue(done.await(5, TimeUnit.SECONDS))
        err.get()?.let { throw it }
    }

    private fun awaitCondition(timeoutMs: Long = 5_000L, predicate: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (predicate()) return
            Thread.sleep(15)
        }
        assertTrue(predicate(), "Timed out after ${timeoutMs}ms waiting for expected state")
    }

    @Test
    fun `REQ-HARD-01 DB assembly commit followed by delivery handoff failure never returns core or parts and preserves AVAILABLE suit for claim`() = runBlocking {
        val db = requireNotNull(handle)
        val users = UserRepository(db)
        val armory = SuitArmoryService(db)
        val suits = SuitService(db)

        val playerUuid = UUID.randomUUID()
        users.upsertOnJoin(playerUuid, "HandoffFailPilot")
        val core = armory.mintCore(playerUuid, SuitPartCatalog.CORE_STANDARD_MK1_ID)
        val (wb, plan) = buildNewAssemblyWorkbench(core)

        val session = TestPlayerSession(playerUuid)
        runtime.sessions[playerUuid] = session
        val adapter = HarnessDeliveryAdapter()

        // Inject failure right after single-TX assembly+reserve commits
        val coordinator = ArmoryCommitCoordinator(
            armoryService = armory,
            suitService = suits,
            runtime = runtime,
            adapter = adapter,
            scope = ioScope,
            afterDbCommitBeforeSessionCheck = { throw RuntimeException("Simulated post-commit reservation/handoff failure") }
        )

        runOnServerBlocking {
            assertNotNull(coordinator.submitCommit(playerUuid, session, wb, plan))
        }

        awaitCondition { wb.state == WorkbenchSessionState.COMMITTED && session.closedGui.get() }

        // Escrow MUST be purged; closing GUI later returns 0 items (no zombie core, no duplicated parts)
        assertTrue(wb.onGuiRemoved().isEmpty())
        assertTrue(session.returnedEscrow.isEmpty())
        assertTrue(session.receivedSuits.isEmpty())

        // DB state: core is ASSEMBLED, suit is ACTIVE + AVAILABLE for /suit claim
        val updatedCore = armory.getCore(core.coreUuid)!!
        assertEquals(SuitCoreStatus.ASSEMBLED, updatedCore.status)
        val suit = suits.getSuit(updatedCore.assembledSuitUuid!!)!!
        assertEquals(SuitDeliveryStatus.AVAILABLE, suit.deliveryStatus)
        assertEquals(plan.assembly.displayName, suit.displayName)

        // Claiming later delivers the exact suit once with preserved display name
        val reservation = suits.reserveSuitDelivery(playerUuid, suit.suitUuid)!!
        assertEquals(plan.assembly.displayName, reservation.displayName)
        assertEquals(plan.assembly.displayName, ExosuitCarrierItem.buildCarrierDataFromReservation(reservation).identity.displayName)
        assertTrue(suits.finishSuitDelivery(suit.suitUuid, reservation.deliveryToken, delivered = true))
        assertEquals(SuitDeliveryStatus.DELIVERED, suits.getSuit(suit.suitUuid)!!.deliveryStatus)
    }

    @Test
    fun `REQ-HARD-02 DB re-tuning commit followed by player disconnect preserves tuned carrier and recovered parts in armory_deliveries without duplication`() = runBlocking {
        val db = requireNotNull(handle)
        val users = UserRepository(db)
        val armory = SuitArmoryService(db)
        val suits = SuitService(db)

        val playerUuid = UUID.randomUUID()
        users.upsertOnJoin(playerUuid, "DisconnectTuner")
        setBalance(db, playerUuid, 2_000L)

        // Assemble initial mutable suit with ERA (DESTROY_ON_REMOVE) + vintage ETC Rail (RECOVERABLE)
        val core = armory.mintCore(playerUuid, SuitPartCatalog.CORE_STANDARD_MK1_ID)
        val vintageRail = SuitPartRegistry.findPart(SuitPartCatalog.MUZZLE_ETC_RAIL_ID)!!.copy(revision = 4, weaponDamage = 13.5f)
        val initialAssembly = SuitAssemblyComposer.composeFromDefinitions(
            core = SuitPartRegistry.findCore(SuitPartCatalog.CORE_STANDARD_MK1_ID)!!,
            armor = SuitPartRegistry.findPart(SuitPartCatalog.ARMOR_ERA_CASSETTE_ID)!!, // DESTROY_ON_REMOVE
            propulsion = SuitPartRegistry.findPart(SuitPartCatalog.PROP_REAPER_IMPULSE_ID)!!,
            frame = SuitPartRegistry.findPart(SuitPartCatalog.FRAME_STANDARD_ID)!!,
            muzzle = vintageRail
        )
        val suit = armory.assembleSuitFromCore(playerUuid, core.coreUuid, initialAssembly)!!
        val res = suits.reserveSuitDelivery(playerUuid, suit.suitUuid)!!
        assertTrue(suits.finishSuitDelivery(res.suitUuid, res.deliveryToken, delivered = true))
        val cipher = SuitCipherSlot(encryptionUuid = UUID.randomUUID(), encryptionStrength = 200L, decryptionProgress = 50L)
        val existingCarrier = buildCarrierData(suit.suitUuid, initialAssembly, cipher)

        // Load into workbench with active cipher key and swap ERA -> STF Nanomesh, ETC Rail -> Rotary Venturi
        val wb = ArmoryWorkbenchSession()
        assertTrue(
            wb.insertExistingCarrierData(existingCarrier, heldKeyUuids = setOf(cipher.encryptionUuid!!))
                is WorkbenchInsertResult.Accepted
        )
        wb.removeFunctionalPart(SuitPartSlot.ARMOR)
        wb.removeFunctionalPart(SuitPartSlot.MUZZLE)
        assertTrue(wb.insertPartDefinition(SuitPartRegistry.findPart(SuitPartCatalog.ARMOR_STF_NANOMESH_ID)!!) is WorkbenchInsertResult.Accepted)
        assertTrue(wb.insertPartDefinition(SuitPartRegistry.findPart(SuitPartCatalog.MUZZLE_ROTARY_VENTURI_ID)!!) is WorkbenchInsertResult.Accepted)
        val plan = wb.buildCommitPlan(500L).getOrThrow()
        assertEquals(WorkbenchCommitPlan.Mode.TUNE_EXISTING, plan.mode)

        val oldSession = TestPlayerSession(playerUuid)
        runtime.sessions[playerUuid] = oldSession
        val adapter = HarnessDeliveryAdapter()

        // Disconnect player right after DB tune commits, before server-thread callback runs
        val coordinator = ArmoryCommitCoordinator(
            armoryService = armory,
            suitService = suits,
            runtime = runtime,
            adapter = adapter,
            scope = ioScope,
            afterDbCommitBeforeSessionCheck = {
                runtime.sessions.remove(playerUuid)
            }
        )

        runOnServerBlocking {
            assertNotNull(coordinator.submitCommit(playerUuid, oldSession, wb, plan))
        }

        // Wait until DB armory_delivery reverts DELIVERING -> AVAILABLE and workbench is marked COMMITTED
        awaitCondition {
            wb.state == WorkbenchSessionState.COMMITTED &&
                runBlocking { armory.listClaimableArmoryDeliveries(playerUuid).isNotEmpty() }
        }

        // Old disconnected session must NEVER be mutated (INV-THR-003) and escrow must NEVER be returned
        assertTrue(oldSession.receivedEntries.isEmpty())
        assertTrue(oldSession.returnedEscrow.isEmpty())
        assertTrue(wb.onGuiRemoved().isEmpty())
        assertEquals(1_500L, users.findByUuid(playerUuid)?.balance)
        assertEquals(1, suits.getSuit(suit.suitUuid)?.tuningCount)

        // Player reconnects with a brand new session and claims pending armory delivery
        val reconnectedSession = TestPlayerSession(playerUuid)
        runtime.sessions[playerUuid] = reconnectedSession
        val pending = armory.listClaimableArmoryDeliveries(playerUuid).single()
        assertEquals(ArmoryDeliveryPackageType.TUNED_OUTPUT, pending.packageType)
        val reservation = armory.reserveArmoryDelivery(playerUuid, pending.deliveryId)!!

        val claimDone = CountDownLatch(1)
        coordinator.deliverReservedArmoryPackage(playerUuid, reconnectedSession, reservation) { valid, delivered, remaining ->
            assertTrue(valid)
            assertEquals(2, delivered) // updated carrier + recovered vintage rail (ERA was incinerated)
            assertEquals(0, remaining)
            claimDone.countDown()
        }
        assertTrue(claimDone.await(5, TimeUnit.SECONDS))

        assertEquals(2, reconnectedSession.receivedEntries.size)
        val carrierEntry = reconnectedSession.receivedEntries.filterIsInstance<ArmoryDeliveryItemEntry.TunedSuitCarrier>().single()
        assertEquals(1, carrierEntry.tuningCount)
        assertEquals(cipher, carrierEntry.cipher, "Existing cipher lock must survive re-tuning claim")
        val recoveredPart = reconnectedSession.receivedEntries.filterIsInstance<ArmoryDeliveryItemEntry.PhysicalPart>().single()
        assertEquals(SuitPartCatalog.MUZZLE_ETC_RAIL_ID, recoveredPart.definition.partId)
        assertEquals(13.5f, recoveredPart.definition.weaponDamage, 1e-6f)
        assertEquals(SuitDeliveryStatus.DELIVERED, armory.getArmoryDelivery(pending.deliveryId)?.deliveryStatus)
    }

    @Test
    fun `REQ-HARD-03 concurrent GUI close during DB commit never duplicates on success and returns once on rollback`() = runBlocking {
        val db = requireNotNull(handle)
        val users = UserRepository(db)
        val armory = SuitArmoryService(db)
        val suits = SuitService(db)
        val adapter = HarnessDeliveryAdapter()

        // --- Sub-case A: GUI closes concurrently while DB assembly is in-flight -> DB SUCCEEDS ---
        val pilotA = UUID.randomUUID()
        users.upsertOnJoin(pilotA, "RaceSuccessPilot")
        val coreA = armory.mintCore(pilotA, SuitPartCatalog.CORE_STANDARD_MK1_ID)
        val (wbA, planA) = buildNewAssemblyWorkbench(coreA)
        val sessionA = TestPlayerSession(pilotA)
        runtime.sessions[pilotA] = sessionA

        val enteredDbA = CountDownLatch(1)
        val releaseDbA = CountDownLatch(1)
        val coordA = ArmoryCommitCoordinator(
            armoryService = armory,
            suitService = suits,
            runtime = runtime,
            adapter = adapter,
            scope = ioScope,
            beforeDbCommit = {
                enteredDbA.countDown()
                assertTrue(releaseDbA.await(5, TimeUnit.SECONDS))
            }
        )

        runOnServerBlocking {
            assertNotNull(coordA.submitCommit(pilotA, sessionA, wbA, planA))
        }
        assertTrue(enteredDbA.await(5, TimeUnit.SECONDS))

        // Player presses ESC while DB TX is still in-flight!
        var drainedOnEsc = EscrowDrainResult.EMPTY
        runOnServerBlocking {
            drainedOnEsc = wbA.onGuiRemovedDetailed()
        }
        assertTrue(drainedOnEsc.isEmpty, "GUI close during COMMITTING must return 0 items")
        assertTrue(wbA.guiClosedDuringCommit)

        releaseDbA.countDown()
        awaitCondition { wbA.state == WorkbenchSessionState.COMMITTED && sessionA.receivedSuits.size == 1 }
        assertTrue(sessionA.returnedEscrow.isEmpty())
        assertEquals(1, sessionA.receivedSuits.size)

        // --- Sub-case B: GUI closes concurrently while DB tune is in-flight -> DB REJECTS (InsufficientFunds) ---
        val pilotB = UUID.randomUUID()
        users.upsertOnJoin(pilotB, "RaceRollbackPilot")
        setBalance(db, pilotB, 0L) // Not enough for 500-coin tuning fee!
        val coreB = armory.mintCore(pilotB, SuitPartCatalog.CORE_STANDARD_MK1_ID)
        val initAssembly = SuitAssemblyComposer.composePreset(SuitPartCatalog.PRESET_MOBILITY)
        val suitB = armory.assembleSuitFromCore(pilotB, coreB.coreUuid, initAssembly)!!
        val resB = suits.reserveSuitDelivery(pilotB, suitB.suitUuid)!!
        assertTrue(suits.finishSuitDelivery(resB.suitUuid, resB.deliveryToken, delivered = true))
        val carrierB = buildCarrierData(suitB.suitUuid, initAssembly)

        val wbB = ArmoryWorkbenchSession()
        assertTrue(wbB.insertExistingCarrierData(carrierB) is WorkbenchInsertResult.Accepted)
        wbB.removeFunctionalPart(SuitPartSlot.MUZZLE)
        assertTrue(wbB.insertPartDefinition(SuitPartRegistry.findPart(SuitPartCatalog.MUZZLE_ROTARY_VENTURI_ID)!!) is WorkbenchInsertResult.Accepted)
        val planB = wbB.buildCommitPlan(500L).getOrThrow()

        val sessionB = TestPlayerSession(pilotB)
        runtime.sessions[pilotB] = sessionB
        val enteredDbB = CountDownLatch(1)
        val releaseDbB = CountDownLatch(1)
        val coordB = ArmoryCommitCoordinator(
            armoryService = armory,
            suitService = suits,
            runtime = runtime,
            adapter = adapter,
            scope = ioScope,
            beforeDbCommit = {
                enteredDbB.countDown()
                assertTrue(releaseDbB.await(5, TimeUnit.SECONDS))
            }
        )

        runOnServerBlocking {
            assertNotNull(coordB.submitCommit(pilotB, sessionB, wbB, planB))
        }
        assertTrue(enteredDbB.await(5, TimeUnit.SECONDS))

        // Player presses ESC while DB is checking balance
        runOnServerBlocking {
            assertTrue(wbB.onGuiRemovedDetailed().isEmpty)
        }
        releaseDbB.countDown()

        awaitCondition { wbB.state == WorkbenchSessionState.ABORTED && sessionB.returnedEscrow.size == 2 }
        // Exactly 2 items returned: original suit carrier + newly inserted rotary muzzle (never virtual unpacked copies)
        assertEquals(2, sessionB.returnedEscrow.size)
        assertTrue(wbB.rollbackCommitAndDrainDetailed().isEmpty)
    }

    @Test
    fun `REQ-HARD-04 full and nearly-full inventory during re-tuning splits undelivered detached parts into child AVAILABLE armory_deliveries`() = runBlocking {
        val db = requireNotNull(handle)
        val users = UserRepository(db)
        val armory = SuitArmoryService(db)
        val suits = SuitService(db)

        val playerUuid = UUID.randomUUID()
        users.upsertOnJoin(playerUuid, "FullInvPilot")
        setBalance(db, playerUuid, 5_000L)

        // Assemble initial suit with 2 RECOVERABLE swapped parts (so tune produces 3 output items: carrier + 2 parts)
        val core = armory.mintCore(playerUuid, SuitPartCatalog.CORE_STANDARD_MK1_ID)
        val initAssembly = SuitAssemblyComposer.composeFromDefinitions(
            core = SuitPartRegistry.findCore(SuitPartCatalog.CORE_STANDARD_MK1_ID)!!,
            armor = SuitPartRegistry.findPart(SuitPartCatalog.ARMOR_STF_NANOMESH_ID)!!,
            propulsion = SuitPartRegistry.findPart(SuitPartCatalog.PROP_REAPER_IMPULSE_ID)!!,
            frame = SuitPartRegistry.findPart(SuitPartCatalog.FRAME_STANDARD_ID)!!,
            muzzle = SuitPartRegistry.findPart(SuitPartCatalog.MUZZLE_ETC_RAIL_ID)!!
        )
        val suit = armory.assembleSuitFromCore(playerUuid, core.coreUuid, initAssembly)!!
        val res = suits.reserveSuitDelivery(playerUuid, suit.suitUuid)!!
        assertTrue(suits.finishSuitDelivery(res.suitUuid, res.deliveryToken, delivered = true))
        val carrierData = buildCarrierData(suit.suitUuid, initAssembly)

        val wb = ArmoryWorkbenchSession()
        assertTrue(wb.insertExistingCarrierData(carrierData) is WorkbenchInsertResult.Accepted)
        wb.removeFunctionalPart(SuitPartSlot.ARMOR)
        wb.removeFunctionalPart(SuitPartSlot.MUZZLE)
        assertTrue(wb.insertPartDefinition(SuitPartRegistry.findPart(SuitPartCatalog.ARMOR_SPACED_HULL_ID)!!) is WorkbenchInsertResult.Accepted)
        assertTrue(wb.insertPartDefinition(SuitPartRegistry.findPart(SuitPartCatalog.MUZZLE_ROTARY_VENTURI_ID)!!) is WorkbenchInsertResult.Accepted)
        val plan = wb.buildCommitPlan(500L).getOrThrow()

        val session = TestPlayerSession(playerUuid)
        // Leave ONLY 1 free slot out of 36 (3 output items -> 1 inserted, 2 split into child AVAILABLE row!)
        session.fillSlots(InventoryDelivery.MAIN_INVENTORY_SIZE - 1)
        assertEquals(1, session.freeSlotCount())
        runtime.sessions[playerUuid] = session

        val coordinator = ArmoryCommitCoordinator(
            armoryService = armory,
            suitService = suits,
            runtime = runtime,
            adapter = HarnessDeliveryAdapter(),
            scope = ioScope
        )

        runOnServerBlocking {
            assertNotNull(coordinator.submitCommit(playerUuid, session, wb, plan))
        }

        awaitCondition {
            wb.state == WorkbenchSessionState.COMMITTED &&
                session.receivedEntries.size == 1 &&
                runBlocking { armory.listClaimableArmoryDeliveries(playerUuid).isNotEmpty() }
        }

        // Verify partial split child row holds the exact 2 undelivered recovered parts
        val remainderRow = armory.listClaimableArmoryDeliveries(playerUuid).single()
        assertNotNull(remainderRow.parentDeliveryId)
        val remainderItems = remainderRow.decodePayload().items
        assertEquals(2, remainderItems.size)

        // Attempting claim while 36/36 full releases back to AVAILABLE (0 delivered, 0 lost)
        assertEquals(0, session.freeSlotCount())
        val fullRes = armory.reserveArmoryDelivery(playerUuid, remainderRow.deliveryId)!!
        val fullClaimDone = CountDownLatch(1)
        coordinator.deliverReservedArmoryPackage(playerUuid, session, fullRes) { _, delivered, remaining ->
            assertEquals(0, delivered)
            assertEquals(2, remaining)
            fullClaimDone.countDown()
        }
        assertTrue(fullClaimDone.await(5, TimeUnit.SECONDS))
        awaitCondition {
            runBlocking { armory.getArmoryDelivery(remainderRow.deliveryId)?.deliveryStatus == SuitDeliveryStatus.AVAILABLE }
        }

        // Clear inventory and claim remaining 2 parts cleanly
        session.clearSlots()
        val finalRes = armory.reserveArmoryDelivery(playerUuid, remainderRow.deliveryId)!!
        val finalClaimDone = CountDownLatch(1)
        coordinator.deliverReservedArmoryPackage(playerUuid, session, finalRes) { _, delivered, remaining ->
            assertEquals(2, delivered)
            assertEquals(0, remaining)
            finalClaimDone.countDown()
        }
        assertTrue(finalClaimDone.await(5, TimeUnit.SECONDS))
        assertEquals(3, session.receivedEntries.size, "Total received across partial + claim must equal exact 3 items")
        awaitCondition {
            runBlocking { armory.getArmoryDelivery(remainderRow.deliveryId)?.deliveryStatus == SuitDeliveryStatus.DELIVERED }
        }
    }

    @Test
    fun `REQ-HARD-05 concurrent assembly attempts with duplicate physical core items across 6 workbenches succeed at most once`() = runBlocking {
        val db = requireNotNull(handle)
        val users = UserRepository(db)
        val armory = SuitArmoryService(db)
        val suits = SuitService(db)

        val ownerUuid = UUID.randomUUID()
        users.upsertOnJoin(ownerUuid, "DupeCoreOwner")
        val singleCore = armory.mintCore(ownerUuid, SuitPartCatalog.CORE_STANDARD_MK1_ID)

        val contenders = 6
        val startGate = CountDownLatch(1)
        val ready = CountDownLatch(contenders)
        val adapter = HarnessDeliveryAdapter()

        val sessions = (0 until contenders).map { idx ->
            val actorUuid = UUID.randomUUID()
            users.upsertOnJoin(actorUuid, "Contender_$idx")
            val s = TestPlayerSession(actorUuid)
            runtime.sessions[actorUuid] = s
            val (wb, plan) = buildNewAssemblyWorkbench(singleCore)
            Triple(actorUuid, s, wb to plan)
        }

        val coord = ArmoryCommitCoordinator(
            armoryService = armory,
            suitService = suits,
            runtime = runtime,
            adapter = adapter,
            scope = ioScope,
            beforeDbCommit = {
                ready.countDown()
                assertTrue(startGate.await(5, TimeUnit.SECONDS))
            }
        )

        runOnServerBlocking {
            for ((actorUuid, s, wbPlan) in sessions) {
                assertNotNull(coord.submitCommit(actorUuid, s, wbPlan.first, wbPlan.second))
            }
        }
        assertTrue(ready.await(5, TimeUnit.SECONDS))
        startGate.countDown()

        awaitCondition {
            sessions.all { (_, s, wbPlan) ->
                wbPlan.first.state == WorkbenchSessionState.COMMITTED ||
                    (wbPlan.first.state == WorkbenchSessionState.EDITING && s.commitFinishedCount.get() >= 1)
            }
        }

        val winners = sessions.filter { it.third.first.state == WorkbenchSessionState.COMMITTED }
        val losers = sessions.filter { it.third.first.state != WorkbenchSessionState.COMMITTED }
        assertEquals(1, winners.size, "Exactly 1 workbench must win core promotion")
        assertEquals(contenders - 1, losers.size)

        val updatedCore = armory.getCore(singleCore.coreUuid)!!
        assertEquals(SuitCoreStatus.ASSEMBLED, updatedCore.status)
        assertNotNull(updatedCore.assembledSuitUuid)
        val winnerSuit = suits.getSuit(updatedCore.assembledSuitUuid!!)!!
        assertEquals(singleCore.coreUuid, winnerSuit.coreUuid)
    }

    @Test
    fun `REQ-HARD-06 SuitPartRegistry falls back to default catalog on DB failure and isolates malformed DB rows`() = runBlocking {
        val cfg = requireNotNull(baseConfig)

        // 1. DB without suit_part_definitions table -> loadFromDatabaseOrFallback safely falls back to defaults
        val emptySchema = "suit_empty_${UUID.randomUUID().toString().replace("-", "").take(10)}"
        val brokenHandle = DatabaseHandle.connect(cfg.copy(schema = emptySchema), runMigrations = false)
        try {
            val fallbackResult = SuitPartRegistry.loadFromDatabaseOrFallback(brokenHandle)
            assertEquals(RegistryLoadSource.DEFAULT_FALLBACK, fallbackResult.source)
            assertNotNull(fallbackResult.failureCause)
            assertTrue(SuitPartRegistry.isUsingFallbackDefaults())
            assertNotNull(SuitPartRegistry.findCore(SuitPartCatalog.CORE_STANDARD_MK1_ID))
            assertTrue(SuitPartRegistry.allActiveParts().size >= 20)
            // Composing from fallback catalog works seamlessly
            val assembled = SuitAssemblyComposer.composePreset(SuitPartCatalog.PRESET_MOBILITY)
            assertEquals(3, assembled.bakedSpec.maxImpulseCharges)
        } finally {
            brokenHandle.close()
            DriverManager.getConnection(cfg.jdbcUrl, cfg.username, cfg.password).use { conn ->
                conn.createStatement().use { stmt ->
                    stmt.execute("DROP SCHEMA IF EXISTS \"$emptySchema\" CASCADE")
                }
            }
        }

        // 2. Per-row fault isolation: insert a row with invalid negative cost_coins in spec_json
        val db = requireNotNull(handle)
        db.dbQuery {
            val conn = connection
            conn.prepareStatement(
                """
                INSERT INTO suit_part_definitions (part_id, revision, slot_type, display_name, summary, detach_policy, spec_json)
                VALUES ('corrupt_test_part', 1, 'FRAME', '손상 부품', 'bad cost', 'RECOVERABLE', '{"cost_coins": -999}'::jsonb)
                """.trimIndent()
            ).use { it.executeUpdate() }
        }
        try {
            val partialResult = SuitPartRegistry.loadFromDatabaseOrFallback(db)
            assertEquals(RegistryLoadSource.DATABASE, partialResult.source)
            assertEquals(1, partialResult.skippedMalformedRows)
            assertNull(SuitPartRegistry.findPart("corrupt_test_part"))
            assertNotNull(SuitPartRegistry.findCore(SuitPartCatalog.CORE_STANDARD_MK1_ID))
        } finally {
            db.dbQuery {
                val conn = connection
                conn.prepareStatement("DELETE FROM suit_part_definitions WHERE part_id = 'corrupt_test_part'").use { it.executeUpdate() }
            }
        }
    }

    @Test
    fun `REQ-HARD-07 V6 enforces strict DESTROYED core CHECK, bidirectional core-suit composite FKs, slot bounds CHECK, and rollback re-migration`(): Unit = runBlocking {
        val db = requireNotNull(handle)
        val users = UserRepository(db)
        val armory = SuitArmoryService(db)
        val suits = SuitService(db)

        val pilot = UUID.randomUUID()
        users.upsertOnJoin(pilot, "DbIntegrityPilot")
        val core1 = armory.mintCore(pilot, SuitPartCatalog.CORE_STANDARD_MK1_ID)
        val core2 = armory.mintCore(pilot, SuitPartCatalog.CORE_STANDARD_MK1_ID)
        val assembly = SuitAssemblyComposer.composePreset(SuitPartCatalog.PRESET_MOBILITY)
        val suit1 = armory.assembleSuitFromCore(pilot, core1.coreUuid, assembly)!!

        // 1. DESTROYED without destroyed_at -> CHECK violation (23514)
        val missingDestroyedAt = assertThrows(SQLException::class.java) {
            runBlocking {
                db.dbQuery {
                    val conn = connection
                    conn.prepareStatement("UPDATE suit_cores SET status = 'DESTROYED', destroyed_at = NULL WHERE core_uuid = ?").use {
                        it.setObject(1, core2.coreUuid)
                        it.executeUpdate()
                    }
                }
            }
        }
        assertEquals("23514", missingDestroyedAt.sqlState)

        // 2. DESTROYED with assembled_at NOT NULL but assembled_suit_uuid NULL -> CHECK violation
        val halfNullDestroyed = assertThrows(SQLException::class.java) {
            runBlocking {
                db.dbQuery {
                    val conn = connection
                    conn.prepareStatement(
                        "UPDATE suit_cores SET status = 'DESTROYED', assembled_suit_uuid = NULL, assembled_at = NOW(), destroyed_at = NOW() WHERE core_uuid = ?"
                    ).use {
                        it.setObject(1, core2.coreUuid)
                        it.executeUpdate()
                    }
                }
            }
        }
        assertEquals("23514", halfNullDestroyed.sqlState)

        // 3. Valid unassembled core DESTROYED (both null + destroyed_at NOT NULL) succeeds
        val core3 = armory.mintCore(pilot, SuitPartCatalog.CORE_STANDARD_MK1_ID)
        db.dbQuery {
            val conn = connection
            conn.prepareStatement(
                "UPDATE suit_cores SET status = 'DESTROYED', destroyed_at = NOW() WHERE core_uuid = ?"
            ).use {
                it.setObject(1, core3.coreUuid)
                assertEquals(1, it.executeUpdate())
            }
        }
        assertNotNull(armory.getCore(core3.coreUuid)?.destroyedAt)

        // 4. Bidirectional FK: inserting suits(core_uuid = core2) WITHOUT updating suit_cores(core2).assembled_suit_uuid fails at COMMIT
        val oneSidedSuitEx = assertThrows(SQLException::class.java) {
            runBlocking {
                db.dbQuery {
                    val conn = connection
                    conn.prepareStatement(
                        """
                        INSERT INTO suits (suit_uuid, owner_uuid, model_id, blueprint_revision, status, delivery_status, fuel, max_fuel, heat, max_heat, core_uuid)
                        VALUES (?, ?, 'test', 1, 'ACTIVE', 'AVAILABLE', 1000, 1000, 0.0, 100.0, ?)
                        """.trimIndent()
                    ).use {
                        it.setObject(1, UUID.randomUUID())
                        it.setObject(2, pilot)
                        it.setObject(3, core2.coreUuid)
                        it.executeUpdate()
                    }
                }
            }
        }
        assertEquals("23503", oneSidedSuitEx.sqlState)

        // 5. Bidirectional FK: pointing core2.assembled_suit_uuid to legacy suit (whose core_uuid IS NULL) fails at COMMIT
        val legacySuit = suits.mintSuit(pilot)
        val crossLinkEx = assertThrows(SQLException::class.java) {
            runBlocking {
                db.dbQuery {
                    val conn = connection
                    conn.prepareStatement(
                        "UPDATE suit_cores SET status = 'ASSEMBLED', assembled_suit_uuid = ?, assembled_at = NOW() WHERE core_uuid = ?"
                    ).use {
                        it.setObject(1, legacySuit.suitUuid)
                        it.setObject(2, core2.coreUuid)
                        it.executeUpdate()
                    }
                }
            }
        }
        assertEquals("23503", crossLinkEx.sqlState)

        // 6. suit_part_definitions CHECK rejects active_slot_count > 8, tactical_slot_count > 8, and software_slot_count > 27 (exosuit V5)
        val badSlotEx = assertThrows(SQLException::class.java) {
            runBlocking {
                db.dbQuery {
                    val conn = connection
                    conn.prepareStatement(
                        """
                        INSERT INTO suit_part_definitions (part_id, revision, slot_type, display_name, detach_policy, spec_json)
                        VALUES ('core_bad_slots', 1, 'CORE', '초과 슬롯 코어', 'RECOVERABLE', '{"active_slot_count": 9, "software_slot_count": 28}'::jsonb)
                        """.trimIndent()
                    ).use { it.executeUpdate() }
                }
            }
        }
        assertEquals("23514", badSlotEx.sqlState)

        // 7. Confirmed death sets destroyed_at on linked suit_core while keeping bidirectional link intact
        assertTrue(suits.destroySuitOnDeath(suit1.suitUuid, pilot, "void"))
        val destroyedCore1 = armory.getCore(core1.coreUuid)!!
        assertEquals(SuitCoreStatus.DESTROYED, destroyedCore1.status)
        assertEquals(suit1.suitUuid, destroyedCore1.assembledSuitUuid)
        assertNotNull(destroyedCore1.assembledAt)
        assertNotNull(destroyedCore1.destroyedAt)

        // 8. Explicit V5 -> V4 -> V3 rollback SQL + forward re-apply verification on a dedicated isolated schema
        val cfg = requireNotNull(baseConfig)
        val rollbackSchema = "suit_v6rb_${UUID.randomUUID().toString().replace("-", "").take(10)}"
        val rbHandle = DatabaseHandle.connect(cfg.copy(schema = rollbackSchema), runMigrations = true)
        try {
            val cl = Thread.currentThread().contextClassLoader
            val rbV6 = requireNotNull(cl.getResourceAsStream("db/rollback/exosuit/V6__rollback_starter_core_grants.sql")).bufferedReader().use { it.readText() }
            val rbV5 = requireNotNull(cl.getResourceAsStream("db/rollback/exosuit/V5__rollback_loadout_blueprints_and_expand_slots.sql")).bufferedReader().use { it.readText() }
            val rbV4 = requireNotNull(cl.getResourceAsStream("db/rollback/exosuit/V4__rollback_phase3a2_nanoparticles_docks_and_utilities.sql")).bufferedReader().use { it.readText() }
            val rbV3 = requireNotNull(cl.getResourceAsStream("db/rollback/exosuit/V3__rollback_harden_armory_integrity_and_deliveries.sql")).bufferedReader().use { it.readText() }
            val fwV3 = requireNotNull(cl.getResourceAsStream("db/migration/exosuit/V3__harden_armory_integrity_and_deliveries.sql")).bufferedReader().use { it.readText() }
            val fwV4 = requireNotNull(cl.getResourceAsStream("db/migration/exosuit/V4__phase3a2_nanoparticles_docks_and_utilities.sql")).bufferedReader().use { it.readText() }
            val fwV5 = requireNotNull(cl.getResourceAsStream("db/migration/exosuit/V5__create_loadout_blueprints_and_expand_slots.sql")).bufferedReader().use { it.readText() }
            val fwV6 = requireNotNull(cl.getResourceAsStream("db/migration/exosuit/V6__create_starter_core_grants.sql")).bufferedReader().use { it.readText() }
            rbHandle.dbQuery {
                val conn = connection
                conn.createStatement().use { stmt ->
                    stmt.execute(rbV6)
                    stmt.execute(rbV5)
                    stmt.execute(rbV4)
                    stmt.execute(rbV3)
                    stmt.execute(fwV3)
                    stmt.execute(fwV4)
                    stmt.execute(fwV5)
                    stmt.execute(fwV6)
                }
            }
        } finally {
            rbHandle.close()
            DriverManager.getConnection(cfg.jdbcUrl, cfg.username, cfg.password).use { conn ->
                conn.createStatement().use { stmt ->
                    stmt.execute("DROP SCHEMA IF EXISTS \"$rollbackSchema\" CASCADE")
                }
            }
        }
    }

    @Test
    fun `REQ-ALIGN-01 purchaseCoreAndReserve preserves physical core in armory_deliveries across disconnect and stale manual resolution`() = runBlocking {
        val db = requireNotNull(handle)
        val users = UserRepository(db)
        val armory = SuitArmoryService(db)
        val suits = SuitService(db)

        val buyer = UUID.randomUUID()
        users.upsertOnJoin(buyer, "CoreBuyerDisconnect")
        setBalance(db, buyer, 10_000L)

        val purchased = armory.purchaseCoreAndReserve(buyer, SuitPartCatalog.CORE_STANDARD_MK1_ID)!!
        assertEquals(5_000L, users.findByUuid(buyer)?.balance)
        assertEquals(ArmoryDeliveryPackageType.CORE_PURCHASE, purchased.delivery.packageType)

        // Simulate disconnect before delivery completes
        val disconnectedSession = TestPlayerSession(buyer)
        val coordinator = ArmoryCommitCoordinator(
            armoryService = armory,
            suitService = suits,
            runtime = runtime,
            adapter = HarnessDeliveryAdapter(),
            scope = ioScope
        )
        val releaseDone = CountDownLatch(1)
        coordinator.deliverReservedArmoryPackage(buyer, disconnectedSession, purchased.delivery) { valid, delivered, _ ->
            assertFalse(valid)
            assertEquals(0, delivered)
            releaseDone.countDown()
        }
        assertTrue(releaseDone.await(5, TimeUnit.SECONDS))
        awaitCondition {
            runBlocking { armory.getArmoryDelivery(purchased.delivery.deliveryId)?.deliveryStatus == SuitDeliveryStatus.AVAILABLE }
        }

        // Reconnect and claim physical core once
        val newSession = TestPlayerSession(buyer)
        runtime.sessions[buyer] = newSession
        val claimRes = armory.reserveArmoryDelivery(buyer, purchased.delivery.deliveryId)!!

        // Verify stale read-only audit & manual resolution API on a second purchase
        val stalePurchase = armory.purchaseCoreAndReserve(buyer, SuitPartCatalog.CORE_STANDARD_MK1_ID)!!
        val staleList = armory.findStaleArmoryDeliveries(olderThanMinutes = 0L)
        assertTrue(staleList.any { it.deliveryId == stalePurchase.delivery.deliveryId })
        assertTrue(armory.resolveStaleArmoryDelivery(stalePurchase.delivery.deliveryId, StaleResolutionAction.REOPEN_AVAILABLE))
        assertEquals(SuitDeliveryStatus.AVAILABLE, armory.getArmoryDelivery(stalePurchase.delivery.deliveryId)?.deliveryStatus)

        val claimDone = CountDownLatch(1)
        coordinator.deliverReservedArmoryPackage(buyer, newSession, claimRes) { valid, delivered, remaining ->
            assertTrue(valid)
            assertEquals(1, delivered)
            assertEquals(0, remaining)
            claimDone.countDown()
        }
        assertTrue(claimDone.await(5, TimeUnit.SECONDS))
        val receivedCore = newSession.receivedEntries.filterIsInstance<ArmoryDeliveryItemEntry.PhysicalCore>().single()
        assertEquals(purchased.core.coreUuid, receivedCore.coreUuid)
        awaitCondition {
            runBlocking { armory.getArmoryDelivery(purchased.delivery.deliveryId)?.deliveryStatus == SuitDeliveryStatus.DELIVERED }
        }
    }

    @Test
    fun `INV-PART-CONSERVATION INV-CNC-001 concurrent stale carrier re-tune race succeeds once via tuning_count CAS`() = runBlocking {
        val db = requireNotNull(handle)
        val users = UserRepository(db)
        val armory = SuitArmoryService(db)
        val suits = SuitService(db)

        val pilot = UUID.randomUUID()
        users.upsertOnJoin(pilot, "StaleTuneRacePilot")
        setBalance(db, pilot, 5_000L)

        val core = armory.mintCore(pilot, SuitPartCatalog.CORE_STANDARD_MK1_ID)
        val initialAssembly = SuitAssemblyComposer.composePreset(SuitPartCatalog.PRESET_MOBILITY)
        val suit = armory.assembleSuitFromCore(pilot, core.coreUuid, initialAssembly)!!
        val suitRes = SuitService(db).reserveSuitDelivery(pilot, suit.suitUuid)!!
        assertTrue(SuitService(db).finishSuitDelivery(suitRes.suitUuid, suitRes.deliveryToken, delivered = true))
        assertEquals(0, suit.tuningCount)

        val tunedAssembly = SuitAssemblyComposer.composePreset(SuitPartCatalog.PRESET_SUPPORT)
            .copy(tuningCount = 1)
        val detachedPart = SuitPartRegistry.findPart(SuitPartCatalog.MUZZLE_ROTARY_VENTURI_ID)!!
        val carrierPayload = ArmoryDeliveryPayload(
            items = listOf(
                ArmoryDeliveryItemEntry.TunedSuitCarrier(
                    suitUuid = suit.suitUuid,
                    modelId = tunedAssembly.modelId,
                    displayName = tunedAssembly.displayName,
                    projectionItemId = tunedAssembly.projectionItemId,
                    tintRgb = tunedAssembly.tintRgb,
                    bakedSpec = tunedAssembly.bakedSpec,
                    loadout = tunedAssembly.loadout,
                    armorSnapshot = tunedAssembly.armorSnapshot,
                    deploymentMode = tunedAssembly.deploymentMode,
                    sealed = tunedAssembly.sealed,
                    tuningCount = 999, // intentionally wrong; DB TX must sync to updatedSuit.tuningCount (1)
                    cipher = SuitCipherSlot.UNENCRYPTED
                ),
                ArmoryDeliveryItemEntry.PhysicalPart(detachedPart, 1)
            )
        )

        // 8 concurrent threads race to re-tune the same suit using stale/duplicated expectedTuningCount = 0
        val threads = 8
        val startLatch = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(threads)
        val results = CopyOnWriteArrayList<SuitTuneWithDeliveryResult>()
        try {
            val futures = (1..threads).map {
                pool.submit {
                    startLatch.await(5, TimeUnit.SECONDS)
                    val res = runBlocking {
                        armory.tuneExistingSuitWithDelivery(
                            actorUuid = pilot,
                            suitUuid = suit.suitUuid,
                            updatedAssembly = tunedAssembly,
                            tuningFeeCoins = 500L,
                            deliveryPayload = carrierPayload,
                            idempotencyKey = UUID.randomUUID(),
                            expectedTuningCount = 0
                        )
                    }
                    results += res
                }
            }
            startLatch.countDown()
            futures.forEach { it.get(15, TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
        }

        val successes = results.filterIsInstance<SuitTuneWithDeliveryResult.Success>()
        val staleRejects = results.filterIsInstance<SuitTuneWithDeliveryResult.StaleCarrierVersion>()
        assertEquals(1, successes.size, "Exactly one re-tune must win expectedTuningCount=0 CAS")
        assertEquals(threads - 1, staleRejects.size, "All other stale/duplicated re-tune attempts must fail with StaleCarrierVersion")
        assertEquals(4_500L, users.findByUuid(pilot)?.balance, "Tuning fee must be debited exactly once")
        assertEquals(1, suits.getSuit(suit.suitUuid)?.tuningCount)

        val winner = successes.single()
        val persistedDelivery = armory.getArmoryDelivery(winner.delivery.deliveryId)!!
        val carrierEntry = persistedDelivery.decodePayload().items
            .filterIsInstance<ArmoryDeliveryItemEntry.TunedSuitCarrier>()
            .single()
        assertEquals(1, carrierEntry.tuningCount, "Persisted TunedSuitCarrier.tuningCount must match DB updatedSuit.tuningCount")

        // Verify ArmoryCommitCoordinator cleanly rolls back stale carrier (tuningCount=0 vs DB tuningCount=1) to EDITING
        val session = TestPlayerSession(pilot)
        runtime.sessions[pilot] = session
        val staleCarrier = SuitCarrierData(
            identity = SuitCarrierIdentity(suit.suitUuid, initialAssembly.modelId, 1, initialAssembly.displayName),
            bakedSpec = initialAssembly.bakedSpec,
            runtimeState = SuitFlightState.initial(initialAssembly.bakedSpec, 0L),
            loadout = initialAssembly.loadout,
            sealed = false,
            tuningCount = 0
        )
        val workbench = ArmoryWorkbenchSession()
        assertTrue(workbench.insertExistingCarrierData(staleCarrier) is WorkbenchInsertResult.Accepted)
        val plan = workbench.buildCommitPlan(500L).getOrThrow()

        val coordinator = ArmoryCommitCoordinator(
            armoryService = armory,
            suitService = suits,
            runtime = runtime,
            adapter = HarnessDeliveryAdapter(),
            scope = ioScope
        )
        var launchedJob: kotlinx.coroutines.Job? = null
        runOnServerBlocking {
            launchedJob = coordinator.submitCommit(pilot, session, workbench, plan)
        }
        assertNotNull(launchedJob)
        launchedJob!!.join()
        awaitCondition { workbench.state == WorkbenchSessionState.EDITING }
        assertEquals(4_500L, users.findByUuid(pilot)?.balance, "Rejected stale coordinator commit must not debit coins")
        assertEquals(1, suits.getSuit(suit.suitUuid)?.tuningCount)
    }

    @Test
    fun `INV-CNC-005 ArmoryCommitCoordinator suppresses false success on token mismatch and resolveStaleArmoryDeliveryPartial splits remaining items atomically`() = runBlocking {
        val db = requireNotNull(handle)
        val users = UserRepository(db)
        val armory = SuitArmoryService(db)
        val suits = SuitService(db)

        val playerUuid = UUID.randomUUID()
        users.upsertOnJoin(playerUuid, "PartialStalePilot")

        val partA = SuitPartRegistry.findPart(SuitPartCatalog.MUZZLE_ROTARY_VENTURI_ID)!!
        val partB = SuitPartRegistry.findPart(SuitPartCatalog.ARMOR_SPACED_HULL_ID)!!
        val partC = SuitPartRegistry.findPart(SuitPartCatalog.PROP_REAPER_IMPULSE_ID)!!
        val threeItemPayload = ArmoryDeliveryPayload(
            items = listOf(
                ArmoryDeliveryItemEntry.PhysicalPart(partA, 1),
                ArmoryDeliveryItemEntry.PhysicalPart(partB, 1),
                ArmoryDeliveryItemEntry.PhysicalPart(partC, 1)
            )
        )

        // 1. Token mismatch (finishArmoryDelivery returns null) -> coordinator MUST NOT report success or /suit claim!
        val createdId = armory.createRollbackEscrowDelivery(
            ownerUuid = playerUuid,
            payload = threeItemPayload
        ).deliveryId
        val reserved = armory.reserveArmoryDelivery(playerUuid, createdId)!!
        val wrongTokenReservation = reserved.copy(deliveryToken = UUID.randomUUID())

        val session = TestPlayerSession(playerUuid)
        runtime.sessions[playerUuid] = session
        val coordinator = ArmoryCommitCoordinator(
            armoryService = armory,
            suitService = suits,
            runtime = runtime,
            adapter = HarnessDeliveryAdapter(),
            scope = ioScope,
            finishRetryDelaysMs = longArrayOf(0L, 0L)
        )

        val mismatchDone = CountDownLatch(1)
        var callbackValidSession: Boolean? = null
        coordinator.deliverReservedArmoryPackage(playerUuid, session, wrongTokenReservation) { valid, _, _ ->
            callbackValidSession = valid
            mismatchDone.countDown()
        }
        assertTrue(mismatchDone.await(5, TimeUnit.SECONDS))
        assertEquals(false, callbackValidSession, "Token mismatch must NOT invoke onComplete(validSession=true)")
        assertTrue(
            session.messages.any { it.contains("DB 확정에 실패") || it.contains("운영자 확인 대기") },
            "Player must receive operator-review warning on DB confirmation mismatch, got: ${session.messages}"
        )
        assertFalse(
            session.messages.any { it.contains("/suit claim") },
            "Must never emit false '/suit claim' prompt when finishArmoryDelivery returned null"
        )
        // Row remains DELIVERING with original reservation token untouched
        val stillDelivering = armory.getArmoryDelivery(createdId)!!
        assertEquals(SuitDeliveryStatus.DELIVERING, stillDelivering.deliveryStatus)
        assertEquals(reserved.deliveryToken, stillDelivering.deliveryToken)

        // 2. Partial stale recovery: invalid index sets (empty, out-of-bounds, full-set) must be rejected
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { armory.resolveStaleArmoryDeliveryPartial(createdId, emptySet(), minAgeMinutes = 0L) }
        }
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { armory.resolveStaleArmoryDeliveryPartial(createdId, setOf(0, 1, 2), minAgeMinutes = 0L) }
        }
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { armory.resolveStaleArmoryDeliveryPartial(createdId, setOf(3), minAgeMinutes = 0L) }
        }

        // Valid partial split: index 0 already delivered in-game, indices {1, 2} still missing -> child AVAILABLE row created
        val childId = armory.resolveStaleArmoryDeliveryPartial(createdId, setOf(1, 2), minAgeMinutes = 0L)
        assertNotNull(childId)
        val parentAfter = armory.getArmoryDelivery(createdId)!!
        assertEquals(SuitDeliveryStatus.DELIVERED, parentAfter.deliveryStatus)

        val childAfter = armory.getArmoryDelivery(childId!!)!!
        assertEquals(SuitDeliveryStatus.AVAILABLE, childAfter.deliveryStatus)
        assertEquals(createdId, childAfter.parentDeliveryId)
        val childItems = childAfter.decodePayload().items
        assertEquals(2, childItems.size)
        val childPartIds = childItems.map { (it as ArmoryDeliveryItemEntry.PhysicalPart).definition.partId }
        assertEquals(listOf(partB.partId, partC.partId), childPartIds)

        // Second split on already-DELIVERED parent returns null (idempotent/safe)
        assertEquals(null, armory.resolveStaleArmoryDeliveryPartial(createdId, setOf(1), minAgeMinutes = 0L))
    }

    private suspend fun setBalance(db: DatabaseHandle, userUuid: UUID, amount: Long) {
        db.dbQuery {
            val conn = connection
            conn.prepareStatement("UPDATE users SET balance = ? WHERE uuid = ?").use { stmt ->
                stmt.setLong(1, amount)
                stmt.setObject(2, userUuid)
                stmt.executeUpdate()
            }
        }
    }

    @Test
    fun `ADR-028 Q3b 8-way concurrent claimStarterCoreAndReserve wins strictly once, supports tier upgrade validator and research gate, assembles suit, and omits core from hub supply`() = runBlocking {
        val db = requireNotNull(handle)
        val users = UserRepository(db)
        val armory = SuitArmoryService(db)
        val claimant = UUID.randomUUID()
        val admin = UUID.randomUUID()
        users.upsertOnJoin(claimant, "StarterClaimant")
        users.upsertOnJoin(admin, "StarterAdmin")

        // Register module capabilities & custom string validator on isolated test registry
        val caps = prd.minecraft.suit.core.module.CapabilityRegistry()
        val testContext = object : prd.minecraft.suit.core.module.SuitModuleContext {
            override val registry = prd.minecraft.suit.core.module.SuitModuleRegistry()
            override val capabilities = caps
            override val events = prd.minecraft.suit.core.event.SuitEventBus { ioScope }
            override val content = prd.minecraft.suit.core.registry.SuitContentRegistry()
        }
        ExosuitModuleBootstrap().onInitialize(testContext)

        // StarterSupplyProviderPort must omit suit_core_mk1 / any CORE offer (Q3)
        val supplyOffers = caps.getCapabilities<prd.minecraft.suit.core.persistence.StarterSupplyProviderPort>()
            .flatMap { it.listOffers() }
        assertTrue(supplyOffers.none { it.id == "suit_core_mk1" || it.displayName.contains("코어") })

        prd.minecraft.suit.config.DynamicParameterRegistry.loadFromDatabase(db)

        // 1. 8-way concurrent claim race behind barrier with default_grants=1 -> strictly 1 winner
        val barrier = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(8)
        val outcomes = try {
            val futures = (1..8).map {
                pool.submit<StarterCoreClaimResult> {
                    barrier.await()
                    runBlocking { armory.claimStarterCoreAndReserve(claimant) }
                }
            }
            barrier.countDown()
            futures.map { it.get() }
        } finally {
            pool.shutdownNow()
        }
        val winners = outcomes.filterIsInstance<StarterCoreClaimResult.Reserved>()
        val noGrants = outcomes.filterIsInstance<StarterCoreClaimResult.NoGrantsRemaining>()
        assertEquals(1, winners.size, "Exactly 1 concurrent caller may claim the single starter grant")
        assertEquals(7, noGrants.size)

        val claimed = winners.single()
        assertEquals(0L, claimed.core.purchasePrice)
        assertEquals(SuitPartCatalog.CORE_STANDARD_MK1_ID, claimed.core.corePartId)
        assertEquals(0, claimed.remainingAfter)
        assertEquals(ArmoryDeliveryPackageType.STARTER_CORE_GRANT, claimed.delivery.packageType)

        // Finish delivery so core enters AVAILABLE circulation & assemble a full suit with it (INV-CORE-ONCE)
        assertNotNull(armory.finishArmoryDelivery(claimed.delivery.deliveryId, claimed.delivery.deliveryToken, deliveredEntries = 1))
        val (_, plan) = buildNewAssemblyWorkbench(claimed.core)
        val assembled = armory.assembleSuitFromCoreAndReserve(claimant, claimed.core.coreUuid, plan.assembly)
        assertNotNull(assembled)
        assertEquals(claimed.core.coreUuid, assembled!!.suit.coreUuid)

        // 2. Grant additional allowance (+2) and verify OPS_GRANT audit row
        val (remAfterGrant, totalAfterGrant) = armory.grantStarterCoreAllowance(claimant, 2, admin, "q3b_test_grant")
        assertEquals(2, remAfterGrant)
        assertEquals(3, totalAfterGrant)
        val opsAuditCount = db.readOnlyJdbc { conn ->
            conn.prepareStatement(
                "SELECT COUNT(*) FROM suit_starter_core_grant_audit WHERE user_uuid = ? AND action = 'OPS_GRANT' AND delta = 2"
            ).use { st ->
                st.setObject(1, claimant)
                st.executeQuery().use { rs -> rs.next(); rs.getInt(1) }
            }
        }
        assertEquals(1, opsAuditCount)

        // 3. Custom validator rejects bogus part_id and accepts valid Tier-2 core ID, upgrading dispensed core
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking {
                prd.minecraft.suit.config.DynamicParameterRegistry.updateParameter(
                    db = db,
                    paramKey = "suit.starter_core.part_id",
                    newValue = "nonexistent_core_id",
                    actorUuid = admin,
                    reason = "invalid test",
                    allowedTiers = setOf(prd.minecraft.suit.config.ParameterAccessTier.COUNCIL, prd.minecraft.suit.config.ParameterAccessTier.DEV_DEBUG)
                )
            }
        }
        prd.minecraft.suit.config.DynamicParameterRegistry.updateParameter(
            db = db,
            paramKey = "suit.starter_core.part_id",
            newValue = SuitPartCatalog.CORE_CRYO_ENDOTHERMIC_ID,
            actorUuid = admin,
            reason = "tier upgrade test",
            allowedTiers = setOf(prd.minecraft.suit.config.ParameterAccessTier.COUNCIL, prd.minecraft.suit.config.ParameterAccessTier.DEV_DEBUG)
        )
        prd.minecraft.suit.config.DynamicParameterRegistry.updateParameter(
            db = db,
            paramKey = "suit.starter_core.required_research_node",
            newValue = "cryo_core_unlock",
            actorUuid = admin,
            reason = "research lock test",
            allowedTiers = setOf(prd.minecraft.suit.config.ParameterAccessTier.COUNCIL, prd.minecraft.suit.config.ParameterAccessTier.DEV_DEBUG)
        )

        // Blocked while research node is locked
        val lockedRes = armory.claimStarterCoreAndReserve(claimant, researchUnlockedChecker = { false })
        assertTrue(lockedRes is StarterCoreClaimResult.ResearchLocked)
        assertEquals(2, armory.getStarterCoreGrantStatus(claimant).remainingGrants)

        // Unlocked dispenses upgraded Cryo core
        val upgradedRes = armory.claimStarterCoreAndReserve(claimant, researchUnlockedChecker = { it == "cryo_core_unlock" })
        assertTrue(upgradedRes is StarterCoreClaimResult.Reserved)
        upgradedRes as StarterCoreClaimResult.Reserved
        assertEquals(SuitPartCatalog.CORE_CRYO_ENDOTHERMIC_ID, upgradedRes.core.corePartId)
        assertEquals(1, upgradedRes.remainingAfter)
    }

    @Test
    fun `GATE_ARMORY_COMMIT blocks SuitService purchase before balance debit and rolls back ArmoryCommitCoordinator cleanly`() = runBlocking {
        val db = requireNotNull(handle)
        val users = UserRepository(db)
        val armory = SuitArmoryService(db)
        val suits = SuitService(db)

        val buyer = UUID.randomUUID()
        users.upsertOnJoin(buyer, "ArmoryGatePilot")
        setBalance(db, buyer, 5_000L)
        val core = armory.mintCore(buyer, SuitPartCatalog.CORE_STANDARD_MK1_ID)
        val bp = SuitBlueprintRegistry.resolveOrDefault("standard_mk1")

        val trippedFlag = AtomicBoolean(true)
        assertNull(
            SuitCoreRuntime.capabilities.getCapability<OpsCircuitBreakerGate>(),
            "OpsCircuitBreakerGate capability must be clean before registration"
        )
        val fakeGate = object : OpsCircuitBreakerGate {
            override fun isTripped(gateKey: String): Boolean =
                gateKey == OpsCircuitBreakerGate.GATE_ARMORY_COMMIT && trippedFlag.get()

            override fun reasonOf(gateKey: String): String? =
                if (isTripped(gateKey)) "긴급 아머리 점검" else null
        }
        SuitCoreRuntime.capabilities.registerCapability<OpsCircuitBreakerGate>(fakeGate)
        try {
            // 1. Direct purchaseSuitFromBlueprint rejects with ArmoryCircuitTrippedException before touching balance or suits table.
            val purchaseEx = assertThrows(ArmoryCircuitTrippedException::class.java) {
                runBlocking {
                    suits.purchaseSuitFromBlueprint(buyer, bp, price = 1_000L)
                }
            }
            assertTrue(purchaseEx.message!!.contains("긴급 동결"))
            assertEquals(5_000L, users.findByUuid(buyer)?.balance)
            val suitCount = db.readOnlyJdbc { conn ->
                conn.prepareStatement("SELECT COUNT(*) FROM suits WHERE owner_uuid = ?").use { st ->
                    st.setObject(1, buyer)
                    st.executeQuery().use { rs -> rs.next(); rs.getInt(1) }
                }
            }
            assertEquals(0, suitCount)

            // 2. ArmoryCommitCoordinator.submitCommit rejects immediately while GATE_ARMORY_COMMIT is tripped.
            val (wb1, plan1) = buildNewAssemblyWorkbench(core)
            val session1 = TestPlayerSession(buyer)
            runtime.sessions[buyer] = session1
            val adapter = HarnessDeliveryAdapter()
            val coord = ArmoryCommitCoordinator(
                armoryService = armory,
                suitService = suits,
                runtime = runtime,
                adapter = adapter,
                scope = ioScope
            )
            var earlyJob: kotlinx.coroutines.Job? = null
            runOnServerBlocking {
                earlyJob = coord.submitCommit(buyer, session1, wb1, plan1)
            }
            assertNull(earlyJob, "Tripped GATE_ARMORY_COMMIT must reject synchronously before workbench commit")
            assertEquals(WorkbenchSessionState.EDITING, wb1.state)
            assertTrue(session1.messages.any { it.contains("긴급 동결") })

            // 3. If GATE_ARMORY_COMMIT trips concurrently before DB commit, NEW_ASSEMBLY performs clean rollback (not AMBIGUOUS_HELD).
            trippedFlag.set(false)
            val (wb2, plan2) = buildNewAssemblyWorkbench(core)
            val session2 = TestPlayerSession(buyer)
            runtime.sessions[buyer] = session2
            val raceCoord = ArmoryCommitCoordinator(
                armoryService = armory,
                suitService = suits,
                runtime = runtime,
                adapter = adapter,
                scope = ioScope,
                beforeDbCommit = { trippedFlag.set(true) }
            )
            runOnServerBlocking {
                assertNotNull(raceCoord.submitCommit(buyer, session2, wb2, plan2))
            }
            awaitCondition {
                wb2.state == WorkbenchSessionState.EDITING && session2.commitFinishedCount.get() == 1
            }
            assertTrue(session2.messages.any { it.contains("긴급 동결") && it.contains("보존") })
            assertTrue(session2.messages.none { it.contains("에스크로를 보류") })
            val coreStatus = db.readOnlyJdbc { conn ->
                conn.prepareStatement("SELECT status FROM suit_cores WHERE core_uuid = ?").use { st ->
                    st.setObject(1, core.coreUuid)
                    st.executeQuery().use { rs -> rs.next(); rs.getString(1) }
                }
            }
            assertEquals("AVAILABLE", coreStatus)
        } finally {
            SuitCoreRuntime.capabilities.unregister(OpsCircuitBreakerGate::class.java, fakeGate)
        }
    }
}
