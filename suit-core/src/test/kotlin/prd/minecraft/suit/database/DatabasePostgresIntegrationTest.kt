package prd.minecraft.suit.database

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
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
import prd.minecraft.suit.core.CoreModuleBootstrap
import prd.minecraft.suit.core.economy.SuitEconomyApi
import java.sql.DriverManager
import java.sql.SQLException
import java.util.UUID
import java.util.concurrent.CountDownLatch

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class DatabasePostgresIntegrationTest {
    private var baseConfig: DatabaseConfig? = null
    private var isolatedSchema: String? = null
    private var handle: DatabaseHandle? = null

    @BeforeAll
    fun setupIsolatedSchema() {
        val cfg = DatabaseConfig.fromTestEnv()
        assumeTrue(cfg != null, "SUIT_TEST_DB_* is not set; skipping PostgreSQL integration tests (unverified)")
        baseConfig = cfg

        val schemaName = "suit_core_test_" + UUID.randomUUID().toString().replace("-", "").take(12)
        isolatedSchema = schemaName
        handle = DatabaseHandle.connect(cfg!!.copy(schema = schemaName), runMigrations = true)
    }

    @AfterAll
    fun tearDownIsolatedSchema() {
        DynamicParameterRegistry.resetToDefaults()
        handle?.close()
        val cfg = baseConfig ?: return
        val schemaName = isolatedSchema ?: return
        DriverManager.getConnection(cfg.jdbcUrl, cfg.username, cfg.password).use { conn ->
            conn.createStatement().use { stmt ->
                stmt.execute("DROP SCHEMA IF EXISTS \"$schemaName\" CASCADE")
            }
        }
    }

    @Test
    fun `Flyway per-module core V1 migration and UserRepository upsertOnJoin tracks first and returning joins`() = runBlocking {
        val db = requireNotNull(handle)
        val repo = UserRepository(db)
        val playerUuid = UUID.randomUUID()

        val firstJoin = repo.upsertOnJoin(playerUuid, "AstronautOne")
        assertTrue(firstJoin.isFirstJoin)
        assertEquals(playerUuid, firstJoin.uuid)
        assertEquals("AstronautOne", firstJoin.username)
        assertEquals(0L, firstJoin.balance)

        val returningJoin = repo.upsertOnJoin(playerUuid, "AstronautRenamed")
        assertFalse(returningJoin.isFirstJoin)
        assertEquals("AstronautRenamed", returningJoin.username)
        assertEquals(0L, returningJoin.balance)

        val loaded = repo.findByUuid(playerUuid)
        assertNotNull(loaded)
        assertEquals("AstronautRenamed", loaded?.username)

        // Verify per-module flyway_history_core table exists and DynamicParameterRegistry loads core seeds cleanly
        val snapshot = DynamicParameterRegistry.loadFromDatabase(db)
        assertEquals(64.0, snapshot.safezone.radius)
        assertEquals("64.0", snapshot.rawValueOrNull("mothership.safezone.radius"))

        val historyExists = db.dbQuery {
            val conn = connection.connection as java.sql.Connection
            conn.prepareStatement(
                "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema = current_schema() AND table_name = ?"
            ).use { stmt ->
                stmt.setString(1, CoreModuleBootstrap.MIGRATION_SPEC.historyTable)
                stmt.executeQuery().use { rs -> rs.next() && rs.getInt(1) == 1 }
            }
        }
        assertTrue(historyExists, "Expected per-module Flyway history table flyway_history_core")
    }

    @Test
    fun `INV-CONS-004 PostgreSQL CHECK constraint rejects negative user balance and SuitEconomyApi debits atomically`() = runBlocking {
        val db = requireNotNull(handle)
        val repo = UserRepository(db)
        val playerUuid = UUID.randomUUID()
        repo.upsertOnJoin(playerUuid, "BalanceGuard")

        val thrown = assertThrows(SQLException::class.java) {
            runBlocking {
                db.dbQuery {
                    val jdbcConn = connection.connection as java.sql.Connection
                    jdbcConn.prepareStatement("UPDATE users SET balance = -1 WHERE uuid = ?").use { stmt ->
                        stmt.setObject(1, playerUuid)
                        stmt.executeUpdate()
                    }
                }
            }
        }
        assertTrue(
            thrown.message?.contains("chk_users_balance_non_negative") == true || thrown.sqlState == "23514",
            "Expected PostgreSQL CHECK violation (23514), got sqlState=${thrown.sqlState}, message=${thrown.message}"
        )

        db.dbQuery {
            val conn = connection.connection as java.sql.Connection
            assertEquals(500L, SuitEconomyApi.creditLocked(conn, playerUuid, 500L))
            assertEquals(500L, SuitEconomyApi.lockBalanceForNoKeyUpdate(conn, playerUuid))
            assertEquals(300L, SuitEconomyApi.tryDebitLocked(conn, playerUuid, 200L))
            assertEquals(null, SuitEconomyApi.tryDebitLocked(conn, playerUuid, 400L))
        }
        assertEquals(300L, repo.findByUuid(playerUuid)?.balance)
    }

    @Test
    fun `Concurrent upsertOnJoin for same UUID succeeds without duplicate errors`() = runBlocking {
        val db = requireNotNull(handle)
        val repo = UserRepository(db)
        val playerUuid = UUID.randomUUID()
        val concurrency = 10
        val startLatch = CountDownLatch(1)

        val results = (1..concurrency).map { idx ->
            async(Dispatchers.IO) {
                startLatch.await()
                repo.upsertOnJoin(playerUuid, "Pilot_$idx")
            }
        }
        startLatch.countDown()
        val completed = results.awaitAll()

        assertEquals(concurrency, completed.size)
        assertEquals(1, completed.count { it.isFirstJoin }, "Exactly one concurrent upsert should observe first join")
        assertEquals(0L, repo.findByUuid(playerUuid)?.balance)
    }

    @Test
    fun `Core V1 rollback SQL cleanly drops core tables and forward SQL re-applies cleanly`() = runBlocking {
        val cfg = requireNotNull(baseConfig)
        val rollbackSchema = "suit_core_rb_" + UUID.randomUUID().toString().replace("-", "").take(10)
        val rbHandle = DatabaseHandle.connect(cfg.copy(schema = rollbackSchema), runMigrations = true)
        try {
            val cl = javaClass.classLoader
            val v2RollbackSql = cl.getResourceAsStream("db/rollback/core/V2__rollback.sql")!!
                .bufferedReader().use { it.readText() }
            val v1RollbackSql = cl.getResourceAsStream("db/rollback/core/V1__rollback_core_users_and_parameters.sql")!!
                .bufferedReader().use { it.readText() }
            val v1ForwardSql = cl.getResourceAsStream("db/migration/core/V1__create_core_users_and_parameters.sql")!!
                .bufferedReader().use { it.readText() }
            val v2ForwardSql = cl.getResourceAsStream("db/migration/core/V2__create_zanzibar_authz_tables.sql")!!
                .bufferedReader().use { it.readText() }

            rbHandle.dbQuery {
                val conn = connection.connection as java.sql.Connection
                conn.createStatement().use { stmt ->
                    stmt.execute(v2RollbackSql)
                    stmt.execute(v1RollbackSql)
                    stmt.execute(v1ForwardSql)
                    stmt.execute(v2ForwardSql)
                }
            }
            val snap = DynamicParameterRegistry.loadFromDatabase(rbHandle)
            assertEquals(64.0, snap.safezone.radius)
        } finally {
            rbHandle.close()
            DriverManager.getConnection(cfg.jdbcUrl, cfg.username, cfg.password).use { conn ->
                conn.createStatement().use { stmt ->
                    stmt.execute("DROP SCHEMA IF EXISTS \"$rollbackSchema\" CASCADE")
                }
            }
        }
    }
}
