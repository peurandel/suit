package prd.minecraft.suit.ops

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import prd.minecraft.suit.core.CoreModuleBootstrap
import prd.minecraft.suit.config.DynamicParameterRegistry
import prd.minecraft.suit.core.authz.AuthzObject
import prd.minecraft.suit.core.authz.AuthzSubject
import prd.minecraft.suit.core.authz.SuitAuthzEngine
import prd.minecraft.suit.core.authz.TupleMutation
import prd.minecraft.suit.core.economy.SuitEconomyApi
import prd.minecraft.suit.core.module.CapabilityRegistry
import prd.minecraft.suit.core.module.registerCapability
import prd.minecraft.suit.core.persistence.CampaignSettlementSummary
import prd.minecraft.suit.core.persistence.EventQuestCampaignPort
import prd.minecraft.suit.core.persistence.MothershipTreasuryPort
import prd.minecraft.suit.core.persistence.OpsCircuitBreakerGate
import prd.minecraft.suit.core.persistence.StaleDeliveryAuditor
import prd.minecraft.suit.core.persistence.StaleDeliveryEntry
import prd.minecraft.suit.core.persistence.StaleResolutionAction
import prd.minecraft.suit.core.persistence.StaleResolutionOutcome
import prd.minecraft.suit.database.DatabaseConfig
import prd.minecraft.suit.database.DatabaseHandle
import prd.minecraft.suit.database.jdbcConnection
import java.net.HttpURLConnection
import java.net.URI
import java.sql.Connection
import java.sql.DriverManager
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

class OpsPostgresIntegrationTest {

    private val schemasToDrop = mutableListOf<String>()

    @AfterEach
    fun tearDown() {
        OpsRuntime.resetForShutdown()
        DynamicParameterRegistry.resetToDefaults()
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

            // 0. Default OPERATOR mode blocks civic judiciary until CIVIC_SANCTIONS is opened
            DynamicParameterRegistry.loadFromDatabase(handle)
            val blockedByOperator = svc.issueSanction(judgeUuid, targetUuid, SanctionType.MOTHERSHIP_EXILE, Duration.ofHours(1), "operator mode check")
            assertFalse(blockedByOperator.success, "Civic judiciary must be blocked while governance mode is OPERATOR")
            DynamicParameterRegistry.updateParameter(
                db = handle,
                paramKey = "mothership.governance.master_mode",
                newValue = "PER_SERVICE",
                reason = "test setup: enable per-service governance for civic sanctions",
                allowedTiers = null
            )
            DynamicParameterRegistry.updateParameter(
                db = handle,
                paramKey = "mothership.governance.mode.civic_sanctions",
                newValue = "COUNCIL",
                reason = "test setup: enable council/judiciary civic sanctions",
                allowedTiers = null
            )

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
            assertTrue(text.contains("suit_db_slow_queries_total "))
            assertTrue(text.contains("suit_db_deadlocks_total "))
            assertTrue(text.contains("suit_db_timeouts_total "))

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
            var resolvedAction: StaleResolutionAction? = null
            caps.registerCapability<StaleDeliveryAuditor>(object : StaleDeliveryAuditor {
                override val domainName: String = "bazaar"
                override suspend fun findStaleDeliveries(handle: DatabaseHandle, staleThresholdMinutes: Long) =
                    listOf(StaleDeliveryEntry("bazaar", "settlement #42 DELIVERING"))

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

    @Test
    fun `BK-001 NEW-004 NEW-009 event settlement fails closed without treasury or campaign port and faucet cancel refunds zero`() {
        runBlocking {
            SuitAuthzEngine.registerCoreNamespaces()
            OpsModule.registerZanzibarNamespaces()
            openOpsDb("suit_ops_evt").use { handle ->
                val council = UUID.randomUUID()
                val keyFig = UUID.randomUUID()
                val admin = UUID.randomUUID()
                handle.dbQuery {
                    val jdbc = jdbcConnection()
                    SuitEconomyApi.ensureUserRow(jdbc, keyFig)
                    SuitEconomyApi.creditLocked(jdbc, keyFig, 700L)
                    SuitAuthzEngine.writeTuplesInTx(
                        this,
                        listOf(
                            TupleMutation.Upsert(AuthzObject("mothership", "main"), "council_member", AuthzSubject.user(council)),
                            TupleMutation.Upsert(AuthzObject("server", "global"), "key_figure", AuthzSubject.user(keyFig)),
                            TupleMutation.Upsert(AuthzObject("server", "global"), "staff_admin", AuthzSubject.user(admin))
                        ),
                        null,
                        "event test setup"
                    )
                }
                SuitAuthzEngine.snapshotCache.refreshFromDatabase(handle)
                DynamicParameterRegistry.loadFromDatabase(handle)
                DynamicParameterRegistry.updateParameter(
                    db = handle,
                    paramKey = "mothership.governance.master_mode",
                    newValue = "PER_SERVICE",
                    reason = "test setup: enable per-service governance for council treasury event",
                    allowedTiers = null
                )
                DynamicParameterRegistry.updateParameter(
                    db = handle,
                    paramKey = "mothership.governance.mode.treasury_events",
                    newValue = "COUNCIL",
                    reason = "test setup: enable council treasury events",
                    allowedTiers = null
                )

                val treasuryBal = AtomicLong(2_000L)
                val fakeTreasury = object : MothershipTreasuryPort {
                    override suspend fun balance(): Long = treasuryBal.get()
                    override suspend fun deposit(sourceTag: String, amount: Long, actorUuid: UUID?, referenceId: UUID?, reason: String): Long =
                        treasuryBal.addAndGet(amount)
                    override fun depositInConnection(conn: Connection, sourceTag: String, amount: Long, actorUuid: UUID?, referenceId: UUID?, reason: String): Long =
                        treasuryBal.addAndGet(amount)
                    override suspend fun escrowForEvent(amount: Long, actorUuid: UUID?, eventId: UUID, reason: String): Boolean =
                        escrowForEventInConnection(error("unused"), amount, actorUuid, eventId, reason)
                    override fun escrowForEventInConnection(conn: Connection, amount: Long, actorUuid: UUID?, eventId: UUID, reason: String): Boolean {
                        while (true) {
                            val cur = treasuryBal.get()
                            if (cur < amount) return false
                            if (treasuryBal.compareAndSet(cur, cur - amount)) return true
                        }
                    }
                    override suspend fun refundFromEvent(amount: Long, eventId: UUID, reason: String): Long =
                        treasuryBal.addAndGet(amount)
                    override fun refundFromEventInConnection(conn: Connection, amount: Long, eventId: UUID, reason: String): Long =
                        treasuryBal.addAndGet(amount)
                }
                val noopCampaignPort = object : EventQuestCampaignPort {
                    override suspend fun activateEventCampaigns(eventId: UUID): Int = 0
                    override suspend fun settleEventCampaigns(eventId: UUID): CampaignSettlementSummary =
                        CampaignSettlementSummary(eventId, 0, 0L, 0L, 0L)
                }

                val now = Instant.now()
                val fullScheduler = OpsEventSchedulerService(handle, treasuryPort = fakeTreasury, campaignPort = noopCampaignPort)

                // NEW-009: Cancelling a SYSTEM_FAUCET event leaves refunded_coins == 0 and reports 0 refunded
                val faucetEv = fullScheduler.scheduleEvent(
                    admin, EventHostTier.SYSTEM_ADMIN, "Faucet Event", "desc",
                    escrowedCoins = 500L, startsAt = now.plusSeconds(60), endsAt = now.plusSeconds(3600)
                )
                assertTrue(faucetEv.success, faucetEv.message)
                val faucetCancel = fullScheduler.cancelEvent(admin, faucetEv.data!!.eventId, "called off")
                assertTrue(faucetCancel.success, faucetCancel.message)
                assertEquals(0L, faucetCancel.data)
                val (faucetStatus, faucetRefunded) = readEventState(handle, faucetEv.data.eventId)
                assertEquals("CANCELLED", faucetStatus)
                assertEquals(0L, faucetRefunded)

                // BK-001: TREASURY_ESCROW settlement stays SETTLING when treasuryPort == null, then refunds once restored
                val councilEv = fullScheduler.scheduleEvent(
                    council, EventHostTier.COUNCIL, "Treasury Drive", "desc",
                    escrowedCoins = 1_000L, startsAt = now.minusSeconds(120), endsAt = now.minusSeconds(10),
                    campaignMode = "GLOBAL_COOP"
                )
                assertTrue(councilEv.success, councilEv.message)
                assertEquals(1_000L, treasuryBal.get())

                val noTreasuryScheduler = OpsEventSchedulerService(handle, treasuryPort = null, campaignPort = noopCampaignPort)
                val (_, concludedWithoutTreasury) = noTreasuryScheduler.advanceLifecycle(now)
                assertEquals(0, concludedWithoutTreasury)
                val (stNoTreasury, refNoTreasury) = readEventState(handle, councilEv.data!!.eventId)
                assertEquals("SETTLING", stNoTreasury)
                assertEquals(0L, refNoTreasury)
                assertEquals(1_000L, treasuryBal.get())

                // Restoring treasuryPort under 4 concurrent sweeps refunds strictly once
                val concludedTotal = coroutineScope {
                    (1..4).map {
                        async(Dispatchers.IO) { fullScheduler.advanceLifecycle(now).second }
                    }.awaitAll().sum()
                }
                assertEquals(1, concludedTotal)
                val (stDone, refDone) = readEventState(handle, councilEv.data.eventId)
                assertEquals("CONCLUDED", stDone)
                assertEquals(1_000L, refDone)
                assertEquals(2_000L, treasuryBal.get())

                // NEW-004: Missing campaignPort keeps campaign/escrowed events in SETTLING, while 0-escrow non-campaign settles
                val campEv = fullScheduler.scheduleEvent(
                    keyFig, EventHostTier.KEY_FIGURE, "Campaign Event", "desc",
                    escrowedCoins = 500L, startsAt = now.minusSeconds(120), endsAt = now.minusSeconds(10),
                    campaignMode = "GLOBAL_COOP"
                ).data!!
                val implicitEscrowEv = fullScheduler.scheduleEvent(
                    keyFig, EventHostTier.KEY_FIGURE, "Escrowed Rally", "desc",
                    escrowedCoins = 200L, startsAt = now.minusSeconds(120), endsAt = now.minusSeconds(10)
                ).data!!
                val socialEv = fullScheduler.scheduleEvent(
                    keyFig, EventHostTier.KEY_FIGURE, "Town Hall", "desc",
                    escrowedCoins = 0L, startsAt = now.minusSeconds(120), endsAt = now.minusSeconds(10)
                ).data!!

                val noCampaignScheduler = OpsEventSchedulerService(handle, treasuryPort = fakeTreasury, campaignPort = null)
                val (_, concludedNoCampaign) = noCampaignScheduler.advanceLifecycle(now)
                assertEquals(1, concludedNoCampaign)
                assertEquals("SETTLING" to 0L, readEventState(handle, campEv.eventId))
                assertEquals("SETTLING" to 0L, readEventState(handle, implicitEscrowEv.eventId))
                assertEquals("CONCLUDED" to 0L, readEventState(handle, socialEv.eventId))
            }
        }
    }

    @Test
    fun `BK-011 OpsCircuitBreakerRegistry setGate uses DB-fresh authz and serializes concurrent reloads`() {
        runBlocking {
            SuitAuthzEngine.registerCoreNamespaces()
            OpsModule.registerZanzibarNamespaces()
            openOpsDb("suit_ops_cb_fresh").use { handle ->
                val adminUuid = UUID.randomUUID()
                handle.dbQuery {
                    SuitAuthzEngine.writeTuplesInTx(
                        this,
                        listOf(TupleMutation.Upsert(AuthzObject("server", "global"), "staff_admin", AuthzSubject.user(adminUuid))),
                        null,
                        "grant admin"
                    )
                }
                SuitAuthzEngine.snapshotCache.refreshFromDatabase(handle)

                val cb = OpsCircuitBreakerRegistry()
                assertTrue(cb.setGate(handle, adminUuid, OpsCircuitBreakerGate.GATE_BAZAAR_TRADING, true, "init").success)

                // Simulate external DB revocation WITHOUT calling markDirty() or refreshFromDatabase()
                handle.dbQuery {
                    val jdbc = jdbcConnection()
                    jdbc.prepareStatement(
                        "DELETE FROM authz_relation_tuples WHERE namespace = 'server' AND object_id = 'global' AND relation = 'staff_admin' AND subject_id = ?"
                    ).use { st ->
                        st.setString(1, adminUuid.toString())
                        st.executeUpdate()
                    }
                    jdbc.prepareStatement(
                        "INSERT INTO authz_changelog (namespace, object_id, relation, op) VALUES ('server', 'global', 'staff_admin', 'DELETE')"
                    ).use { it.executeUpdate() }
                }
                assertFalse(SuitAuthzEngine.snapshotCache.isDirty())
                val revokedAttempt = cb.setGate(handle, adminUuid, OpsCircuitBreakerGate.GATE_BAZAAR_TRADING, false, "bypass")
                assertFalse(revokedAttempt.success, "Revoked admin must be rejected immediately via DB zookie check")
                assertTrue(cb.isTripped(OpsCircuitBreakerGate.GATE_BAZAAR_TRADING))

                // Re-grant admin and execute 12 concurrent alternating updates; cached state must match DB final state
                handle.dbQuery {
                    SuitAuthzEngine.writeTuplesInTx(
                        this,
                        listOf(TupleMutation.Upsert(AuthzObject("server", "global"), "staff_admin", AuthzSubject.user(adminUuid))),
                        null,
                        "re-grant admin"
                    )
                }
                coroutineScope {
                    (0 until 12).map { idx ->
                        async(Dispatchers.IO) {
                            val trip = idx % 2 == 0
                            cb.setGate(handle, adminUuid, OpsCircuitBreakerGate.GATE_VESSEL_WARP, trip, if (trip) "r-$idx" else "")
                        }
                    }.awaitAll()
                }
                val dbTripped = handle.readOnlyJdbc { conn ->
                    conn.prepareStatement("SELECT is_tripped FROM ops_circuit_breakers WHERE gate_key = ?").use { st ->
                        st.setString(1, OpsCircuitBreakerGate.GATE_VESSEL_WARP)
                        st.executeQuery().use { rs -> rs.next(); rs.getBoolean(1) }
                    }
                }
                assertEquals(dbTripped, cb.isTripped(OpsCircuitBreakerGate.GATE_VESSEL_WARP))
            }
        }
    }

    @Test
    fun `A-01 A-10 OpsCircuitBreakerRegistry reconciles dirty state after failure and EVENT_SCHEDULER blocks activation only`() {
        runBlocking {
            SuitAuthzEngine.registerCoreNamespaces()
            OpsModule.registerZanzibarNamespaces()
            openOpsDb("suit_ops_dirty_evt").use { handle ->
                val admin = UUID.randomUUID()
                val keyFig = UUID.randomUUID()
                handle.dbQuery {
                    val jdbc = jdbcConnection()
                    SuitEconomyApi.ensureUserRow(jdbc, keyFig)
                    SuitEconomyApi.creditLocked(jdbc, keyFig, 1_000L)
                    SuitAuthzEngine.writeTuplesInTx(
                        this,
                        listOf(
                            TupleMutation.Upsert(AuthzObject("server", "global"), "staff_admin", AuthzSubject.user(admin)),
                            TupleMutation.Upsert(AuthzObject("server", "global"), "key_figure", AuthzSubject.user(keyFig))
                        ),
                        null,
                        "dirty reconcile setup"
                    )
                }
                SuitAuthzEngine.snapshotCache.refreshFromDatabase(handle)

                val cb = OpsCircuitBreakerRegistry()
                cb.preloadFromDatabase(handle)
                assertFalse(cb.isDirty())
                assertFalse(cb.reconcileIfDirty(handle))

                // Simulate committed DB update whose post-commit refresh failed
                handle.dbQuery {
                    jdbcConnection().prepareStatement(
                        """
                        INSERT INTO ops_circuit_breakers (gate_key, is_tripped, reason, updated_by, updated_at)
                        VALUES (?, TRUE, 'transient refresh fail', NULL, NOW())
                        ON CONFLICT (gate_key) DO UPDATE SET is_tripped = TRUE, reason = EXCLUDED.reason, updated_at = NOW()
                        """.trimIndent()
                    ).use { st ->
                        st.setString(1, OpsCircuitBreakerGate.GATE_EVENT_SCHEDULER)
                        st.executeUpdate()
                    }
                }
                cb.markDirty()
                assertTrue(cb.isDirty())

                // Failed reconcile keeps dirty bit set
                val closedHandle = openOpsDb("suit_ops_closed")
                closedHandle.close()
                assertFalse(cb.reconcileIfDirty(closedHandle))
                assertTrue(cb.isDirty())
                assertFalse(cb.isTripped(OpsCircuitBreakerGate.GATE_EVENT_SCHEDULER))

                // Subsequent reconcile against live DB heals state and clears dirty bit
                assertTrue(cb.reconcileIfDirty(handle))
                assertFalse(cb.isDirty())
                assertTrue(cb.isTripped(OpsCircuitBreakerGate.GATE_EVENT_SCHEDULER))

                // Close gate to schedule events, activate one, then re-trip gate
                assertTrue(cb.setGate(handle, admin, OpsCircuitBreakerGate.GATE_EVENT_SCHEDULER, false, "").success)
                val noopCampaignPort = object : EventQuestCampaignPort {
                    override suspend fun activateEventCampaigns(eventId: UUID): Int = 0
                    override suspend fun settleEventCampaigns(eventId: UUID): CampaignSettlementSummary =
                        CampaignSettlementSummary(eventId, 0, 0L, 0L, 0L)
                }
                val scheduler = OpsEventSchedulerService(handle, campaignPort = noopCampaignPort, circuitBreakers = cb)
                val now = Instant.now()

                val activeEv = scheduler.scheduleEvent(
                    keyFig, EventHostTier.KEY_FIGURE, "Running Event", "desc",
                    escrowedCoins = 400L, startsAt = now.minusSeconds(120), endsAt = now.plusSeconds(60)
                ).data!!
                assertEquals(1 to 0, scheduler.advanceLifecycle(now))
                assertEquals("ACTIVE" to 0L, readEventState(handle, activeEv.eventId))

                val pendingEv = scheduler.scheduleEvent(
                    keyFig, EventHostTier.KEY_FIGURE, "Pending Event", "desc",
                    escrowedCoins = 300L, startsAt = now.plusSeconds(10), endsAt = now.plusSeconds(300)
                ).data!!
                val cancelableEv = scheduler.scheduleEvent(
                    keyFig, EventHostTier.KEY_FIGURE, "Cancelable Event", "desc",
                    escrowedCoins = 300L, startsAt = now.plusSeconds(10), endsAt = now.plusSeconds(300)
                ).data!!

                // Trip EVENT_SCHEDULER: blocks new activations, while ending ACTIVE settles & cancel refunds safely
                assertTrue(cb.setGate(handle, admin, OpsCircuitBreakerGate.GATE_EVENT_SCHEDULER, true, "maintenance").success)
                val (activatedWhileTripped, concludedWhileTripped) = scheduler.advanceLifecycle(now.plusSeconds(120))
                assertEquals(0, activatedWhileTripped)
                assertEquals(1, concludedWhileTripped)
                assertEquals("CONCLUDED" to 400L, readEventState(handle, activeEv.eventId))
                assertEquals("SCHEDULED" to 0L, readEventState(handle, pendingEv.eventId))

                val cancelRes = scheduler.cancelEvent(keyFig, cancelableEv.eventId, "refund while tripped")
                assertTrue(cancelRes.success, cancelRes.message)
                assertEquals(300L, cancelRes.data)
                assertEquals("CANCELLED" to 300L, readEventState(handle, cancelableEv.eventId))

                // Untripping resumes activation for pendingEv
                assertTrue(cb.setGate(handle, admin, OpsCircuitBreakerGate.GATE_EVENT_SCHEDULER, false, "").success)
                val (activatedAfterUntrip, _) = scheduler.advanceLifecycle(now.plusSeconds(120))
                assertEquals(1, activatedAfterUntrip)
                assertEquals("ACTIVE" to 0L, readEventState(handle, pendingEv.eventId))
            }
        }
    }

    @Test
    fun `NEW-005 and BK-004 prevent moderator from sanctioning or revoking equal or higher staff and strip mod access on ban`() = runBlocking {
        SuitAuthzEngine.registerCoreNamespaces()
        OpsModule.registerZanzibarNamespaces()
        SuitAuthzEngine.validateSchemasFailClosed()

        openOpsDb("suit_ops_rank").use { handle ->
            val ownerUuid = UUID.randomUUID()
            val adminUuid = UUID.randomUUID()
            val mod1Uuid = UUID.randomUUID()
            val mod2Uuid = UUID.randomUUID()

            handle.dbQuery {
                SuitAuthzEngine.writeTuplesInTx(
                    this,
                    listOf(
                        TupleMutation.Upsert(AuthzObject("server", "global"), "staff_owner", AuthzSubject.user(ownerUuid)),
                        TupleMutation.Upsert(AuthzObject("server", "global"), "staff_admin", AuthzSubject.user(adminUuid)),
                        TupleMutation.Upsert(AuthzObject("server", "global"), "staff_moderator", AuthzSubject.user(mod1Uuid)),
                        TupleMutation.Upsert(AuthzObject("server", "global"), "staff_moderator", AuthzSubject.user(mod2Uuid)),
                        TupleMutation.Upsert(AuthzObject("command", "suit.ops.sanction"), "execute", AuthzSubject.user(mod1Uuid))
                    ),
                    null,
                    "rank setup"
                )
            }
            SuitAuthzEngine.snapshotCache.refreshFromDatabase(handle)

            val svc = OpsSanctionService(handle)

            // 1. Moderator cannot sanction equal (mod2) or higher (admin / owner) staff
            assertFalse(svc.issueSanction(mod1Uuid, mod2Uuid, SanctionType.SYSTEM_BAN, Duration.ofMinutes(10), "peer").success)
            assertFalse(svc.issueSanction(mod1Uuid, adminUuid, SanctionType.SYSTEM_BAN, Duration.ofMinutes(10), "coup").success)
            assertFalse(svc.issueSanction(mod1Uuid, ownerUuid, SanctionType.SYSTEM_BAN, Duration.ofMinutes(10), "coup").success)

            // 2. Admin cannot sanction owner, CAN SYSTEM_BAN mod1 -> strips mod1 staff_moderator & command execute
            assertFalse(svc.issueSanction(adminUuid, ownerUuid, SanctionType.SYSTEM_BAN, Duration.ofMinutes(10), "admin vs owner").success)
            val banMod1 = svc.issueSanction(adminUuid, mod1Uuid, SanctionType.SYSTEM_BAN, Duration.ofHours(1), "rogue mod")
            assertTrue(banMod1.success, banMod1.message)
            assertFalse(SuitAuthzEngine.check(AuthzSubject.user(mod1Uuid), "server", "global", "staff_moderator"))
            assertFalse(SuitAuthzEngine.checkCommand(mod1Uuid, "suit.ops.sanction"))
            assertEquals(1, SuitAuthzEngine.rawStaffRank(mod1Uuid))

            // 3. Console can sanction admin; mod2 CANNOT revoke admin's sanction even though admin is currently banned
            val banAdmin = svc.issueSanction(null, adminUuid, SanctionType.SYSTEM_BAN, Duration.ofMinutes(30), "console lockdown", bypassAuthCheckForConsole = true)
            assertTrue(banAdmin.success, banAdmin.message)
            assertFalse(SuitAuthzEngine.check(AuthzSubject.user(adminUuid), "server", "global", "staff_admin"))
            assertEquals(2, SuitAuthzEngine.rawStaffRank(adminUuid))

            val modRevokeAdmin = svc.revokeSanction(mod2Uuid, banAdmin.data!!.sanctionId, "unauthorized unban")
            assertFalse(modRevokeAdmin.success)

            // Console bypass and higher rank (owner) can revoke
            val ownerRevokeAdmin = svc.revokeSanction(ownerUuid, banAdmin.data.sanctionId, "owner restored")
            assertTrue(ownerRevokeAdmin.success, ownerRevokeAdmin.message)
            assertTrue(SuitAuthzEngine.check(AuthzSubject.user(adminUuid), "server", "global", "staff_admin"))
        }
    }

    @Test
    fun `ADR-027 W2 7th breaker GATE_AUCTION_TRADING, OpsAuditService, and alert-only OpsEconomyAnomalyMonitor`() = runBlocking {
        SuitAuthzEngine.registerCoreNamespaces()
        OpsModule.registerZanzibarNamespaces()
        SuitAuthzEngine.validateSchemasFailClosed()

        openOpsDb("suit_ops_adr027").use { handle ->
            val adminUuid = UUID.randomUUID()
            val playerUuid = UUID.randomUUID()
            handle.dbQuery {
                SuitAuthzEngine.writeTuplesInTx(
                    this,
                    listOf(
                        TupleMutation.Upsert(AuthzObject("server", "global"), "staff_admin", AuthzSubject.user(adminUuid))
                    ),
                    null,
                    "adr027 ops setup"
                )
            }
            SuitAuthzEngine.snapshotCache.refreshFromDatabase(handle)
            prd.minecraft.suit.database.UserRepository(handle).upsertOnJoin(playerUuid, "AuditTarget")

            // 1. 7th circuit breaker GATE_AUCTION_TRADING persists across reload
            val cb = OpsCircuitBreakerRegistry()
            cb.preloadFromDatabase(handle)
            assertFalse(cb.isTripped(OpsCircuitBreakerGate.GATE_AUCTION_TRADING))
            val tripRes = cb.setGate(handle, adminUuid, OpsCircuitBreakerGate.GATE_AUCTION_TRADING, true, "auction test freeze")
            assertTrue(tripRes.success, tripRes.message)
            val cbReloaded = OpsCircuitBreakerRegistry()
            cbReloaded.preloadFromDatabase(handle)
            assertTrue(cbReloaded.isTripped(OpsCircuitBreakerGate.GATE_AUCTION_TRADING))
            assertTrue(cb.setGate(handle, adminUuid, OpsCircuitBreakerGate.GATE_AUCTION_TRADING, false, "unfreeze").success)

            // 2. OpsAuditService aggregates users + ops_sanctions + OpsAuditContributorPort
            val sanctionSvc = OpsSanctionService(handle)
            val sanc = sanctionSvc.issueSanction(adminUuid, playerUuid, SanctionType.TRADE_FREEZE, Duration.ofHours(2), "audit check")
            assertTrue(sanc.success, sanc.message)

            val caps = CapabilityRegistry()
            caps.registerCapability<prd.minecraft.suit.core.persistence.OpsAuditContributorPort>(
                object : prd.minecraft.suit.core.persistence.OpsAuditContributorPort {
                    override val domainId: String = "mock-econ"
                    override val order: Int = 10
                    override suspend fun collectPlayerAudit(
                        handle: DatabaseHandle,
                        targetUuid: UUID,
                        since: Instant
                    ): prd.minecraft.suit.core.persistence.OpsAuditSection =
                        prd.minecraft.suit.core.persistence.OpsAuditSection(
                            domainId = domainId,
                            title = "가상 경제 요약",
                            lines = listOf("체결 3건 / 경매 1건")
                        )
                }
            )
            val auditSvc = OpsAuditService(handle, caps)
            assertEquals(playerUuid, auditSvc.resolveTargetUuidByNameOrUuid("audittarget"))
            val report = auditSvc.buildAuditReport(playerUuid, 7)
            val formatted = report.formatLines().joinToString("\n")
            assertTrue(formatted.contains("AuditTarget"))
            assertTrue(formatted.contains("TRADE_FREEZE"))
            assertTrue(formatted.contains("가상 경제 요약"))
            assertTrue(formatted.contains("체결 3건 / 경매 1건"))

            val baseNow = Instant.parse("2026-12-13T12:00:00Z")
            // 3. OpsEconomyAnomalyMonitor alerts, deduplicates for 60m, re-alerts after 61m, and NEVER bans or trips gates
            handle.dbQuery {
                val conn = jdbcConnection()
                SuitEconomyApi.ensureUserRow(conn, adminUuid)
                conn.prepareStatement(
                    """
                    INSERT INTO ops_system_faucet_ledger (event_id, actor_uuid, amount, reason, created_at)
                    VALUES (NULL, ?, 750000, 'test faucet burst', ?)
                    """.trimIndent()
                ).use { st ->
                    st.setObject(1, adminUuid)
                    st.setTimestamp(2, java.sql.Timestamp.from(baseNow.minusSeconds(120)))
                    st.executeUpdate()
                }
            }
            val nowRef = java.util.concurrent.atomic.AtomicReference(baseNow)
            val receivedAlerts = mutableListOf<prd.minecraft.suit.core.persistence.EconomyAnomalyAlert>()
            caps.registerCapability<prd.minecraft.suit.core.persistence.OpsAnomalyDetectorPort>(
                object : prd.minecraft.suit.core.persistence.OpsAnomalyDetectorPort {
                    override val detectorId: String = "mock-detector"
                    override suspend fun detectAnomalies(handle: DatabaseHandle, now: Instant) = listOf(
                        prd.minecraft.suit.core.persistence.EconomyAnomalyAlert(
                            alertKey = "MOCK_SPIKE:$playerUuid",
                            ruleId = "MOCK_SPIKE",
                            severity = "WARN",
                            summary = "테스트 이상 급증",
                            details = "detail"
                        )
                    )
                }
            )
            caps.registerCapability<prd.minecraft.suit.core.persistence.OpsEconomyAnomalySink>(
                object : prd.minecraft.suit.core.persistence.OpsEconomyAnomalySink {
                    override suspend fun onAnomaliesDetected(alerts: List<prd.minecraft.suit.core.persistence.EconomyAnomalyAlert>) {
                        receivedAlerts.addAll(alerts)
                    }
                }
            )

            val monitor = OpsEconomyAnomalyMonitor(
                capabilities = caps,
                clockNow = { nowRef.get() }
            )
            val firstPass = monitor.runCheckOnce(handle)
            assertEquals(2, firstPass.size)
            assertEquals(2, receivedAlerts.size)

            // Within 60m cooldown -> deduplicated (0 sent)
            nowRef.set(nowRef.get().plusSeconds(30L * 60L))
            val secondPass = monitor.runCheckOnce(handle)
            assertEquals(0, secondPass.size)
            assertEquals(2, receivedAlerts.size)

            // Past 60m cooldown -> alerts fire again
            nowRef.set(nowRef.get().plusSeconds(61L * 60L))
            val thirdPass = monitor.runCheckOnce(handle)
            assertTrue(thirdPass.isNotEmpty())
            assertTrue(receivedAlerts.size >= 3)

            // Strictly alert-only: zero circuit breakers tripped and no automatic ban on playerUuid
            cb.preloadFromDatabase(handle)
            assertTrue(cb.snapshot().values.none { it.isTripped }, "Anomaly monitor must NEVER trip circuit breakers")
            assertFalse(
                sanctionSvc.listActiveSanctions(playerUuid).any { it.type == SanctionType.SYSTEM_BAN },
                "Anomaly monitor must NEVER auto-ban"
            )

            // 4. Issuing a shorter temporary sanction never downgrades a permanent or longer active Zanzibar tuple TTL
            val ttlVictim = UUID.randomUUID()
            prd.minecraft.suit.database.UserRepository(handle).upsertOnJoin(ttlVictim, "TtlVictim")
            assertTrue(sanctionSvc.issueSanction(adminUuid, ttlVictim, SanctionType.SYSTEM_BAN, null, "perm ban").success)
            assertTrue(sanctionSvc.issueSanction(adminUuid, ttlVictim, SanctionType.SYSTEM_BAN, Duration.ofMinutes(10), "short ban").success)
            val banExp = handle.readOnlyJdbc { conn ->
                conn.prepareStatement(
                    "SELECT expires_at FROM authz_relation_tuples WHERE namespace = 'server' AND object_id = 'global' AND relation = 'banned' AND subject_id = ?"
                ).use { st ->
                    st.setString(1, ttlVictim.toString())
                    st.executeQuery().use { rs -> assertTrue(rs.next()); rs.getTimestamp(1) }
                }
            }
            assertEquals(null, banExp, "Permanent sanction must remain permanent after shorter sanction")

            assertTrue(sanctionSvc.issueSanction(adminUuid, ttlVictim, SanctionType.CHAT_MUTE, Duration.ofMinutes(60), "long mute").success)
            val muteExpBefore = handle.readOnlyJdbc { conn ->
                conn.prepareStatement(
                    "SELECT expires_at FROM authz_relation_tuples WHERE namespace = 'server' AND object_id = 'global' AND relation = 'muted' AND subject_id = ?"
                ).use { st ->
                    st.setString(1, ttlVictim.toString())
                    st.executeQuery().use { rs -> assertTrue(rs.next()); rs.getTimestamp(1).toInstant() }
                }
            }
            assertTrue(sanctionSvc.issueSanction(adminUuid, ttlVictim, SanctionType.CHAT_MUTE, Duration.ofMinutes(5), "short mute").success)
            val muteExpAfter = handle.readOnlyJdbc { conn ->
                conn.prepareStatement(
                    "SELECT expires_at FROM authz_relation_tuples WHERE namespace = 'server' AND object_id = 'global' AND relation = 'muted' AND subject_id = ?"
                ).use { st ->
                    st.setString(1, ttlVictim.toString())
                    st.executeQuery().use { rs -> assertTrue(rs.next()); rs.getTimestamp(1).toInstant() }
                }
            }
            assertFalse(muteExpAfter.isBefore(muteExpBefore), "Longer TTL ($muteExpBefore) must not be shortened to $muteExpAfter")

            // 5. Failing all anomaly sinks must NOT consume deduplication cooldown
            val failCaps = CapabilityRegistry()
            failCaps.registerCapability<prd.minecraft.suit.core.persistence.OpsAnomalyDetectorPort>(
                object : prd.minecraft.suit.core.persistence.OpsAnomalyDetectorPort {
                    override val detectorId: String = "retry-detector"
                    override suspend fun detectAnomalies(handle: DatabaseHandle, now: Instant) = listOf(
                        prd.minecraft.suit.core.persistence.EconomyAnomalyAlert(
                            alertKey = "FAIL_TEST_KEY:$ttlVictim",
                            ruleId = "FAIL_TEST",
                            severity = "WARN",
                            summary = "retry test",
                            details = "d"
                        )
                    )
                }
            )
            var sinkShouldFail = true
            var sinkDeliveredCount = 0
            failCaps.registerCapability<prd.minecraft.suit.core.persistence.OpsEconomyAnomalySink>(
                object : prd.minecraft.suit.core.persistence.OpsEconomyAnomalySink {
                    override suspend fun onAnomaliesDetected(alerts: List<prd.minecraft.suit.core.persistence.EconomyAnomalyAlert>) {
                        if (sinkShouldFail) error("simulated discord outbox failure")
                        sinkDeliveredCount += alerts.size
                    }
                }
            )
            val retryMonitor = OpsEconomyAnomalyMonitor(capabilities = failCaps, clockNow = { baseNow })
            retryMonitor.runCheckOnce(handle)
            assertEquals(0, sinkDeliveredCount)
            sinkShouldFail = false
            retryMonitor.runCheckOnce(handle)
            assertTrue(sinkDeliveredCount > 0, "Alert must fire immediately once sink recovers instead of being suppressed by failed attempt")
            val deliveredBeforeDedup = sinkDeliveredCount
            retryMonitor.runCheckOnce(handle)
            assertEquals(deliveredBeforeDedup, sinkDeliveredCount, "Successful delivery must arm cooldown")
        }
    }

    private suspend fun readEventState(handle: DatabaseHandle, eventId: UUID): Pair<String, Long> =
        handle.readOnlyJdbc { conn ->
            conn.prepareStatement("SELECT status, refunded_coins FROM ops_scheduled_events WHERE event_id = ?").use { st ->
                st.setObject(1, eventId)
                st.executeQuery().use { rs ->
                    rs.next()
                    rs.getString("status") to rs.getLong("refunded_coins")
                }
            }
        }

    @Test
    fun `H-01 SUPERVISED governance blocks non-admin direct CIVIC sanctions and COUNCIL treasury events until COUNCIL mode`() = runBlocking {
        SuitAuthzEngine.registerCoreNamespaces()
        OpsModule.registerZanzibarNamespaces()
        SuitAuthzEngine.validateSchemasFailClosed()

        openOpsDb("suit_ops_sup").use { handle ->
            val adminUuid = UUID.randomUUID()
            val judgeUuid = UUID.randomUUID()
            val councilUuid = UUID.randomUUID()
            val targetUuid = UUID.randomUUID()

            handle.dbQuery {
                SuitAuthzEngine.writeTuplesInTx(
                    this,
                    listOf(
                        TupleMutation.Upsert(AuthzObject("server", "global"), "staff_admin", AuthzSubject.user(adminUuid)),
                        TupleMutation.Upsert(AuthzObject("mothership", "main"), "judiciary", AuthzSubject.user(judgeUuid)),
                        TupleMutation.Upsert(AuthzObject("mothership", "main"), "council_member", AuthzSubject.user(councilUuid))
                    ),
                    null,
                    "H-01 supervised test setup"
                )
            }
            SuitAuthzEngine.snapshotCache.refreshFromDatabase(handle)
            DynamicParameterRegistry.loadFromDatabase(handle)

            DynamicParameterRegistry.updateParameter(
                db = handle,
                paramKey = prd.minecraft.suit.config.MothershipGovernanceRegistry.MASTER_PARAM_KEY,
                newValue = "PER_SERVICE",
                reason = "enable per-service mode",
                allowedTiers = null
            )
            DynamicParameterRegistry.updateParameter(
                db = handle,
                paramKey = prd.minecraft.suit.config.MothershipGovernanceService.CIVIC_SANCTIONS.paramKey,
                newValue = "SUPERVISED",
                reason = "set civic to SUPERVISED",
                allowedTiers = null
            )
            DynamicParameterRegistry.updateParameter(
                db = handle,
                paramKey = prd.minecraft.suit.config.MothershipGovernanceService.TREASURY_EVENTS.paramKey,
                newValue = "SUPERVISED",
                reason = "set treasury_events to SUPERVISED",
                allowedTiers = null
            )

            val sanctionSvc = OpsSanctionService(handle)
            val scheduler = OpsEventSchedulerService(db = handle)
            val startsAt = Instant.now().plusSeconds(60)
            val endsAt = startsAt.plusSeconds(300)

            // Non-admin judiciary & council blocked in SUPERVISED
            val judgeDenied = sanctionSvc.issueSanction(judgeUuid, targetUuid, SanctionType.MOTHERSHIP_EXILE, Duration.ofHours(1), "supervised block")
            assertFalse(judgeDenied.success)
            val councilEventDenied = scheduler.scheduleEvent(
                hostUuid = councilUuid,
                hostTier = EventHostTier.COUNCIL,
                title = "Blocked Supervised Event",
                description = "Needs admin or COUNCIL mode",
                escrowedCoins = 0L,
                startsAt = startsAt,
                endsAt = endsAt
            )
            assertFalse(councilEventDenied.success)

            // Admin remains permitted on both in SUPERVISED
            assertTrue(
                sanctionSvc.issueSanction(adminUuid, targetUuid, SanctionType.MOTHERSHIP_EXILE, Duration.ofHours(1), "admin allowed").success
            )
            assertTrue(
                scheduler.scheduleEvent(
                    hostUuid = adminUuid,
                    hostTier = EventHostTier.COUNCIL,
                    title = "Admin Supervised Event",
                    description = "Admin override",
                    escrowedCoins = 0L,
                    startsAt = startsAt,
                    endsAt = endsAt
                ).success
            )

            // Switching to COUNCIL unlocks non-admin judiciary and council_member
            DynamicParameterRegistry.updateParameter(
                db = handle,
                paramKey = prd.minecraft.suit.config.MothershipGovernanceService.CIVIC_SANCTIONS.paramKey,
                newValue = "COUNCIL",
                reason = "open civic to COUNCIL",
                allowedTiers = null
            )
            DynamicParameterRegistry.updateParameter(
                db = handle,
                paramKey = prd.minecraft.suit.config.MothershipGovernanceService.TREASURY_EVENTS.paramKey,
                newValue = "COUNCIL",
                reason = "open treasury_events to COUNCIL",
                allowedTiers = null
            )
            assertTrue(
                sanctionSvc.issueSanction(judgeUuid, targetUuid, SanctionType.MOTHERSHIP_EXILE, Duration.ofHours(1), "council unlocked").success
            )
            assertTrue(
                scheduler.scheduleEvent(
                    hostUuid = councilUuid,
                    hostTier = EventHostTier.COUNCIL,
                    title = "Unlocked Council Event",
                    description = "Council autonomous",
                    escrowedCoins = 0L,
                    startsAt = startsAt,
                    endsAt = endsAt
                ).success
            )
        }
    }

    @Test
    fun `C1-02 C1-04 C1-06 fail-closed unwired sanctions, prevent self and higher-issuer revoke, exclude exiled judiciary, and recover failed ACTIVE campaigns`() = runBlocking {
        SuitAuthzEngine.registerCoreNamespaces()
        OpsModule.registerZanzibarNamespaces()
        SuitAuthzEngine.validateSchemasFailClosed()

        openOpsDb("suit_ops_c1_hardening").use { handle ->
            val adminUuid = UUID.randomUUID()
            val judge1Uuid = UUID.randomUUID()
            val judge2Uuid = UUID.randomUUID()
            val victimUuid = UUID.randomUUID()
            handle.dbQuery {
                SuitAuthzEngine.writeTuplesInTx(
                    this,
                    listOf(
                        TupleMutation.Upsert(AuthzObject("server", "global"), "staff_admin", AuthzSubject.user(adminUuid)),
                        TupleMutation.Upsert(AuthzObject("mothership", "main"), "judiciary", AuthzSubject.user(judge1Uuid)),
                        TupleMutation.Upsert(AuthzObject("mothership", "main"), "judiciary", AuthzSubject.user(judge2Uuid))
                    ),
                    null,
                    "c1 hardening setup"
                )
            }
            DynamicParameterRegistry.loadFromDatabase(handle)
            DynamicParameterRegistry.updateParameter(
                db = handle,
                paramKey = prd.minecraft.suit.config.MothershipGovernanceService.CIVIC_SANCTIONS.paramKey,
                newValue = "COUNCIL",
                reason = "enable council civic track",
                allowedTiers = null
            )
            SuitAuthzEngine.snapshotCache.refreshFromDatabase(handle)

            val sanctionSvc = OpsSanctionService(handle)

            // C1-06: unwired sanction types fail closed
            for (unwired in listOf(
                SanctionType.CARGO_FREEZE,
                SanctionType.CARGO_QUOTA_REDUCE,
                SanctionType.CARGO_CONFISCATE,
                SanctionType.CIVIC_FINE
            )) {
                val res = sanctionSvc.issueSanction(judge1Uuid, victimUuid, unwired, Duration.ofHours(1), "test unwired")
                assertFalse(res.success, "Unwired sanction $unwired must be rejected fail-closed")
            }

            // C1-02: admin-issued MOTHERSHIP_EXILE cannot be revoked by victim (self) or non-staff peer judge2
            val adminExile = sanctionSvc.issueSanction(adminUuid, judge1Uuid, SanctionType.MOTHERSHIP_EXILE, Duration.ofHours(2), "admin exile")
            assertTrue(adminExile.success, adminExile.message)
            assertFalse(sanctionSvc.revokeSanction(judge1Uuid, adminExile.data!!.sanctionId, "self revoke").success)
            assertFalse(sanctionSvc.revokeSanction(judge2Uuid, adminExile.data.sanctionId, "non-staff override admin").success)
            // Exiled judge1 also loses judiciary authority for issuing new civic sanctions (C1-02 exclusion)
            assertFalse(sanctionSvc.issueSanction(judge1Uuid, victimUuid, SanctionType.MOTHERSHIP_EXILE, Duration.ofHours(1), "exiled judge").success)

            // Judge2-issued MOTHERSHIP_EXILE CAN be revoked by admin, NOT by victim judge1 (even if judge1 were not exiled)
            val peerExile = sanctionSvc.issueSanction(judge2Uuid, victimUuid, SanctionType.MOTHERSHIP_EXILE, Duration.ofHours(1), "peer exile")
            assertTrue(peerExile.success)
            assertTrue(sanctionSvc.revokeSanction(adminUuid, peerExile.data!!.sanctionId, "admin appeal").success)

            // C1-04: advanceLifecycle sweeps already ACTIVE events when campaign activation failed on the initial transition
            val breakers = OpsCircuitBreakerRegistry()
            breakers.preloadFromDatabase(handle)
            var activateAttempts = 0
            val scheduler = OpsEventSchedulerService(
                db = handle,
                circuitBreakers = breakers,
                campaignPort = object : prd.minecraft.suit.core.persistence.EventQuestCampaignPort {
                    override suspend fun activateEventCampaigns(eventId: UUID): Int {
                        activateAttempts++
                        if (activateAttempts == 1) throw RuntimeException("transient failure")
                        return 1
                    }
                    override suspend fun settleEventCampaigns(eventId: UUID) =
                        prd.minecraft.suit.core.persistence.CampaignSettlementSummary(eventId, 0, 0L, 0L)
                    override fun cancelEventCampaignsInConnection(conn: java.sql.Connection, eventId: UUID) = 0
                }
            )
            val t0 = java.time.Instant.now()
            val ev = scheduler.scheduleEvent(
                hostUuid = adminUuid,
                hostTier = EventHostTier.SYSTEM_ADMIN,
                title = "Retry Activation",
                description = "C1-04",
                escrowedCoins = 0L,
                startsAt = t0.minusSeconds(10),
                endsAt = t0.plusSeconds(300)
            )
            assertTrue(ev.success)
            val (act1, _) = scheduler.advanceLifecycle(t0)
            assertEquals(1, act1)
            assertEquals(1, activateAttempts)
            val (act2, _) = scheduler.advanceLifecycle(t0.plusSeconds(5))
            assertEquals(0, act2)
            assertEquals(2, activateAttempts, "Subsequent lifecycle sweep must retry ACTIVE event campaign activation")
        }
    }

    @Test
    fun `console sanction requires staff_owner to revoke and freshSnapshot rejects demoted admin even with stale cache`() = runBlocking {
        SuitAuthzEngine.registerCoreNamespaces()
        OpsModule.registerZanzibarNamespaces()
        SuitAuthzEngine.validateSchemasFailClosed()

        openOpsDb("suit_ops_fresh_auth").use { handle ->
            val ownerUuid = UUID.randomUUID()
            val adminUuid = UUID.randomUUID()
            val demotedAdminUuid = UUID.randomUUID()
            val targetUuid = UUID.randomUUID()

            handle.dbQuery {
                SuitAuthzEngine.writeTuplesInTx(
                    this,
                    listOf(
                        TupleMutation.Upsert(AuthzObject("server", "global"), "staff_owner", AuthzSubject.user(ownerUuid)),
                        TupleMutation.Upsert(AuthzObject("server", "global"), "staff_admin", AuthzSubject.user(adminUuid)),
                        TupleMutation.Upsert(AuthzObject("server", "global"), "staff_admin", AuthzSubject.user(demotedAdminUuid))
                    ),
                    null,
                    "fresh authz setup"
                )
            }
            SuitAuthzEngine.snapshotCache.refreshFromDatabase(handle)

            val sanctionSvc = OpsSanctionService(handle)
            val consoleMute = sanctionSvc.issueSanction(
                null,
                targetUuid,
                SanctionType.CHAT_MUTE,
                Duration.ofMinutes(30),
                "console mute",
                bypassAuthCheckForConsole = true
            )
            assertTrue(consoleMute.success, consoleMute.message)

            // staff_admin (rank 2) CANNOT revoke a console sanction (rank 3); staff_owner (rank 3) and console CAN.
            val adminRevokeDenied = sanctionSvc.revokeSanction(adminUuid, consoleMute.data!!.sanctionId, "admin override attempt")
            assertFalse(adminRevokeDenied.success, "staff_admin must NOT revoke console sanction (issuerRank = 3)")
            val ownerRevokeOk = sanctionSvc.revokeSanction(ownerUuid, consoleMute.data.sanctionId, "owner override")
            assertTrue(ownerRevokeOk.success, ownerRevokeOk.message)

            val consoleMute2 = sanctionSvc.issueSanction(
                null,
                targetUuid,
                SanctionType.CHAT_MUTE,
                Duration.ofMinutes(15),
                "console mute 2",
                bypassAuthCheckForConsole = true
            )
            assertTrue(consoleMute2.success)
            assertTrue(
                sanctionSvc.revokeSanction(null, consoleMute2.data!!.sanctionId, "console revoke", bypassAuthCheckForConsole = true).success
            )

            // Schedule an admin-cancelable event before demoting demotedAdminUuid
            val breakers = OpsCircuitBreakerRegistry()
            breakers.preloadFromDatabase(handle)
            val scheduler = OpsEventSchedulerService(db = handle, circuitBreakers = breakers)
            val t0 = Instant.now()
            val adminEvent = scheduler.scheduleEvent(
                hostUuid = adminUuid,
                hostTier = EventHostTier.SYSTEM_ADMIN,
                title = "Fresh Auth Check Event",
                description = "test",
                escrowedCoins = 0L,
                startsAt = t0.plusSeconds(300),
                endsAt = t0.plusSeconds(900)
            )
            assertTrue(adminEvent.success, adminEvent.message)

            // Demote demotedAdminUuid directly in DB WITHOUT refreshing in-memory SuitAuthzEngine.snapshotCache!
            handle.dbQuery {
                SuitAuthzEngine.writeTuplesInTx(
                    this,
                    listOf(TupleMutation.Delete(AuthzObject("server", "global"), "staff_admin", AuthzSubject.user(demotedAdminUuid))),
                    ownerUuid,
                    "demote without cache refresh"
                )
            }
            // Confirm in-memory cache is still stale on purpose
            assertTrue(SuitAuthzEngine.check(AuthzSubject.user(demotedAdminUuid), "server", "global", "staff_admin"))

            val caps = CapabilityRegistry()
            var auditorCalled = false
            caps.registerCapability<StaleDeliveryAuditor>(object : StaleDeliveryAuditor {
                override val domainName: String = "bazaar"
                override suspend fun findStaleDeliveries(handle: DatabaseHandle, staleThresholdMinutes: Long) = emptyList<StaleDeliveryEntry>()
                override suspend fun resolveStale(
                    handle: DatabaseHandle,
                    recordId: String,
                    action: StaleResolutionAction,
                    actorUuid: UUID?,
                    reason: String,
                    minAgeMinutes: Long
                ): StaleResolutionOutcome {
                    auditorCalled = true
                    return StaleResolutionOutcome(true, "ok")
                }
            })
            val staleSvc = OpsStaleRecoveryService(caps)
            val staleRes = staleSvc.resolveStaleDelivery(
                handle = handle,
                actorUuid = demotedAdminUuid,
                domain = "bazaar",
                recordId = "1",
                action = StaleResolutionAction.CONFIRM_DELIVERED,
                rawReason = "stale stale check",
                minAgeMinutes = 5L
            )
            assertFalse(staleRes.success, "OpsStaleRecoveryService must reject demoted admin via checkFresh")
            assertFalse(auditorCalled)

            // Re-establish stale cache for scheduleEvent check
            handle.dbQuery {
                SuitAuthzEngine.writeTuplesInTx(
                    this,
                    listOf(TupleMutation.Upsert(AuthzObject("server", "global"), "staff_admin", AuthzSubject.user(demotedAdminUuid))),
                    ownerUuid,
                    "re-grant"
                )
            }
            SuitAuthzEngine.snapshotCache.refreshFromDatabase(handle)
            handle.dbQuery {
                SuitAuthzEngine.writeTuplesInTx(
                    this,
                    listOf(TupleMutation.Delete(AuthzObject("server", "global"), "staff_admin", AuthzSubject.user(demotedAdminUuid))),
                    ownerUuid,
                    "demote again without cache refresh"
                )
            }
            val scheduleDenied = scheduler.scheduleEvent(
                hostUuid = demotedAdminUuid,
                hostTier = EventHostTier.SYSTEM_ADMIN,
                title = "Demoted Schedule Attempt",
                description = "must fail",
                escrowedCoins = 0L,
                startsAt = t0.plusSeconds(300),
                endsAt = t0.plusSeconds(900)
            )
            assertFalse(scheduleDenied.success, "OpsEventSchedulerService.scheduleEvent must reject demoted admin via freshSnapshot")

            // Same stale-cache setup for cancelEvent
            handle.dbQuery {
                SuitAuthzEngine.writeTuplesInTx(
                    this,
                    listOf(TupleMutation.Upsert(AuthzObject("server", "global"), "staff_admin", AuthzSubject.user(demotedAdminUuid))),
                    ownerUuid,
                    "re-grant 2"
                )
            }
            SuitAuthzEngine.snapshotCache.refreshFromDatabase(handle)
            handle.dbQuery {
                SuitAuthzEngine.writeTuplesInTx(
                    this,
                    listOf(TupleMutation.Delete(AuthzObject("server", "global"), "staff_admin", AuthzSubject.user(demotedAdminUuid))),
                    ownerUuid,
                    "demote 3 without cache refresh"
                )
            }
            val cancelDenied = scheduler.cancelEvent(demotedAdminUuid, adminEvent.data!!.eventId, "stale cancel attempt")
            assertFalse(cancelDenied.success, "OpsEventSchedulerService.cancelEvent must reject demoted admin via freshSnapshot")
        }
    }

    @Test
    fun `C1-08 ops V2 allows console null hostUuid and actorUuid for faucet and treasury events without phantom UUID(0,0)`() = runBlocking {
        SuitAuthzEngine.registerCoreNamespaces()
        OpsModule.registerZanzibarNamespaces()
        SuitAuthzEngine.validateSchemasFailClosed()

        openOpsDb("suit_ops_v2_console").use { handle ->
            val treasuryBal = AtomicLong(5_000L)
            val fakeTreasury = object : MothershipTreasuryPort {
                override suspend fun balance(): Long = treasuryBal.get()
                override suspend fun deposit(sourceTag: String, amount: Long, actorUuid: UUID?, referenceId: UUID?, reason: String): Long =
                    treasuryBal.addAndGet(amount)
                override fun depositInConnection(conn: Connection, sourceTag: String, amount: Long, actorUuid: UUID?, referenceId: UUID?, reason: String): Long =
                    treasuryBal.addAndGet(amount)
                override suspend fun escrowForEvent(amount: Long, actorUuid: UUID?, eventId: UUID, reason: String): Boolean =
                    escrowForEventInConnection(error("unused"), amount, actorUuid, eventId, reason)
                override fun escrowForEventInConnection(conn: Connection, amount: Long, actorUuid: UUID?, eventId: UUID, reason: String): Boolean {
                    assertEquals(null, actorUuid)
                    while (true) {
                        val cur = treasuryBal.get()
                        if (cur < amount) return false
                        if (treasuryBal.compareAndSet(cur, cur - amount)) return true
                    }
                }
                override suspend fun refundFromEvent(amount: Long, eventId: UUID, reason: String): Long =
                    treasuryBal.addAndGet(amount)
                override fun refundFromEventInConnection(conn: Connection, amount: Long, eventId: UUID, reason: String): Long =
                    treasuryBal.addAndGet(amount)
            }
            val noopCampaignPort = object : EventQuestCampaignPort {
                override suspend fun activateEventCampaigns(eventId: UUID): Int = 0
                override suspend fun settleEventCampaigns(eventId: UUID): CampaignSettlementSummary =
                    CampaignSettlementSummary(eventId, 0, 0L, 0L, 0L)
            }

            val scheduler = OpsEventSchedulerService(handle, treasuryPort = fakeTreasury, campaignPort = noopCampaignPort)
            val now = Instant.now()

            // KEY_FIGURE (PERSONAL_ESCROW) must reject null hostUuid even with console bypass
            val kfNullDenied = scheduler.scheduleEvent(
                hostUuid = null,
                hostTier = EventHostTier.KEY_FIGURE,
                title = "Invalid Null KeyFigure",
                description = "must fail",
                escrowedCoins = 100L,
                startsAt = now.plusSeconds(60),
                endsAt = now.plusSeconds(300),
                bypassAuthCheckForConsole = true
            )
            assertFalse(kfNullDenied.success)

            // Non-console null hostUuid must also fail
            assertFalse(
                scheduler.scheduleEvent(
                    hostUuid = null,
                    hostTier = EventHostTier.SYSTEM_ADMIN,
                    title = "Non-console null",
                    description = "must fail",
                    escrowedCoins = 100L,
                    startsAt = now.plusSeconds(60),
                    endsAt = now.plusSeconds(300),
                    bypassAuthCheckForConsole = false
                ).success
            )

            // Console SYSTEM_FAUCET event succeeds with hostUuid = null and writes actor_uuid = NULL to faucet ledger
            val faucetEv = scheduler.scheduleEvent(
                hostUuid = null,
                hostTier = EventHostTier.SYSTEM_ADMIN,
                title = "Console Faucet Rally",
                description = "console",
                escrowedCoins = 1_500L,
                startsAt = now.minusSeconds(120),
                endsAt = now.minusSeconds(10),
                bypassAuthCheckForConsole = true
            )
            assertTrue(faucetEv.success, faucetEv.message)
            assertEquals(null, faucetEv.data!!.hostUuid)

            // Console TREASURY_ESCROW event schedules & cancels cleanly with actorUuid = null
            val treasuryEv = scheduler.scheduleEvent(
                hostUuid = null,
                hostTier = EventHostTier.COUNCIL,
                title = "Console Treasury Event",
                description = "console treasury",
                escrowedCoins = 2_000L,
                startsAt = now.plusSeconds(120),
                endsAt = now.plusSeconds(600),
                bypassAuthCheckForConsole = true
            )
            assertTrue(treasuryEv.success, treasuryEv.message)
            assertEquals(3_000L, treasuryBal.get())

            val cancelRes = scheduler.cancelEvent(null, treasuryEv.data!!.eventId, "console cancel", bypassAuthCheckForConsole = true)
            assertTrue(cancelRes.success, cancelRes.message)
            assertEquals(2_000L, cancelRes.data)
            assertEquals(5_000L, treasuryBal.get())

            // Advance lifecycle settles console SYSTEM_FAUCET event cleanly
            val (_, concluded) = scheduler.advanceLifecycle(now)
            assertEquals(1, concluded)
            assertEquals("CONCLUDED" to 0L, readEventState(handle, faucetEv.data.eventId))

            val listed = scheduler.listEvents(10)
            assertTrue(listed.all { it.hostUuid == null })

            val (zeroUsers, faucetActorNullCount) = handle.readOnlyJdbc { conn ->
                val z = conn.prepareStatement("SELECT COUNT(*) FROM users WHERE uuid = ?").use { st ->
                    st.setObject(1, UUID(0L, 0L))
                    st.executeQuery().use { rs -> rs.next(); rs.getInt(1) }
                }
                val f = conn.prepareStatement("SELECT COUNT(*) FROM ops_system_faucet_ledger WHERE actor_uuid IS NULL AND event_id = ?").use { st ->
                    st.setObject(1, faucetEv.data.eventId)
                    st.executeQuery().use { rs -> rs.next(); rs.getInt(1) }
                }
                z to f
            }
            assertEquals(0, zeroUsers, "Console events must never insert phantom UUID(0,0) into users")
            assertEquals(1, faucetActorNullCount)
        }
    }

    @Test
    fun `INV-OPS-001 S6-03 concurrent ensureUsersCanonical, stacked issueSanction, and 6-way revokeSanction serialize without deadlocks`() = runBlocking {
        SuitAuthzEngine.registerCoreNamespaces()
        OpsModule.registerZanzibarNamespaces()
        SuitAuthzEngine.validateSchemasFailClosed()

        openOpsDb("suit_ops_conc").use { handle ->
            val modUuid = UUID.randomUUID()
            val judgeUuid = UUID.randomUUID()
            val targetUuid = UUID.randomUUID()

            // 1. 8-way opposite-order SuitEconomyApi.ensureUsersCanonical never deadlocks and matches PostgreSQL unsigned UUID order
            val lowMsbUuid = UUID.fromString("00000000-0000-4000-8000-000000000001")
            val highMsbUuid = UUID.fromString("ffffffff-ffff-4fff-8fff-ffffffffffff")
            val rawSet = listOf(highMsbUuid, modUuid, judgeUuid, targetUuid, lowMsbUuid)
            val reversedSet = rawSet.reversed()
            val expectedCanonical = rawSet.distinct().sortedWith(SuitEconomyApi::compareUuidsUnsigned)
            val userGate = java.util.concurrent.CountDownLatch(1)
            val ensuredOrders = (0 until 8).map { idx ->
                async(Dispatchers.IO) {
                    userGate.await()
                    val order = if (idx % 2 == 0) rawSet else reversedSet
                    handle.dbQuery {
                        SuitEconomyApi.ensureUsersCanonical(jdbcConnection(), order)
                    }
                }
            }
            userGate.countDown()
            val canonicalResults = ensuredOrders.awaitAll()
            assertTrue(canonicalResults.all { it == expectedCanonical })

            val pgOrdered = handle.readOnlyJdbc { conn ->
                val arr = conn.createArrayOf("uuid", rawSet.toTypedArray())
                try {
                    conn.prepareStatement("SELECT uuid FROM users WHERE uuid = ANY(?) ORDER BY uuid").use { st ->
                        st.setArray(1, arr)
                        st.executeQuery().use { rs ->
                            buildList {
                                while (rs.next()) add(rs.getObject("uuid", UUID::class.java))
                            }
                        }
                    }
                } finally {
                    arr.free()
                }
            }
            assertEquals(expectedCanonical, pgOrdered, "Unsigned canonical UUID order must match PostgreSQL ORDER BY uuid")

            handle.dbQuery {
                SuitAuthzEngine.writeTuplesInTx(
                    this,
                    listOf(
                        TupleMutation.Upsert(AuthzObject("server", "global"), "staff_moderator", AuthzSubject.user(modUuid)),
                        TupleMutation.Upsert(AuthzObject("mothership", "main"), "judiciary", AuthzSubject.user(judgeUuid))
                    ),
                    null,
                    "s6-03 race setup"
                )
            }
            SuitAuthzEngine.snapshotCache.refreshFromDatabase(handle)
            DynamicParameterRegistry.loadFromDatabase(handle)
            DynamicParameterRegistry.updateParameter(
                db = handle,
                paramKey = "mothership.governance.master_mode",
                newValue = "PER_SERVICE",
                reason = "s6-03",
                allowedTiers = null
            )
            DynamicParameterRegistry.updateParameter(
                db = handle,
                paramKey = "mothership.governance.mode.civic_sanctions",
                newValue = "COUNCIL",
                reason = "s6-03",
                allowedTiers = null
            )

            val svc = OpsSanctionService(handle)

            // 2. 2-way stacked concurrent issueSanction on the same targetUuid across independent tracks
            val issueGate = java.util.concurrent.CountDownLatch(1)
            val sysFuture = async(Dispatchers.IO) {
                issueGate.await()
                svc.issueSanction(modUuid, targetUuid, SanctionType.SYSTEM_BAN, Duration.ofMinutes(30), "concurrent system ban")
            }
            val civicFuture = async(Dispatchers.IO) {
                issueGate.await()
                svc.issueSanction(judgeUuid, targetUuid, SanctionType.MOTHERSHIP_EXILE, Duration.ofMinutes(30), "concurrent civic exile")
            }
            issueGate.countDown()
            val sysRes = sysFuture.await()
            val civicRes = civicFuture.await()
            assertTrue(sysRes.success, sysRes.message)
            assertTrue(civicRes.success, civicRes.message)

            // 3. 6-way concurrent revokeSanction on the same SYSTEM_BAN id -> exactly 1 succeeds, 5 fail cleanly
            val banId = sysRes.data!!.sanctionId
            val revokeGate = java.util.concurrent.CountDownLatch(1)
            val revokeOutcomes = (0 until 6).map { idx ->
                async(Dispatchers.IO) {
                    revokeGate.await()
                    svc.revokeSanction(modUuid, banId, "concurrent revoke #$idx")
                }
            }
            revokeGate.countDown()
            val revokes = revokeOutcomes.awaitAll()
            assertEquals(1, revokes.count { it.success }, "Exactly one concurrent revoke may flip ACTIVE -> REVOKED")
            assertEquals(5, revokes.count { !it.success })

            val (banStatus, exileStatus) = handle.readOnlyJdbc { conn ->
                fun statusOf(id: UUID): String = conn.prepareStatement("SELECT status FROM ops_sanctions WHERE sanction_id = ?").use { st ->
                    st.setObject(1, id)
                    st.executeQuery().use { rs ->
                        assertTrue(rs.next())
                        rs.getString("status")
                    }
                }
                statusOf(banId) to statusOf(civicRes.data!!.sanctionId)
            }
            assertEquals("REVOKED", banStatus)
            assertEquals("ACTIVE", exileStatus)
        }
    }
}
