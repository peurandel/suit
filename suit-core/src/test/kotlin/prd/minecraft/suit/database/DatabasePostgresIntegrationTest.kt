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
        assertEquals(64.0, snapshot.doubleOr("mothership.safezone.radius", -1.0))
        assertEquals("64.0", snapshot.rawValueOrNull("mothership.safezone.radius"))

        val historyExists = db.dbQuery {
            val conn = connection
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
                    val jdbcConn = connection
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
            val conn = connection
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
            val v3RollbackSql = cl.getResourceAsStream("db/rollback/core/V3__rollback_governance_modes_and_player_settings.sql")!!
                .bufferedReader().use { it.readText() }
            val v2RollbackSql = cl.getResourceAsStream("db/rollback/core/V2__rollback.sql")!!
                .bufferedReader().use { it.readText() }
            val v1RollbackSql = cl.getResourceAsStream("db/rollback/core/V1__rollback_core_users_and_parameters.sql")!!
                .bufferedReader().use { it.readText() }
            val v1ForwardSql = cl.getResourceAsStream("db/migration/core/V1__create_core_users_and_parameters.sql")!!
                .bufferedReader().use { it.readText() }
            val v2ForwardSql = cl.getResourceAsStream("db/migration/core/V2__create_zanzibar_authz_tables.sql")!!
                .bufferedReader().use { it.readText() }
            val v3ForwardSql = cl.getResourceAsStream("db/migration/core/V3__governance_modes_and_player_settings.sql")!!
                .bufferedReader().use { it.readText() }

            rbHandle.dbQuery {
                val conn = connection
                conn.createStatement().use { stmt ->
                    stmt.execute(v3RollbackSql)
                    stmt.execute(v2RollbackSql)
                    stmt.execute(v1RollbackSql)
                    stmt.execute(v1ForwardSql)
                    stmt.execute(v2ForwardSql)
                    stmt.execute(v3ForwardSql)
                }
            }
            val snap = DynamicParameterRegistry.loadFromDatabase(rbHandle)
            assertEquals(64.0, snap.doubleOr("mothership.safezone.radius", -1.0))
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
    fun `ADR-025 SuitTransaction enforces READ COMMITTED, mid-block rollback, single-attempt deterministic SQLException, and nested-call fail-fast`(): Unit = runBlocking {
        val db = requireNotNull(handle)
        val repo = UserRepository(db)

        // 1. Isolation level is TRANSACTION_READ_COMMITTED
        val isolation = db.dbQuery { connection.transactionIsolation }
        assertEquals(java.sql.Connection.TRANSACTION_READ_COMMITTED, isolation)

        // 2. Explicit mid-block rollback() discards writes even on normal return
        val rolledBackUser = UUID.randomUUID()
        val rbOutcome = db.dbQuery {
            SuitEconomyApi.ensureUserRow(connection, rolledBackUser, "RolledBackUser")
            rollback()
            "rolled_back"
        }
        assertEquals("rolled_back", rbOutcome)
        assertEquals(null, repo.findByUuid(rolledBackUser))

        // 3. RuntimeException rolls back writes and executes exactly once
        val thrownUser = UUID.randomUUID()
        var runtimeAttempts = 0
        assertThrows(IllegalStateException::class.java) {
            runBlocking {
                db.dbQuery {
                    runtimeAttempts++
                    SuitEconomyApi.ensureUserRow(connection, thrownUser, "ThrownUser")
                    throw IllegalStateException("abort tx")
                }
            }
        }
        assertEquals(1, runtimeAttempts)
        assertEquals(null, repo.findByUuid(thrownUser))

        // 4. Deterministic PostgreSQL CHECK violation (23514) fails fast in 1 attempt (never retried 3x)
        val checkUser = UUID.randomUUID()
        repo.upsertOnJoin(checkUser, "CheckOnce")
        var sqlAttempts = 0
        assertThrows(SQLException::class.java) {
            runBlocking {
                db.dbQuery {
                    sqlAttempts++
                    connection.prepareStatement("UPDATE users SET balance = -1 WHERE uuid = ?").use { st ->
                        st.setObject(1, checkUser)
                        st.executeUpdate()
                    }
                }
            }
        }
        assertEquals(1, sqlAttempts, "Deterministic CHECK violation (23514) must not be retried")

        // 5. Nested dbQuery / readOnlyJdbc on a maxPoolSize=1 pool fails fast with IllegalStateException instead of deadlocking
        val cfg = requireNotNull(baseConfig)
        val singlePool = DatabaseHandle.connect(
            cfg.copy(schema = isolatedSchema, maxPoolSize = 1),
            runMigrations = false
        )
        try {
            assertThrows(IllegalStateException::class.java) {
                runBlocking {
                    singlePool.dbQuery {
                        runBlocking { singlePool.dbQuery {} }
                    }
                }
            }
            assertThrows(IllegalStateException::class.java) {
                runBlocking {
                    singlePool.dbQuery {
                        runBlocking { singlePool.readOnlyJdbc {} }
                    }
                }
            }
        } finally {
            singlePool.close()
        }
    }

    @Test
    fun `M-03 PlayerSettingsStore loadFromDatabase ignores stale async DB reads across concurrent toggle and quit`() = runBlocking {
        val db = requireNotNull(handle)
        val repo = UserRepository(db)
        val store = prd.minecraft.suit.core.command.PlayerSettingsStore
        store.clear()
        try {
            val playerA = UUID.randomUUID()
            repo.upsertOnJoin(playerA, "SettingsRaceA")
            store.saveToDatabase(db, playerA, prd.minecraft.suit.core.command.PlayerUiSettings(recoilKick = false))

            // Online load succeeds when no disconnect or local toggle occurred
            store.onPlayerJoin(playerA)
            val initial = store.loadFromDatabase(db, playerA)
            assertFalse(initial.recoilKick)
            assertFalse(store.get(playerA).recoilKick)

            // Disconnect clears memory & bumps epoch; loadFromDatabase must not re-populate offline state
            val playerB = UUID.randomUUID()
            repo.upsertOnJoin(playerB, "SettingsQuitB")
            store.saveToDatabase(db, playerB, prd.minecraft.suit.core.command.PlayerUiSettings(recoilKick = false))
            store.onPlayerJoin(playerB)
            store.onPlayerQuit(playerB)
            store.loadFromDatabase(db, playerB)
            assertTrue(store.get(playerB).recoilKick, "Offline player must not retain loaded non-default state")

            // Concurrent toggle / quit+rejoin bumps epoch; stale expectedEpoch DB read must not overwrite newer local setting
            val oldEpoch = store.onPlayerJoin(playerA)
            store.onPlayerQuit(playerA)
            val newEpoch = store.onPlayerJoin(playerA)
            assertTrue(newEpoch > oldEpoch)
            store.update(playerA) { it.copy(recoilKick = true) }
            store.loadFromDatabase(db, playerA, expectedEpoch = oldEpoch)
            assertTrue(store.get(playerA).recoilKick, "Stale expectedEpoch load must not overwrite newer state")

            // S6-01: Local toggle right after onPlayerJoin before loadFromDatabase runs on IO must not be overwritten
            val playerC = UUID.randomUUID()
            repo.upsertOnJoin(playerC, "SettingsJoinToggleC")
            store.saveToDatabase(db, playerC, prd.minecraft.suit.core.command.PlayerUiSettings(recoilKick = true))
            val joinEpochC = store.onPlayerJoin(playerC)
            store.update(playerC) { it.copy(recoilKick = false) }
            store.loadFromDatabase(db, playerC, expectedEpoch = joinEpochC)
            assertFalse(store.get(playerC).recoilKick, "Post-join toggle before IO load must win over stale DB value")

            // PR #48 Slice 1 regression: toggle v1 (false) -> toggle v2 (true) -> quit before async tasks execute.
            // Task A (cap1) must never overwrite DB with v1 while poisoning lastPersistedVersions to drop Task B (cap2).
            val playerD = UUID.randomUUID()
            repo.upsertOnJoin(playerD, "SettingsAsyncRaceD")
            store.onPlayerJoin(playerD)
            val v1 = store.update(playerD) { it.copy(recoilKick = false) }
            val cap1 = store.captureAsyncSave(playerD, v1)
            val v2 = store.update(playerD) { it.copy(recoilKick = true) }
            val cap2 = store.captureAsyncSave(playerD, v2)
            store.onPlayerQuit(playerD)
            assertTrue(store.trackedEntryCountForTest() > 0, "Pending async ops must keep entry alive until drained")

            store.persistCapturedAsync(db, playerD, cap1)
            store.persistCapturedAsync(db, playerD, cap2)

            val dbRecoilD = db.readOnlyJdbc { conn ->
                conn.prepareStatement("SELECT recoil_kick FROM player_ui_settings WHERE player_uuid = ?").use { st ->
                    st.setObject(1, playerD)
                    st.executeQuery().use { rs ->
                        assertTrue(rs.next())
                        rs.getBoolean(1)
                    }
                }
            }
            assertTrue(dbRecoilD, "Latest v2 toggle before quit must win in PostgreSQL")
            store.onPlayerQuit(playerA)
            store.onPlayerQuit(playerC)
            assertEquals(0, store.trackedEntryCountForTest(), "Offline entries with zero pending ops must evict cleanly")
        } finally {
            store.clear()
        }
    }

    @Test
    fun `INV-THR-001 S6-01 PlayerSettingsStore out-of-order async saves after quit and concurrent barrier storm never clobber latest value or leak entries`() = runBlocking {
        val db = requireNotNull(handle)
        val repo = UserRepository(db)
        val store = prd.minecraft.suit.core.command.PlayerSettingsStore
        store.clear()
        try {
            // 1. Out-of-order post-quit async saves: onPlayerQuit occurs BEFORE cap2 and older cap1 flush out-of-order
            val pOop = UUID.randomUUID()
            repo.upsertOnJoin(pOop, "OopQuitPlayer")
            store.onPlayerJoin(pOop)
            val s1 = store.update(pOop) { it.copy(recoilKick = false) }
            val cap1 = store.captureAsyncSave(pOop, s1)
            val s2 = store.update(pOop) { it.copy(recoilKick = true) }
            val cap2 = store.captureAsyncSave(pOop, s2)
            store.onPlayerQuit(pOop)

            store.persistCapturedAsync(db, pOop, cap2)
            store.persistCapturedAsync(db, pOop, cap1)

            val dbRecoilOop = db.dbQuery {
                connection.prepareStatement("SELECT recoil_kick FROM player_ui_settings WHERE player_uuid = ?").use { st ->
                    st.setObject(1, pOop)
                    st.executeQuery().use { rs ->
                        assertTrue(rs.next())
                        rs.getBoolean("recoil_kick")
                    }
                }
            }
            assertTrue(dbRecoilOop, "Older cap1 flushed after cap2 and quit must never clobber latest recoilKick=true")
            assertEquals(0, store.trackedEntryCountForTest(), "Quit entry must evict once pending async saves complete")

            // 2. 8-player concurrent barrier storm with out-of-order async saves and quit eviction
            val stormPlayers = (0 until 8).map { idx ->
                UUID.randomUUID().also { uuid -> repo.upsertOnJoin(uuid, "StormSettings_$idx") }
            }
            val startGate = CountDownLatch(1)
            val stormJobs = stormPlayers.mapIndexed { idx, uuid ->
                async(Dispatchers.IO) {
                    startGate.await()
                    val expectedLatest = (idx % 2 == 0)
                    store.onPlayerJoin(uuid)
                    val first = store.update(uuid) { it.copy(recoilKick = !expectedLatest) }
                    val olderCap = store.captureAsyncSave(uuid, first)
                    val latest = store.update(uuid) { it.copy(recoilKick = expectedLatest) }
                    val newerCap = store.captureAsyncSave(uuid, latest)
                    store.onPlayerQuit(uuid)
                    store.persistCapturedAsync(db, uuid, newerCap)
                    store.persistCapturedAsync(db, uuid, olderCap)
                    uuid to expectedLatest
                }
            }
            startGate.countDown()
            val expectedPairs = stormJobs.awaitAll()

            for ((uuid, expectedRecoil) in expectedPairs) {
                val actualDb = db.dbQuery {
                    connection.prepareStatement("SELECT recoil_kick FROM player_ui_settings WHERE player_uuid = ?").use { st ->
                        st.setObject(1, uuid)
                        st.executeQuery().use { rs ->
                            assertTrue(rs.next())
                            rs.getBoolean("recoil_kick")
                        }
                    }
                }
                assertEquals(expectedRecoil, actualDb, "DB value for $uuid must match final state despite out-of-order storm")
            }
            assertEquals(0, store.trackedEntryCountForTest(), "All 8 offline storm entries must evict without leaks")
        } finally {
            store.clear()
        }
    }
}
