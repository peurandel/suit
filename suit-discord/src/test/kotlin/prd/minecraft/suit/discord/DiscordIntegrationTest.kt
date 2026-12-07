package prd.minecraft.suit.discord

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch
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
import prd.minecraft.suit.core.persistence.OpsControlPlanePort
import prd.minecraft.suit.core.persistence.StaleDeliveryEntry
import prd.minecraft.suit.core.persistence.StaleResolutionAction
import prd.minecraft.suit.core.persistence.StaleResolutionOutcome
import prd.minecraft.suit.database.DatabaseConfig
import prd.minecraft.suit.database.DatabaseHandle
import prd.minecraft.suit.database.DatabaseManager
import java.net.InetSocketAddress
import java.sql.DriverManager
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

class DiscordIntegrationTest {

    private val schemasToDrop = mutableListOf<String>()

    @AfterEach
    fun tearDown() {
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

    private fun openDiscordDb(prefix: String): DatabaseHandle {
        val base = DatabaseConfig.fromTestEnv()
        assumeTrue(base != null, "SUIT_TEST_DB_* must be set")
        val schema = "${prefix}_${UUID.randomUUID().toString().replace("-", "").take(10)}"
        schemasToDrop.add(schema)
        val specs = listOf(CoreModuleBootstrap.MIGRATION_SPEC, DiscordModule.MIGRATION_SPEC)
        return DatabaseHandle.connect(base!!.copy(schema = schema, maxPoolSize = 10), runMigrations = true, migrationSpecs = specs)
    }

    @Test
    fun `INV-DSC-001 concurrent Outbox SKIP LOCKED delivers each message once, handles 429 Retry-After and DEAD_LETTER`() = runBlocking {
        val receivedCount = AtomicInteger(0)
        val rateLimitHits = AtomicInteger(0)

        val mockServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        mockServer.createContext("/api/v10/channels/ok/messages") { ex ->
            receivedCount.incrementAndGet()
            val body = """{"id":"1"}""".toByteArray()
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        mockServer.createContext("/api/v10/channels/rl/messages") { ex ->
            val hit = rateLimitHits.incrementAndGet()
            if (hit == 1) {
                ex.responseHeaders.add("Retry-After", "1")
                val body = """{"message":"rate limited"}""".toByteArray()
                ex.sendResponseHeaders(429, body.size.toLong())
                ex.responseBody.use { it.write(body) }
            } else {
                val body = """{"id":"2"}""".toByteArray()
                ex.sendResponseHeaders(200, body.size.toLong())
                ex.responseBody.use { it.write(body) }
            }
        }
        mockServer.createContext("/api/v10/channels/bad/messages") { ex ->
            val body = """{"message":"bad request"}""".toByteArray()
            ex.sendResponseHeaders(400, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        mockServer.start()

        try {
            val baseUrl = "http://127.0.0.1:${mockServer.address.port}/api/v10"
            openDiscordDb("suit_dsc_outbox").use { handle ->
                DiscordRestClient("test-token", baseUrl).use { client ->
                    val w1 = DiscordOutboxWorker(handle, client)
                    val w2 = DiscordOutboxWorker(handle, client)
                    val w3 = DiscordOutboxWorker(handle, client)
                    val w4 = DiscordOutboxWorker(handle, client)

                    repeat(6) { idx ->
                        w1.enqueue("bucket-ok", "POST", "/channels/ok/messages", """{"content":"msg $idx"}""")
                    }
                    // 4 concurrent workers compete via FOR UPDATE SKIP LOCKED -> total sent must be exactly 6
                    val summaries = listOf(w1, w2, w3, w4).map { worker ->
                        async(Dispatchers.IO) { worker.drainBatch(10) }
                    }.awaitAll()
                    assertEquals(6, summaries.sumOf { it.sent })
                    assertEquals(6, receivedCount.get(), "Zero duplicate HTTP deliveries under SKIP LOCKED")

                    // 429 Retry-After -> retried, then succeeds once window elapses
                    w1.enqueue("bucket-rl", "POST", "/channels/rl/messages", """{"content":"rl"}""")
                    val firstRl = w1.drainBatch(5)
                    assertEquals(1, firstRl.retried)
                    val secondRl = w1.drainBatch(5, now = Instant.now().plusSeconds(5))
                    assertEquals(1, secondRl.sent)

                    // Permanent 400 -> DEAD_LETTER
                    w1.enqueue("bucket-bad", "POST", "/channels/bad/messages", """{"content":"bad"}""")
                    val badRes = w1.drainBatch(5)
                    assertEquals(1, badRes.deadLettered)
                }
            }
        } finally {
            mockServer.stop(0)
        }
    }

    @Test
    fun `INV-DSC-001 OTP 1-to-1 link, role sync outbox, and MC UUID + Zookie dual-auth ops dispatch`() = runBlocking {
        SuitAuthzEngine.registerCoreNamespaces()
        openDiscordDb("suit_dsc_auth").use { handle ->
            val adminUuid = UUID.randomUUID()
            val otherUuid = UUID.randomUUID()
            val discordId = "998877665544332211"

            val linkSvc = DiscordAccountLinkService(handle, relinkCooldown = Duration.ofHours(24))
            DiscordRestClient("unused", "http://127.0.0.1:1").use { unusedClient ->
                val outbox = DiscordOutboxWorker(handle, unusedClient)
                val roleSync = DiscordRoleSyncService(handle, linkSvc, outbox)

            // 1. Issue OTP & complete 1:1 link
            val otp = linkSvc.issueOtpChallenge(adminUuid)
            val otpCode = requireNotNull(otp.code)
            assertTrue(otp.success)
            assertTrue(linkSvc.completeLink(discordId, otpCode).first)
            // Reusing consumed OTP fails
            assertFalse(linkSvc.completeLink("1111111", otpCode).first)
            // Binding same Discord ID to second MC account fails (1:1 UNIQUE)
            val otp2 = linkSvc.issueOtpChallenge(otherUuid)
            assertTrue(otp2.success)
            assertFalse(linkSvc.completeLink(discordId, requireNotNull(otp2.code)).first)

            // 2. Role mapping -> Zanzibar check -> outbox enqueue
            roleSync.upsertRoleMapping("server", "global", "staff_admin", "role_admin_1")
            val zGrant = handle.dbQuery {
                SuitAuthzEngine.writeTuplesInTx(
                    this,
                    listOf(TupleMutation.Upsert(AuthzObject("server", "global"), "staff_admin", AuthzSubject.user(adminUuid))),
                    null,
                    "grant admin"
                )
            }
            SuitAuthzEngine.snapshotCache.refreshFromDatabase(handle)
            assertEquals(1, roleSync.enqueueRoleSyncForUser("guild_1", adminUuid))

            // 3. Dual-auth ops dispatcher: unlinked rejected, linked staff_admin allowed, revoked rejected at new Zookie
            var circuitTripped = false
            val fakeOps = object : OpsControlPlanePort {
                override suspend fun getHealthSummary() = mapOf("status" to "ok")
                override fun listCircuitBreakers() = emptyMap<String, Pair<Boolean, String>>()
                override suspend fun setCircuitBreaker(actorUuid: UUID, gateKey: String, tripped: Boolean, reason: String): Pair<Boolean, String> {
                    circuitTripped = tripped
                    return true to "tripped=$tripped"
                }
                override suspend fun issueSanction(actorUuid: UUID, targetUuid: UUID, sanctionType: String, duration: Duration?, reason: String, evidenceRef: String?) = true to "ok"
                override suspend fun revokeSanction(actorUuid: UUID, sanctionId: UUID, reason: String) = true to "ok"
                override suspend fun listStaleDeliveries(thresholdMinutes: Long) = emptyList<StaleDeliveryEntry>()
                override suspend fun resolveStaleDelivery(actorUuid: UUID, domain: String, recordId: String, action: StaleResolutionAction, reason: String, minAgeMinutes: Long) = StaleResolutionOutcome(true, "ok")
            }

            val dispatcher = DiscordOpsCommandDispatcher(linkSvc) { fakeOps }
            assertFalse(dispatcher.isPublicChatBridgeEnabled(), "Public chat bridge must default to false (anti-metagaming)")
            assertFalse(dispatcher.dispatchOpsCommand("unlinked_999", "status").allowed)

            val okCmd = dispatcher.dispatchOpsCommand(
                discordId, "circuit", mapOf("gate" to "BAZAAR_TRADING", "tripped" to "true", "reason" to "test"),
                minZookie = zGrant
            )
            assertTrue(okCmd.allowed, okCmd.message)
            assertTrue(circuitTripped)

            // Revoke staff_admin directly in DB WITHOUT refreshing local snapshot cache!
            // Audit #2: checkFresh must detect the newer DB zookie even with default minZookie and reject immediately.
            DatabaseManager.publishHandle(handle, DatabaseConfig.fromTestEnv()!!)
            try {
                handle.dbQuery {
                    SuitAuthzEngine.writeTuplesInTx(
                        this,
                        listOf(TupleMutation.Delete(AuthzObject("server", "global"), "staff_admin", AuthzSubject.user(adminUuid))),
                        null,
                        "revoke admin"
                    )
                }
                val deniedAfterRevoke = dispatcher.dispatchOpsCommand(
                    discordId,
                    "circuit",
                    mapOf("gate" to "BAZAAR_TRADING", "tripped" to "false")
                )
                assertFalse(deniedAfterRevoke.allowed, "Must reject immediately via DB-fresh Zookie even when local cache is stale")
            } finally {
                DatabaseManager.shutdown()
            }
            }
        }
    }

    @Test
    fun `DiscordRestClient supports immediate coroutine cancellation without swallowing CancellationException and closes cleanly`() = runBlocking {
        val requestStarted = kotlinx.coroutines.CompletableDeferred<Unit>()
        val mockServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        mockServer.createContext("/api/v10/channels/hang/messages") { _ ->
            // Intentionally never respond until server stops so cancellation is tested on an in-flight request
            requestStarted.complete(Unit)
        }
        mockServer.start()

        try {
            openDiscordDb("suit_dsc_cancel").use { handle ->
                val baseUrl = "http://127.0.0.1:${mockServer.address.port}/api/v10"
                DiscordRestClient("test-token", baseUrl).use { client ->
                    val worker = DiscordOutboxWorker(handle, client)
                    worker.enqueue("bucket-hang", "POST", "/channels/hang/messages", """{"content":"hang"}""")

                    val job = launch(Dispatchers.IO) {
                        worker.drainBatch(1)
                    }
                    requestStarted.await()
                    val elapsedMs = kotlin.system.measureTimeMillis {
                        job.cancel()
                        job.join()
                    }
                    assertTrue(job.isCancelled)
                    assertTrue(elapsedMs < 2_000L, "Cancelling in-flight HTTP must return quickly, took ${elapsedMs}ms")

                    // Row must remain SENDING (NOT marked HTTP 599 retry/error because CancellationException propagated!)
                    val status = handle.readOnlyJdbc { conn ->
                        conn.prepareStatement("SELECT status, last_error FROM discord_outbox LIMIT 1").use { st ->
                            st.executeQuery().use { rs ->
                                assertTrue(rs.next())
                                rs.getString("status") to rs.getString("last_error")
                            }
                        }
                    }
                    assertEquals("SENDING", status.first)
                    assertEquals(null, status.second)
                }
            }
        } finally {
            mockServer.stop(0)
        }

        // Verify DiscordCommand cooldown throttles rapid invocations
        val p = UUID.randomUUID()
        DiscordCommand.cooldown.reset()
        assertEquals(0L, DiscordCommand.cooldown.tryAcquire(p, nowMs = 1_000L))
        assertTrue(DiscordCommand.cooldown.tryAcquire(p, nowMs = 1_200L) > 0L)
        DiscordCommand.cooldown.reset()
    }
}
