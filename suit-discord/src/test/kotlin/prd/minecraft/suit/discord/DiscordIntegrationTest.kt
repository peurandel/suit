package prd.minecraft.suit.discord

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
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
import java.net.Authenticator
import java.net.CookieHandler
import java.net.InetSocketAddress
import java.net.ProxySelector
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.sql.DriverManager
import java.time.Duration
import java.time.Instant
import java.util.Optional
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLParameters

class DiscordIntegrationTest {

    private val schemasToDrop = mutableListOf<String>()

    @AfterEach
    fun tearDown() {
        SuitAuthzEngine.snapshotCache.clear()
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
                val client = DiscordRestClient("test-token", baseUrl)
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
            val outbox = DiscordOutboxWorker(handle, DiscordRestClient("unused", "http://127.0.0.1:1"))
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

    @Test
    fun `BK-012 DiscordOpsCommandDispatcher preserves discord attribution suffix within 255 chars`() {
        val discordId = "998877665544332211"
        val longReason = "r".repeat(300)
        val formatted = DiscordOpsCommandDispatcher.formatAuditReason(longReason, discordId)
        assertEquals(255, formatted.length)
        assertTrue(formatted.endsWith(" [discord:$discordId]"))
        assertEquals("[discord:$discordId]", DiscordOpsCommandDispatcher.formatAuditReason("   ", discordId))
    }

    @Test
    fun `BK-036 NEW-006 DiscordOutboxWorker uses injected now for 429 retry and rethrows CancellationException`() {
        runBlocking {
            val mockServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
            mockServer.createContext("/api/v10/channels/rl42/messages") { ex ->
                ex.responseHeaders.add("Retry-After", "42")
                val body = """{"message":"rate limited"}""".toByteArray()
                ex.sendResponseHeaders(429, body.size.toLong())
                ex.responseBody.use { it.write(body) }
            }
            mockServer.start()
            try {
                val baseUrl = "http://127.0.0.1:${mockServer.address.port}/api/v10"
                openDiscordDb("suit_dsc_clock").use { handle ->
                    val worker = DiscordOutboxWorker(handle, DiscordRestClient("tok", baseUrl))
                    val rowId = worker.enqueue("bucket-rl42", "POST", "/channels/rl42/messages", "{}")
                    val injectedNow = Instant.now().plusSeconds(600)
                    val summary = worker.drainBatch(5, now = injectedNow)
                    assertEquals(1, summary.retried)

                    val scheduledAt = handle.readOnlyJdbc { conn ->
                        conn.prepareStatement("SELECT next_attempt_at FROM discord_outbox WHERE id = ?").use { st ->
                            st.setLong(1, rowId)
                            st.executeQuery().use { rs -> rs.next(); rs.getTimestamp(1).toInstant() }
                        }
                    }
                    val drift = Duration.between(injectedNow.plusSeconds(42), scheduledAt).abs()
                    assertTrue(drift < Duration.ofMillis(10), "Expected retry at injectedNow+42s, drift=$drift")

                    // NEW-006: CancellationException from restClient.execute must propagate rather than turn into HTTP 599
                    val cancellingClient = DiscordRestClient("tok", baseUrl, CancellingHttpClient())
                    val cancelWorker = DiscordOutboxWorker(handle, cancellingClient)
                    cancelWorker.enqueue("bucket-cancel", "POST", "/channels/cancel/messages", "{}")
                    assertThrows(CancellationException::class.java) {
                        runBlocking { cancelWorker.drainBatch(5, now = injectedNow) }
                    }
                }
            } finally {
                mockServer.stop(0)
            }
        }
    }

    @Test
    fun `BK-037 NEW-007 upsertRoleMapping returns existing UUID on conflict and role sync refreshes stale authz cache`() {
        runBlocking {
            SuitAuthzEngine.registerCoreNamespaces()
            openDiscordDb("suit_dsc_sync").use { handle ->
                val userUuid = UUID.randomUUID()
                val linkSvc = DiscordAccountLinkService(handle)
                val outbox = DiscordOutboxWorker(handle, DiscordRestClient("unused", "http://127.0.0.1:1"))
                val roleSync = DiscordRoleSyncService(handle, linkSvc, outbox)

                val firstId = roleSync.upsertRoleMapping("server", "global", "staff_admin", "role_1")
                val dupId = roleSync.upsertRoleMapping("server", "global", "staff_admin", "role_1")
                assertEquals(firstId, dupId, "Duplicate upsertRoleMapping must return the existing mapping_id")

                val otp = requireNotNull(linkSvc.issueOtpChallenge(userUuid).code)
                assertTrue(linkSvc.completeLink("554433221100", otp).first)
                handle.dbQuery {
                    SuitAuthzEngine.writeTuplesInTx(
                        this,
                        listOf(TupleMutation.Upsert(AuthzObject("server", "global"), "staff_admin", AuthzSubject.user(userUuid))),
                        null,
                        "grant"
                    )
                }
                SuitAuthzEngine.snapshotCache.refreshFromDatabase(handle)

                // Revoke directly via SQL without markDirty() or refreshFromDatabase()
                handle.dbQuery {
                    val conn = connection
                    conn.prepareStatement(
                        "DELETE FROM authz_relation_tuples WHERE namespace = 'server' AND object_id = 'global' AND relation = 'staff_admin' AND subject_id = ?"
                    ).use { st ->
                        st.setString(1, userUuid.toString())
                        st.executeUpdate()
                    }
                    conn.prepareStatement(
                        "INSERT INTO authz_changelog (namespace, object_id, relation, op) VALUES ('server', 'global', 'staff_admin', 'DELETE')"
                    ).use { it.executeUpdate() }
                }
                assertFalse(SuitAuthzEngine.snapshotCache.isDirty())
                assertEquals(1, roleSync.enqueueRoleSyncForUser("guild_1", userUuid))

                val method = handle.readOnlyJdbc { conn ->
                    conn.prepareStatement("SELECT http_method FROM discord_outbox ORDER BY id DESC LIMIT 1").use { st ->
                        st.executeQuery().use { rs -> rs.next(); rs.getString(1) }
                    }
                }
                assertEquals("DELETE", method, "Role sync must observe DB-fresh revocation instead of stale cache")
            }
        }
    }

    @Test
    fun `A-10 StaleDeliveryAlertSink deduplicates per domain and key, clears resolved keys, and re-reminds after 60m`() {
        runBlocking {
            openDiscordDb("suit_dsc_stale_dedup").use { handle ->
                var nowMs = 1_000L
                val dedup = StaleDeliveryAlertDeduplicator(nowProvider = { nowMs })
                val sink = createStaleDeliveryAlertSink(
                    alertChannelId = "staff-alerts",
                    deduplicator = dedup,
                    handleProvider = { handle }
                )

                suspend fun outboxCount(): Int = handle.readOnlyJdbc { conn ->
                    conn.prepareStatement("SELECT COUNT(*) FROM discord_outbox").use { st ->
                        st.executeQuery().use { rs -> rs.next(); rs.getInt(1) }
                    }
                }

                val e1Initial = StaleDeliveryEntry("bazaar-settlement", "#42 initial", recordKey = "42", reservedAt = Instant.EPOCH)
                val e1UpdatedSummary = StaleDeliveryEntry("bazaar-settlement", "#42 different summary", recordKey = "42", reservedAt = Instant.EPOCH)
                val e2NoKey = StaleDeliveryEntry("bazaar-settlement", "legacy summary without key")

                // First observation alerts immediately once
                sink.onStaleDeliveriesDetected("bazaar-settlement", 5L, listOf(e1Initial, e2NoKey))
                assertEquals(1, outboxCount())

                // Unchanged keys (including recordKey with altered summary) suppressed within 60 minutes
                nowMs += 900_000L
                sink.onStaleDeliveriesDetected("bazaar-settlement", 5L, listOf(e1UpdatedSummary, e2NoKey))
                assertEquals(1, outboxCount())

                // Disappearing key e2 is pruned from the domain map without alerting
                nowMs += 900_000L
                sink.onStaleDeliveriesDetected("bazaar-settlement", 5L, listOf(e1UpdatedSummary))
                assertEquals(1, outboxCount())

                // Re-observing previously resolved e2 alerts immediately while e1 stays suppressed
                nowMs += 300_000L
                sink.onStaleDeliveriesDetected("bazaar-settlement", 5L, listOf(e1UpdatedSummary, e2NoKey))
                assertEquals(2, outboxCount())

                // Identical recordKey in another domain alerts independently
                sink.onStaleDeliveriesDetected(
                    "storage-delivery",
                    5L,
                    listOf(StaleDeliveryEntry("storage-delivery", "storage #42", recordKey = "42"))
                )
                assertEquals(3, outboxCount())

                // Still suppressed 1ms before 60-minute remind window for e1
                nowMs = 1_000L + StaleDeliveryAlertDeduplicator.REMIND_INTERVAL_MS - 1L
                sink.onStaleDeliveriesDetected("bazaar-settlement", 5L, listOf(e1UpdatedSummary, e2NoKey))
                assertEquals(3, outboxCount())

                // Re-reminds once at exactly 60 minutes, then suppresses again
                nowMs = 1_000L + StaleDeliveryAlertDeduplicator.REMIND_INTERVAL_MS
                sink.onStaleDeliveriesDetected("bazaar-settlement", 5L, listOf(e1UpdatedSummary, e2NoKey))
                assertEquals(4, outboxCount())

                nowMs += 60_000L
                sink.onStaleDeliveriesDetected("bazaar-settlement", 5L, listOf(e1UpdatedSummary, e2NoKey))
                assertEquals(4, outboxCount())

                // Failed enqueue does not record alerted timestamp, so recovery sweep alerts immediately
                val closedHandle = openDiscordDb("suit_dsc_closed")
                closedHandle.close()
                val failingSink = createStaleDeliveryAlertSink(
                    alertChannelId = "staff-alerts",
                    deduplicator = dedup,
                    handleProvider = { closedHandle }
                )
                val e3 = StaleDeliveryEntry("bazaar-settlement", "#99 stuck", recordKey = "99")
                assertThrows(Exception::class.java) {
                    runBlocking { failingSink.onStaleDeliveriesDetected("bazaar-settlement", 5L, listOf(e1UpdatedSummary, e2NoKey, e3)) }
                }
                sink.onStaleDeliveriesDetected("bazaar-settlement", 5L, listOf(e1UpdatedSummary, e2NoKey, e3))
                assertEquals(5, outboxCount())
            }
        }
    }

    @Test
    fun `BK-004 DiscordOpsCommandDispatcher uses injected dbHandleProvider to reject newly banned staff_admin while keeping owner immune`() {
        SuitAuthzEngine.registerCoreNamespaces()
        runBlocking {
            openDiscordDb("suit_dsc_ban").use { handle ->
                val adminUuid = UUID.randomUUID()
                val ownerUuid = UUID.randomUUID()

                val linkSvc = DiscordAccountLinkService(handle)
                val adminDiscord = "111222333444555666"
                val ownerDiscord = "999888777666555444"
                val adminOtp = linkSvc.issueOtpChallenge(adminUuid)
                assertTrue(adminOtp.success)
                assertTrue(linkSvc.completeLink(adminDiscord, requireNotNull(adminOtp.code)).first)
                val ownerOtp = linkSvc.issueOtpChallenge(ownerUuid)
                assertTrue(ownerOtp.success)
                assertTrue(linkSvc.completeLink(ownerDiscord, requireNotNull(ownerOtp.code)).first)

                handle.dbQuery {
                    SuitAuthzEngine.writeTuplesInTx(
                        this,
                        listOf(
                            TupleMutation.Upsert(AuthzObject("server", "global"), "staff_admin", AuthzSubject.user(adminUuid)),
                            TupleMutation.Upsert(AuthzObject("server", "global"), "staff_owner", AuthzSubject.user(ownerUuid))
                        ),
                        null,
                        "setup discord ban test"
                    )
                }
                SuitAuthzEngine.snapshotCache.refreshFromDatabase(handle)

                val fakeOps = object : OpsControlPlanePort {
                    override suspend fun getHealthSummary() = mapOf("status" to "ok")
                    override fun listCircuitBreakers() = emptyMap<String, Pair<Boolean, String>>()
                    override suspend fun setCircuitBreaker(actorUuid: UUID, gateKey: String, tripped: Boolean, reason: String) = true to "ok"
                    override suspend fun issueSanction(actorUuid: UUID, targetUuid: UUID, sanctionType: String, duration: Duration?, reason: String, evidenceRef: String?) = true to "ok"
                    override suspend fun revokeSanction(actorUuid: UUID, sanctionId: UUID, reason: String) = true to "ok"
                    override suspend fun listStaleDeliveries(thresholdMinutes: Long) = emptyList<StaleDeliveryEntry>()
                    override suspend fun resolveStaleDelivery(actorUuid: UUID, domain: String, recordId: String, action: StaleResolutionAction, reason: String, minAgeMinutes: Long) = StaleResolutionOutcome(true, "ok")
                }

                // Do NOT call DatabaseManager.publishHandle — verify explicit dbHandleProvider works standalone
                val dispatcher = DiscordOpsCommandDispatcher(
                    linkSvc,
                    dbHandleProvider = { handle },
                    controlPlaneProvider = { fakeOps }
                )
                assertTrue(dispatcher.dispatchOpsCommand(adminDiscord, "status").allowed)
                assertTrue(dispatcher.dispatchOpsCommand(ownerDiscord, "status").allowed)

                // Insert server:global#banned directly in DB without touching local snapshotCache
                handle.dbQuery {
                    SuitAuthzEngine.writeTuplesInTx(
                        this,
                        listOf(
                            TupleMutation.Upsert(AuthzObject("server", "global"), "banned", AuthzSubject.user(adminUuid)),
                            TupleMutation.Upsert(AuthzObject("server", "global"), "banned", AuthzSubject.user(ownerUuid))
                        ),
                        null,
                        "ban both in DB"
                    )
                }

                val adminOutcome = dispatcher.dispatchOpsCommand(adminDiscord, "circuit", mapOf("gate" to "BAZAAR_TRADING", "tripped" to "true"))
                assertFalse(adminOutcome.allowed, "Banned admin must be rejected via injected dbHandleProvider checkFresh")
                val ownerOutcome = dispatcher.dispatchOpsCommand(ownerDiscord, "status")
                assertTrue(ownerOutcome.allowed, "staff_owner must remain immune against lockout")

                // Unbanned owner dispatching sanction rejects invalid/non-positive minutes while preserving omitted duration=null
                val seenDurations = mutableListOf<Duration?>()
                val captureOps = object : OpsControlPlanePort by fakeOps {
                    override suspend fun issueSanction(
                        actorUuid: UUID,
                        targetUuid: UUID,
                        sanctionType: String,
                        duration: Duration?,
                        reason: String,
                        evidenceRef: String?
                    ): Pair<Boolean, String> {
                        seenDurations.add(duration)
                        return true to "ok"
                    }
                }
                val captureDispatcher = DiscordOpsCommandDispatcher(
                    linkSvc,
                    dbHandleProvider = { handle },
                    controlPlaneProvider = { captureOps }
                )
                val victim = UUID.randomUUID().toString()
                assertFalse(captureDispatcher.dispatchOpsCommand(ownerDiscord, "sanction", mapOf("targetUuid" to victim, "type" to "CHAT_MUTE", "minutes" to "abc")).allowed)
                assertFalse(captureDispatcher.dispatchOpsCommand(ownerDiscord, "sanction", mapOf("targetUuid" to victim, "type" to "CHAT_MUTE", "minutes" to "0")).allowed)
                assertFalse(captureDispatcher.dispatchOpsCommand(ownerDiscord, "sanction", mapOf("targetUuid" to victim, "type" to "CHAT_MUTE", "minutes" to "-10")).allowed)
                assertTrue(seenDurations.isEmpty(), "Invalid/non-positive minutes must not call issueSanction")
                assertTrue(captureDispatcher.dispatchOpsCommand(ownerDiscord, "sanction", mapOf("targetUuid" to victim, "type" to "CHAT_MUTE")).allowed)
                assertTrue(captureDispatcher.dispatchOpsCommand(ownerDiscord, "sanction", mapOf("targetUuid" to victim, "type" to "CHAT_MUTE", "minutes" to "15")).allowed)
                assertEquals(listOf(null, Duration.ofMinutes(15)), seenDurations)

                // Channel messages queued via DiscordRoleSyncService and stale sink include allowed_mentions.parse=[]
                val outbox = DiscordOutboxWorker(handle, DiscordRestClient("unused", "http://127.0.0.1:1"))
                val roleSync = DiscordRoleSyncService(handle, linkSvc, outbox)
                val feedRowId = roleSync.enqueueChannelFeedMessage("alerts", "@everyone ping attempt")
                val staleSink = createStaleDeliveryAlertSink("alerts", StaleDeliveryAlertDeduplicator(), handleProvider = { handle })
                staleSink.onStaleDeliveriesDetected("bazaar-settlement", 5L, listOf(StaleDeliveryEntry("bazaar-settlement", "test")))
                val payloads = handle.readOnlyJdbc { conn ->
                    conn.prepareStatement("SELECT payload_json FROM discord_outbox WHERE id >= ? ORDER BY id ASC").use { st ->
                        st.setLong(1, feedRowId)
                        st.executeQuery().use { rs ->
                            buildList { while (rs.next()) add(rs.getString(1)) }
                        }
                    }
                }
                assertEquals(2, payloads.size)
                assertTrue(payloads.all { it.contains("\"allowed_mentions\":{\"parse\":[]}") }, "Channel messages must suppress mentions: $payloads")
            }
        }
    }

    private class CancellingHttpClient : HttpClient() {
        override fun cookieHandler(): Optional<CookieHandler> = Optional.empty()
        override fun connectTimeout(): Optional<Duration> = Optional.empty()
        override fun followRedirects(): Redirect = Redirect.NEVER
        override fun proxy(): Optional<ProxySelector> = Optional.empty()
        override fun sslContext(): SSLContext = SSLContext.getDefault()
        override fun sslParameters(): SSLParameters = SSLParameters()
        override fun authenticator(): Optional<Authenticator> = Optional.empty()
        override fun version(): Version = Version.HTTP_1_1
        override fun executor(): Optional<Executor> = Optional.empty()
        override fun <T> send(request: HttpRequest, responseBodyHandler: HttpResponse.BodyHandler<T>): HttpResponse<T> =
            throw CancellationException("simulated shutdown cancellation")
        override fun <T> sendAsync(
            request: HttpRequest,
            responseBodyHandler: HttpResponse.BodyHandler<T>
        ): CompletableFuture<HttpResponse<T>> = throw UnsupportedOperationException()
        override fun <T> sendAsync(
            request: HttpRequest,
            responseBodyHandler: HttpResponse.BodyHandler<T>,
            pushPromiseHandler: HttpResponse.PushPromiseHandler<T>?
        ): CompletableFuture<HttpResponse<T>> = throw UnsupportedOperationException()
    }

    @Test
    fun `C1-05 drainBatch samples clock after HTTP latency so Retry-After is never skewed backward`() = runBlocking {
        val t0 = Instant.now().plusSeconds(60).truncatedTo(java.time.temporal.ChronoUnit.SECONDS)
        var currentNow = t0
        val mockServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        mockServer.createContext("/api/v10/channels/slow-rl/messages") { ex ->
            currentNow = currentNow.plusSeconds(20)
            ex.responseHeaders.add("Retry-After", "5")
            val body = """{"message":"rate limited"}""".toByteArray()
            ex.sendResponseHeaders(429, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        mockServer.start()
        try {
            val baseUrl = "http://127.0.0.1:${mockServer.address.port}/api/v10"
            openDiscordDb("suit_dsc_clock").use { handle ->
                val client = DiscordRestClient("test-token", baseUrl)
                val worker = DiscordOutboxWorker(handle, client)
                worker.enqueue("bucket-slow", "POST", "/channels/slow-rl/messages", """{"content":"hi"}""")
                val summary = worker.drainBatch(5) { currentNow }
                assertEquals(1, summary.retried)
                val nextAttempt = handle.readOnlyJdbc { conn ->
                    conn.prepareStatement("SELECT next_attempt_at FROM discord_outbox").use { st ->
                        st.executeQuery().use { rs ->
                            rs.next()
                            rs.getTimestamp(1).toInstant()
                        }
                    }
                }
                assertEquals(t0.plusSeconds(25), nextAttempt, "Retry-After must be anchored to post-HTTP clock")
            }
        } finally {
            mockServer.stop(0)
        }
    }
}
