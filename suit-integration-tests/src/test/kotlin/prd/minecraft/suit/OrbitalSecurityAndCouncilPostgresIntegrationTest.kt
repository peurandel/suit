package prd.minecraft.suit

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import prd.minecraft.suit.config.DynamicParameterRegistry
import prd.minecraft.suit.config.ParameterAccessTier
import prd.minecraft.suit.core.CoreModuleBootstrap
import prd.minecraft.suit.core.SuitCoreRuntime
import prd.minecraft.suit.core.event.CataclysmEligibilityReachedEvent
import prd.minecraft.suit.core.event.CouncilProposalAwaitingOpsReviewEvent
import prd.minecraft.suit.core.event.MothershipOrbitedPlanetChangedEvent
import prd.minecraft.suit.core.event.SuitEventBus
import prd.minecraft.suit.core.module.CapabilityRegistry
import prd.minecraft.suit.core.module.ResearchGate
import prd.minecraft.suit.core.module.registerCapability
import prd.minecraft.suit.core.persistence.CouncilDecreeExecutionPort
import prd.minecraft.suit.core.persistence.GuildLiabilityMember
import prd.minecraft.suit.core.persistence.GuildLiabilityRoster
import prd.minecraft.suit.core.persistence.GuildMembershipHistoryPort
import prd.minecraft.suit.core.persistence.MothershipTreasuryPort
import prd.minecraft.suit.database.DatabaseConfig
import prd.minecraft.suit.database.DatabaseHandle
import prd.minecraft.suit.database.UserRepository
import prd.minecraft.suit.database.jdbcConnection
import prd.minecraft.suit.mothership.CouncilProposalStatus
import prd.minecraft.suit.mothership.CouncilProposalType
import prd.minecraft.suit.mothership.CouncilVoteChoice
import prd.minecraft.suit.mothership.MothershipModule
import prd.minecraft.suit.mothership.MothershipService
import prd.minecraft.suit.mothership.MothershipTreasuryService
import prd.minecraft.suit.planets.CataclysmService
import prd.minecraft.suit.planets.CataclysmStatus
import prd.minecraft.suit.planets.EnlistmentStatus
import prd.minecraft.suit.planets.PlanetRegistryService
import prd.minecraft.suit.planets.PlanetResourceTier
import prd.minecraft.suit.planets.PlanetSecuritySnapshotCache
import prd.minecraft.suit.planets.PlanetarySecurityEvaluator
import prd.minecraft.suit.planets.PlanetsCouncilDecreeAdapter
import prd.minecraft.suit.planets.PlanetsModule
import prd.minecraft.suit.planets.SecurityStandingService
import prd.minecraft.suit.social.GuildPermission
import prd.minecraft.suit.social.SocialModule
import prd.minecraft.suit.social.SocialService
import prd.minecraft.suit.social.SocialSnapshotCache
import prd.minecraft.suit.vessel.VesselClass
import prd.minecraft.suit.vessel.VesselCoreModule
import prd.minecraft.suit.vessel.VesselOwnerType
import prd.minecraft.suit.vessel.VesselService
import prd.minecraft.suit.zone.ZoneProtectionModule
import java.sql.DriverManager
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Mandatory PostgreSQL concurrency & invariant verification for `ADR-024` (`INV-MSH-002`, `INV-SEC-001 ~ 004`).
 * Strictly runs against isolated schemas on `SUIT_TEST_DB_*` only (never `SUIT_DB_*`).
 */
class OrbitalSecurityAndCouncilPostgresIntegrationTest {

    private val schemasToDrop = mutableListOf<String>()

    private fun testDbBaseConfig(): DatabaseConfig? =
        DatabaseConfig.fromTestEnv()?.copy(maxPoolSize = 12)

    private fun openIsolatedHandle(prefix: String): DatabaseHandle {
        val base = testDbBaseConfig()
        assumeTrue(base != null, "SUIT_TEST_DB_* must be set for PostgreSQL integration verification")
        val schema = "${prefix}_${UUID.randomUUID().toString().replace("-", "").take(12)}"
        schemasToDrop.add(schema)
        val specs = listOf(
            CoreModuleBootstrap.MIGRATION_SPEC,
            SocialModule.MIGRATION_SPEC,
            ZoneProtectionModule.MIGRATION_SPEC,
            VesselCoreModule.MIGRATION_SPEC,
            MothershipModule.MIGRATION_SPEC,
            PlanetsModule.MIGRATION_SPEC
        )
        return DatabaseHandle.connect(base!!.copy(schema = schema), runMigrations = true, migrationSpecs = specs)
    }

    @AfterEach
    fun tearDown() {
        DynamicParameterRegistry.resetToDefaults()
        val cfg = testDbBaseConfig() ?: return
        if (schemasToDrop.isEmpty()) return
        DriverManager.getConnection(cfg.jdbcUrl, cfg.username, cfg.password).use { conn ->
            conn.createStatement().use { st ->
                for (schema in schemasToDrop) {
                    st.execute("DROP SCHEMA IF EXISTS \"$schema\" CASCADE")
                }
            }
        }
        schemasToDrop.clear()
    }

    @Test
    fun `INV-MSH-002 and INV-SEC-001 Council MOVE_MOTHERSHIP auto-enacts once under concurrency and AMEND_SECURITY_LAW waits for ops review`() = runBlocking {
        openIsolatedHandle("suit_adr024_msh").use { handle ->
            DynamicParameterRegistry.loadFromDatabase(handle)
            val caps = CapabilityRegistry()
            val eventBus = SuitEventBus { SuitCoreRuntime.ioScope }
            val cache = PlanetSecuritySnapshotCache()
            val reviewEvents = CopyOnWriteArrayList<CouncilProposalAwaitingOpsReviewEvent>()
            val movedEvents = CopyOnWriteArrayList<MothershipOrbitedPlanetChangedEvent>()
            eventBus.subscribeAsync<CouncilProposalAwaitingOpsReviewEvent> { reviewEvents.add(it) }
            eventBus.subscribeAsync<MothershipOrbitedPlanetChangedEvent> { movedEvents.add(it) }

            caps.registerCapability<MothershipTreasuryPort>(MothershipTreasuryService(handle))
            caps.registerCapability<CouncilDecreeExecutionPort>(PlanetsCouncilDecreeAdapter({ handle }, cache))

            val users = UserRepository(handle)
            val proposer = UUID.randomUUID()
            val admin = UUID.randomUUID()
            users.upsertOnJoin(proposer, "CouncilProposer")
            users.upsertOnJoin(admin, "StaffAdmin")

            val planets = PlanetRegistryService(handle, cache)
            planets.registerPlanet("alpha", "suit:alpha", "Alpha Prime", PlanetResourceTier.LOW_TIER, baseSecurityMilli = 600)
            planets.registerPlanet("beta", "suit:beta", "Beta Frontier", PlanetResourceTier.MID_TIER, baseSecurityMilli = 200)

            val vessels = VesselService(handle)
            val mothershipVessel = vessels.registerVessel(
                vesselClass = VesselClass.MOTHERSHIP,
                ownerType = VesselOwnerType.PUBLIC,
                ownerId = proposer,
                displayName = "USS Suit",
                hullTier = 10,
                maxFuel = 100_000L,
                initialFuel = 10_000L
            ).data!!

            val msh = MothershipService(handle, vessels, caps, eventBus)
            assertTrue(msh.bindMothershipVessel(mothershipVessel.vesselUuid, "alpha", "suit:alpha").success)

            // 1. Concurrent finalize/enact on MOVE_MOTHERSHIP -> must warp EXACTLY ONCE!
            val closesAt = Instant.now().plusSeconds(60)
            val moveProp = msh.createTypedProposal(
                proposerUuid = proposer,
                proposalType = CouncilProposalType.MOVE_MOTHERSHIP,
                title = "Move Mothership to Beta",
                description = "Relocate orbit to Beta Frontier",
                quorumVotes = 1,
                closesAt = closesAt,
                payloadJson = """{"planetKey":"beta"}"""
            ).data!!
            assertTrue(msh.castVote(moveProp.proposalId, proposer, CouncilVoteChoice.YES, closesAt.minusSeconds(10)).success)

            val afterClose = closesAt.plusSeconds(5)
            val results = coroutineScope {
                (1..8).map {
                    async { msh.finalizeProposal(moveProp.proposalId, nowOverride = afterClose, executorUuid = proposer) }
                }.awaitAll()
            }
            assertTrue(results.all { it.success })

            val finalMove = msh.findProposal(moveProp.proposalId)!!
            assertEquals(CouncilProposalStatus.ENACTED, finalMove.status)
            val updatedVessel = vessels.getVessel(mothershipVessel.vesselUuid)!!
            // Cross-dimension warp costs exactly 500 fuel ONCE (10_000 - 500 = 9_500)
            assertEquals(9_500L, updatedVessel.fuel)
            assertEquals("suit:beta", updatedVessel.coordinates.dimensionId)

            val state = msh.getMothershipState()
            assertEquals("beta", state.orbitedPlanetKey)
            assertEquals("suit:beta", state.orbitedDimensionId)

            // Beta auto-elevated to 1.0, Alpha reverted to base 0.6
            cache.refreshFromDatabase(handle)
            val eval = PlanetarySecurityEvaluator(cache)
            assertEquals(1_000, eval.resolveSecurityAt("suit:beta", 0.0, 64.0, 0.0).effectiveSecurityMilli)
            assertEquals(600, eval.resolveSecurityAt("suit:alpha", 0.0, 64.0, 0.0).effectiveSecurityMilli)

            // 2. Council SET_PLANET_SECURITY auto-enacts within bounds
            val secProp = msh.createTypedProposal(
                proposerUuid = proposer,
                proposalType = CouncilProposalType.SET_PLANET_SECURITY,
                title = "Adjust Alpha Security to 0.8",
                description = "Raise Alpha security",
                quorumVotes = 1,
                closesAt = closesAt,
                payloadJson = """{"planetKey":"alpha","baseSecurityMilli":800}"""
            ).data!!
            assertTrue(msh.castVote(secProp.proposalId, proposer, CouncilVoteChoice.YES, closesAt.minusSeconds(5)).success)
            val secFinal = msh.finalizeProposal(secProp.proposalId, nowOverride = afterClose, executorUuid = proposer)
            assertTrue(secFinal.success)
            assertEquals(CouncilProposalStatus.ENACTED, secFinal.data!!.status)
            assertEquals(800, eval.resolveSecurityAt("suit:alpha", 0.0, 64.0, 0.0).effectiveSecurityMilli)

            // 3. AMEND_SECURITY_LAW MUST NOT auto-apply; must wait in AWAITING_OPS_REVIEW & block council_member bypass
            val lawProp = msh.createTypedProposal(
                proposerUuid = proposer,
                proposalType = CouncilProposalType.AMEND_SECURITY_LAW,
                title = "Lower High-Sec threshold to 0.6",
                description = "Amend high_sec_min_milli",
                quorumVotes = 1,
                closesAt = closesAt,
                payloadJson = """{"parameters":{"planets.law.high_sec_min_milli":"600"}}"""
            ).data!!
            assertTrue(msh.castVote(lawProp.proposalId, proposer, CouncilVoteChoice.YES, closesAt.minusSeconds(5)).success)
            val lawFinal = msh.finalizeProposal(lawProp.proposalId, nowOverride = afterClose, executorUuid = proposer)
            assertTrue(lawFinal.success)
            assertEquals(CouncilProposalStatus.AWAITING_OPS_REVIEW, lawFinal.data!!.status)
            // Parameter MUST remain unchanged (still 500) before operator manual review!
            assertEquals(500, DynamicParameterRegistry.loadFromDatabase(handle).intOr("planets.law.high_sec_min_milli", -1))

            // Council member direct bypass via ParameterAccessTier.COUNCIL is blocked (DEV_DEBUG tier)
            assertThrows(IllegalArgumentException::class.java) {
                runBlocking {
                    DynamicParameterRegistry.updateParameter(
                        db = handle,
                        paramKey = "planets.law.high_sec_min_milli",
                        newValue = "600",
                        actorUuid = proposer,
                        reason = "unauthorized bypass",
                        allowedTiers = setOf(ParameterAccessTier.COUNCIL)
                    )
                }
            }

            // Operator reviews pending queue and approves with edited value 650
            val pending = msh.listPendingOpsReviews()
            assertEquals(1, pending.size)
            assertEquals(lawProp.proposalId, pending.first().proposalId)

            val (approved, _) = msh.approveReviewedProposal(
                proposalId = lawProp.proposalId,
                reviewerUuid = admin,
                overridePayloadJson = """{"parameters":{"planets.law.high_sec_min_milli":"650"}}""",
                reason = "Ops reviewed and tuned to 0.65"
            )
            assertTrue(approved)
            assertEquals(650, DynamicParameterRegistry.snapshot().intOr("planets.law.high_sec_min_milli", -1))
            assertEquals(CouncilProposalStatus.ENACTED, msh.findProposal(lawProp.proposalId)!!.status)
        }
    }

    @Test
    fun `INV-MSH-002 and INV-CNC-002 symmetric AMNESTY_DEAL enactments lock payload targets first and roll back failed decrees`() = runBlocking {
        openIsolatedHandle("suit_adr024_amn").use { handle ->
            DynamicParameterRegistry.loadFromDatabase(handle)
            val caps = CapabilityRegistry()
            val cache = PlanetSecuritySnapshotCache()
            caps.registerCapability<MothershipTreasuryPort>(MothershipTreasuryService(handle))
            caps.registerCapability<CouncilDecreeExecutionPort>(PlanetsCouncilDecreeAdapter({ handle }, cache))
            val standing = SecurityStandingService(handle, cache, caps)

            val users = UserRepository(handle)
            val hostile = UUID.randomUUID()
            val neutral = UUID.randomUUID()
            users.upsertOnJoin(hostile, "HostileTarget")
            users.upsertOnJoin(neutral, "NeutralTarget")
            assertTrue(standing.adminSetStanding(neutral, hostile, -15_000, "test setup").success)
            assertEquals(null, standing.getStanding(neutral))

            val msh = MothershipService(handle, VesselService(handle), caps, SuitEventBus { SuitCoreRuntime.ioScope })
            val closesAt = Instant.now().plusSeconds(60)
            fun amnestyPayload(target: UUID) =
                """{"targetUserUuid":"$target","indemnityCoins":1000,"probationHours":24}"""
            // Same shape as `/hub council propose amnesty`: target lives only in payloadJson (target_user_uuid = NULL).
            val validProp = msh.createTypedProposal(
                proposerUuid = neutral,
                proposalType = CouncilProposalType.AMNESTY_DEAL,
                title = "Amnesty for hostile",
                description = "valid plenary amnesty",
                quorumVotes = 1,
                closesAt = closesAt,
                payloadJson = amnestyPayload(hostile)
            ).data!!
            val invalidProp = msh.createTypedProposal(
                proposerUuid = hostile,
                proposalType = CouncilProposalType.AMNESTY_DEAL,
                title = "Amnesty for neutral",
                description = "target is not mothership-hostile",
                quorumVotes = 1,
                closesAt = closesAt,
                payloadJson = amnestyPayload(neutral)
            ).data!!
            assertEquals(null, validProp.targetUserUuid)
            assertTrue(msh.castVote(validProp.proposalId, neutral, CouncilVoteChoice.YES, closesAt.minusSeconds(10)).success)
            assertTrue(msh.castVote(invalidProp.proposalId, hostile, CouncilVoteChoice.YES, closesAt.minusSeconds(10)).success)

            // Symmetric A->B / B->A enactments race on users rows; neither may deadlock (40P01) or throw.
            val afterClose = closesAt.plusSeconds(5)
            coroutineScope {
                (1..6).flatMap {
                    listOf(
                        async { msh.finalizeProposal(validProp.proposalId, nowOverride = afterClose, executorUuid = neutral) },
                        async { msh.finalizeProposal(invalidProp.proposalId, nowOverride = afterClose, executorUuid = hostile) }
                    )
                }.awaitAll()
            }

            assertEquals(CouncilProposalStatus.ENACTED, msh.findProposal(validProp.proposalId)!!.status)
            assertEquals(CouncilProposalStatus.PASSED, msh.findProposal(invalidProp.proposalId)!!.status)
            val dealsByUser = handle.dbQuery {
                jdbcConnection().prepareStatement(
                    "SELECT user_uuid, COUNT(*) FROM security_amnesty_deals WHERE deal_track = 'COUNCIL_PLENARY' GROUP BY user_uuid"
                ).use { st ->
                    st.executeQuery().use { rs ->
                        buildMap { while (rs.next()) put(rs.getObject(1, UUID::class.java), rs.getLong(2)) }
                    }
                }
            }
            assertEquals(mapOf(hostile to 1L), dealsByUser)
            // Failed decree must not leave the standing row it created for the neutral target.
            assertEquals(null, standing.getStanding(neutral))
        }
    }

    @Test
    fun `INV-SEC-002 and INV-SEC-003 enforce standing floor, concurrent fine conservation, outlaw anti-farming, enlistment desertion, and amnesty tracks`() = runBlocking {
        openIsolatedHandle("suit_adr024_sec").use { handle ->
            DynamicParameterRegistry.loadFromDatabase(handle)
            val caps = CapabilityRegistry()
            val treasury = MothershipTreasuryService(handle)
            caps.registerCapability<MothershipTreasuryPort>(treasury)
            val cache = PlanetSecuritySnapshotCache()
            val standing = SecurityStandingService(handle, cache, caps)

            val users = UserRepository(handle)
            val criminal = UUID.randomUUID()
            val hunter = UUID.randomUUID()
            val victim = UUID.randomUUID()
            users.upsertOnJoin(criminal, "Criminal")
            users.upsertOnJoin(hunter, "Hunter")
            users.upsertOnJoin(victim, "Victim")
            handle.dbQuery {
                val c = jdbcConnection()
                c.prepareStatement("UPDATE users SET balance = 10000000 WHERE uuid = ?").use {
                    it.setObject(1, criminal)
                    it.executeUpdate()
                }
            }

            // 1. Ordinary PvP crimes clamp strictly at -10.0 (-10000), never below
            repeat(25) {
                standing.recordIllegalPvpCrime(criminal, "LOW_SEC_PVP", "gank #$it")
            }
            assertEquals(-10_000, standing.getStanding(criminal)!!.standingMilli)

            // 2. Concurrent Track 1 fine recovery with same idempotencyKey -> debits & credits treasury EXACTLY ONCE
            val idemKey = UUID.randomUUID()
            val now = Instant.now()
            val fineResults = coroutineScope {
                (1..6).map {
                    async { standing.payFineRecovery(criminal, requestedRecoverMilli = 500, idempotencyKey = idemKey, nowOverride = now) }
                }.awaitAll()
            }
            assertTrue(fineResults.all { it.success })
            val paid = fineResults.first().data!!.coinsPaid
            assertEquals(paid, treasury.balance())
            assertEquals(10_000_000L - paid, users.findByUuid(criminal)!!.balance)
            assertEquals(-9_500, standing.getStanding(criminal)!!.standingMilli)

            // 3. Track 2 outlaw kill anti-farming (low gear rejected; valid kill credited once; repeat kill blocked)
            standing.adminSetStanding(hunter, hunter, -2_000, "test setup")
            val lowGear = standing.recordOutlawKillRecovery(hunter, criminal, victimGearValueEstimate = 100L, nowOverride = now)
            assertFalse(lowGear.success)
            val validKill = standing.recordOutlawKillRecovery(hunter, criminal, victimGearValueEstimate = 50_000L, nowOverride = now)
            assertTrue(validKill.success)
            assertEquals(-1_750, validKill.data!!.standingMilli)
            val repeatKill = standing.recordOutlawKillRecovery(hunter, criminal, victimGearValueEstimate = 50_000L, nowOverride = now.plusSeconds(60))
            assertFalse(repeatKill.success)

            // 4. Track 3 'Mothership Trooper' enlistment (concurrent enroll -> 1 active; desertion -> <= -5.5 + perm ban)
            val enlistResults = coroutineScope {
                (1..4).map { async { standing.enlistMothershipTrooper(hunter, nowOverride = now) } }.awaitAll()
            }
            assertEquals(1, enlistResults.count { it.success })
            assertEquals(EnlistmentStatus.ACTIVE, enlistResults.first { it.success }.data!!.status)
            val deserted = standing.desertEnlistment(hunter, "re-offended in high-sec", nowOverride = now.plusSeconds(30))
            assertTrue(deserted.success)
            assertTrue(deserted.data!!.standingMilli <= -5_500)
            assertTrue(deserted.data!!.enlistmentPermanentlyBanned)
            assertFalse(standing.enlistMothershipTrooper(hunter, nowOverride = now.plusSeconds(60)).success)

            // 5. Direct Mothership attack drops criminal below -10.0 -> System fine BLOCKED -> Track 4 Statutory Amnesty restores to -10.0
            val atk = standing.recordMothershipDirectAttack(criminal, null, "SUPPLY_OUTPOST", destroyedCoreFacility = false)
            assertTrue(atk.success)
            assertTrue(atk.data!!.attackerStandingAfterMilli <= -10_001)
            val blockedFine = standing.payFineRecovery(criminal, 500, nowOverride = now.plusSeconds(600))
            assertFalse(blockedFine.success)

            val deal = standing.openStatutoryAmnestyDeal(criminal, useFallbackTrack = false)
            assertTrue(deal.success)
            val treasuryBeforeAmnesty = treasury.balance()
            val paidDeal = standing.payAmnestyIndemnity(criminal, deal.data!!.dealId, nowOverride = now.plusSeconds(700))
            assertTrue(paidDeal.success)
            assertEquals(treasuryBeforeAmnesty + deal.data!!.indemnityCoins, treasury.balance())
            val completedDeal = standing.completeAmnestyProbation(
                criminal,
                deal.data!!.dealId,
                nowOverride = now.plusSeconds(700 + deal.data!!.probationHours * 3600L + 10L)
            )
            assertTrue(completedDeal.success)
            assertEquals(-10_000, standing.getStanding(criminal)!!.standingMilli)
        }
    }

    @Test
    fun `INV-SEC-003 organizational guild collective liability blocks 1-person spy griefing and catches recent guild leavers without deadlock`() = runBlocking {
        openIsolatedHandle("suit_adr024_gld").use { handle ->
            DynamicParameterRegistry.loadFromDatabase(handle)
            val socialCache = SocialSnapshotCache()
            val social = SocialService(handle, socialCache)

            val users = UserRepository(handle)
            val leader = UUID.randomUUID()
            val rookieSpy = UUID.randomUUID()
            val leaver = UUID.randomUUID()
            users.upsertOnJoin(leader, "GuildLeader")
            users.upsertOnJoin(rookieSpy, "RookieSpy")
            users.upsertOnJoin(leaver, "LeaverMember")

            val guild = social.createGuild(leader, "CrimsonFleet", "CF").data!!
            social.inviteToGuild(leader, guild.guildId, rookieSpy)
            social.acceptGuildInvite(rookieSpy, guild.guildId)
            social.inviteToGuild(leader, guild.guildId, leaver)
            social.acceptGuildInvite(leaver, guild.guildId)

            val officerBits = GuildPermission.KICK.bit or GuildPermission.DIPLOMACY.bit or GuildPermission.ZONE_MANAGE.bit
            val caps = CapabilityRegistry()
            caps.registerCapability<GuildMembershipHistoryPort>(object : GuildMembershipHistoryPort {
                override fun isOfficerOrLeaderLockFree(userUuid: UUID, guildId: UUID): Boolean {
                    val m = socialCache.snapshot().memberOf(userUuid) ?: return false
                    return m.guildId == guildId && (m.isLeader || (m.permissionsMask and officerBits) != 0L)
                }

                override fun areSamePartyOrGuildLockFree(userA: UUID, userB: UUID): Boolean = false

                override fun snapshotGuildMembersAndRecentLeaversInTx(
                    conn: java.sql.Connection,
                    guildId: UUID,
                    lookbackHours: Int
                ): GuildLiabilityRoster {
                    val byUser = LinkedHashMap<UUID, GuildLiabilityMember>()
                    conn.prepareStatement(
                        """
                        SELECT gm.user_uuid, gr.permissions_mask, (g.leader_uuid = gm.user_uuid) AS is_leader
                        FROM guild_members gm
                        JOIN guild_roles gr ON gr.guild_id = gm.guild_id AND gr.role_id = gm.role_id
                        JOIN guilds g ON g.guild_id = gm.guild_id
                        WHERE gm.guild_id = ?
                        """.trimIndent()
                    ).use { st ->
                        st.setObject(1, guildId)
                        st.executeQuery().use { rs ->
                            while (rs.next()) {
                                val u = rs.getObject("user_uuid", UUID::class.java)
                                byUser[u] = GuildLiabilityMember(u, rs.getBoolean("is_leader") || (rs.getLong("permissions_mask") and officerBits) != 0L, true)
                            }
                        }
                    }
                    conn.prepareStatement(
                        """
                        SELECT DISTINCT ON (user_uuid) user_uuid, permissions_mask, was_leader
                        FROM guild_membership_history
                        WHERE guild_id = ? AND occurred_at >= NOW() - (? * INTERVAL '1 hour')
                        ORDER BY user_uuid, occurred_at DESC
                        """.trimIndent()
                    ).use { st ->
                        st.setObject(1, guildId)
                        st.setInt(2, lookbackHours)
                        st.executeQuery().use { rs ->
                            while (rs.next()) {
                                val u = rs.getObject("user_uuid", UUID::class.java)
                                byUser.putIfAbsent(u, GuildLiabilityMember(u, rs.getBoolean("was_leader") || (rs.getLong("permissions_mask") and officerBits) != 0L, false))
                            }
                        }
                    }
                    return GuildLiabilityRoster(guildId, byUser.values.toList())
                }
            })

            val cache = PlanetSecuritySnapshotCache()
            val standing = SecurityStandingService(handle, cache, caps)

            // 1. Single ordinary rookie attacking Mothership MUST NOT punish leader or other guildmates (anti-spy-griefing!)
            val spyRes = standing.recordMothershipDirectAttack(rookieSpy, guild.guildId, "SUPPLY_OUTPOST", destroyedCoreFacility = false).data!!
            assertFalse(spyRes.collectiveLiabilityTriggered)
            assertEquals(listOf(rookieSpy), spyRes.affectedGuildMembers)
            assertEquals(null, standing.getStanding(leader))

            // 2. Concurrent leaveGuild + leader direct attack -> zero deadlock AND leaver is STILL caught via guild_membership_history!
            val (leaveRes, leaderAtkRes) = coroutineScope {
                val f1 = async { social.leaveGuild(leaver) }
                val f2 = async { standing.recordMothershipDirectAttack(leader, guild.guildId, "MOTHERSHIP_HULL", destroyedCoreFacility = false) }
                f1.await() to f2.await()
            }
            assertTrue(leaveRes.success)
            assertTrue(leaderAtkRes.success)
            assertTrue(leaderAtkRes.data!!.collectiveLiabilityTriggered)
            assertTrue(leaver in leaderAtkRes.data!!.affectedGuildMembers)
            assertTrue(standing.getStanding(leaver)!!.standingMilli <= -10_001)
            assertTrue(standing.getStanding(leader)!!.standingMilli <= -10_001)
        }
    }

    @Test
    fun `INV-SEC-004 non-scheduled Cataclysm blocks peacetime sabotage, reaches ELIGIBLE via criteria, and requires explicit operator declaration`() = runBlocking {
        openIsolatedHandle("suit_adr024_cat").use { handle ->
            DynamicParameterRegistry.loadFromDatabase(handle)
            val caps = CapabilityRegistry()
            val unlocked = HashSet<String>()
            caps.registerCapability<ResearchGate>(object : ResearchGate {
                override fun isUnlocked(nodeKey: String): Boolean = nodeKey in unlocked
                override fun unlockedNodeKeys(): Set<String> = unlocked.toSet()
            })
            val eventBus = SuitEventBus { SuitCoreRuntime.ioScope }
            val eligibleEvents = CopyOnWriteArrayList<CataclysmEligibilityReachedEvent>()
            eventBus.subscribeAsync<CataclysmEligibilityReachedEvent> { eligibleEvents.add(it) }

            val cache = PlanetSecuritySnapshotCache()
            val standing = SecurityStandingService(handle, cache, caps)
            val cataclysm = CataclysmService(handle, cache, standing, caps, eventBus)

            val users = UserRepository(handle)
            val rebel = UUID.randomUUID()
            val admin = UUID.randomUUID()
            users.upsertOnJoin(rebel, "RebelCommander")
            users.upsertOnJoin(admin, "ServerAdmin")
            handle.dbQuery {
                val c = jdbcConnection()
                c.prepareStatement("UPDATE users SET balance = 500000 WHERE uuid = ?").use {
                    it.setObject(1, rebel)
                    it.executeUpdate()
                }
            }

            val camp = cataclysm.createCampaign("season-2", listOf("tech_orbital_disruptor"), requiredRebelEscrowCoins = 100_000L).data!!
            val node = cataclysm.registerSabotageNode(camp.campaignId, "orbital_weapons", UUID.randomUUID(), "ORBITAL_RELAY", "Alpha Relay", maxHp = 1_000L).data!!

            // 1. Peacetime sabotage strictly rejected (INV-SEC-004)
            assertFalse(cataclysm.damageSabotageNode(rebel, null, node.nodeId, 500L).success)
            // Cannot declare before ELIGIBLE
            assertFalse(cataclysm.declareCataclysmPrep(admin, "too early").success)

            // 2. Satisfy escrow + ResearchGate -> transitions PEACETIME -> ELIGIBLE (still invulnerable until operator declares!)
            assertTrue(cataclysm.contributeRebelEscrow(rebel, 100_000L).success)
            assertEquals(CataclysmStatus.PEACETIME.name, cataclysm.getActiveCampaignSummary()!!.status) // research not yet unlocked
            unlocked.add("tech_orbital_disruptor")
            val evalRes = cataclysm.evaluateAndAdvanceEligibility()
            assertTrue(evalRes.success)
            assertEquals(CataclysmStatus.ELIGIBLE, evalRes.data!!.status)
            assertFalse(cataclysm.damageSabotageNode(rebel, null, node.nodeId, 500L).success)

            // 3. Concurrent operator declareCataclysmPrep -> succeeds ONCE cleanly
            val decls = coroutineScope {
                (1..6).map { async { cataclysm.declareCataclysmPrep(admin, "Season 2 finale declared") } }.awaitAll()
            }
            assertEquals(1, decls.count { it.success })
            assertEquals(CataclysmStatus.CATACLYSM_PREP.name, cataclysm.getActiveCampaignSummary()!!.status)

            // 4. Now sabotage node is vulnerable; destroying it pushes rebel below -10.0!
            val destroy = cataclysm.damageSabotageNode(rebel, null, node.nodeId, 1_000L)
            assertTrue(destroy.success)
            assertEquals(0L, destroy.data!!.currentHp)
            assertTrue(standing.getStanding(rebel)!!.standingMilli <= -10_001)

            // 5. Activate -> Conclude restores invulnerability
            assertTrue(cataclysm.activateCataclysm(admin, "Main battle begins").success)
            assertTrue(cataclysm.concludeCataclysm(admin, "DEFENDED", "Mothership survived").success)
            assertEquals(null, cataclysm.getActiveCampaignSummary())
        }
    }
}
