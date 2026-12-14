package prd.minecraft.suit.ops

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import prd.minecraft.suit.IsolatedPostgresSchema
import prd.minecraft.suit.core.CoreModuleBootstrap
import prd.minecraft.suit.core.SuitCoreRuntime
import prd.minecraft.suit.core.authz.AuthzObject
import prd.minecraft.suit.core.authz.AuthzSubject
import prd.minecraft.suit.core.authz.SuitAuthzEngine
import prd.minecraft.suit.core.authz.TupleMutation
import prd.minecraft.suit.core.module.registerCapability
import prd.minecraft.suit.core.persistence.OpsCircuitBreakerGate
import prd.minecraft.suit.config.DynamicParameterRegistry
import prd.minecraft.suit.bazaar.BazaarService
import prd.minecraft.suit.bazaar.EconomyModule
import prd.minecraft.suit.mothership.MothershipModule
import prd.minecraft.suit.mothership.MothershipTreasuryService
import prd.minecraft.suit.newsquest.CampaignMode
import prd.minecraft.suit.newsquest.NewsQuestModule
import prd.minecraft.suit.newsquest.QuestCampaignService
import prd.minecraft.suit.newsquest.QuestContractService
import prd.minecraft.suit.newsquest.QuestIssuerType
import prd.minecraft.suit.newsquest.QuestObjectiveType
import prd.minecraft.suit.social.SocialModule
import prd.minecraft.suit.vessel.VesselCoreModule
import prd.minecraft.suit.zone.ZoneProtectionModule
import java.time.Instant
import java.util.UUID
import prd.minecraft.suit.bazaar.placeBuyOrder
import prd.minecraft.suit.bazaar.registerItem

class EventSchedulerAndCampaignPostgresConcurrencyTest {

    @AfterEach
    fun tearDown() {
        OpsRuntime.resetForShutdown()
        DynamicParameterRegistry.resetToDefaults()
        SuitAuthzEngine.snapshotCache.clear()
        SuitAuthzEngine.registry.clearForTest()
        SuitAuthzEngine.registerCoreNamespaces()
    }

    @Test
    fun `INV-EVT-001 3-tier funding guardrails, 3 campaign archetypes, 8-way concurrent contributions, and exact escrow conservation`() = runBlocking {
        SuitAuthzEngine.registerCoreNamespaces()
        OpsModule.registerZanzibarNamespaces()

        val specs = listOf(
            CoreModuleBootstrap.MIGRATION_SPEC,
            SocialModule.MIGRATION_SPEC,
            ZoneProtectionModule.MIGRATION_SPEC,
            VesselCoreModule.MIGRATION_SPEC,
            MothershipModule.MIGRATION_SPEC,
            NewsQuestModule.MIGRATION_SPEC,
            OpsModule.MIGRATION_SPEC
        )
        IsolatedPostgresSchema.openOrSkip("suit_evt_g3", specs).use { iso ->
            val handle = iso.handle
            val keyFig = UUID.randomUUID()
            val council = UUID.randomUUID()
            val admin = UUID.randomUUID()
            val p1 = UUID.randomUUID()
            val p2 = UUID.randomUUID()
            val p3 = UUID.randomUUID()

            handle.dbQuery {
                val conn = connection
                for ((u, bal) in listOf(keyFig to 1_000L, council to 0L, admin to 0L, p1 to 0L, p2 to 0L, p3 to 0L)) {
                    conn.prepareStatement("INSERT INTO users (uuid, username, balance) VALUES (?, ?, ?)").use { st ->
                        st.setObject(1, u)
                        st.setString(2, "U_${u.toString().take(6)}")
                        st.setLong(3, bal)
                        st.executeUpdate()
                    }
                }
                SuitAuthzEngine.writeTuplesInTx(
                    this,
                    listOf(
                        TupleMutation.Upsert(AuthzObject("server", "global"), "key_figure", AuthzSubject.user(keyFig)),
                        TupleMutation.Upsert(AuthzObject("mothership", "main"), "council_member", AuthzSubject.user(council)),
                        TupleMutation.Upsert(AuthzObject("server", "global"), "staff_admin", AuthzSubject.user(admin))
                    ),
                    null,
                    "g3 test roles"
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

            val treasury = MothershipTreasuryService(handle)
            lateinit var scheduler: OpsEventSchedulerService
            val campaigns = QuestCampaignService(handle) { scheduler }
            scheduler = OpsEventSchedulerService(
                db = handle,
                treasuryPort = treasury,
                campaignPort = campaigns,
                dailySystemFaucetCap = 5_000L,
                perEventSystemFaucetCap = 3_000L
            )

            val now = Instant.now()

            // 1. KEY_FIGURE: 100% personal escrow + exact cancel refund
            val kfEv = scheduler.scheduleEvent(
                keyFig, EventHostTier.KEY_FIGURE, "KeyFigure Mining Rally", "desc",
                escrowedCoins = 1_000L, startsAt = now.plusSeconds(60), endsAt = now.plusSeconds(3600)
            )
            assertTrue(kfEv.success, kfEv.message)
            assertEquals(0L, readBalance(handle, keyFig))
            val kfCancel = scheduler.cancelEvent(keyFig, kfEv.data!!.eventId, "postponed")
            assertTrue(kfCancel.success, kfCancel.message)
            assertEquals(1_000L, readBalance(handle, keyFig))

            // 2. COUNCIL: funded strictly from mothership_treasury
            val failCouncil = scheduler.scheduleEvent(
                council, EventHostTier.COUNCIL, "Empty Treasury Event", "desc",
                escrowedCoins = 500L, startsAt = now.plusSeconds(60), endsAt = now.plusSeconds(3600)
            )
            assertFalse(failCouncil.success, "Council event must fail when treasury has 0 balance")
            assertEquals(2_000L, treasury.deposit("BAZAAR_TAX", 2_000L, null, null, "tax sink"))

            val councilEv = scheduler.scheduleEvent(
                council, EventHostTier.COUNCIL, "Global Supply Drive", "desc",
                escrowedCoins = 1_000L, startsAt = now.minusSeconds(10), endsAt = now.plusSeconds(3600),
                campaignMode = "GLOBAL_COOP"
            )
            assertTrue(councilEv.success, councilEv.message)
            assertEquals(1_000L, treasury.balance())

            // GLOBAL_COOP with indivisible prize (1000 / 3 = 333 each -> 999 paid + 1 dust refunded to treasury)
            val coopId = campaigns.createCampaignContract(
                parentEventId = councilEv.data!!.eventId,
                issuerUuid = council,
                title = "Coop Alloy",
                campaignMode = CampaignMode.GLOBAL_COOP,
                objectiveType = "DELIVERY",
                objectiveTarget = "minecraft:iron_ingot",
                targetAmount = 24L,
                escrowedCoins = 1_000L
            )
            // Audit #3: Campaign allocation exceeding parent event budget must fail (no coin minting)
            assertThrows(IllegalArgumentException::class.java) {
                runBlocking {
                    campaigns.createCampaignContract(
                        parentEventId = councilEv.data!!.eventId,
                        issuerUuid = council,
                        title = "Over-Allocated Coop",
                        campaignMode = CampaignMode.GLOBAL_COOP,
                        objectiveType = "DELIVERY",
                        objectiveTarget = "minecraft:iron_ingot",
                        targetAmount = 10L,
                        escrowedCoins = 1L
                    )
                }
            }

            // 8-way concurrent contributions across 3 players (p1: 8, p2: 8, p3: 8)
            val contribJobs = listOf(p1, p1, p1, p2, p2, p2, p3, p3).mapIndexed { idx, uid ->
                async(Dispatchers.IO) {
                    val delta = if (idx == 7) 5L else if (idx == 6) 3L else if (idx % 3 == 2) 2L else 3L
                    campaigns.recordContribution(coopId, uid, delta)
                }
            }
            assertTrue(contribJobs.awaitAll().all { it.first })

            // Advance lifecycle past endsAt -> settles GLOBAL_COOP and refunds dust back to treasury!
            val (activated, concluded) = scheduler.advanceLifecycle(now.plusSeconds(7200))
            assertEquals(1, activated)
            assertEquals(1, concluded)
            val paidSum = readBalance(handle, p1) + readBalance(handle, p2) + readBalance(handle, p3)
            val treasuryAfter = treasury.balance()
            assertEquals(2_000L, paidSum + treasuryAfter, "Exact coin conservation: paid ($paidSum) + treasury ($treasuryAfter) == 2000")
            assertTrue(paidSum in 997L..1_000L)

            // Audit #3: GLOBAL_COOP with unmet target pays 0 and refunds 100% back to host
            val unmetEv = scheduler.scheduleEvent(
                keyFig, EventHostTier.KEY_FIGURE, "Unmet Coop Rally", "desc",
                escrowedCoins = 400L, startsAt = now.minusSeconds(20), endsAt = now.plusSeconds(60)
            )
            assertTrue(unmetEv.success, unmetEv.message)
            assertEquals(600L, readBalance(handle, keyFig))
            val unmetCoop = campaigns.createCampaignContract(
                parentEventId = unmetEv.data!!.eventId,
                issuerUuid = keyFig,
                title = "High Target Coop",
                campaignMode = CampaignMode.GLOBAL_COOP,
                objectiveType = "DELIVERY",
                objectiveTarget = "minecraft:gold_ingot",
                targetAmount = 100L,
                escrowedCoins = 400L
            )
            assertTrue(campaigns.recordContribution(unmetCoop, p1, 10L).first)
            val p1BeforeUnmet = readBalance(handle, p1)
            val (_, unmetConcluded) = scheduler.advanceLifecycle(now.plusSeconds(7200))
            assertEquals(1, unmetConcluded)
            assertEquals(p1BeforeUnmet, readBalance(handle, p1), "Unmet GLOBAL_COOP must not pay out")
            assertEquals(1_000L, readBalance(handle, keyFig), "Unmet GLOBAL_COOP must refund 100% to origin")

            // Audit #4: Crash-stuck SETTLING event recovers cleanly with zero double-refund
            val crashEv = scheduler.scheduleEvent(
                keyFig, EventHostTier.KEY_FIGURE, "Stuck Settling Recovery", "desc",
                escrowedCoins = 300L, startsAt = now.minusSeconds(30), endsAt = now.minusSeconds(10)
            )
            assertTrue(crashEv.success, crashEv.message)
            handle.dbQuery {
                val conn = connection
                conn.prepareStatement("UPDATE ops_scheduled_events SET status = 'SETTLING' WHERE event_id = ?").use { st ->
                    st.setObject(1, crashEv.data!!.eventId)
                    st.executeUpdate()
                }
            }
            val (_, recoveredCount) = scheduler.advanceLifecycle(now.plusSeconds(7200))
            assertEquals(1, recoveredCount)
            assertEquals(1_000L, readBalance(handle, keyFig), "Recovered SETTLING event must refund exact unspent principal")
            // Running advanceLifecycle again is a strict no-op (zero double refund)
            assertEquals(0, scheduler.advanceLifecycle(now.plusSeconds(7200)).second)
            assertEquals(1_000L, readBalance(handle, keyFig))

            // 3. COMPETITIVE_RANKED rejects abusable KILL objective & refunds unfilled rank slot
            val rankedParentEv = scheduler.scheduleEvent(
                admin, EventHostTier.SYSTEM_ADMIN, "Ranked Event", "desc",
                escrowedCoins = 1_000L, startsAt = now.minusSeconds(10), endsAt = now.plusSeconds(3600)
            )
            assertTrue(rankedParentEv.success, rankedParentEv.message)
            assertThrows(IllegalArgumentException::class.java) {
                runBlocking {
                    campaigns.createCampaignContract(
                        rankedParentEv.data!!.eventId, admin, "Bad Ranked", CampaignMode.COMPETITIVE_RANKED,
                        "KILL", "minecraft:zombie", 10L, 1_000L, rankPayouts = listOf(600L, 400L)
                    )
                }
            }
            val rankedId = campaigns.createCampaignContract(
                rankedParentEv.data!!.eventId, admin, "Top Supplier", CampaignMode.COMPETITIVE_RANKED,
                "DELIVERY", "minecraft:diamond", 10L, 1_000L, rankPayouts = listOf(600L, 300L, 100L)
            )
            campaigns.recordContribution(rankedId, p1, 50L)
            campaigns.recordContribution(rankedId, p2, 20L)
            val rankedSettle = campaigns.settleCampaign(rankedId)
            assertEquals(900L, rankedSettle.totalPaidCoins)
            assertEquals(100L, rankedSettle.refundCoins) // 3rd place unfilled -> refunded

            // 4. PHASED_CAMPAIGN unlocks stage 2 atomically when stage 1 completes
            val phasedParentEv = scheduler.scheduleEvent(
                admin, EventHostTier.SYSTEM_ADMIN, "Phased Event", "desc",
                escrowedCoins = 500L, startsAt = now.minusSeconds(10), endsAt = now.plusSeconds(3600)
            )
            assertTrue(phasedParentEv.success, phasedParentEv.message)
            val phasedEventId = phasedParentEv.data!!.eventId
            val stage1 = campaigns.createCampaignContract(
                phasedEventId, admin, "Phase 1", CampaignMode.PHASED_CAMPAIGN,
                "MINING", "minecraft:iron_ore", 10L, 200L, phaseIndex = 1
            )
            val stage2 = campaigns.createCampaignContract(
                phasedEventId, admin, "Phase 2", CampaignMode.PHASED_CAMPAIGN,
                "DELIVERY", "minecraft:iron_ingot", 10L, 300L, phaseIndex = 2
            )
            // Stage 2 is initially LOCKED_STAGE
            assertFalse(campaigns.recordContribution(stage2, p1, 1L).first)
            // Complete Stage 1 -> unlocks Stage 2 atomically
            assertTrue(campaigns.recordContribution(stage1, p1, 10L).first)
            assertTrue(campaigns.recordContribution(stage2, p1, 5L).first)

            // 5. SYSTEM_ADMIN faucet hard-cap check (per-event & concurrent daily cap serialization)
            val overCap = scheduler.scheduleEvent(
                admin, EventHostTier.SYSTEM_ADMIN, "Over Cap", "desc",
                escrowedCoins = 4_000L, startsAt = now.plusSeconds(60), endsAt = now.plusSeconds(120)
            )
            assertFalse(overCap.success, "Must reject system faucet exceeding per-event cap")

            // Audit #4: 6 concurrent faucet requests of 1,500 each when 3,500 remaining in daily cap -> at most 2 succeed!
            val faucetRace = (1..6).map { idx ->
                async(Dispatchers.IO) {
                    scheduler.scheduleEvent(
                        admin, EventHostTier.SYSTEM_ADMIN, "Faucet Race $idx", "desc",
                        escrowedCoins = 1_500L, startsAt = now.plusSeconds(60), endsAt = now.plusSeconds(120)
                    )
                }
            }.awaitAll()
            val succeededFaucet = faucetRace.count { it.success }
            assertEquals(2, succeededFaucet, "Concurrent daily faucet cap must serialize via pg_advisory_xact_lock (expected 2, got $succeededFaucet)")
        }
    }

    private suspend fun readBalance(handle: prd.minecraft.suit.database.DatabaseHandle, uuid: UUID): Long =
        handle.readOnlyJdbc { conn ->
            conn.prepareStatement("SELECT balance FROM users WHERE uuid = ?").use { st ->
                st.setObject(1, uuid)
                st.executeQuery().use { rs -> rs.next(); rs.getLong("balance") }
            }
        }

    @Test
    fun `Audit #5 runtime circuit breaker and trade_frozen enforcement blocks Bazaar and Quest publish`() = runBlocking {
        SuitAuthzEngine.registerCoreNamespaces()
        OpsModule.registerZanzibarNamespaces()
        val specs = listOf(
            CoreModuleBootstrap.MIGRATION_SPEC,
            EconomyModule.MIGRATION_SPEC,
            NewsQuestModule.MIGRATION_SPEC,
            OpsModule.MIGRATION_SPEC
        )
        IsolatedPostgresSchema.openOrSkip("suit_ops_enforce", specs).use { iso ->
            val handle = iso.handle
            val player = UUID.randomUUID()
            handle.dbQuery {
                val conn = connection
                conn.prepareStatement("INSERT INTO users (uuid, username, balance) VALUES (?, 'Trader', 10000)").use { st ->
                    st.setObject(1, player)
                    st.executeUpdate()
                }
            }
            SuitCoreRuntime.capabilities.registerCapability<OpsCircuitBreakerGate>(OpsRuntime.circuitBreakers)
            OpsRuntime.circuitBreakers.preloadFromDatabase(handle)

            val bazaar = BazaarService(handle)
            bazaar.registerItem("minecraft:iron_ingot", "Iron Ingot")
            val quests = QuestContractService(handle)

            // 1. Tripping BAZAAR_TRADING blocks placeBuyOrder
            assertTrue(OpsRuntime.circuitBreakers.setGate(handle, null, OpsCircuitBreakerGate.GATE_BAZAAR_TRADING, true, "audit halt", bypassAuthCheckForConsole = true).success)
            assertThrows(IllegalStateException::class.java) {
                runBlocking { bazaar.placeBuyOrder(player, "minecraft:iron_ingot", 1, 10L) }
            }
            assertTrue(OpsRuntime.circuitBreakers.setGate(handle, null, OpsCircuitBreakerGate.GATE_BAZAAR_TRADING, false, "resume", bypassAuthCheckForConsole = true).success)

            // 2. Issuing TRADE_FREEZE blocks placeBuyOrder via server:global#trade_frozen
            val sanc = OpsSanctionService(handle).issueSanction(null, player, SanctionType.TRADE_FREEZE, java.time.Duration.ofHours(1), "wash trade", bypassAuthCheckForConsole = true)
            assertTrue(sanc.success, sanc.message)
            assertThrows(IllegalStateException::class.java) {
                runBlocking { bazaar.placeBuyOrder(player, "minecraft:iron_ingot", 1, 10L) }
            }

            // 3. Tripping QUEST_PUBLISH blocks publishEscrowedContract
            assertTrue(OpsRuntime.circuitBreakers.setGate(handle, null, OpsCircuitBreakerGate.GATE_QUEST_PUBLISH, true, "quest halt", bypassAuthCheckForConsole = true).success)
            val qRes = quests.publishEscrowedContract(
                QuestIssuerType.PLAYER, player, "Blocked Quest", QuestObjectiveType.MINING,
                "minecraft:iron_ore", 10L, 100L
            )
            assertFalse(qRes.success)
        }
    }

    @Test
    fun `cancelEvent atomically cancels linked quest campaigns and serializes against concurrent createCampaignContract`() = runBlocking {
        SuitAuthzEngine.registerCoreNamespaces()
        OpsModule.registerZanzibarNamespaces()
        val specs = listOf(
            CoreModuleBootstrap.MIGRATION_SPEC,
            SocialModule.MIGRATION_SPEC,
            ZoneProtectionModule.MIGRATION_SPEC,
            VesselCoreModule.MIGRATION_SPEC,
            MothershipModule.MIGRATION_SPEC,
            NewsQuestModule.MIGRATION_SPEC,
            OpsModule.MIGRATION_SPEC
        )
        IsolatedPostgresSchema.openOrSkip("suit_evt_cancel", specs).use { iso ->
            val handle = iso.handle
            val host = UUID.randomUUID()
            handle.dbQuery {
                val conn = connection
                conn.prepareStatement("INSERT INTO users (uuid, username, balance) VALUES (?, 'EventHost', 5000)").use { st ->
                    st.setObject(1, host)
                    st.executeUpdate()
                }
                SuitAuthzEngine.writeTuplesInTx(
                    this,
                    listOf(TupleMutation.Upsert(AuthzObject("server", "global"), "key_figure", AuthzSubject.user(host))),
                    null,
                    "cancel event test"
                )
            }
            SuitAuthzEngine.snapshotCache.refreshFromDatabase(handle)

            val treasury = MothershipTreasuryService(handle)
            lateinit var scheduler: OpsEventSchedulerService
            val campaigns = QuestCampaignService(handle) { scheduler }
            scheduler = OpsEventSchedulerService(
                db = handle,
                treasuryPort = treasury,
                campaignPort = campaigns,
                dailySystemFaucetCap = 10_000L,
                perEventSystemFaucetCap = 5_000L
            )

            val now = Instant.now()
            val ev1 = scheduler.scheduleEvent(
                host, EventHostTier.KEY_FIGURE, "Cancel Sync Event", "desc",
                escrowedCoins = 1_000L, startsAt = now.plusSeconds(120), endsAt = now.plusSeconds(360)
            ).data!!.eventId
            val openId = campaigns.createCampaignContract(
                ev1, host, "Phase 1", CampaignMode.PHASED_CAMPAIGN, "DELIVERY", "minecraft:iron_ingot", 10L, 300L, phaseIndex = 1
            )
            val lockedId = campaigns.createCampaignContract(
                ev1, host, "Phase 2", CampaignMode.PHASED_CAMPAIGN, "DELIVERY", "minecraft:iron_ingot", 10L, 300L, phaseIndex = 2
            )

            val cancelRes = scheduler.cancelEvent(host, ev1, "cancelled before start")
            assertTrue(cancelRes.success, cancelRes.message)
            assertEquals(1_000L, cancelRes.data)
            assertEquals(5_000L, readBalance(handle, host))

            // Linked OPEN and LOCKED_STAGE campaigns must both be CANCELLED with 0 remaining escrow
            handle.readOnlyJdbc { conn ->
                conn.prepareStatement(
                    "SELECT status, remaining_escrow_coins FROM quest_contracts WHERE contract_id IN (?, ?)"
                ).use { st ->
                    st.setObject(1, openId)
                    st.setObject(2, lockedId)
                    st.executeQuery().use { rs ->
                        var count = 0
                        while (rs.next()) {
                            count++
                            assertEquals("CANCELLED", rs.getString("status"))
                            assertEquals(0L, rs.getLong("remaining_escrow_coins"))
                        }
                        assertEquals(2, count)
                    }
                }
            }

            // Subsequent createCampaignContract throws and settleEventCampaigns pays 0
            assertThrows(IllegalStateException::class.java) {
                runBlocking {
                    campaigns.createCampaignContract(
                        ev1, host, "Too Late", CampaignMode.GLOBAL_COOP, "MINING", "minecraft:stone", 5L, 100L
                    )
                }
            }
            val settled = campaigns.settleEventCampaigns(ev1)
            assertEquals(0L, settled.totalPaidCoins)
            assertEquals(0L, settled.totalRefundCoins)

            // Concurrent race between cancelEvent and createCampaignContract leaves zero non-cancelled campaigns
            val ev2 = scheduler.scheduleEvent(
                host, EventHostTier.KEY_FIGURE, "Cancel Race Event", "desc",
                escrowedCoins = 1_000L, startsAt = now.plusSeconds(120), endsAt = now.plusSeconds(360)
            ).data!!.eventId
            val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
            val cJob = async(Dispatchers.IO) {
                gate.await()
                scheduler.cancelEvent(host, ev2, "race cancel")
            }
            val createJob = async(Dispatchers.IO) {
                gate.await()
                runCatching {
                    campaigns.createCampaignContract(
                        ev2, host, "Racing Contract", CampaignMode.GLOBAL_COOP, "MINING", "minecraft:stone", 5L, 400L
                    )
                }
            }
            gate.complete(Unit)
            assertTrue(cJob.await().success)
            createJob.await()

            val activeCount = handle.readOnlyJdbc { conn ->
                conn.prepareStatement(
                    "SELECT COUNT(*) FROM quest_contracts WHERE parent_event_id = ? AND status NOT IN ('CANCELLED', 'EXPIRED')"
                ).use { st ->
                    st.setObject(1, ev2)
                    st.executeQuery().use { rs -> rs.next(); rs.getInt(1) }
                }
            }
            assertEquals(0, activeCount)

            // SETTLING event is inactive for new campaign creation
            val settlingEv = scheduler.scheduleEvent(
                host, EventHostTier.KEY_FIGURE, "Settling Check Event", "desc",
                escrowedCoins = 500L, startsAt = now.minusSeconds(60), endsAt = now.plusSeconds(360)
            ).data!!.eventId
            handle.dbQuery {
                connection.prepareStatement(
                    "UPDATE ops_scheduled_events SET status = 'SETTLING' WHERE event_id = ?"
                ).use { st ->
                    st.setObject(1, settlingEv)
                    st.executeUpdate()
                }
            }
            val activeForCampaign = handle.readOnlyJdbc { conn ->
                OpsEventSchedulerService.isEventActiveForCampaignInTx(conn, settlingEv)
            }
            assertFalse(activeForCampaign, "SETTLING event must reject late campaign attachments")

            // INDIVIDUAL quest contract fails closed in recordContribution & settleCampaign without mutating status or escrow
            val contractSvc = QuestContractService(handle)
            val soloRes = contractSvc.publishEscrowedContract(
                issuerType = QuestIssuerType.PLAYER,
                issuerUuid = host,
                title = "Solo Stone Contract",
                objectiveType = QuestObjectiveType.MINING,
                objectiveTarget = "minecraft:stone",
                targetAmount = 10L,
                rewardCoins = 500L
            )
            assertTrue(soloRes.success, soloRes.message)
            val soloId = soloRes.data!!.contractId

            val contribRes = campaigns.recordContribution(soloId, host, 5L)
            assertFalse(contribRes.first, "INDIVIDUAL contract must reject recordContribution")
            assertThrows(IllegalArgumentException::class.java) {
                runBlocking { campaigns.settleCampaign(soloId) }
            }
            val (soloStatus, soloRemaining) = handle.readOnlyJdbc { conn ->
                conn.prepareStatement(
                    "SELECT status, remaining_escrow_coins FROM quest_contracts WHERE contract_id = ?"
                ).use { st ->
                    st.setObject(1, soloId)
                    st.executeQuery().use { rs -> rs.next(); rs.getString(1) to rs.getLong(2) }
                }
            }
            assertEquals("OPEN", soloStatus)
            assertEquals(500L, soloRemaining)
        }
    }
}
