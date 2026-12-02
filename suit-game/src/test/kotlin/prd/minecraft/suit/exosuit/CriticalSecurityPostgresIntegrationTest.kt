package prd.minecraft.suit.exosuit

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import net.minecraft.SharedConstants
import net.minecraft.server.Bootstrap
import net.minecraft.world.entity.EquipmentSlot
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import prd.minecraft.suit.database.DatabaseConfig
import prd.minecraft.suit.database.DatabaseHandle
import prd.minecraft.suit.database.UserRepository
import java.sql.DriverManager
import java.sql.SQLException
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Isolated PostgreSQL 16 (`SUIT_TEST_DB_*`) concurrency & FK integrity tests for CRITICAL fixes
 * C-4 (DB-confirmed 1-time death salvage + missing-user FK auto-heal) and C-5/C-6 (`ROLLBACK_ESCROW` FK auto-heal).
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class CriticalSecurityPostgresIntegrationTest {

    private var baseConfig: DatabaseConfig? = null
    private var isolatedSchema: String? = null
    private var dbHandle: DatabaseHandle? = null

    private lateinit var ioScope: CoroutineScope
    private lateinit var suitService: SuitService
    private lateinit var armoryService: SuitArmoryService
    private lateinit var userRepository: UserRepository

    @BeforeAll
    fun setupDatabase() {
        SharedConstants.tryDetectVersion()
        Bootstrap.bootStrap()
        SuitPartRegistry.resetToDefaults()

        val testConfig = DatabaseConfig.fromTestEnv()
        assumeTrue(
            testConfig != null,
            "Skipping CriticalSecurityPostgresIntegrationTest: SUIT_TEST_DB_URL/USER/PASSWORD not configured"
        )
        baseConfig = testConfig

        val schemaName = "suit_crit_${UUID.randomUUID().toString().replace("-", "").take(12)}"
        isolatedSchema = schemaName
        val handle = DatabaseHandle.connect(testConfig!!.copy(schema = schemaName), runMigrations = true)
        dbHandle = handle
        suitService = SuitService(handle)
        armoryService = SuitArmoryService(handle)
        userRepository = UserRepository(handle)
        runBlocking {
            SuitPartRegistry.loadFromDatabaseOrFallback(handle)
        }
    }

    @BeforeEach
    fun setupPerTest() {
        ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }

    @AfterEach
    fun teardownPerTest() {
        ioScope.cancel()
    }

    @AfterAll
    fun teardownDatabase() {
        SuitPartRegistry.resetToDefaults()
        dbHandle?.close()
        val cfg = baseConfig ?: return
        val s = isolatedSchema ?: return
        runCatching {
            DriverManager.getConnection(cfg.jdbcUrl, cfg.username, cfg.password).use { conn ->
                conn.createStatement().use { stmt ->
                    stmt.execute("DROP SCHEMA IF EXISTS \"$s\" CASCADE")
                }
            }
        }
    }

    private fun buildAssemblyForCore(core: SuitCoreRecord): ComposedSuitAssembly {
        val coreDef = SuitPartDefinition.fromFullJson(core.bakedCoreSpecJson)!!
        val wb = ArmoryWorkbenchSession()
        assertTrue(wb.insertPhysicalCoreData(PhysicalSuitCoreData(core.coreUuid, coreDef)) is WorkbenchInsertResult.Accepted)
        assertTrue(wb.insertPartDefinition(SuitPartRegistry.findPart(SuitPartCatalog.ARMOR_STF_NANOMESH_ID)!!) is WorkbenchInsertResult.Accepted)
        assertTrue(wb.insertPartDefinition(SuitPartRegistry.findPart(SuitPartCatalog.PROP_REAPER_IMPULSE_ID)!!) is WorkbenchInsertResult.Accepted)
        assertTrue(wb.insertPartDefinition(SuitPartRegistry.findPart(SuitPartCatalog.FRAME_STANDARD_ID)!!) is WorkbenchInsertResult.Accepted)
        assertTrue(wb.insertPartDefinition(SuitPartRegistry.findPart(SuitPartCatalog.MUZZLE_ETC_RAIL_ID)!!) is WorkbenchInsertResult.Accepted)
        return wb.buildCommitPlan(500L).getOrThrow().assembly
    }

    @Test
    fun `C-4 INV-DEATH-LOOT-ONCE concurrent duplicate suit deaths confirm salvage drop exactly once`() = runBlocking {
        val ownerUuid = UUID.randomUUID()
        userRepository.upsertOnJoin(ownerUuid, "pilot_c4_race")

        val core = armoryService.mintCore(ownerUuid, SuitPartCatalog.CORE_STANDARD_MK1_ID)
        val assembly = buildAssemblyForCore(core)
        val assembled = armoryService.assembleSuitFromCoreAndReserve(ownerUuid, core.coreUuid, assembly, UUID.randomUUID())
        assertNotNull(assembled)
        val suitUuid = assembled!!.suit.suitUuid

        val salvagePlan = DeathSalvagePlan(
            armorSnbts = mapOf(EquipmentSlot.HEAD to "{id:\"minecraft:diamond_helmet\",count:1}"),
            recoverableParts = listOf(SuitPartRegistry.findPart(SuitPartCatalog.MUZZLE_ETC_RAIL_ID)!!)
        )

        val racers = 20
        val startGate = CountDownLatch(1)
        val doneGate = CountDownLatch(racers)
        val confirmedDrops = AtomicInteger(0)
        val blockedDuplicates = AtomicInteger(0)
        val dbErrors = AtomicInteger(0)
        val serverExecutor = Executors.newSingleThreadExecutor()

        try {
            val pool = Executors.newFixedThreadPool(racers)
            try {
                for (i in 0 until racers) {
                    pool.submit {
                        startGate.await(5, TimeUnit.SECONDS)
                        SuitDeathListener.launchDbConfirmedSalvage(
                            suitUuid = suitUuid,
                            playerUuid = ownerUuid,
                            cause = "fall",
                            salvagePlan = salvagePlan,
                            scope = ioScope,
                            destroyInDb = { suitService.destroySuitOnDeath(suitUuid, ownerUuid, "fall") },
                            executeOnServer = { task -> serverExecutor.execute(task) },
                            onConfirmedSalvage = {
                                confirmedDrops.incrementAndGet()
                                doneGate.countDown()
                            },
                            onDuplicateBlocked = {
                                blockedDuplicates.incrementAndGet()
                                doneGate.countDown()
                            },
                            onDbFailure = {
                                dbErrors.incrementAndGet()
                                doneGate.countDown()
                            }
                        )
                    }
                }
                startGate.countDown()
                assertTrue(doneGate.await(15, TimeUnit.SECONDS), "All racing death salvage tasks must finish")
            } finally {
                pool.shutdownNow()
            }
        } finally {
            serverExecutor.shutdownNow()
        }

        assertEquals(0, dbErrors.get(), "Zero DB errors expected")
        assertEquals(1, confirmedDrops.get(), "Exactly ONE death may spawn salvage drops")
        assertEquals(racers - 1, blockedDuplicates.get(), "All other duplicate deaths must be blocked")

        val suitAfter = suitService.getSuit(suitUuid)!!
        assertEquals(SuitStatus.DESTROYED, suitAfter.status)
        val coreAfter = armoryService.getCore(core.coreUuid)!!
        assertEquals(SuitCoreStatus.DESTROYED, coreAfter.status)
        assertNotNull(coreAfter.destroyedAt)
        val destroyEvents = suitService.listEventsForSuit(suitUuid).filter { it.eventType == SuitEventType.DESTROYED }
        assertEquals(1, destroyEvents.size, "Exactly one DESTROYED audit event must exist")
    }

    @Test
    fun `C-4 destroySuitOnDeath auto-heals missing users FK row and DB errors withhold salvage`() = runBlocking {
        val ownerUuid = UUID.randomUUID()
        val unsyncedWearerUuid = UUID.randomUUID() // Intentionally NEVER inserted into users table
        userRepository.upsertOnJoin(ownerUuid, "owner_fk_test")

        val core = armoryService.mintCore(ownerUuid, SuitPartCatalog.CORE_STANDARD_MK1_ID)
        val assembly = buildAssemblyForCore(core)
        val assembled = armoryService.assembleSuitFromCoreAndReserve(ownerUuid, core.coreUuid, assembly, UUID.randomUUID())!!

        // Even though unsyncedWearerUuid has no users row, destroySuitOnDeath must NOT fail with FK error
        val destroyed = suitService.destroySuitOnDeath(assembled.suit.suitUuid, unsyncedWearerUuid, "lava")
        assertTrue(destroyed, "destroySuitOnDeath must auto-ensure users row and transition ACTIVE -> DESTROYED")
        assertEquals(SuitStatus.DESTROYED, suitService.getSuit(assembled.suit.suitUuid)!!.status)
        assertNotNull(userRepository.findByUuid(unsyncedWearerUuid), "Missing actor user row must be auto-created")

        // When DB throws an exception, launchDbConfirmedSalvage must withhold salvage drops completely
        val confirmed = AtomicInteger(0)
        val failed = AtomicInteger(0)
        val latch = CountDownLatch(1)
        SuitDeathListener.launchDbConfirmedSalvage(
            suitUuid = UUID.randomUUID(),
            playerUuid = ownerUuid,
            cause = "void",
            salvagePlan = DeathSalvagePlan(emptyMap(), emptyList()),
            scope = ioScope,
            destroyInDb = { throw SQLException("simulated DB outage") },
            executeOnServer = { it() },
            onConfirmedSalvage = { confirmed.incrementAndGet() },
            onDbFailure = {
                failed.incrementAndGet()
                latch.countDown()
            }
        )
        assertTrue(latch.await(5, TimeUnit.SECONDS))
        assertEquals(0, confirmed.get(), "Salvage must NOT spawn when DB transition fails")
        assertEquals(1, failed.get())
    }

    @Test
    fun `C-5 and C-6 createRollbackEscrowDelivery succeeds even without prior users row and preserves items for claim`() = runBlocking {
        val unsyncedOwnerUuid = UUID.randomUUID()
        val partDef = SuitPartRegistry.findPart(SuitPartCatalog.MUZZLE_ETC_RAIL_ID)!!
        val payload = ArmoryDeliveryPayload(
            items = listOf(ArmoryDeliveryItemEntry.PhysicalPart(partDef, 1))
        )

        val record = armoryService.createRollbackEscrowDelivery(
            ownerUuid = unsyncedOwnerUuid,
            payload = payload,
            packageType = ArmoryDeliveryPackageType.ROLLBACK_ESCROW
        )
        assertEquals(SuitDeliveryStatus.AVAILABLE, record.deliveryStatus)
        assertNotNull(userRepository.findByUuid(unsyncedOwnerUuid))

        val reservation = armoryService.reserveArmoryDelivery(unsyncedOwnerUuid, record.deliveryId)
        assertNotNull(reservation)
        assertEquals(1, reservation!!.payload.items.size)
        val finished = armoryService.finishArmoryDelivery(
            deliveryId = reservation.deliveryId,
            deliveryToken = reservation.deliveryToken,
            deliveredEntries = 1,
            remainingPayload = null
        )
        assertNotNull(finished)
    }
}
