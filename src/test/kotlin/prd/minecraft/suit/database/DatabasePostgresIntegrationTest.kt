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

        val schemaName = "suit_test_" + UUID.randomUUID().toString().replace("-", "").take(12)
        isolatedSchema = schemaName
        handle = DatabaseHandle.connect(cfg!!.copy(schema = schemaName), runMigrations = true)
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

    @Test
    fun `Flyway V1 migration and UserRepository upsertOnJoin tracks first and returning joins`() = runBlocking {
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
    }

    @Test
    fun `INV-CONS-004 PostgreSQL CHECK constraint rejects negative user balance`() = runBlocking {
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

        val loaded = repo.findByUuid(playerUuid)
        assertEquals(0L, loaded?.balance)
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
}

