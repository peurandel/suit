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
import prd.minecraft.suit.config.DynamicParameterRegistry
import prd.minecraft.suit.config.ParameterAccessTier
import prd.minecraft.suit.database.DatabaseConfig
import prd.minecraft.suit.database.DatabaseHandle
import prd.minecraft.suit.database.UserRepository
import prd.minecraft.suit.exosuit.SuitArmoryService
import prd.minecraft.suit.exosuit.SuitAssemblyComposer
import prd.minecraft.suit.exosuit.SuitPartCatalog
import prd.minecraft.suit.exosuit.SuitService
import prd.minecraft.suit.exosuit.SuitTuneResult
import java.sql.Connection
import java.sql.DriverManager
import java.util.UUID

class AuditBatch3BazaarArmoryPostgresIntegrationTest {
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
            val schemaName = "suit_b3baz_${UUID.randomUUID().toString().replace("-", "").take(12)}"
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

    private fun readClasspathResource(path: String): String {
        val stream = checkNotNull(javaClass.classLoader.getResourceAsStream(path)) {
            "Missing classpath resource: $path"
        }
        return stream.bufferedReader(Charsets.UTF_8).use { it.readText() }
    }

    @Test
    fun `H-02 concurrent mutual Bazaar instantBuy matching opposite makers has zero AB-BA users FOR UPDATE deadlocks`() = runBlocking {
        val itemA = newItem("h02_a")
        val itemB = newItem("h02_b")
        val playerA = newUser("H02PlayerA", balance = 1_000_000L)
        val playerB = newUser("H02PlayerB", balance = 1_000_000L)

        // Player A sells itemA, Player B sells itemB; both concurrently instantBuy each other's orders
        repeat(20) {
            bazaar.placeSellOrder(playerA, itemA, unitPrice = 10L, quantity = 5)
            bazaar.placeSellOrder(playerB, itemB, unitPrice = 10L, quantity = 5)
        }

        val jobs = (1..20).flatMap {
            listOf(
                async(Dispatchers.IO) { bazaar.instantBuy(playerA, itemB, requestedQuantity = 5) },
                async(Dispatchers.IO) { bazaar.instantBuy(playerB, itemA, requestedQuantity = 5) }
            )
        }
        val results = jobs.awaitAll()
        assertEquals(200, results.sumOf { it.filledQuantity })
    }

    @Test
    fun `H-03 multi-batch instantBuy across more than 64 SELL orders with concurrent better-priced insertion uses monotonic keyset cursor without deadlock`() = runBlocking {
        val itemId = newItem("h03_cursor")
        val maker = newUser("H03Maker", balance = 0L)
        val cutter = newUser("H03Cutter", balance = 0L)
        val buyer1 = newUser("H03Buyer1", balance = 10_000_000L)
        val buyer2 = newUser("H03Buyer2", balance = 10_000_000L)

        // Create 80 SELL orders (> ORDER_MATCH_BATCH_SIZE = 64) at unitPrice = 20
        repeat(80) {
            bazaar.placeSellOrder(maker, itemId, unitPrice = 20L, quantity = 1)
        }

        // Concurrently sweep 80 units (multi-batch), insert cheaper price=10 orders mid-sweep, and run second buyer
        val jobs = listOf(
            async(Dispatchers.IO) { bazaar.instantBuy(buyer1, itemId, requestedQuantity = 80) },
            async(Dispatchers.IO) {
                repeat(5) {
                    bazaar.placeSellOrder(cutter, itemId, unitPrice = 10L, quantity = 1)
                }
                null
            },
            async(Dispatchers.IO) { bazaar.instantBuy(buyer2, itemId, requestedQuantity = 10) }
        )
        val results = jobs.awaitAll().filterNotNull()
        val totalFilled = results.sumOf { it.filledQuantity }
        assertTrue(totalFilled in 80..85, "Expected 80..85 filled without deadlock, got $totalFilled")
    }

    @Test
    fun `M-12 tuneExistingSuit rejects non-DELIVERED suits and obeys users-before-suits lock order`() = runBlocking {
        val owner = newUser("M12Owner", balance = 50_000L)
        val core = armory.mintCore(owner, SuitPartCatalog.CORE_STANDARD_MK1_ID)
        val assembly = SuitAssemblyComposer.composePreset(SuitPartCatalog.PRESET_MOBILITY)

        // Assemble suit -> defaults to delivery_status = AVAILABLE (not yet DELIVERED)
        val suit = armory.assembleSuitFromCore(owner, core.coreUuid, assembly)!!

        // M-12: Tuning an undelivered (AVAILABLE) suit must be rejected!
        val rejectedBeforeDelivery = armory.tuneExistingSuit(owner, suit.suitUuid, assembly, tuningFeeCoins = 100L)
        assertEquals(SuitTuneResult.NotFoundOrDestroyed, rejectedBeforeDelivery)

        // Reserve -> DELIVERING must ALSO be rejected!
        val reservation = suitService.reserveSuitDelivery(owner, suit.suitUuid)!!
        val rejectedWhileDelivering = armory.tuneExistingSuit(owner, suit.suitUuid, assembly, tuningFeeCoins = 100L)
        assertEquals(SuitTuneResult.NotFoundOrDestroyed, rejectedWhileDelivering)

        // Mark DELIVERED -> tuning now succeeds and debits fee cleanly under users -> suits lock order
        assertTrue(suitService.finishSuitDelivery(reservation.suitUuid, reservation.deliveryToken, delivered = true))
        val tuned = armory.tuneExistingSuit(owner, suit.suitUuid, assembly, tuningFeeCoins = 100L)
        assertTrue(tuned is SuitTuneResult.Success, "Expected tuning DELIVERED suit to succeed, got $tuned")
    }

    @Test
    fun `M-16 M-13 O-04 zone shield coin_per_hp parameter is seeded and V8_4 V6 V5 rollbacks succeed with parameter_audit_log history`() = runBlocking {
        val db = handle!!
        val operator = newUser("M16Council", balance = 0L)

        // M-16: zone.shield.coin_per_hp must exist and be editable by COUNCIL tier
        val updated = DynamicParameterRegistry.updateParameter(
            db = db,
            paramKey = "zone.shield.coin_per_hp",
            newValue = "25",
            actorUuid = operator,
            reason = "M-16 verify",
            allowedTiers = setOf(ParameterAccessTier.COUNCIL)
        )
        assertEquals("25", updated.paramValue)
        assertEquals(25L, DynamicParameterRegistry.snapshot().shieldCoinPerHp)

        // M-13: Also write audit history for V5 and V6 parameters to ensure rollbacks clear parameter_audit_log first!
        DynamicParameterRegistry.updateParameter(
            db = db,
            paramKey = "suit.armory.default_tuning_fee_coins",
            newValue = "500",
            actorUuid = operator,
            reason = "M-13 V5 audit log check"
        )
        DynamicParameterRegistry.updateParameter(
            db = db,
            paramKey = "mothership.safezone.protect_blocks",
            newValue = "false",
            actorUuid = operator,
            reason = "M-13 V6 audit log check"
        )

        // Verify V8_4 rollback + forward re-apply succeeds even with parameter_audit_log history!
        val rollbackEconV2 = readClasspathResource("db/rollback/economy/V2__rollback_bazaar_sell_idempotency_and_indexes.sql")
        val rollbackZoneV2 = readClasspathResource("db/rollback/zone/V2__rollback_zone_shield_epoch_and_param_seed.sql")
        val forwardEconV2 = readClasspathResource("db/migration/economy/V2__bazaar_sell_idempotency_and_indexes.sql")
        val forwardZoneV2 = readClasspathResource("db/migration/zone/V2__zone_shield_epoch_and_param_seed.sql")
        val rollbackV6 = readClasspathResource("db/rollback/exosuit/V3__rollback_harden_armory_integrity_and_deliveries.sql")
        val rollbackV5 = readClasspathResource("db/rollback/exosuit/V2__rollback_suit_cores_and_armory.sql")

        db.dbQuery {
            val jdbc = connection.connection as Connection
            jdbc.createStatement().use { stmt ->
                stmt.execute(rollbackEconV2)
                stmt.execute(rollbackZoneV2)
                stmt.execute(forwardEconV2)
                stmt.execute(forwardZoneV2)
            }
            // Verify zone.shield.coin_per_hp and O-04 partial indexes exist after re-apply
            val paramExists = jdbc.prepareStatement(
                "SELECT param_value FROM system_parameters WHERE param_key = 'zone.shield.coin_per_hp'"
            ).use { stmt ->
                stmt.executeQuery().use { rs -> if (rs.next()) rs.getString("param_value") else null }
            }
            assertEquals("10", paramExists)

            val activeBuyIndexExists = jdbc.prepareStatement(
                "SELECT 1 FROM pg_indexes WHERE schemaname = current_schema() AND indexname = 'idx_bazaar_orders_active_buy'"
            ).use { stmt ->
                stmt.executeQuery().use { it.next() }
            }
            assertTrue(activeBuyIndexExists, "O-04 idx_bazaar_orders_active_buy must exist")
        }

        // Verify V6 and V5 rollbacks execute cleanly in a rolled-back transaction (no FK 23503 on parameter_audit_log!)
        val cfg = baseConfig!!
        val schema = isolatedSchema!!
        DriverManager.getConnection(cfg.jdbcUrl, cfg.username, cfg.password).use { conn ->
            conn.autoCommit = false
            try {
                conn.createStatement().use { stmt ->
                    stmt.execute("SET search_path TO \"$schema\"")
                    stmt.execute(rollbackV6)
                    stmt.execute(rollbackV5)
                }
            } finally {
                conn.rollback()
            }
        }
        assertNotNull(DynamicParameterRegistry.loadFromDatabase(db))
    }
}
