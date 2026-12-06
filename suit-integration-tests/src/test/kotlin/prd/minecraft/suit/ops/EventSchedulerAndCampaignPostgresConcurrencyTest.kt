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
import prd.minecraft.suit.core.authz.AuthzObject
import prd.minecraft.suit.core.authz.AuthzSubject
import prd.minecraft.suit.core.authz.SuitAuthzEngine
import prd.minecraft.suit.core.authz.TupleMutation
import prd.minecraft.suit.mothership.MothershipModule
import prd.minecraft.suit.mothership.MothershipTreasuryService
import prd.minecraft.suit.newsquest.CampaignMode
import prd.minecraft.suit.newsquest.NewsQuestModule
import prd.minecraft.suit.newsquest.QuestCampaignService
import prd.minecraft.suit.social.SocialModule
import prd.minecraft.suit.vessel.VesselCoreModule
import prd.minecraft.suit.zone.ZoneProtectionModule
import java.time.Instant
import java.util.UUID

class EventSchedulerAndCampaignPostgresConcurrencyTest {

    @AfterEach
    fun tearDown() {
        OpsRuntime.resetForShutdown()
        SuitAuthzEngine.snapshotCache.clearForTest()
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
                val conn = connection.connection as java.sql.Connection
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

            val treasury = MothershipTreasuryService(handle)
            val campaigns = QuestCampaignService(handle)
            val scheduler = OpsEventSchedulerService(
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

            // 3. COMPETITIVE_RANKED rejects abusable KILL objective & refunds unfilled rank slot
            assertThrows(IllegalArgumentException::class.java) {
                runBlocking {
                    campaigns.createCampaignContract(
                        UUID.randomUUID(), admin, "Bad Ranked", CampaignMode.COMPETITIVE_RANKED,
                        "KILL", "minecraft:zombie", 10L, 1_000L, rankPayouts = listOf(600L, 400L)
                    )
                }
            }
            val rankedId = campaigns.createCampaignContract(
                UUID.randomUUID(), admin, "Top Supplier", CampaignMode.COMPETITIVE_RANKED,
                "DELIVERY", "minecraft:diamond", 10L, 1_000L, rankPayouts = listOf(600L, 300L, 100L)
            )
            campaigns.recordContribution(rankedId, p1, 50L)
            campaigns.recordContribution(rankedId, p2, 20L)
            val rankedSettle = campaigns.settleCampaign(rankedId)
            assertEquals(900L, rankedSettle.totalPaidCoins)
            assertEquals(100L, rankedSettle.refundCoins) // 3rd place unfilled -> refunded

            // 4. PHASED_CAMPAIGN unlocks stage 2 atomically when stage 1 completes
            val phasedEventId = UUID.randomUUID()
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

            // 5. SYSTEM_ADMIN faucet hard-cap check
            val overCap = scheduler.scheduleEvent(
                admin, EventHostTier.SYSTEM_ADMIN, "Over Cap", "desc",
                escrowedCoins = 4_000L, startsAt = now.plusSeconds(60), endsAt = now.plusSeconds(120)
            )
            assertFalse(overCap.success, "Must reject system faucet exceeding per-event cap")
        }
    }

    private suspend fun readBalance(handle: prd.minecraft.suit.database.DatabaseHandle, uuid: UUID): Long =
        handle.readOnlyJdbc { conn ->
            conn.prepareStatement("SELECT balance FROM users WHERE uuid = ?").use { st ->
                st.setObject(1, uuid)
                st.executeQuery().use { rs -> rs.next(); rs.getLong("balance") }
            }
        }
}
