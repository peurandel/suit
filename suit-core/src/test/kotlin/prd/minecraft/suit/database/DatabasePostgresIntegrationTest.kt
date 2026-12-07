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
    fun `Core V1-V3 rollback SQL cleanly drops core tables and forward SQL re-applies cleanly`() = runBlocking {
        val cfg = requireNotNull(baseConfig)
        val rollbackSchema = "suit_core_rb_" + UUID.randomUUID().toString().replace("-", "").take(10)
        val rbHandle = DatabaseHandle.connect(cfg.copy(schema = rollbackSchema), runMigrations = true)
        try {
            val cl = javaClass.classLoader
            val v3RollbackSql = cl.getResourceAsStream("db/rollback/core/V3__rollback.sql")!!
                .bufferedReader().use { it.readText() }
            val v2RollbackSql = cl.getResourceAsStream("db/rollback/core/V2__rollback.sql")!!
                .bufferedReader().use { it.readText() }
            val v1RollbackSql = cl.getResourceAsStream("db/rollback/core/V1__rollback_core_users_and_parameters.sql")!!
                .bufferedReader().use { it.readText() }
            val v1ForwardSql = cl.getResourceAsStream("db/migration/core/V1__create_core_users_and_parameters.sql")!!
                .bufferedReader().use { it.readText() }
            val v2ForwardSql = cl.getResourceAsStream("db/migration/core/V2__create_zanzibar_authz_tables.sql")!!
                .bufferedReader().use { it.readText() }
            val v3ForwardSql = cl.getResourceAsStream("db/migration/core/V3__seed_external_mod_zanzibar_permissions.sql")!!
                .bufferedReader().use { it.readText() }

            rbHandle.dbQuery {
                val conn = connection.connection as java.sql.Connection
                conn.createStatement().use { stmt ->
                    stmt.execute(v3RollbackSql)
                    stmt.execute(v2RollbackSql)
                    stmt.execute(v1RollbackSql)
                    stmt.execute(v1ForwardSql)
                    stmt.execute(v2ForwardSql)
                    stmt.execute(v3ForwardSql)
                    // Running V3 forward SQL a second time must be 100% idempotent
                    stmt.execute(v3ForwardSql)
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

    @Test
    fun `INV-AUTHZ-001 Core V3 seeds explicit external mod permission bundles, preserves non-zero zookie, and rolls back idempotently`() = runBlocking {
        val cfg = requireNotNull(baseConfig)
        val v3Schema = "suit_core_v3_" + UUID.randomUUID().toString().replace("-", "").take(10)
        val v3Handle = DatabaseHandle.connect(cfg.copy(schema = v3Schema), runMigrations = true)
        try {
            prd.minecraft.suit.core.authz.SuitAuthzEngine.registry.clearForTest()
            prd.minecraft.suit.core.authz.SuitAuthzEngine.registerCoreNamespaces()
            prd.minecraft.suit.core.authz.SuitAuthzEngine.preloadFromDatabase(v3Handle)
            assertTrue(prd.minecraft.suit.core.authz.SuitAuthzEngine.currentZookie().seq > 0L)

            val adminUuid = UUID.randomUUID()
            val modUuid = UUID.randomUUID()
            val customTupleUuid = UUID.randomUUID()
            v3Handle.dbQuery {
                val conn = connection.connection as java.sql.Connection
                prd.minecraft.suit.core.authz.SuitAuthzEngine.writeTuplesInConnection(
                    conn,
                    listOf(
                        prd.minecraft.suit.core.authz.TupleMutation.Upsert(
                            prd.minecraft.suit.core.authz.AuthzObject("server", "global"),
                            "staff_admin",
                            prd.minecraft.suit.core.authz.AuthzSubject.user(adminUuid)
                        ),
                        prd.minecraft.suit.core.authz.TupleMutation.Upsert(
                            prd.minecraft.suit.core.authz.AuthzObject("server", "global"),
                            "staff_moderator",
                            prd.minecraft.suit.core.authz.AuthzSubject.user(modUuid)
                        ),
                        prd.minecraft.suit.core.authz.TupleMutation.Upsert(
                            prd.minecraft.suit.core.authz.AuthzObject("command", "custom.perm"),
                            "execute",
                            prd.minecraft.suit.core.authz.AuthzSubject.user(customTupleUuid)
                        )
                    ),
                    null,
                    "v3 seed verify"
                )
            }
            prd.minecraft.suit.core.authz.SuitAuthzEngine.snapshotCache.refreshFromDatabase(v3Handle)

            // Admin gets seeded bundles (including bare 'spark' and inherited mod bundles)
            for (allowed in listOf("suit.ops.sanction", "spark", "spark.profiler", "chunky.start", "chunky.command.border", "servercore.status", "ledger.commands.rollback", "bluemap.render", "grim.alerts")) {
                assertTrue(
                    prd.minecraft.suit.core.authz.SuitAuthzEngine.checkCommand(adminUuid, allowed),
                    "staff_admin should allow $allowed"
                )
            }
            // Admin is explicitly denied dangerous bypass/owner and ungranted CBT mod nodes (TriState.FALSE)
            for (excluded in listOf(
                "grim.exempt",
                "grim.nosetback",
                "grim.nomodifypacket",
                "chunkyborder.bypass.place",
                "suit.owner",
                "styledchat.reload",
                "styledplayerlist.reload",
                "voicechat.admin"
            )) {
                assertFalse(
                    prd.minecraft.suit.core.authz.SuitAuthzEngine.checkCommand(adminUuid, excluded),
                    "staff_admin must NOT allow $excluded"
                )
                assertEquals(
                    net.fabricmc.fabric.api.util.TriState.FALSE,
                    prd.minecraft.suit.core.authz.FabricPermissionsBridge.evaluatePlayerPermission(adminUuid, excluded)
                )
            }
            assertEquals(
                net.fabricmc.fabric.api.util.TriState.DEFAULT,
                prd.minecraft.suit.core.authz.FabricPermissionsBridge.evaluatePlayerPermission(adminUuid, "voicechat.speak")
            )

            // Moderator gets only moderator subset (including ledger.commands.page for pagination)
            for (allowedMod in listOf("ledger.commands.inspect", "ledger.commands.search", "ledger.commands.preview", "ledger.commands.page", "grim.alerts")) {
                assertTrue(
                    prd.minecraft.suit.core.authz.SuitAuthzEngine.checkCommand(modUuid, allowedMod),
                    "staff_moderator should allow $allowedMod"
                )
            }
            for (deniedMod in listOf("ledger.commands.rollback", "spark", "chunky.start", "suit.ops.sanction", "grim.exempt", "styledchat.reload", "voicechat.admin")) {
                assertFalse(
                    prd.minecraft.suit.core.authz.SuitAuthzEngine.checkCommand(modUuid, deniedMod),
                    "staff_moderator must NOT allow $deniedMod"
                )
            }

            // Rollback V3 removes only V3 seeded rows and leaves custom tuples untouched
            val cl = javaClass.classLoader
            val v3RollbackSql = cl.getResourceAsStream("db/rollback/core/V3__rollback.sql")!!.bufferedReader().use { it.readText() }
            val v3ForwardSql = cl.getResourceAsStream("db/migration/core/V3__seed_external_mod_zanzibar_permissions.sql")!!.bufferedReader().use { it.readText() }

            // Verify /hub council config mounts WITHOUT :suit-mothership, allows COUNCIL parameters, and rejects DEV_DEBUG parameters
            DynamicParameterRegistry.loadFromDatabase(v3Handle)
            net.minecraft.SharedConstants.tryDetectVersion()
            net.minecraft.server.Bootstrap.bootStrap()
            val cfgDispatcher = com.mojang.brigadier.CommandDispatcher<net.minecraft.commands.CommandSourceStack>()
            prd.minecraft.suit.core.command.SuitCommandRegistry.beginRegistration()
            prd.minecraft.suit.core.command.SuitConfigCommand.register(cfgDispatcher)
            prd.minecraft.suit.core.command.SuitCommandRegistry.flushRoots(cfgDispatcher, prodMode = false)
            val consoleSrc = prd.minecraft.suit.core.command.testCommandSourceStack()
            assertNotNull(cfgDispatcher.root.getChild("hub").getChild("council").getChild("config"))
            assertEquals(
                0,
                cfgDispatcher.execute("hub council config get discord.public_chat_bridge.enabled", consoleSrc),
                "/hub council config get must reject DEV_DEBUG parameter"
            )
            assertEquals(
                1,
                cfgDispatcher.execute("hub council config get mothership.safezone.radius", consoleSrc),
                "/hub council config get must allow COUNCIL parameter"
            )
            val nonConsoleSrc = prd.minecraft.suit.core.command.testCommandSourceStack(
                permissions = net.minecraft.server.permissions.PermissionSet.NO_PERMISSIONS,
                textName = "Plain"
            )
            assertFalse(cfgDispatcher.root.getChild("ops").getChild("config").canUse(nonConsoleSrc))
            v3Handle.dbQuery {
                val conn = connection.connection as java.sql.Connection
                conn.createStatement().use { stmt -> stmt.execute(v3RollbackSql) }
            }
            prd.minecraft.suit.core.authz.SuitAuthzEngine.snapshotCache.refreshFromDatabase(v3Handle)
            assertFalse(prd.minecraft.suit.core.authz.SuitAuthzEngine.checkCommand(adminUuid, "spark.profiler"))
            assertFalse(prd.minecraft.suit.core.authz.SuitAuthzEngine.checkCommand(modUuid, "ledger.commands.page"))
            assertTrue(prd.minecraft.suit.core.authz.SuitAuthzEngine.checkCommand(customTupleUuid, "custom.perm"))

            // Re-up V3 restores seeded permissions cleanly
            v3Handle.dbQuery {
                val conn = connection.connection as java.sql.Connection
                conn.createStatement().use { stmt -> stmt.execute(v3ForwardSql) }
            }
            prd.minecraft.suit.core.authz.SuitAuthzEngine.snapshotCache.refreshFromDatabase(v3Handle)
            assertTrue(prd.minecraft.suit.core.authz.SuitAuthzEngine.checkCommand(adminUuid, "spark.profiler"))
            assertTrue(prd.minecraft.suit.core.authz.SuitAuthzEngine.checkCommand(modUuid, "ledger.commands.page"))

            // Mixed-case command grant via SuitCorePermCommand normalizes to lowercase so evaluateCommand matches
            DatabaseManager.publishHandle(v3Handle, cfg)
            try {
                prd.minecraft.suit.core.command.SuitCorePermCommand.persistGrant(
                    rawObject = "command:Spark.MixedCase",
                    relation = "Execute",
                    rawSubject = "User:$modUuid",
                    ttlSeconds = 0L,
                    actorUuid = null,
                    reason = "mixed-case normalization test"
                )
                assertTrue(prd.minecraft.suit.core.authz.SuitAuthzEngine.checkCommand(modUuid, "spark.mixedcase"))
            } finally {
                DatabaseManager.shutdown()
            }
        } finally {
            prd.minecraft.suit.core.authz.SuitAuthzEngine.snapshotCache.clearForTest()
            prd.minecraft.suit.core.authz.SuitAuthzEngine.registry.clearForTest()
            prd.minecraft.suit.core.authz.SuitAuthzEngine.registerCoreNamespaces()
            v3Handle.close()
            DriverManager.getConnection(cfg.jdbcUrl, cfg.username, cfg.password).use { conn ->
                conn.createStatement().use { stmt ->
                    stmt.execute("DROP SCHEMA IF EXISTS \"$v3Schema\" CASCADE")
                }
            }
        }
    }
}
