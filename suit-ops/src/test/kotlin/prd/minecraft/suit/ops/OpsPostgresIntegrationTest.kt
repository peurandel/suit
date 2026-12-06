package prd.minecraft.suit.ops

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import prd.minecraft.suit.core.CoreModuleBootstrap
import prd.minecraft.suit.core.authz.AuthzObject
import prd.minecraft.suit.core.authz.AuthzSubject
import prd.minecraft.suit.core.authz.SuitAuthzEngine
import prd.minecraft.suit.core.authz.TupleMutation
import prd.minecraft.suit.core.module.CapabilityRegistry
import prd.minecraft.suit.core.module.registerCapability
import prd.minecraft.suit.core.persistence.OpsCircuitBreakerGate
import prd.minecraft.suit.core.persistence.StaleDeliveryAdminPort
import prd.minecraft.suit.core.persistence.StaleDeliveryAuditor
import prd.minecraft.suit.core.persistence.StaleDeliveryEntry
import prd.minecraft.suit.core.persistence.StaleResolutionAction
import prd.minecraft.suit.core.persistence.StaleResolutionOutcome
import prd.minecraft.suit.database.DatabaseConfig
import prd.minecraft.suit.database.DatabaseHandle
import java.net.HttpURLConnection
import java.net.URI
import java.sql.DriverManager
import java.time.Duration
import java.util.UUID

class OpsPostgresIntegrationTest {

    private val schemasToDrop = mutableListOf<String>()

    @AfterEach
    fun tearDown() {
        OpsRuntime.resetForShutdown()
        SuitAuthzEngine.snapshotCache.clearForTest()
        SuitAuthzEngine.registry.clearForTest()
        SuitAuthzEngine.registerCoreNamespaces()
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

    private fun openOpsDb(prefix: String): DatabaseHandle {
        val base = DatabaseConfig.fromTestEnv()
        assumeTrue(base != null, "SUIT_TEST_DB_* must be set")
        val schema = "${prefix}_${UUID.randomUUID().toString().replace("-", "").take(10)}"
        schemasToDrop.add(schema)
        val specs = listOf(CoreModuleBootstrap.MIGRATION_SPEC, OpsModule.MIGRATION_SPEC)
        return DatabaseHandle.connect(base!!.copy(schema = schema, maxPoolSize = 8), runMigrations = true, migrationSpecs = specs)
    }

    @Test
    fun `INV-OPS-001 2-track sanction isolation, atomic Zanzibar exclusion, and stacked sanction revocation`() = runBlocking {
        SuitAuthzEngine.registerCoreNamespaces()
        OpsModule.registerZanzibarNamespaces()
        SuitAuthzEngine.validateSchemasFailClosed()

        openOpsDb("suit_ops_sanc").use { handle ->
            val modUuid = UUID.randomUUID()
            val judgeUuid = UUID.randomUUID()
            val targetUuid = UUID.randomUUID()

            // Grant Zanzibar roles: mod -> staff_moderator, judge -> mothership:main#judiciary
            handle.dbQuery {
                SuitAuthzEngine.writeTuplesInTx(
                    this,
                    listOf(
                        TupleMutation.Upsert(AuthzObject("server", "global"), "staff_moderator", AuthzSubject.user(modUuid)),
                        TupleMutation.Upsert(AuthzObject("mothership", "main"), "judiciary", AuthzSubject.user(judgeUuid))
                    ),
                    null,
                    "test setup"
                )
            }
            SuitAuthzEngine.snapshotCache.refreshFromDatabase(handle)

            val svc = OpsSanctionService(handle)

            // 1. Civic judiciary CANNOT issue SYSTEM_BAN (strict track isolation)
            val deniedSys = svc.issueSanction(judgeUuid, targetUuid, SanctionType.SYSTEM_BAN, Duration.ofHours(1), "overreach")
            assertFalse(deniedSys.success, "Judiciary must be blocked from SYSTEM track")

            // 2. Civic judiciary CAN issue MOTHERSHIP_EXILE -> syncs mothership:main#exiled
            val civicRes = svc.issueSanction(judgeUuid, targetUuid, SanctionType.MOTHERSHIP_EXILE, Duration.ofHours(2), "smuggling")
            assertTrue(civicRes.success, civicRes.message)
            assertTrue(SuitAuthzEngine.check(AuthzSubject.user(targetUuid), "mothership", "main", "exiled"))

            // 3. Staff moderator issues TWO stacked SYSTEM_BAN sanctions
            val ban1 = svc.issueSanction(modUuid, targetUuid, SanctionType.SYSTEM_BAN, Duration.ofHours(1), "offense 1")
            val ban2 = svc.issueSanction(modUuid, targetUuid, SanctionType.SYSTEM_BAN, Duration.ofHours(2), "offense 2")
            assertTrue(ban1.success && ban2.success)
            assertTrue(SuitAuthzEngine.check(AuthzSubject.user(targetUuid), "server", "global", "banned"))

            // Revoking ban1 must KEEP target banned because ban2 is still ACTIVE
            val rev1 = svc.revokeSanction(modUuid, ban1.data!!.sanctionId, "appeal 1 accepted")
            assertTrue(rev1.success, rev1.message)
            assertTrue(SuitAuthzEngine.check(AuthzSubject.user(targetUuid), "server", "global", "banned"))

            // Revoking ban2 clears server:global#banned
            val rev2 = svc.revokeSanction(modUuid, ban2.data!!.sanctionId, "appeal 2 accepted")
            assertTrue(rev2.success, rev2.message)
            assertFalse(SuitAuthzEngine.check(AuthzSubject.user(targetUuid), "server", "global", "banned"))

            // 4. Ticket linked to sanction
            val ticket = svc.createTicket(targetUuid, TicketType.APPEAL, "Appeal exile", relatedSanctionId = civicRes.data!!.sanctionId)
            assertTrue(ticket.success, ticket.message)

            // 5. Audit #8: Console sanction uses nullable issuerUuid and never inserts phantom UUID(0, 0) into users
            val consoleBan = svc.issueSanction(null, targetUuid, SanctionType.CHAT_MUTE, Duration.ofMinutes(15), "console mute", bypassAuthCheckForConsole = true)
            assertTrue(consoleBan.success, consoleBan.message)
            assertEquals(null, consoleBan.data!!.issuerUuid)
            val zeroUuidCount = handle.readOnlyJdbc { conn ->
                conn.prepareStatement("SELECT COUNT(*) FROM users WHERE uuid = ?").use { st ->
                    st.setObject(1, UUID(0L, 0L))
                    st.executeQuery().use { rs -> rs.next(); rs.getInt(1) }
                }
            }
            assertEquals(0, zeroUuidCount, "Console sanction must never pollute users with phantom zero UUID")
        }
    }

    @Test
    fun `INV-OPS-001 circuit breakers enforce staff_admin, persist across reload, and export Prometheus metrics`() = runBlocking {
        SuitAuthzEngine.registerCoreNamespaces()
        OpsModule.registerZanzibarNamespaces()

        openOpsDb("suit_ops_cb").use { handle ->
            val modUuid = UUID.randomUUID()
            val adminUuid = UUID.randomUUID()
            handle.dbQuery {
                SuitAuthzEngine.writeTuplesInTx(
                    this,
                    listOf(
                        TupleMutation.Upsert(AuthzObject("server", "global"), "staff_moderator", AuthzSubject.user(modUuid)),
                        TupleMutation.Upsert(AuthzObject("server", "global"), "staff_admin", AuthzSubject.user(adminUuid))
                    ),
                    null,
                    "cb setup"
                )
            }
            SuitAuthzEngine.snapshotCache.refreshFromDatabase(handle)

            val cb = OpsCircuitBreakerRegistry()
            cb.preloadFromDatabase(handle)
            assertFalse(cb.isTripped(OpsCircuitBreakerGate.GATE_BAZAAR_TRADING))

            // Moderator denied
            val modTry = cb.setGate(handle, modUuid, OpsCircuitBreakerGate.GATE_BAZAAR_TRADING, true, "test")
            assertFalse(modTry.success)

            // Admin trips gate
            val tripRes = cb.setGate(handle, adminUuid, OpsCircuitBreakerGate.GATE_BAZAAR_TRADING, true, "emergency freeze")
            assertTrue(tripRes.success, tripRes.message)
            assertTrue(cb.isTripped(OpsCircuitBreakerGate.GATE_BAZAAR_TRADING))
            assertEquals("emergency freeze", cb.reasonOf(OpsCircuitBreakerGate.GATE_BAZAAR_TRADING))

            // Reload into fresh registry verifies PostgreSQL persistence
            val cb2 = OpsCircuitBreakerRegistry()
            cb2.preloadFromDatabase(handle)
            assertTrue(cb2.isTripped(OpsCircuitBreakerGate.GATE_BAZAAR_TRADING))

            // Prometheus exporter renders tripped gauge and serves loopback /metrics
            val exporter = PrometheusMetricsExporter(cb2)
            val text = exporter.renderMetricsText()
            assertTrue(text.contains("""suit_circuit_breaker_tripped{gate="BAZAAR_TRADING"} 1"""))
            assertTrue(text.contains("""suit_circuit_breaker_tripped{gate="ARMORY_COMMIT"} 0"""))

            // Verify loopback HTTP server binds cleanly on kernel-assigned ephemeral port
            val bound = exporter.startOnLoopbackPort(0)
            try {
                assertTrue(bound > 0)
                val conn = URI("http://127.0.0.1:$bound/metrics").toURL().openConnection() as HttpURLConnection
                assertEquals(200, conn.responseCode)
                val body = conn.inputStream.bufferedReader().use { it.readText() }
                assertTrue(body.contains("suit_circuit_breaker_tripped"))
            } finally {
                exporter.stop()
            }
        }
    }

    @Test
    fun `INV-CNC-005 OpsStaleRecoveryService lists across domains and requires staff_admin and non-blank reason`() = runBlocking {
        SuitAuthzEngine.registerCoreNamespaces()
        openOpsDb("suit_ops_stale").use { handle ->
            val adminUuid = UUID.randomUUID()
            val plainUuid = UUID.randomUUID()
            handle.dbQuery {
                SuitAuthzEngine.writeTuplesInTx(
                    this,
                    listOf(TupleMutation.Upsert(AuthzObject("server", "global"), "staff_admin", AuthzSubject.user(adminUuid))),
                    null,
                    "stale test"
                )
            }
            SuitAuthzEngine.snapshotCache.refreshFromDatabase(handle)

            val caps = CapabilityRegistry()
            caps.registerCapability<StaleDeliveryAuditor>(object : StaleDeliveryAuditor {
                override val domainName: String = "bazaar"
                override suspend fun findStaleDeliveries(handle: DatabaseHandle, staleThresholdMinutes: Long) =
                    listOf(StaleDeliveryEntry("bazaar", "settlement #42 DELIVERING"))
            })
            var resolvedAction: StaleResolutionAction? = null
            caps.registerCapability<StaleDeliveryAdminPort>(object : StaleDeliveryAdminPort {
                override val domainName: String = "bazaar"
                override suspend fun resolveStale(
                    handle: DatabaseHandle,
                    recordId: String,
                    action: StaleResolutionAction,
                    actorUuid: UUID?,
                    reason: String,
                    minAgeMinutes: Long
                ): StaleResolutionOutcome {
                    resolvedAction = action
                    return StaleResolutionOutcome(true, "Resolved $recordId -> $action")
                }
            })

            val recovery = OpsStaleRecoveryService(caps)
            val list = recovery.listAllStaleDeliveries(handle, 5L)
            assertEquals(1, list.size)

            assertFalse(recovery.resolveStaleDelivery(handle, plainUuid, "bazaar", "42", StaleResolutionAction.CONFIRM_DELIVERED, "checked", 5L).success)
            assertFalse(recovery.resolveStaleDelivery(handle, adminUuid, "bazaar", "42", StaleResolutionAction.CONFIRM_DELIVERED, "   ", 5L).success)
            val ok = recovery.resolveStaleDelivery(handle, adminUuid, "bazaar", "42", StaleResolutionAction.CONFIRM_DELIVERED, "verified in player inv", 5L)
            assertTrue(ok.success, ok.message)
            assertEquals(StaleResolutionAction.CONFIRM_DELIVERED, resolvedAction)
        }
    }
}
