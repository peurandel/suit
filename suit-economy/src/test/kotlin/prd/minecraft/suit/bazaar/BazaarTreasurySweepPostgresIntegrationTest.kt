package prd.minecraft.suit.bazaar

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import prd.minecraft.suit.config.DynamicParameterRegistry
import prd.minecraft.suit.core.CoreModuleBootstrap
import prd.minecraft.suit.core.module.CapabilityRegistry
import prd.minecraft.suit.core.module.registerCapability
import prd.minecraft.suit.core.persistence.MothershipTreasuryPort
import prd.minecraft.suit.database.DatabaseConfig
import prd.minecraft.suit.database.DatabaseHandle
import prd.minecraft.suit.database.UserRepository
import prd.minecraft.suit.database.jdbcConnection
import java.sql.Connection
import java.sql.DriverManager
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors

class BazaarTreasurySweepPostgresIntegrationTest {

    private val schemasToDrop = mutableListOf<String>()

    private class SqlBackedTreasuryPort(private val db: DatabaseHandle) : MothershipTreasuryPort {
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
        ): Long = conn.prepareStatement(
            "UPDATE test_treasury SET balance = balance + ? WHERE id = 'MAIN' RETURNING balance"
        ).use { st ->
            st.setLong(1, amount)
            st.executeQuery().use { rs -> rs.next(); rs.getLong(1) }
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

    @Test
    fun `INV-AUC-004 bazaar treasury sweep is lossless, monotonic across concurrent sweeps, and falls back to burn sink when treasury unloaded`() = runBlocking {
        val base = DatabaseConfig.fromTestEnv()
        assumeTrue(base != null, "SUIT_TEST_DB_* must be set")

        // 1. With MothershipTreasuryPort active
        val schema1 = "suit_bzswp_${UUID.randomUUID().toString().replace("-", "").take(10)}"
        schemasToDrop.add(schema1)
        val specs = listOf(CoreModuleBootstrap.MIGRATION_SPEC, EconomyModule.MIGRATION_SPEC)
        DatabaseHandle.connect(base!!.copy(schema = schema1, maxPoolSize = 12), runMigrations = true, migrationSpecs = specs).use { db ->
            DynamicParameterRegistry.loadFromDatabase(db)
            val caps = CapabilityRegistry()
            val treasury = SqlBackedTreasuryPort(db).also { it.initTable() }
            caps.registerCapability<MothershipTreasuryPort>(treasury)

            val users = UserRepository(db)
            val maker = UUID.randomUUID()
            val taker = UUID.randomUUID()
            users.upsertOnJoin(maker, "BzMaker")
            users.upsertOnJoin(taker, "BzTaker")
            val bazaar = BazaarService(db, BazaarPricingConfig(tradeTaxRate = 0.02))
            bazaar.registerItem("minecraft:diamond", "다이아몬드")
            bazaar.creditBalance(taker, 100_000L)
            bazaar.creditBalance(maker, 100_000L)

            // Execute 2 taxed trades (each 5,000 coins -> 100 tax = 200 total)
            bazaar.placeBuyOrder(maker, "minecraft:diamond", 10, 1_000L)
            bazaar.instantSell(taker, "minecraft:diamond", 5, 1_000L)
            bazaar.instantSell(taker, "minecraft:diamond", 5, 1_000L)

            val sweeper = BazaarTreasurySweepService(db, caps)
            val gate = CountDownLatch(1)
            val pool = Executors.newFixedThreadPool(6)
            try {
                val futures = (1..6).map {
                    pool.submit<BazaarTreasurySweepResult> {
                        gate.await()
                        runBlocking { sweeper.sweepOnce(1) }
                    }
                }
                gate.countDown()
                futures.map { it.get() }
            } finally {
                pool.shutdownNow()
            }
            while (sweeper.sweepOnce(10).tradesSwept > 0) {}

            assertEquals(200L, treasury.balance(), "All 2% trade taxes (5000*2%*2 = 200) must reach MAIN treasury exactly once")
            assertEquals(0L, sweeper.sweepOnce().creditedToTreasuryCoins, "Subsequent idle sweep must credit 0")
            assertEquals(0, sweeper.sweepOnce().tradesSwept)
        }

        // 2. Without MothershipTreasuryPort loaded -> burns safely and still advances cursor
        val schema2 = "suit_bzburn_${UUID.randomUUID().toString().replace("-", "").take(10)}"
        schemasToDrop.add(schema2)
        DatabaseHandle.connect(base.copy(schema = schema2, maxPoolSize = 8), runMigrations = true, migrationSpecs = specs).use { db ->
            DynamicParameterRegistry.loadFromDatabase(db)
            val users = UserRepository(db)
            val maker = UUID.randomUUID()
            val taker = UUID.randomUUID()
            users.upsertOnJoin(maker, "BurnMaker")
            users.upsertOnJoin(taker, "BurnTaker")
            val bazaar = BazaarService(db, BazaarPricingConfig(tradeTaxRate = 0.02))
            bazaar.registerItem("minecraft:iron_ingot", "철 주괴")
            bazaar.creditBalance(maker, 50_000L)
            bazaar.placeBuyOrder(maker, "minecraft:iron_ingot", 10, 1_000L)
            bazaar.instantSell(taker, "minecraft:iron_ingot", 10, 1_000L)

            val sweeper = BazaarTreasurySweepService(db, CapabilityRegistry())
            val res = sweeper.sweepOnce()
            assertEquals(1, res.tradesSwept)
            assertEquals(200L, res.totalFeesCoins)
            assertEquals(0L, res.creditedToTreasuryCoins)
            assertEquals(200L, res.burnedSinkCoins)
            assertEquals(0, sweeper.sweepOnce().tradesSwept)
        }
    }
}
