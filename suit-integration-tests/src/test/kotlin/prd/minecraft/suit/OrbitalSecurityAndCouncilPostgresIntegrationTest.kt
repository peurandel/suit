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
import prd.minecraft.suit.social.acceptGuildInvite
import prd.minecraft.suit.social.createGuild
import prd.minecraft.suit.social.inviteToGuild
import prd.minecraft.suit.social.leaveGuild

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

    private suspend fun enableCouncilGovernanceForTest(handle: DatabaseHandle) {
        DynamicParameterRegistry.loadFromDatabase(handle)
        DynamicParameterRegistry.updateParametersBatch(
            db = handle,
            updates = mapOf(
                "mothership.governance.master_mode" to "PER_SERVICE",
                "mothership.governance.mode.navigation_security" to "COUNCIL",
                "mothership.governance.mode.council_appointments" to "COUNCIL",
                "mothership.governance.mode.treasury_events" to "COUNCIL"
            ),
            reason = "test setup: enable council autonomy",
            allowedTiers = null
        )
    }

    @Test
    fun `INV-MSH-002 and INV-SEC-001 Council MOVE_MOTHERSHIP auto-enacts once under concurrency and AMEND_SECURITY_LAW waits for ops review`() = runBlocking {
        openIsolatedHandle("suit_adr024_msh").use { handle ->
            enableCouncilGovernanceForTest(handle)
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

            // 1. Concurrent finalize + direct enactPassedProposal on MOVE_MOTHERSHIP -> must warp EXACTLY ONCE!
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
            val moveBarrier = java.util.concurrent.CountDownLatch(1)
            val results = coroutineScope {
                val jobs = (1..8).map { idx ->
                    async(kotlinx.coroutines.Dispatchers.IO) {
                        moveBarrier.await()
                        if (idx % 2 == 0) {
                            msh.finalizeProposal(moveProp.proposalId, nowOverride = afterClose, executorUuid = proposer)
                        } else {
                            // Race finalizeProposal with direct enactPassedProposal
                            msh.finalizeProposal(moveProp.proposalId, nowOverride = afterClose, executorUuid = proposer)
                            msh.enactPassedProposal(moveProp.proposalId, actorUuid = proposer, nowOverride = afterClose)
                        }
                    }
                }
                moveBarrier.countDown()
                jobs.awaitAll()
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
    fun `INV-MSH-002 and INV-CNC-002 symmetric AMNESTY_DEAL enactments lock payload targets first, roll back failed decrees, and isolate deferred Savepoints`() = runBlocking {
        openIsolatedHandle("suit_adr024_amn").use { handle ->
            enableCouncilGovernanceForTest(handle)
            val caps = CapabilityRegistry()
            val cache = PlanetSecuritySnapshotCache()
            caps.registerCapability<MothershipTreasuryPort>(MothershipTreasuryService(handle))
            caps.registerCapability<CouncilDecreeExecutionPort>(PlanetsCouncilDecreeAdapter({ handle }, cache))
            val standing = SecurityStandingService(handle, cache, caps)

            val users = UserRepository(handle)
            val hostile = UUID.randomUUID()
            val neutral = UUID.randomUUID()
            val deferredTarget = UUID.randomUUID()
            users.upsertOnJoin(hostile, "HostileTarget")
            users.upsertOnJoin(neutral, "NeutralTarget")
            users.upsertOnJoin(deferredTarget, "DeferredTarget")
            assertTrue(standing.adminSetStanding(neutral, hostile, -15_000, "test setup").success)
            assertEquals(null, standing.getStanding(neutral))
            assertEquals(null, standing.getStanding(deferredTarget))

            val vessels = VesselService(handle)
            // Use an empty CapabilityRegistry for finalizeProposal so both proposals transition OPEN -> PASSED
            // without enacting yet, letting all 12 coroutines genuinely race on enactPassedProposal().
            val mshNoPort = MothershipService(handle, vessels, CapabilityRegistry(), SuitEventBus { SuitCoreRuntime.ioScope })
            val msh = MothershipService(handle, vessels, caps, SuitEventBus { SuitCoreRuntime.ioScope })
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

            val afterClose = closesAt.plusSeconds(5)
            assertTrue(mshNoPort.finalizeProposal(validProp.proposalId, nowOverride = afterClose, executorUuid = neutral).success)
            assertTrue(mshNoPort.finalizeProposal(invalidProp.proposalId, nowOverride = afterClose, executorUuid = hostile).success)
            assertEquals(CouncilProposalStatus.PASSED, msh.findProposal(validProp.proposalId)!!.status)
            assertEquals(CouncilProposalStatus.PASSED, msh.findProposal(invalidProp.proposalId)!!.status)

            // Symmetric A->B / B->A direct enactPassedProposal race behind a barrier; 40P01 is NOT retried by dbQuery,
            // so any lock-order inversion immediately fails this test.
            val barrier = java.util.concurrent.CountDownLatch(1)
            val outcomes = coroutineScope {
                val jobs = (1..6).flatMap {
                    listOf(
                        async(kotlinx.coroutines.Dispatchers.IO) {
                            barrier.await()
                            "valid" to msh.enactPassedProposal(validProp.proposalId, actorUuid = neutral, nowOverride = afterClose)
                        },
                        async(kotlinx.coroutines.Dispatchers.IO) {
                            barrier.await()
                            "invalid" to msh.enactPassedProposal(invalidProp.proposalId, actorUuid = hostile, nowOverride = afterClose)
                        }
                    )
                }
                barrier.countDown()
                jobs.awaitAll()
            }
            val validOutcomes = outcomes.filter { it.first == "valid" }.map { it.second }
            val invalidOutcomes = outcomes.filter { it.first == "invalid" }.map { it.second }
            assertEquals(6, validOutcomes.count { it.success }, "All valid enact calls must succeed (1 commit + 5 idempotent)")
            assertEquals(5, validOutcomes.count { it.message == "already enacted" }, "Exactly 5 valid callers must hit idempotent already-enacted")
            assertEquals(6, invalidOutcomes.count { !it.success }, "All invalid enact calls must fail and roll back")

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

            // Savepoint isolation: a decree port that writes a row then returns deferred=true must not leak that row.
            val deferredProp = msh.createTypedProposal(
                proposerUuid = neutral,
                proposalType = CouncilProposalType.AMNESTY_DEAL,
                title = "Deferred amnesty",
                description = "tests Savepoint rollback on deferred outcome",
                quorumVotes = 1,
                closesAt = closesAt,
                payloadJson = amnestyPayload(deferredTarget)
            ).data!!
            assertTrue(msh.castVote(deferredProp.proposalId, neutral, CouncilVoteChoice.YES, closesAt.minusSeconds(10)).success)
            assertTrue(mshNoPort.finalizeProposal(deferredProp.proposalId, nowOverride = afterClose, executorUuid = neutral).success)

            val leakyDeferredCaps = CapabilityRegistry()
            leakyDeferredCaps.registerCapability<CouncilDecreeExecutionPort>(object : CouncilDecreeExecutionPort {
                override fun validateProposalPayload(proposalType: String, payloadJson: String) = true to ""
                override fun extractLockUserUuids(proposalType: String, payloadJson: String) = setOf(deferredTarget)
                override fun executePassedDecreeInTx(
                    conn: java.sql.Connection,
                    proposalId: UUID,
                    proposalType: String,
                    payloadJson: String,
                    actorUuid: UUID?
                ): prd.minecraft.suit.core.persistence.CouncilDecreeOutcome {
                    conn.prepareStatement(
                        "INSERT INTO player_security_standings (user_uuid, standing_milli) VALUES (?, -12000)"
                    ).use { st ->
                        st.setObject(1, deferredTarget)
                        st.executeUpdate()
                    }
                    return prd.minecraft.suit.core.persistence.CouncilDecreeOutcome(false, "temporarily deferred", deferred = true)
                }
                override fun applyReviewedSecurityLawInTx(
                    conn: java.sql.Connection,
                    proposalId: UUID,
                    effectivePayloadJson: String,
                    reviewerUuid: UUID?,
                    reason: String
                ) = prd.minecraft.suit.core.persistence.CouncilDecreeOutcome(false, "unused")
                override fun resolvePlanetWarpTargetInTx(conn: java.sql.Connection, planetKey: String) = null
                override suspend fun refreshSecurityCachesAfterCommit() = Unit
            })
            val mshDeferred = MothershipService(handle, vessels, leakyDeferredCaps, SuitEventBus { SuitCoreRuntime.ioScope })
            val defRes = mshDeferred.enactPassedProposal(deferredProp.proposalId, actorUuid = neutral, nowOverride = afterClose)
            assertTrue(defRes.success)
            assertEquals(CouncilProposalStatus.PASSED, msh.findProposal(deferredProp.proposalId)!!.status)
            assertTrue(msh.findProposal(deferredProp.proposalId)!!.executionResult.contains("DEFERRED: temporarily deferred"))
            assertEquals(null, standing.getStanding(deferredTarget), "Savepoint must discard decree writes before recording DEFERRED outcome")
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
            assertEquals("{}", deal.data!!.materialQuotaJson)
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
    fun `S4-03 openStatutoryAmnestyDeal replays identical idempotencyKey and clears materialQuotaJson`() = runBlocking {
        openIsolatedHandle("suit_s403_idem").use { handle ->
            DynamicParameterRegistry.loadFromDatabase(handle)
            val caps = CapabilityRegistry()
            caps.registerCapability<MothershipTreasuryPort>(MothershipTreasuryService(handle))
            val cache = PlanetSecuritySnapshotCache()
            val standing = SecurityStandingService(handle, cache, caps)

            val users = UserRepository(handle)
            val admin = UUID.randomUUID()
            val criminal1 = UUID.randomUUID()
            val criminal2 = UUID.randomUUID()
            users.upsertOnJoin(admin, "AmnestyAdmin")
            users.upsertOnJoin(criminal1, "HostileOne")
            users.upsertOnJoin(criminal2, "HostileTwo")
            assertTrue(standing.adminSetStanding(admin, criminal1, -12_000, "s403 setup 1").success)
            assertTrue(standing.adminSetStanding(admin, criminal2, -12_000, "s403 setup 2").success)

            // 1. Sequential duplicate idempotencyKey replays the exact same deal without error or duplicate rows
            val idem1 = UUID.randomUUID()
            val first = standing.openStatutoryAmnestyDeal(criminal1, useFallbackTrack = false, idempotencyKey = idem1)
            assertTrue(first.success, first.message)
            assertEquals("{}", first.data!!.materialQuotaJson)

            val replay = standing.openStatutoryAmnestyDeal(criminal1, useFallbackTrack = false, idempotencyKey = idem1)
            assertTrue(replay.success, replay.message)
            assertEquals(first.data!!.dealId, replay.data!!.dealId)

            // 2. Concurrent 2-way barrier race with identical idempotencyKey produces 1 DB row and identical dealId
            val idem2 = UUID.randomUUID()
            val barrier = java.util.concurrent.CountDownLatch(1)
            val concurrent = coroutineScope {
                val j1 = async(kotlinx.coroutines.Dispatchers.IO) {
                    barrier.await()
                    standing.openStatutoryAmnestyDeal(criminal2, useFallbackTrack = false, idempotencyKey = idem2)
                }
                val j2 = async(kotlinx.coroutines.Dispatchers.IO) {
                    barrier.await()
                    standing.openStatutoryAmnestyDeal(criminal2, useFallbackTrack = false, idempotencyKey = idem2)
                }
                barrier.countDown()
                listOf(j1.await(), j2.await())
            }
            assertTrue(concurrent.all { it.success }, concurrent.joinToString { it.message })
            assertEquals(concurrent[0].data!!.dealId, concurrent[1].data!!.dealId)
            assertEquals("{}", concurrent[0].data!!.materialQuotaJson)

            val dealCount = handle.readOnlyJdbc { conn ->
                conn.prepareStatement("SELECT COUNT(*) FROM security_amnesty_deals WHERE user_uuid = ?").use { st ->
                    st.setObject(1, criminal2)
                    st.executeQuery().use { rs ->
                        rs.next()
                        rs.getInt(1)
                    }
                }
            }
            assertEquals(1, dealCount)
        }
    }

    @Test
    fun `S4-02 bindMothershipVessel rejects DECOMMISSIONED vessel and races operatorMoveMothership without 40P01 deadlock`() = runBlocking {
        openIsolatedHandle("suit_s402_bind").use { handle ->
            enableCouncilGovernanceForTest(handle)
            val caps = CapabilityRegistry()
            val eventBus = SuitEventBus { SuitCoreRuntime.ioScope }
            val cache = PlanetSecuritySnapshotCache()
            caps.registerCapability<MothershipTreasuryPort>(MothershipTreasuryService(handle))
            caps.registerCapability<CouncilDecreeExecutionPort>(PlanetsCouncilDecreeAdapter({ handle }, cache))

            val users = UserRepository(handle)
            val admin = UUID.randomUUID()
            users.upsertOnJoin(admin, "MshOperator")

            val planets = PlanetRegistryService(handle, cache)
            planets.registerPlanet("alpha", "suit:alpha", "Alpha Prime", PlanetResourceTier.LOW_TIER, baseSecurityMilli = 600)
            planets.registerPlanet("beta", "suit:beta", "Beta Frontier", PlanetResourceTier.MID_TIER, baseSecurityMilli = 200)

            val vessels = VesselService(handle)
            val v1 = vessels.registerVessel(
                vesselClass = VesselClass.MOTHERSHIP,
                ownerType = VesselOwnerType.PUBLIC,
                ownerId = admin,
                displayName = "USS Alpha",
                hullTier = 10,
                maxFuel = 100_000L,
                initialFuel = 50_000L
            ).data!!
            val v2 = vessels.registerVessel(
                vesselClass = VesselClass.MOTHERSHIP,
                ownerType = VesselOwnerType.PUBLIC,
                ownerId = admin,
                displayName = "USS Beta",
                hullTier = 10,
                maxFuel = 100_000L,
                initialFuel = 50_000L
            ).data!!
            val vDead = vessels.registerVessel(
                vesselClass = VesselClass.MOTHERSHIP,
                ownerType = VesselOwnerType.PUBLIC,
                ownerId = admin,
                displayName = "USS Retired",
                hullTier = 10,
                maxFuel = 100_000L,
                initialFuel = 10_000L
            ).data!!
            handle.dbQuery {
                connection.prepareStatement("UPDATE vessels SET status = 'DECOMMISSIONED' WHERE vessel_uuid = ?").use { st ->
                    st.setObject(1, vDead.vesselUuid)
                    st.executeUpdate()
                }
            }

            val msh = MothershipService(handle, vessels, caps, eventBus)
            assertFalse(
                msh.bindMothershipVessel(vDead.vesselUuid, "alpha", "suit:alpha").success,
                "DECOMMISSIONED vessel must not be bound as Mothership"
            )
            assertTrue(msh.bindMothershipVessel(v1.vesselUuid, "alpha", "suit:alpha").success)

            val baseTime = Instant.now().plusSeconds(3_600L)
            repeat(8) { round ->
                val targetVessel = if (round % 2 == 0) v2.vesselUuid else v1.vesselUuid
                val targetPlanet = if (round % 2 == 0) "beta" else "alpha"
                val roundNow = baseTime.plusSeconds((round + 1) * 3_600L)
                val barrier = java.util.concurrent.CountDownLatch(1)
                val (bindRes, moveRes) = coroutineScope {
                    val b = async(kotlinx.coroutines.Dispatchers.IO) {
                        barrier.await()
                        msh.bindMothershipVessel(targetVessel)
                    }
                    val m = async(kotlinx.coroutines.Dispatchers.IO) {
                        barrier.await()
                        msh.operatorMoveMothership(admin, targetPlanet, "deadlock stress round $round", nowOverride = roundNow)
                    }
                    barrier.countDown()
                    b.await() to m.await()
                }
                assertTrue(bindRes.success, "bindMothershipVessel failed on round $round: ${bindRes.message}")
                assertTrue(moveRes.success, "operatorMoveMothership failed on round $round: ${moveRes.message}")
            }
            assertEquals(v1.vesselUuid, msh.getMothershipState().mothershipVesselUuid)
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

            // 6. Verify dynamic PlanetsModuleBootstrap failClosedInProdOnPreloadFailure policy toggle
            val bootstrap = prd.minecraft.suit.planets.PlanetsModuleBootstrap()
            assertFalse(bootstrap.failClosedInProdOnPreloadFailure)
            DynamicParameterRegistry.updateParameter(
                db = handle,
                paramKey = "planets.orbital_security_enabled",
                newValue = "true",
                actorUuid = admin,
                reason = "enable orbital security",
                allowedTiers = setOf(ParameterAccessTier.DEV_DEBUG, ParameterAccessTier.COUNCIL)
            )
            assertTrue(bootstrap.failClosedInProdOnPreloadFailure)
        }
    }

    @Test
    fun `Council rejects non-positive TTL and banned or exiled voters, crime revokes amnesty deals, and leave-before-attack catches guild liability`() = runBlocking {
        prd.minecraft.suit.core.authz.SuitAuthzEngine.registerCoreNamespaces()
        prd.minecraft.suit.ops.OpsModule.registerZanzibarNamespaces()
        openIsolatedHandle("suit_sec_hard").use { handle ->
            enableCouncilGovernanceForTest(handle)
            val socialCache = SocialSnapshotCache()
            val social = SocialService(handle, socialCache)
            val users = UserRepository(handle)

            val leader = UUID.randomUUID()
            val leaver = UUID.randomUUID()
            val bannedVoter = UUID.randomUUID()
            val exiledVoter = UUID.randomUUID()
            val pvpCriminal = UUID.randomUUID()
            val mothershipAttacker = UUID.randomUUID()
            for ((idx, u) in listOf(leader, leaver, bannedVoter, exiledVoter, pvpCriminal, mothershipAttacker).withIndex()) {
                users.upsertOnJoin(u, "SecHard_$idx")
            }
            handle.dbQuery {
                val conn = jdbcConnection()
                for (u in listOf(pvpCriminal, mothershipAttacker)) {
                    conn.prepareStatement("UPDATE users SET balance = 50000000 WHERE uuid = ?").use { st ->
                        st.setObject(1, u)
                        st.executeUpdate()
                    }
                }
                prd.minecraft.suit.core.authz.SuitAuthzEngine.writeTuplesInTx(
                    this,
                    listOf(
                        prd.minecraft.suit.core.authz.TupleMutation.Upsert(
                            prd.minecraft.suit.core.authz.AuthzObject("server", "global"),
                            "banned",
                            prd.minecraft.suit.core.authz.AuthzSubject.user(bannedVoter)
                        ),
                        prd.minecraft.suit.core.authz.TupleMutation.Upsert(
                            prd.minecraft.suit.core.authz.AuthzObject("mothership", "main"),
                            "exiled",
                            prd.minecraft.suit.core.authz.AuthzSubject.user(exiledVoter)
                        )
                    ),
                    null,
                    "council vote sanction test"
                )
            }
            prd.minecraft.suit.core.authz.SuitAuthzEngine.snapshotCache.refreshFromDatabase(handle)

            try {
                val msh = MothershipService(handle, VesselService(handle), CapabilityRegistry(), SuitEventBus { SuitCoreRuntime.ioScope })
                val closesAt = Instant.now().plusSeconds(120)

                // 1. roleTtlSeconds <= 0 rejected
                assertFalse(
                    msh.createTypedProposal(
                        proposerUuid = leader,
                        proposalType = CouncilProposalType.APPOINT_ROLE,
                        title = "Zero TTL",
                        description = "invalid ttl",
                        quorumVotes = 1,
                        closesAt = closesAt,
                        targetUserUuid = leaver,
                        targetRole = "council_member",
                        roleTtlSeconds = 0L
                    ).success
                )
                assertFalse(
                    msh.createTypedProposal(
                        proposerUuid = leader,
                        proposalType = CouncilProposalType.APPOINT_ROLE,
                        title = "Neg TTL",
                        description = "invalid ttl",
                        quorumVotes = 1,
                        closesAt = closesAt,
                        targetUserUuid = leaver,
                        targetRole = "council_member",
                        roleTtlSeconds = -5L
                    ).success
                )

                // 2. banned and exiled voters blocked in castVote
                val openProp = msh.createTypedProposal(
                    proposerUuid = leader,
                    proposalType = CouncilProposalType.GENERAL,
                    title = "Sanctioned Vote Check",
                    description = "block banned and exiled voters",
                    quorumVotes = 1,
                    closesAt = closesAt
                ).data!!
                assertFalse(msh.castVote(openProp.proposalId, bannedVoter, CouncilVoteChoice.YES, closesAt.minusSeconds(5)).success)
                assertFalse(msh.castVote(openProp.proposalId, exiledVoter, CouncilVoteChoice.NO, closesAt.minusSeconds(5)).success)
                assertTrue(msh.castVote(openProp.proposalId, leader, CouncilVoteChoice.YES, closesAt.minusSeconds(5)).success)
            } finally {
                prd.minecraft.suit.core.authz.SuitAuthzEngine.snapshotCache.clear()
                prd.minecraft.suit.core.authz.SuitAuthzEngine.registry.clearForTest()
                prd.minecraft.suit.core.authz.SuitAuthzEngine.registerCoreNamespaces()
                prd.minecraft.suit.ops.OpsModule.registerZanzibarNamespaces()
            }

            // 3. Reoffending (illegal PvP & Mothership attack) revokes active PENDING_PAYMENT and PROBATION amnesty deals
            val officerBits = GuildPermission.KICK.bit or GuildPermission.DIPLOMACY.bit or GuildPermission.ZONE_MANAGE.bit
            val caps = CapabilityRegistry()
            caps.registerCapability<MothershipTreasuryPort>(MothershipTreasuryService(handle))
            caps.registerCapability<GuildMembershipHistoryPort>(object : GuildMembershipHistoryPort {
                override fun isOfficerOrLeaderLockFree(userUuid: UUID, guildId: UUID): Boolean {
                    val m = socialCache.snapshot().memberOf(userUuid) ?: return false
                    return m.guildId == guildId && (m.isLeader || (m.permissionsMask and officerBits) != 0L)
                }

                override fun areSamePartyOrGuildLockFree(userA: UUID, userB: UUID): Boolean = false

                override fun findRecentGuildForUserInTx(conn: java.sql.Connection, userUuid: UUID, lookbackHours: Int): UUID? {
                    val currentGuild = conn.prepareStatement("SELECT guild_id FROM guild_members WHERE user_uuid = ? LIMIT 1").use { st ->
                        st.setObject(1, userUuid)
                        st.executeQuery().use { rs -> if (rs.next()) rs.getObject("guild_id", UUID::class.java) else null }
                    }
                    if (currentGuild != null) return currentGuild
                    return conn.prepareStatement(
                        """
                        SELECT guild_id FROM guild_membership_history
                        WHERE user_uuid = ? AND occurred_at >= NOW() - (? * INTERVAL '1 hour')
                        ORDER BY occurred_at DESC LIMIT 1
                        """.trimIndent()
                    ).use { st ->
                        st.setObject(1, userUuid)
                        st.setInt(2, lookbackHours.coerceIn(1, 168))
                        st.executeQuery().use { rs -> if (rs.next()) rs.getObject("guild_id", UUID::class.java) else null }
                    }
                }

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

            val standing = SecurityStandingService(handle, PlanetSecuritySnapshotCache(), caps)
            assertTrue(standing.recordMothershipDirectAttack(pvpCriminal, null, "SUPPLY_OUTPOST").success)
            val pendingDeal = standing.openStatutoryAmnestyDeal(pvpCriminal, useFallbackTrack = false).data!!
            assertTrue(standing.recordIllegalPvpCrime(pvpCriminal, "HIGHSEC_PVP", "reoffend during pending payment").success)
            val pendingStatus = handle.readOnlyJdbc { conn ->
                conn.prepareStatement("SELECT status FROM security_amnesty_deals WHERE deal_id = ?").use { st ->
                    st.setObject(1, pendingDeal.dealId)
                    st.executeQuery().use { rs -> rs.next(); rs.getString("status") }
                }
            }
            assertEquals("REVOKED", pendingStatus)

            assertTrue(standing.recordMothershipDirectAttack(mothershipAttacker, null, "SUPPLY_OUTPOST").success)
            val probDeal = standing.openStatutoryAmnestyDeal(mothershipAttacker, useFallbackTrack = false).data!!
            assertTrue(standing.payAmnestyIndemnity(mothershipAttacker, probDeal.dealId).success)
            assertTrue(standing.recordMothershipDirectAttack(mothershipAttacker, null, "MOTHERSHIP_HULL").success)
            val probStatus = handle.readOnlyJdbc { conn ->
                conn.prepareStatement("SELECT status FROM security_amnesty_deals WHERE deal_id = ?").use { st ->
                    st.setObject(1, probDeal.dealId)
                    st.executeQuery().use { rs -> rs.next(); rs.getString("status") }
                }
            }
            assertEquals("REVOKED", probStatus)

            // 4. Leave-before-attack with attackerGuildId = null STILL resolves recent guild and applies collective liability
            val guild = social.createGuild(leader, "GhostFleet", "GF").data!!
            social.inviteToGuild(leader, guild.guildId, leaver)
            social.acceptGuildInvite(leaver, guild.guildId)
            assertTrue(social.leaveGuild(leaver).success)

            val ghostAtk = standing.recordMothershipDirectAttack(
                attackerUuid = leaver,
                attackerGuildId = null,
                targetKind = "MOTHERSHIP_CORE",
                destroyedCoreFacility = true
            )
            assertTrue(ghostAtk.success)
            assertTrue(ghostAtk.data!!.collectiveLiabilityTriggered)
            assertTrue(leader in ghostAtk.data!!.affectedGuildMembers)
            assertTrue(standing.getStanding(leader)!!.standingMilli <= -10_001)
        }
    }

    @Test
    fun `M-13 operatorSetPlanetSecurity updates base_security_milli and clears stale updated_by_proposal_id`() = runBlocking {
        openIsolatedHandle("suit_m13_planet").use { handle ->
            val users = UserRepository(handle)
            val admin = UUID.randomUUID()
            users.upsertOnJoin(admin, "PlanetOpsAdmin")

            val cache = PlanetSecuritySnapshotCache()
            val registry = PlanetRegistryService(handle, cache)
            val regRes = registry.registerPlanet(
                planetKey = "m13_world",
                dimensionId = "suit:m13_world",
                displayName = "M13 World",
                resourceTier = PlanetResourceTier.MID_TIER,
                baseSecurityMilli = 200,
                minSecurityMilli = -500,
                maxSecurityMilli = 900,
                orbitalAltitudeY = 320.0,
                orbitalDimensionId = null,
                warpX = 0.0,
                warpY = 128.0,
                warpZ = 0.0
            )
            assertTrue(regRes.success, regRes.message)

            val vessels = VesselService(handle)
            val msh = MothershipService(handle, vessels, CapabilityRegistry(), SuitEventBus { SuitCoreRuntime.ioScope })
            val closesAt = Instant.now().plusSeconds(60)
            enableCouncilGovernanceForTest(handle)
            val prop = msh.createTypedProposal(
                proposerUuid = admin,
                proposalType = CouncilProposalType.SET_PLANET_SECURITY,
                title = "Raise M13 security",
                description = "council decree",
                quorumVotes = 1,
                closesAt = closesAt,
                payloadJson = """{"planetKey":"m13_world","baseSecurityMilli":600}"""
            ).data!!
            assertTrue(msh.castVote(prop.proposalId, admin, CouncilVoteChoice.YES, closesAt.minusSeconds(5)).success)

            handle.dbQuery {
                val res = registry.applyCouncilPlanetSecurityInTx(connection, prop.proposalId, "m13_world", 600)
                assertTrue(res.success, res.message)
            }
            cache.refreshFromDatabase(handle)
            assertEquals(prop.proposalId, cache.snapshot().planetsByKey["m13_world"]?.updatedByProposalId)
            assertEquals(600, cache.snapshot().planetsByKey["m13_world"]?.baseSecurityMilli)

            // Ops override must clear updated_by_proposal_id = NULL so old decree reference is never stale
            val opsRes = registry.operatorSetPlanetSecurity(
                planetKey = "m13_world",
                newBaseSecurityMilli = 300,
                actorUuid = admin,
                reason = "ops rebalance"
            )
            assertTrue(opsRes.success, opsRes.message)
            assertEquals(300, opsRes.data!!.baseSecurityMilli)
            assertEquals(null, opsRes.data!!.updatedByProposalId)
        }
    }

    @Test
    fun `C1-08 console approveReviewedProposal and vetoProposal use null reviewerUuid without phantom UUID(0,0) in users`() = runBlocking {
        openIsolatedHandle("suit_c108_console").use { handle ->
            enableCouncilGovernanceForTest(handle)
            val caps = CapabilityRegistry()
            val cache = PlanetSecuritySnapshotCache()
            val treasury = MothershipTreasuryService(handle)
            caps.registerCapability<MothershipTreasuryPort>(treasury)
            caps.registerCapability<CouncilDecreeExecutionPort>(PlanetsCouncilDecreeAdapter({ handle }, cache))

            val users = UserRepository(handle)
            val proposer = UUID.randomUUID()
            users.upsertOnJoin(proposer, "ConsoleReviewProposer")

            val vessels = VesselService(handle)
            val mothershipVessel = vessels.registerVessel(
                vesselClass = VesselClass.MOTHERSHIP,
                ownerType = VesselOwnerType.PUBLIC,
                ownerId = proposer,
                displayName = "Console Mothership",
                hullTier = 10,
                maxFuel = 100_000L,
                initialFuel = 10_000L
            ).data!!
            val planets = PlanetRegistryService(handle, cache)
            planets.registerPlanet("alpha", "suit:alpha", "Alpha", PlanetResourceTier.LOW_TIER, baseSecurityMilli = 600)
            planets.registerPlanet("beta", "suit:beta", "Beta", PlanetResourceTier.MID_TIER, baseSecurityMilli = 200)

            val msh = MothershipService(handle, vessels, caps, SuitEventBus { SuitCoreRuntime.ioScope })
            assertTrue(msh.bindMothershipVessel(mothershipVessel.vesselUuid, "alpha", "suit:alpha").success)

            val closesAt = Instant.now().plusSeconds(60)
            // 1. Console approves AMEND_SECURITY_LAW with reviewerUuid = null
            val lawProp = msh.createTypedProposal(
                proposerUuid = proposer,
                proposalType = CouncilProposalType.AMEND_SECURITY_LAW,
                title = "Console Approved Law",
                description = "console approve test",
                quorumVotes = 1,
                closesAt = closesAt,
                payloadJson = """{"parameters":{"planets.law.high_sec_min_milli":"625"}}"""
            ).data!!
            assertTrue(msh.castVote(lawProp.proposalId, proposer, CouncilVoteChoice.YES, closesAt.minusSeconds(5)).success)
            val finalizedLaw = msh.finalizeProposal(lawProp.proposalId, nowOverride = closesAt.plusSeconds(5), executorUuid = proposer)
            assertTrue(finalizedLaw.success)
            assertEquals(CouncilProposalStatus.AWAITING_OPS_REVIEW, finalizedLaw.data!!.status)

            val (approvedOk, approveMsg) = msh.approveReviewedProposal(
                proposalId = lawProp.proposalId,
                reviewerUuid = null,
                overridePayloadJson = null,
                reason = "console approved"
            )
            assertTrue(approvedOk, approveMsg)
            val enactedLaw = msh.findProposal(lawProp.proposalId)!!
            assertEquals(CouncilProposalStatus.ENACTED, enactedLaw.status)
            assertEquals(null, enactedLaw.reviewedBy)

            // 2. Console approves SUPERVISED MOVE_MOTHERSHIP with reviewerUuid = null -> exercises VesselService null actor warp
            DynamicParameterRegistry.updateParameter(
                db = handle,
                paramKey = "mothership.governance.mode.navigation_security",
                newValue = "SUPERVISED",
                reason = "enable supervised move for console test",
                allowedTiers = null
            )
            val moveProp = msh.createTypedProposal(
                proposerUuid = proposer,
                proposalType = CouncilProposalType.MOVE_MOTHERSHIP,
                title = "Console Move",
                description = "console move approve",
                quorumVotes = 1,
                closesAt = closesAt,
                payloadJson = """{"planetKey":"beta"}"""
            ).data!!
            assertTrue(msh.castVote(moveProp.proposalId, proposer, CouncilVoteChoice.YES, closesAt.minusSeconds(5)).success)
            assertTrue(msh.finalizeProposal(moveProp.proposalId, nowOverride = closesAt.plusSeconds(5), executorUuid = proposer).success)
            val (moveOk, moveMsg) = msh.approveReviewedProposal(
                proposalId = moveProp.proposalId,
                reviewerUuid = null,
                overridePayloadJson = null,
                reason = "console move approved"
            )
            assertTrue(moveOk, moveMsg)
            assertEquals(CouncilProposalStatus.ENACTED, msh.findProposal(moveProp.proposalId)!!.status)
            assertEquals(null, msh.findProposal(moveProp.proposalId)!!.reviewedBy)

            // 3. Console vetoes an OPEN proposal with reviewerUuid = null
            val vetoProp = msh.createTypedProposal(
                proposerUuid = proposer,
                proposalType = CouncilProposalType.GENERAL,
                title = "Console Veto Target",
                description = "console veto",
                quorumVotes = 1,
                closesAt = closesAt,
                payloadJson = "{}"
            ).data!!
            val (vetoOk, vetoMsg) = msh.vetoProposal(vetoProp.proposalId, reviewerUuid = null, reason = "console veto")
            assertTrue(vetoOk, vetoMsg)
            val vetoed = msh.findProposal(vetoProp.proposalId)!!
            assertEquals(CouncilProposalStatus.VETOED, vetoed.status)
            assertEquals(null, vetoed.reviewedBy)

            // 4. MothershipTreasuryService escrowForEvent with actorUuid = null
            assertTrue(treasury.deposit("BAZAAR_TAX", 1_000L, null, null, "seed") == 1_000L)
            assertTrue(treasury.escrowForEvent(400L, null, UUID.randomUUID(), "console treasury event"))
            assertEquals(600L, treasury.balance())

            val zeroUuidCount = handle.readOnlyJdbc { conn ->
                conn.prepareStatement("SELECT COUNT(*) FROM users WHERE uuid = ?").use { st ->
                    st.setObject(1, UUID(0L, 0L))
                    st.executeQuery().use { rs -> rs.next(); rs.getInt(1) }
                }
            }
            assertEquals(0, zeroUuidCount, "Console review/veto/treasury must NEVER insert phantom UUID(0,0) in users")
        }
    }
}
