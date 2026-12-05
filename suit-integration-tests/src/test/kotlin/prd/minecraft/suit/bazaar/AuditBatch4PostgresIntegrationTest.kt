package prd.minecraft.suit.bazaar

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import prd.minecraft.suit.config.DynamicParameterRegistry
import prd.minecraft.suit.config.ParameterAccessTier
import prd.minecraft.suit.database.DatabaseConfig
import prd.minecraft.suit.database.DatabaseHandle
import prd.minecraft.suit.database.UserRepository
import prd.minecraft.suit.exosuit.ArmoryCommitCoordinator
import prd.minecraft.suit.exosuit.ArmoryDeliveryItemEntry
import prd.minecraft.suit.exosuit.ArmoryDeliveryPackageType
import prd.minecraft.suit.exosuit.ArmoryDeliveryPayload
import prd.minecraft.suit.exosuit.ArmorySessionDeliveryAdapter
import prd.minecraft.suit.exosuit.EscrowDrainResult
import prd.minecraft.suit.exosuit.PayloadInsertOutcome
import prd.minecraft.suit.exosuit.SuitArmoryService
import prd.minecraft.suit.exosuit.SuitDeliveryReservation
import prd.minecraft.suit.exosuit.SuitPartCatalog
import prd.minecraft.suit.exosuit.SuitPartRegistry
import prd.minecraft.suit.exosuit.SuitService
import prd.minecraft.suit.thread.ServerSessionRuntime
import java.sql.Connection
import java.sql.DriverManager
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

class AuditBatch4PostgresIntegrationTest {
    companion object {
        private var baseConfig: DatabaseConfig? = null
        private var isolatedSchema: String? = null
        private var handle: DatabaseHandle? = null
        private lateinit var users: UserRepository
        private lateinit var bazaar: BazaarService
        private lateinit var armory: SuitArmoryService
        private lateinit var suitService: SuitService

        @JvmStatic
        @BeforeAll
        fun setUpDatabase() = runBlocking {
            val cfg = DatabaseConfig.fromTestEnv()
            assumeTrue(cfg != null, "PostgreSQL test env (SUIT_TEST_DB_URL) not configured")
            val schemaName = "suit_b4_${UUID.randomUUID().toString().replace("-", "").take(12)}"
            baseConfig = cfg
            isolatedSchema = schemaName
            val connected = DatabaseHandle.connect(cfg!!.copy(schema = schemaName), runMigrations = true)
            handle = connected
            users = UserRepository(connected)
            bazaar = BazaarService(connected)
            armory = SuitArmoryService(connected)
            suitService = SuitService(connected)
        }

        @JvmStatic
        @AfterAll
        fun tearDownDatabase() {
            DynamicParameterRegistry.resetToDefaults()
            SuitPartRegistry.resetToDefaults()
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

    @Test
    fun `M-03 listAuditLogs filters DEV_DEBUG entries for non-full-admin callers`() = runBlocking {
        val db = handle!!
        val adminUuid = newUser("AdminM03", 10_000L)
        DynamicParameterRegistry.loadFromDatabase(db)

        // Update both a COUNCIL param and DEV_DEBUG param so both appear in audit log
        DynamicParameterRegistry.updateParameter(
            db = db,
            paramKey = "bazaar.trade_tax_rate",
            newValue = "0.03",
            actorUuid = adminUuid,
            reason = "test balance change",
            allowedTiers = ParameterAccessTier.entries.toSet()
        )
        DynamicParameterRegistry.updateParameter(
            db = db,
            paramKey = "monitor.stale.threshold_minutes",
            newValue = "10",
            actorUuid = adminUuid,
            reason = "test dev debug change",
            allowedTiers = setOf(ParameterAccessTier.DEV_DEBUG)
        )

        val councilLogs = DynamicParameterRegistry.listAuditLogs(db, paramKey = null, limit = 50, includeDevDebug = false)
        assertTrue(councilLogs.none { it.paramKey == "monitor.stale.threshold_minutes" }, "Council audit log query must filter out DEV_DEBUG keys")
        assertTrue(councilLogs.any { it.paramKey == "bazaar.trade_tax_rate" })

        val councilTargeted = DynamicParameterRegistry.listAuditLogs(db, paramKey = "monitor.stale.threshold_minutes", limit = 10, includeDevDebug = false)
        assertTrue(councilTargeted.isEmpty(), "Council targeted query for DEV_DEBUG key must return empty")

        val fullAdminLogs = DynamicParameterRegistry.listAuditLogs(db, paramKey = null, limit = 50, includeDevDebug = true)
        assertTrue(fullAdminLogs.any { it.paramKey == "monitor.stale.threshold_minutes" }, "Full admin audit log must include DEV_DEBUG keys")
    }

    @Test
    fun `M-06 listSettlementsForInbox prioritizes AVAILABLE rows ahead of 60 DELIVERED history rows with exact count`() = runBlocking {
        val db = handle!!
        val seller = newUser("SellerM06", 100_000L)
        bazaar.registerItem("minecraft:emerald", "Emerald", "TEST", active = true)

        // Create 60 DELIVERED settlements FIRST, then 3 older AVAILABLE settlements (backdated created_at)
        db.dbQuery {
            val conn = connection.connection as Connection
            conn.prepareStatement(
                """
                INSERT INTO bazaar_settlements (
                    owner_uuid, kind, reason, item_id, coin_amount, initial_item_amount, item_amount,
                    status, created_at, delivered_at
                ) VALUES (?, 'COIN', 'MAKER_SELL_PROCEEDS', NULL, 100, 0, 0, 'DELIVERED', NOW(), NOW())
                """.trimIndent()
            ).use { insertDelivered ->
                repeat(60) {
                    insertDelivered.setObject(1, seller)
                    insertDelivered.addBatch()
                }
                insertDelivered.executeBatch()
            }

            conn.prepareStatement(
                """
                INSERT INTO bazaar_settlements (
                    owner_uuid, kind, reason, item_id, coin_amount, initial_item_amount, item_amount,
                    status, created_at
                ) VALUES (?, 'ITEM', 'MAKER_BUY_ITEMS', 'minecraft:emerald', 0, 5, 5, 'AVAILABLE', NOW() - INTERVAL '2 days')
                """.trimIndent()
            ).use { insertAvailable ->
                repeat(3) {
                    insertAvailable.setObject(1, seller)
                    insertAvailable.addBatch()
                }
                insertAvailable.executeBatch()
            }
        }

        val (entries, totalAvailableCount) = bazaar.listSettlementsForInbox(seller, limit = 45)
        assertEquals(3, totalAvailableCount, "Exact count of AVAILABLE settlements must be 3")
        assertEquals(45, entries.size)
        // First 3 rows MUST be the older AVAILABLE rows, never hidden behind the 60 newer DELIVERED rows!
        assertTrue(
            entries.take(3).all { it.status == SettlementStatus.AVAILABLE },
            "All 3 AVAILABLE settlements must appear first in inbox ordering"
        )
    }

    @Test
    fun `M-11 SuitPartRegistry serializes concurrent loadFromDatabase and upsertPartDefinition cleanly`() = runBlocking {
        val db = handle!!
        SuitPartRegistry.loadFromDatabase(db)
        val baseDef = SuitPartRegistry.findPart(SuitPartCatalog.CORE_STANDARD_MK1_ID)!!
        val customId = "test_part_m11_${UUID.randomUUID().toString().take(8)}"
        val customDef = baseDef.copy(partId = customId, displayName = "M11 Test Part")

        val jobs = (1..4).map { idx ->
            async(Dispatchers.IO) {
                if (idx % 2 == 0) {
                    SuitPartRegistry.loadFromDatabase(db)
                } else {
                    SuitPartRegistry.upsertPartDefinition(db, customDef.copy(displayName = "M11 Rev $idx"))
                }
            }
        }
        jobs.awaitAll()

        val finalSnap = SuitPartRegistry.loadFromDatabase(db)
        assertNotNull(finalSnap.find(customId))
        assertNull(SuitPartRegistry.lastLoadError())

        // Retire and verify active = false & error cleared
        SuitPartRegistry.retirePartDefinition(db, customId)
        assertFalse(SuitPartRegistry.snapshot().find(customId)?.active ?: true)
        assertNull(SuitPartRegistry.lastLoadError())
    }

    @Test
    fun `H-08 ArmoryCommitCoordinator invokes onComplete even when session disconnects between hop 1 and hop 2`() = runBlocking {
        val db = handle!!
        SuitPartRegistry.loadFromDatabase(db)
        val playerUuid = newUser("ClaimH08", 50_000L)
        val coreDef = SuitPartRegistry.findPart(SuitPartCatalog.CORE_STANDARD_MK1_ID)!!

        val delivery = armory.createRollbackEscrowDelivery(
            ownerUuid = playerUuid,
            payload = ArmoryDeliveryPayload(listOf(ArmoryDeliveryItemEntry.PhysicalPart(definition = coreDef, count = 1))),
            packageType = ArmoryDeliveryPackageType.ROLLBACK_ESCROW
        )
        val reservation = armory.reserveArmoryDelivery(playerUuid, delivery.deliveryId)
        assertNotNull(reservation)

        val serverExecutor = Executors.newSingleThreadExecutor()
        val sessions = ConcurrentHashMap<UUID, Any>()
        val expectedSession = Any()
        sessions[playerUuid] = expectedSession
        var serverThreadRef: Thread? = null
        serverExecutor.submit { serverThreadRef = Thread.currentThread() }.get()

        val runtime = object : ServerSessionRuntime<Any> {
            override fun isOnServerThread(): Boolean = Thread.currentThread() == serverThreadRef
            override fun executeOnServer(task: () -> Unit) {
                serverExecutor.execute(task)
            }
            override fun activeSession(playerUuid: UUID): Any? = sessions[playerUuid]
        }

        val adapter = object : ArmorySessionDeliveryAdapter<Any> {
            override fun insertSuitReservation(session: Any, reservation: SuitDeliveryReservation): Boolean = true
            override fun insertDeliveryPayload(session: Any, payload: ArmoryDeliveryPayload): PayloadInsertOutcome {
                // Simulate player disconnecting right AFTER hop 1 succeeds and BEFORE hop 2 callback runs!
                sessions.remove(playerUuid)
                return PayloadInsertOutcome(insertedEntries = payload.items.size, remainingEntries = emptyList())
            }
            override fun returnEscrowedItems(session: Any, drained: EscrowDrainResult): ArmoryDeliveryPayload = ArmoryDeliveryPayload(emptyList())
            override fun onUiFeedback(session: Any, message: String, isError: Boolean, isWarning: Boolean) = Unit
            override fun onCommitFinished(session: Any, shouldCloseGui: Boolean) = Unit
        }

        val completed = CompletableDeferred<Triple<Boolean, Int, Int>>()
        try {
            val coordinator = ArmoryCommitCoordinator(
                armoryService = armory,
                suitService = suitService,
                runtime = runtime,
                adapter = adapter,
                scope = this
            )
            coordinator.deliverReservedArmoryPackage(playerUuid, expectedSession, reservation!!) { valid, delivered, remaining ->
                completed.complete(Triple(valid, delivered, remaining))
            }
            val (valid, delivered, remaining) = withTimeout(5_000L) { completed.await() }
            assertFalse(valid, "Session disconnected before hop 2, so validSession must be false")
            assertEquals(1, delivered)
            assertEquals(0, remaining)
        } finally {
            serverExecutor.shutdownNow()
        }
    }
}
