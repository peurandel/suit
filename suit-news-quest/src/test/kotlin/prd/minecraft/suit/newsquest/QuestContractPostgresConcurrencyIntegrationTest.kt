package prd.minecraft.suit.newsquest

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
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
import prd.minecraft.suit.core.CoreModuleBootstrap
import prd.minecraft.suit.core.SuitCoreRuntime
import prd.minecraft.suit.core.economy.SuitEconomyApi
import prd.minecraft.suit.core.module.registerCapability
import prd.minecraft.suit.core.persistence.EventEscrowBudgetPort
import prd.minecraft.suit.core.persistence.OpsCircuitBreakerGate
import prd.minecraft.suit.database.DatabaseConfig
import prd.minecraft.suit.database.DatabaseHandle
import prd.minecraft.suit.database.UserRepository
import java.sql.Connection
import java.sql.DriverManager
import java.time.Instant
import java.util.UUID

/**
 * Verifies `INV-QST-001` (100% upfront escrow, exact single payout under concurrency,
 * exact cancel/expiry refund conservation, onboarding NPC per-account limits, and deterministic objective verification).
 */
class QuestContractPostgresConcurrencyIntegrationTest {
    companion object {
        private var baseCfg: DatabaseConfig? = null
        private var schema: String? = null
        private var db: DatabaseHandle? = null
        private lateinit var users: UserRepository
        private lateinit var service: QuestContractService

        @JvmStatic
        @BeforeAll
        fun setUp() = runBlocking {
            val cfg = DatabaseConfig.fromTestEnv()
            assumeTrue(cfg != null, "PostgreSQL test env (SUIT_TEST_DB_URL) not configured")
            val schemaName = "suit_qst_${UUID.randomUUID().toString().replace("-", "").take(12)}"
            baseCfg = cfg
            schema = schemaName
            val connected = DatabaseHandle.connect(
                cfg!!.copy(schema = schemaName),
                runMigrations = true,
                migrationSpecs = listOf(CoreModuleBootstrap.MIGRATION_SPEC, NewsQuestModule.MIGRATION_SPEC)
            )
            db = connected
            users = UserRepository(connected)
            service = QuestContractService(connected)
        }

        @JvmStatic
        @AfterAll
        fun tearDown() {
            db?.close()
            val cfg = baseCfg ?: return
            val s = schema ?: return
            runCatching {
                DriverManager.getConnection(cfg.jdbcUrl, cfg.username, cfg.password).use { conn ->
                    conn.createStatement().use { st -> st.execute("DROP SCHEMA IF EXISTS \"$s\" CASCADE") }
                }
            }
        }
    }

    @Test
    fun `deterministic QuestVerificationEngine evaluates coordinate, delivery, and mining targets`() {
        assertTrue(QuestVerificationEngine.isWithinCoordinateTarget("minecraft:overworld:0:128:0:32", "minecraft:overworld", 10.0, 128.0, -10.0))
        assertFalse(QuestVerificationEngine.isWithinCoordinateTarget("minecraft:overworld:0:128:0:32", "minecraft:the_nether", 0.0, 128.0, 0.0))
        assertFalse(QuestVerificationEngine.isWithinCoordinateTarget("minecraft:overworld:0:128:0:32", "minecraft:overworld", 100.0, 128.0, 0.0))
        assertEquals(8L, QuestVerificationEngine.verifyDeliveryDelta("minecraft:iron_ingot", "minecraft:iron_ingot", 8L))
        assertEquals(0L, QuestVerificationEngine.verifyDeliveryDelta("minecraft:iron_ingot", "minecraft:gold_ingot", 8L))
        assertEquals(4L, QuestVerificationEngine.verifyMiningDelta("minecraft:iron_ore", "minecraft:iron_ore", 4L))
    }

    @Test
    fun `INV-QST-001 16-way concurrent completion on 1-slot escrowed contract pays strictly once and conserves coins`() = runBlocking {
        val issuer = UUID.randomUUID()
        users.upsertOnJoin(issuer, "QuestIssuer")
        db!!.dbQuery {
            val conn = connection
            SuitEconomyApi.creditLocked(conn, issuer, 50_000L)
        }

        // Insufficient funds rejected without publishing
        val tooExpensive = service.publishEscrowedContract(
            issuerType = QuestIssuerType.PLAYER,
            issuerUuid = issuer,
            title = "Impossible Bounty",
            objectiveType = QuestObjectiveType.DELIVERY,
            objectiveTarget = "minecraft:diamond",
            targetAmount = 10L,
            rewardCoins = 100_000L,
            maxCompletions = 1
        )
        assertFalse(tooExpensive.success)

        // Publish 1-slot contract with 20,000 upfront escrow
        val published = service.publishEscrowedContract(
            issuerType = QuestIssuerType.PLAYER,
            issuerUuid = issuer,
            title = "Titanium Supply",
            objectiveType = QuestObjectiveType.DELIVERY,
            objectiveTarget = "minecraft:iron_ingot",
            targetAmount = 10L,
            rewardCoins = 20_000L,
            maxCompletions = 1,
            idempotencyKey = UUID.randomUUID()
        )
        assertTrue(published.success, published.message)
        val contractId = published.data!!.contractId
        assertEquals(30_000L, requireNotNull(users.findByUuid(issuer)).balance)

        // 16 distinct claimers accept, then race to complete simultaneously -> EXACTLY 1 paid
        val claimers = (1..16).map { idx ->
            UUID.randomUUID().also { id ->
                users.upsertOnJoin(id, "Claimer_$idx")
                assertTrue(service.acceptContract(contractId, id).success)
            }
        }

        val gate = CompletableDeferred<Unit>()
        val results = coroutineScope {
            claimers.map { claimer ->
                async(Dispatchers.IO) {
                    gate.await()
                    service.recordProgressAndSettle(contractId, claimer, 10L)
                }
            }.also { gate.complete(Unit) }.awaitAll()
        }

        val winners = results.filter { it.success && it.data?.settledNow == true }
        assertEquals(1, winners.size, "Exactly one claimer must receive the single escrowed reward (INV-QST-001)")
        val totalClaimerBalances = claimers.sumOf { requireNotNull(users.findByUuid(it)).balance }
        assertEquals(20_000L, totalClaimerBalances)
        assertEquals(30_000L, requireNotNull(users.findByUuid(issuer)).balance)
    }

    @Test
    fun `INV-QST-001 concurrent settlement vs cancel-refund race preserves exact total coin supply`() = runBlocking {
        val issuer = UUID.randomUUID()
        val claimerA = UUID.randomUUID()
        val claimerB = UUID.randomUUID()
        users.upsertOnJoin(issuer, "RaceIssuer")
        users.upsertOnJoin(claimerA, "RaceClaimerA")
        users.upsertOnJoin(claimerB, "RaceClaimerB")

        db!!.dbQuery {
            val conn = connection
            SuitEconomyApi.creditLocked(conn, issuer, 40_000L)
        }

        // 3 slots x 10,000 = 30,000 escrowed (issuer keeps 10,000)
        val contract = requireNotNull(
            service.publishEscrowedContract(
                issuerType = QuestIssuerType.PLAYER,
                issuerUuid = issuer,
                title = "Multi-Slot Ore Contract",
                objectiveType = QuestObjectiveType.MINING,
                objectiveTarget = "minecraft:iron_ore",
                targetAmount = 5L,
                rewardCoins = 10_000L,
                maxCompletions = 3
            ).data
        )
        assertTrue(service.acceptContract(contract.contractId, claimerA).success)
        assertTrue(service.acceptContract(contract.contractId, claimerB).success)

        // Race claimerA settle, claimerB settle, and issuer cancel simultaneously!
        val gate = CompletableDeferred<Unit>()
        coroutineScope {
            val j1 = async(Dispatchers.IO) { gate.await(); service.recordProgressAndSettle(contract.contractId, claimerA, 5L) }
            val j2 = async(Dispatchers.IO) { gate.await(); service.recordProgressAndSettle(contract.contractId, claimerB, 5L) }
            val j3 = async(Dispatchers.IO) { gate.await(); service.cancelOrExpireContract(contract.contractId, issuer) }
            gate.complete(Unit)
            listOf(j1, j2, j3).awaitAll()
        }

        // Whether 0, 1, or 2 claimers won before cancel, total coins across all 3 accounts MUST equal 40,000!
        val finalTotal = requireNotNull(users.findByUuid(issuer)).balance +
            requireNotNull(users.findByUuid(claimerA)).balance +
            requireNotNull(users.findByUuid(claimerB)).balance
        assertEquals(40_000L, finalTotal, "Exact coin conservation violated in settle-vs-cancel race (INV-QST-001)")
    }

    @Test
    fun `seeded onboarding fixed NPC quests enforce strict per_account_limit = 1 under concurrent completion storm`() = runBlocking {
        val rookie = UUID.randomUUID()
        users.upsertOnJoin(rookie, "RookiePilot")

        val q1 = assertNotNull(service.findByContractKey("onboarding_reach_mothership_hub"))
        val q2 = assertNotNull(service.findByContractKey("onboarding_mine_starter_ore"))
        val q3 = assertNotNull(service.findByContractKey("onboarding_deliver_first_alloy"))
        assertEquals(3, listOf(q1, q2, q3).size)

        val quest = service.findByContractKey("onboarding_reach_mothership_hub")!!
        assertTrue(service.acceptContract(quest.contractId, rookie, Instant.now()).success)

        val gate = CompletableDeferred<Unit>()
        val storm = coroutineScope {
            (1..10).map {
                async(Dispatchers.IO) {
                    gate.await()
                    service.recordProgressAndSettle(quest.contractId, rookie, 1L)
                }
            }.also { gate.complete(Unit) }.awaitAll()
        }

        assertEquals(1, storm.count { it.success && it.data?.settledNow == true })
        assertEquals(500L, requireNotNull(users.findByUuid(rookie)).balance)
        // Re-accepting after reaching per_account_limit = 1 is strictly blocked
        assertFalse(service.acceptContract(quest.contractId, rookie).success)

        // AUD-06: Fixed NPC onboarding quest MUST NEVER be expired via asExpiration = true!
        assertFalse(
            service.cancelOrExpireContract(quest.contractId, rookie, asExpiration = true).success,
            "FIXED_NPC quest must never expire (AUD-06)"
        )
    }

    @Test
    fun `AUD-06 AUD-41 AUD-42 concurrent publishEscrowedContract conserves balance, blocks premature expiration, and isolates idempotency keys`() = runBlocking {
        val issuerA = UUID.randomUUID()
        val issuerB = UUID.randomUUID()
        users.upsertOnJoin(issuerA, "PublishIssuerA")
        users.upsertOnJoin(issuerB, "PublishIssuerB")
        db!!.dbQuery {
            val conn = connection
            SuitEconomyApi.creditLocked(conn, issuerA, 25_000L)
            SuitEconomyApi.creditLocked(conn, issuerB, 25_000L)
        }

        // 10 concurrent publishes @ 10,000 each against 25,000 balance -> exactly 2 succeed, 5,000 remaining
        val gate = CompletableDeferred<Unit>()
        val pubResults = coroutineScope {
            (1..10).map { idx ->
                async(Dispatchers.IO) {
                    gate.await()
                    service.publishEscrowedContract(
                        issuerType = QuestIssuerType.PLAYER,
                        issuerUuid = issuerA,
                        title = "Race Contract #$idx",
                        objectiveType = QuestObjectiveType.MINING,
                        objectiveTarget = "minecraft:iron_ore",
                        targetAmount = 5L,
                        rewardCoins = 10_000L,
                        maxCompletions = 1,
                        expiresAt = Instant.now().plusSeconds(3600),
                        idempotencyKey = UUID.randomUUID()
                    )
                }
            }.also { gate.complete(Unit) }.awaitAll()
        }
        assertEquals(2, pubResults.count { it.success })
        assertEquals(5_000L, requireNotNull(users.findByUuid(issuerA)).balance)

        // AUD-06: Premature expiration before expiresAt must fail; expiration after expiresAt succeeds & refunds
        val firstContract = pubResults.first { it.success }.data!!
        assertFalse(service.cancelOrExpireContract(firstContract.contractId, issuerB, asExpiration = true).success)
        val expired = service.cancelOrExpireContract(
            firstContract.contractId,
            issuerB,
            asExpiration = true,
            nowOverride = firstContract.expiresAt!!.plusSeconds(1)
        )
        assertTrue(expired.success, expired.message)
        assertEquals(10_000L, expired.data!!.refundedCoins)
        assertEquals(15_000L, requireNotNull(users.findByUuid(issuerA)).balance)

        // #20 / V2: Cross-issuer idempotency key reuse is scoped by (issuer_uuid, idempotency_key)
        // so issuerB creates its own independent contract instead of colliding or replaying issuerA's contract.
        val crossIssuer = service.publishEscrowedContract(
            issuerType = QuestIssuerType.PLAYER,
            issuerUuid = issuerB,
            title = "Cross Issuer Key Reuse",
            objectiveType = QuestObjectiveType.MINING,
            objectiveTarget = "minecraft:iron_ore",
            targetAmount = 5L,
            rewardCoins = 1_000L,
            maxCompletions = 1,
            idempotencyKey = firstContract.idempotencyKey
        )
        assertTrue(crossIssuer.success, crossIssuer.message)
        assertEquals(issuerB, crossIssuer.data!!.issuerUuid)
        assertFalse(crossIssuer.data!!.contractId == firstContract.contractId)
    }

    @Test
    fun `V2 idempotency checked before expiresAt, listOpenContracts filters expired and limits, and per-issuer active cap enforced`() = runBlocking {
        val issuer = UUID.randomUUID()
        users.upsertOnJoin(issuer, "CapAndReplayIssuer")
        db!!.dbQuery {
            val conn = connection
            SuitEconomyApi.creditLocked(conn, issuer, 1_000_000L)
        }

        val now = Instant.now()
        val expKey = UUID.randomUUID()
        val expiresSoon = now.plusSeconds(60)

        val first = service.publishEscrowedContract(
            issuerType = QuestIssuerType.PLAYER,
            issuerUuid = issuer,
            title = "Replayable Expiring Contract",
            objectiveType = QuestObjectiveType.MINING,
            objectiveTarget = "minecraft:iron_ore",
            targetAmount = 5L,
            rewardCoins = 100L,
            maxCompletions = 1,
            expiresAt = expiresSoon,
            idempotencyKey = expKey,
            nowOverride = now
        )
        assertTrue(first.success, first.message)

        // Retry with same idempotencyKey AFTER expiresAt has passed -> must replay, NOT fail on expiresAt!
        val replayAfterExpiry = service.publishEscrowedContract(
            issuerType = QuestIssuerType.PLAYER,
            issuerUuid = issuer,
            title = "Replayable Expiring Contract",
            objectiveType = QuestObjectiveType.MINING,
            objectiveTarget = "minecraft:iron_ore",
            targetAmount = 5L,
            rewardCoins = 100L,
            maxCompletions = 1,
            expiresAt = expiresSoon,
            idempotencyKey = expKey,
            nowOverride = expiresSoon.plusSeconds(10)
        )
        assertTrue(replayAfterExpiry.success, replayAfterExpiry.message)
        assertEquals(first.data!!.contractId, replayAfterExpiry.data!!.contractId)
        assertEquals("idempotent replay", replayAfterExpiry.message)

        // Insert an already-expired OPEN row directly to verify listOpenContracts filters expires_at > NOW()
        val expiredContractId = UUID.randomUUID()
        db!!.dbQuery {
            val conn = connection
            conn.prepareStatement(
                """
                INSERT INTO quest_contracts (
                    contract_id, contract_key, issuer_type, issuer_uuid, title,
                    objective_type, objective_target, target_amount, reward_coins,
                    escrowed_coins, remaining_escrow_coins, max_completions, completed_count,
                    per_account_limit, status, expires_at
                ) VALUES (?, NULL, 'PLAYER', ?, 'Already Expired', 'MINING', 'minecraft:stone', 1, 10, 10, 10, 1, 0, 1, 'OPEN', NOW() - INTERVAL '1 minute')
                """.trimIndent()
            ).use { stmt ->
                stmt.setObject(1, expiredContractId)
                stmt.setObject(2, issuer)
                stmt.executeUpdate()
            }
        }
        val openList = service.listOpenContracts(limit = 500)
        assertFalse(openList.any { it.contractId == expiredContractId })
        assertTrue(service.listOpenContracts(limit = 2).size <= 2)

        // Fill up to MAX_ACTIVE_CONTRACTS_PER_ISSUER (currently 1 active from `first`)
        repeat(QuestContractService.MAX_ACTIVE_CONTRACTS_PER_ISSUER - 1) { idx ->
            val res = service.publishEscrowedContract(
                issuerType = QuestIssuerType.PLAYER,
                issuerUuid = issuer,
                title = "Cap Filler #$idx",
                objectiveType = QuestObjectiveType.MINING,
                objectiveTarget = "minecraft:iron_ore",
                targetAmount = 5L,
                rewardCoins = 10L,
                maxCompletions = 1,
                expiresAt = now.plusSeconds(3600),
                nowOverride = now
            )
            assertTrue(res.success, res.message)
        }

        val overCap = service.publishEscrowedContract(
            issuerType = QuestIssuerType.PLAYER,
            issuerUuid = issuer,
            title = "Over Cap Contract",
            objectiveType = QuestObjectiveType.MINING,
            objectiveTarget = "minecraft:iron_ore",
            targetAmount = 5L,
            rewardCoins = 10L,
            maxCompletions = 1,
            expiresAt = now.plusSeconds(3600),
            nowOverride = now
        )
        assertFalse(overCap.success, "Per-issuer active contract cap must reject contracts above MAX_ACTIVE_CONTRACTS_PER_ISSUER")
    }

    @Test
    fun `INV-QST-001 concurrent accept and non-settling partial progress under FOR SHARE vs completion under FOR UPDATE`() = runBlocking {
        val issuer = UUID.randomUUID()
        users.upsertOnJoin(issuer, "ShareIssuer")
        db!!.dbQuery {
            val conn = connection
            SuitEconomyApi.creditLocked(conn, issuer, 100_000L)
        }
        val contract = service.publishEscrowedContract(
            issuerType = QuestIssuerType.PLAYER,
            issuerUuid = issuer,
            title = "Concurrent Partial Progress",
            objectiveType = QuestObjectiveType.MINING,
            objectiveTarget = "minecraft:iron_ore",
            targetAmount = 10L,
            rewardCoins = 1_000L,
            maxCompletions = 2
        ).data!!

        val claimers = (1..6).map { idx ->
            UUID.randomUUID().also { users.upsertOnJoin(it, "ShareClaimer_$idx") }
        }
        val gate1 = CompletableDeferred<Unit>()
        val accepts = coroutineScope {
            claimers.map { c ->
                async(Dispatchers.IO) {
                    gate1.await()
                    service.acceptContract(contract.contractId, c)
                }
            }.also { gate1.complete(Unit) }.awaitAll()
        }
        assertTrue(accepts.all { it.success })

        // Concurrent partial progress (FOR SHARE)
        val gate2 = CompletableDeferred<Unit>()
        val partials = coroutineScope {
            claimers.map { c ->
                async(Dispatchers.IO) {
                    gate2.await()
                    service.recordProgressAndSettle(contract.contractId, c, 4L)
                }
            }.also { gate2.complete(Unit) }.awaitAll()
        }
        assertTrue(partials.all { it.success && it.data?.settledNow == false && it.data?.claim?.progressAmount == 4L })

        // Concurrent completion (FOR UPDATE) -> only maxCompletions=2 succeed
        val gate3 = CompletableDeferred<Unit>()
        val completions = coroutineScope {
            claimers.map { c ->
                async(Dispatchers.IO) {
                    gate3.await()
                    service.recordProgressAndSettle(contract.contractId, c, 6L)
                }
            }.also { gate3.complete(Unit) }.awaitAll()
        }
        assertEquals(2, completions.count { it.success && it.data?.settledNow == true })
        assertEquals(2_000L, claimers.sumOf { requireNotNull(users.findByUuid(it)).balance })
    }

    @Test
    fun `BK-010 NEW-001 NEW-002 NEW-008 campaign rows deserialize safely, are blocked from individual quest flows, and reject Long overflow`() {
        runBlocking {
            val council = UUID.randomUUID()
            val player = UUID.randomUUID()
            users.upsertOnJoin(council, "CampaignCouncil")
            users.upsertOnJoin(player, "CampaignPlayer")
            val budgetPort = object : EventEscrowBudgetPort {
                override suspend fun escrowedBudgetForEvent(eventId: UUID): Long = 10_000L
            }
            val campaigns = QuestCampaignService(db!!) { budgetPort }
            val parentEventId = UUID.randomUUID()

            // NEW-008: rankPayouts Long sum overflow must be rejected with IllegalArgumentException
            assertThrows(IllegalArgumentException::class.java) {
                runBlocking {
                    campaigns.createCampaignContract(
                        parentEventId = parentEventId,
                        issuerUuid = council,
                        title = "Overflow Ranked",
                        campaignMode = CampaignMode.COMPETITIVE_RANKED,
                        objectiveType = "DELIVERY",
                        objectiveTarget = "minecraft:iron_ingot",
                        targetAmount = 10L,
                        escrowedCoins = 1_000L,
                        rankPayouts = listOf(Long.MAX_VALUE, 1L)
                    )
                }
            }

            // NEW-002: RESEARCH_CONTRIBUTION (OPEN) and LOCKED_STAGE (phase 2) campaigns
            val rankedId = campaigns.createCampaignContract(
                parentEventId = parentEventId,
                issuerUuid = council,
                title = "Research Drive",
                campaignMode = CampaignMode.COMPETITIVE_RANKED,
                objectiveType = "RESEARCH_CONTRIBUTION",
                objectiveTarget = "warp_mk2",
                targetAmount = 50L,
                escrowedCoins = 1_000L,
                rankPayouts = listOf(600L, 400L)
            )
            val lockedStageId = campaigns.createCampaignContract(
                parentEventId = parentEventId,
                issuerUuid = council,
                title = "Phased Stage 2",
                campaignMode = CampaignMode.PHASED_CAMPAIGN,
                objectiveType = "DELIVERY",
                objectiveTarget = "minecraft:iron_ingot",
                targetAmount = 50L,
                escrowedCoins = 1_000L,
                phaseIndex = 2
            )
            // Backdate expires_at on rankedId to verify BK-010 rejects asExpiration = true on FACTORY_AI
            db!!.dbQuery {
                val conn = connection
                conn.prepareStatement("UPDATE quest_contracts SET expires_at = NOW() - INTERVAL '1 minute' WHERE contract_id = ?").use { st ->
                    st.setObject(1, rankedId)
                    st.executeUpdate()
                }
            }

            // listOpenContracts must NOT crash on RESEARCH_CONTRIBUTION and must hide campaign rows
            val openList = service.listOpenContracts(limit = 500)
            assertFalse(openList.any { it.contractId == rankedId || it.contractId == lockedStageId })

            // NEW-001: acceptContract blocks both OPEN and LOCKED_STAGE campaign contracts without enum crash
            assertFalse(service.acceptContract(rankedId, player).success)
            assertFalse(service.acceptContract(lockedStageId, player).success)

            // Defense-in-depth: even if a claim row existed, recordProgressAndSettle must refuse campaign rows
            db!!.dbQuery {
                val conn = connection
                conn.prepareStatement(
                    """
                    INSERT INTO quest_claims (claim_id, contract_id, claimer_uuid, progress_amount, status, payout_coins, claimed_at, paid_at)
                    VALUES (?, ?, ?, 0, 'ACTIVE', 0, NOW(), NULL)
                    """.trimIndent()
                ).use { st ->
                    st.setObject(1, UUID.randomUUID())
                    st.setObject(2, rankedId)
                    st.setObject(3, player)
                    st.executeUpdate()
                }
            }
            assertFalse(service.recordProgressAndSettle(rankedId, player, 100L).success)
            assertEquals(0L, requireNotNull(users.findByUuid(player)).balance)

            // BK-010 & NEW-001: neither issuer cancel nor third-party expiration can cancel/credit FACTORY_AI campaign
            assertFalse(service.cancelOrExpireContract(rankedId, council, asExpiration = false).success)
            assertFalse(service.cancelOrExpireContract(rankedId, player, asExpiration = true).success)
            assertEquals(0L, requireNotNull(users.findByUuid(council)).balance)

            val remaining = db!!.readOnlyJdbc { conn ->
                conn.prepareStatement("SELECT status, remaining_escrow_coins FROM quest_contracts WHERE contract_id = ?").use { st ->
                    st.setObject(1, rankedId)
                    st.executeQuery().use { rs -> rs.next(); rs.getString(1) to rs.getLong(2) }
                }
            }
            assertEquals("OPEN" to 1_000L, remaining)
        }
    }

    @Test
    fun `NEW-003 concurrent cancelOrExpireContract storm uses FOR UPDATE without 40P01 deadlock and refunds strictly once`() {
        runBlocking {
            val issuer = UUID.randomUUID()
            val expirer = UUID.randomUUID()
            users.upsertOnJoin(issuer, "CancelStormIssuer")
            users.upsertOnJoin(expirer, "CancelStormExpirer")
            db!!.dbQuery {
                val conn = connection
                SuitEconomyApi.creditLocked(conn, issuer, 2_000L)
            }
            val now = Instant.now()
            val contract = service.publishEscrowedContract(
                issuerType = QuestIssuerType.PLAYER,
                issuerUuid = issuer,
                title = "Cancel Storm Contract",
                objectiveType = QuestObjectiveType.MINING,
                objectiveTarget = "minecraft:iron_ore",
                targetAmount = 5L,
                rewardCoins = 2_000L,
                maxCompletions = 1,
                expiresAt = now.plusSeconds(60),
                nowOverride = now
            ).data!!
            assertEquals(0L, requireNotNull(users.findByUuid(issuer)).balance)

            val gate = CompletableDeferred<Unit>()
            val outcomes = coroutineScope {
                val cancels = (1..6).map {
                    async(Dispatchers.IO) {
                        gate.await()
                        service.cancelOrExpireContract(contract.contractId, issuer, asExpiration = false, nowOverride = now.plusSeconds(10))
                    }
                }
                val expires = (1..6).map {
                    async(Dispatchers.IO) {
                        gate.await()
                        service.cancelOrExpireContract(contract.contractId, expirer, asExpiration = true, nowOverride = now.plusSeconds(120))
                    }
                }
                (cancels + expires).also { gate.complete(Unit) }.awaitAll()
            }
            assertEquals(1, outcomes.count { it.success }, "Exactly one cancel/expire must succeed without 40P01 deadlock")
            assertEquals(2_000L, requireNotNull(users.findByUuid(issuer)).balance)
            assertEquals(0L, requireNotNull(users.findByUuid(expirer)).balance)
        }
    }

    @Test
    fun `A-10 QUEST_PUBLISH gate blocks QuestCampaignService createCampaignContract and fails open when unregistered`() {
        runBlocking {
            val council = UUID.randomUUID()
            users.upsertOnJoin(council, "GateCouncil")
            val budgetPort = object : EventEscrowBudgetPort {
                override suspend fun escrowedBudgetForEvent(eventId: UUID): Long = 5_000L
            }
            val campaigns = QuestCampaignService(db!!) { budgetPort }
            val parentEventId = UUID.randomUUID()

            val trippedGate = object : OpsCircuitBreakerGate {
                override fun isTripped(gateKey: String): Boolean = gateKey == OpsCircuitBreakerGate.GATE_QUEST_PUBLISH
                override fun reasonOf(gateKey: String): String? = if (isTripped(gateKey)) "quest halt" else null
            }
            SuitCoreRuntime.capabilities.registerCapability<OpsCircuitBreakerGate>(trippedGate)
            try {
                assertThrows(IllegalStateException::class.java) {
                    runBlocking {
                        campaigns.createCampaignContract(
                            parentEventId = parentEventId,
                            issuerUuid = council,
                            title = "Blocked Campaign",
                            campaignMode = CampaignMode.GLOBAL_COOP,
                            objectiveType = "DELIVERY",
                            objectiveTarget = "minecraft:iron_ingot",
                            targetAmount = 10L,
                            escrowedCoins = 1_000L
                        )
                    }
                }
                val count = db!!.readOnlyJdbc { conn ->
                    conn.prepareStatement("SELECT COUNT(*) FROM quest_contracts WHERE parent_event_id = ?").use { st ->
                        st.setObject(1, parentEventId)
                        st.executeQuery().use { rs -> rs.next(); rs.getInt(1) }
                    }
                }
                assertEquals(0, count)
            } finally {
                SuitCoreRuntime.capabilities.unregister(OpsCircuitBreakerGate::class.java, trippedGate)
            }

            // Fail-open when OpsCircuitBreakerGate capability is absent
            val createdId = campaigns.createCampaignContract(
                parentEventId = parentEventId,
                issuerUuid = council,
                title = "Allowed Campaign",
                campaignMode = CampaignMode.GLOBAL_COOP,
                objectiveType = "DELIVERY",
                objectiveTarget = "minecraft:iron_ingot",
                targetAmount = 10L,
                escrowedCoins = 1_000L
            )
            assertNotNull(createdId)
        }
    }

    @Test
    fun `H-11 M-12 QuestLiveTracker drain prevents lost wake-up and disconnect clears online tracking`() {
        // H-11 lost wake-up test: mid-drain delta addition re-triggers follow-up drain
        val playerUuid = UUID.randomUUID()
        val contractId = UUID.randomUUID()
        val key = playerUuid to contractId
        val pendingMap = java.util.concurrent.ConcurrentHashMap<Pair<UUID, UUID>, java.util.concurrent.atomic.AtomicLong>()
        val inFlight = java.util.concurrent.ConcurrentHashMap.newKeySet<Pair<UUID, UUID>>()
        var drainedTotal = 0L
        var launches = 0
        var active = true

        lateinit var stepFn: (() -> Unit) -> Unit
        stepFn = { onFinally ->
            launches++
            val taken = pendingMap[key]?.getAndSet(0L) ?: 0L
            drainedTotal += taken
            if (launches == 1) {
                // Simulate concurrent block break arriving while first drain is in flight BEFORE onFinally runs
                QuestLiveTracker.enqueuePendingDeltaAndDrain(
                    key = key,
                    delta = 3L,
                    pendingMap = pendingMap,
                    inFlightSet = inFlight,
                    shouldContinue = { active },
                    launchDrain = stepFn
                )
            }
            onFinally()
        }
        QuestLiveTracker.enqueuePendingDeltaAndDrain(
            key = key,
            delta = 2L,
            pendingMap = pendingMap,
            inFlightSet = inFlight,
            shouldContinue = { active },
            launchDrain = stepFn
        )
        assertEquals(2, launches)
        assertEquals(5L, drainedTotal)
        assertTrue(inFlight.isEmpty())

        // M-12 disconnect removes onlinePlayers mark so stale refreshes are ignored
        QuestLiveTracker.markPlayerOnline(playerUuid)
        assertTrue(QuestLiveTracker.isPlayerOnlineForTest(playerUuid))
        QuestLiveTracker.clearPlayer(playerUuid)
        assertFalse(QuestLiveTracker.isPlayerOnlineForTest(playerUuid))
    }

    @Test
    fun `H-10 QuestDeliveryRefundService reserves once, supports partial recovery, stale resolution, and news_quest V4 rollback parity`() = runBlocking {
        val handle = requireNotNull(db)
        val refunds = QuestDeliveryRefundService(handle)
        val owner = UUID.randomUUID()
        users.upsertOnJoin(owner, "QuestRefundOwner")

        val refundId = refunds.recordRefundAvailable(
            ownerUuid = owner,
            contractId = null,
            itemId = "minecraft:iron_ingot",
            quantity = 10,
            reason = "test_overflow"
        )
        assertEquals(Triple(1, 10, 0), refunds.summarizeForOwner(owner))

        val r1 = requireNotNull(refunds.reserveNextAvailable(owner))
        assertEquals(refundId, r1.refundId)
        assertEquals(Triple(0, 0, 1), refunds.summarizeForOwner(owner))

        // Partial delivery (4 of 10) leaves 6 AVAILABLE
        assertTrue(refunds.finishDelivery(refundId, r1.deliveryToken!!, deliveredQuantity = 4))
        assertEquals(Triple(1, 6, 0), refunds.summarizeForOwner(owner))

        // Stale recovery paths on past-reserved row
        val past = Instant.now().minusSeconds(600)
        val r2 = requireNotNull(refunds.reserveNextAvailable(owner, nowOverride = past))
        val staleEntries = refunds.findStaleDeliveries(staleThresholdMinutes = 5L)
        assertTrue(staleEntries.any { it.recordKey == refundId.toString() })

        assertTrue(
            refunds.resolveStaleDelivery(
                refundId,
                prd.minecraft.suit.core.persistence.StaleResolutionAction.REOPEN_AVAILABLE,
                minAgeMinutes = 5L
            )
        )
        assertEquals(Triple(1, 6, 0), refunds.summarizeForOwner(owner))

        val r3 = requireNotNull(refunds.reserveNextAvailable(owner))
        assertTrue(refunds.finishDelivery(refundId, r3.deliveryToken!!, deliveredQuantity = 6))
        assertEquals(Triple(0, 0, 0), refunds.summarizeForOwner(owner))

        // Explicit news_quest V4 rollback + forward re-apply parity
        val cl = Thread.currentThread().contextClassLoader
        val rbV4 = cl.getResourceAsStream("db/rollback/news_quest/V4__rollback.sql")!!.bufferedReader().use { it.readText() }
        val fwV4 = cl.getResourceAsStream("db/migration/news_quest/V4__quest_delivery_refunds.sql")!!.bufferedReader().use { it.readText() }
        handle.dbQuery {
            connection.createStatement().use { st ->
                st.execute(rbV4)
                st.execute(fwV4)
            }
        }
        refunds.recordRefundAvailable(owner, null, "minecraft:diamond", 2, "post_v4_rb")
        assertEquals(Triple(1, 2, 0), refunds.summarizeForOwner(owner))
    }

    @Test
    fun `S6-02 concurrent QuestDeliveryRefundService reserveNextAvailable claims each refund row once and respects S2-02 idempotency`() = runBlocking {
        val handle = requireNotNull(db)
        val refunds = QuestDeliveryRefundService(handle)
        val service = QuestContractService(handle)
        val owner = UUID.randomUUID()
        val issuer = UUID.randomUUID()
        users.upsertOnJoin(owner, "RefundRaceOwner")
        users.upsertOnJoin(issuer, "RefundRaceIssuer")

        // 1. 8-way concurrent reserveNextAvailable on a single AVAILABLE refund row
        val refundId = refunds.recordRefundAvailable(owner, null, "minecraft:emerald", 5, "race_test")
        val startGate = java.util.concurrent.CountDownLatch(1)
        val reservedResults = (0 until 8).map {
            async(Dispatchers.IO) {
                startGate.await()
                refunds.reserveNextAvailable(owner)
            }
        }
        startGate.countDown()
        val nonNullReserved = reservedResults.awaitAll().filterNotNull()
        assertEquals(1, nonNullReserved.size, "Only one concurrent claimer may reserve the single refund row")
        assertEquals(refundId, nonNullReserved.single().refundId)
        assertTrue(refunds.finishDelivery(refundId, nonNullReserved.single().deliveryToken!!, 5))
        assertEquals(Triple(0, 0, 0), refunds.summarizeForOwner(owner))

        // 2. S2-02: recordProgressAndSettle idempotencyKey + hasDeliveryIdempotency probe + V5 rollback parity
        handle.dbQuery {
            SuitEconomyApi.creditLocked(connection, issuer, 5_000L)
        }
        val contract = service.publishEscrowedContract(
            issuerType = QuestIssuerType.PLAYER,
            issuerUuid = issuer,
            title = "Idempotent Delivery Test",
            objectiveType = QuestObjectiveType.DELIVERY,
            objectiveTarget = "minecraft:iron_ingot",
            targetAmount = 4L,
            rewardCoins = 1_000L,
            maxCompletions = 1
        )
        assertTrue(contract.success)
        val cid = contract.data!!.contractId
        assertTrue(service.acceptContract(cid, owner).success)

        val key = UUID.randomUUID()
        assertFalse(service.hasDeliveryIdempotency(owner, key))
        val first = service.recordProgressAndSettle(cid, owner, 2L, idempotencyKey = key)
        assertTrue(first.success)
        assertTrue(service.hasDeliveryIdempotency(owner, key))
        val duplicate = service.recordProgressAndSettle(cid, owner, 2L, idempotencyKey = key)
        assertFalse(duplicate.success, "Duplicate idempotencyKey must be rejected")

        val cl = Thread.currentThread().contextClassLoader
        val rbV5 = cl.getResourceAsStream("db/rollback/news_quest/V5__rollback.sql")!!.bufferedReader().use { it.readText() }
        val fwV5 = cl.getResourceAsStream("db/migration/news_quest/V5__quest_delivery_idempotency.sql")!!.bufferedReader().use { it.readText() }
        handle.dbQuery {
            connection.createStatement().use { st ->
                st.execute(rbV5)
                st.execute(fwV5)
            }
        }
        assertFalse(service.hasDeliveryIdempotency(owner, key))
    }

    @Test
    fun `INV-QST-001 S2-02 8-way concurrent recordProgressAndSettle with identical idempotencyKey settles once and conserves reward`() = runBlocking {
        val handle = requireNotNull(db)
        val issuer = UUID.randomUUID()
        val claimer = UUID.randomUUID()
        users.upsertOnJoin(issuer, "QstRaceIssuer")
        users.upsertOnJoin(claimer, "QstRaceClaimer")
        handle.dbQuery {
            SuitEconomyApi.creditLocked(connection, issuer, 5_000L)
        }

        val contract = service.publishEscrowedContract(
            issuerType = QuestIssuerType.PLAYER,
            issuerUuid = issuer,
            title = "8-Way Idempotent Delivery",
            objectiveType = QuestObjectiveType.DELIVERY,
            objectiveTarget = "minecraft:gold_ingot",
            targetAmount = 4L,
            rewardCoins = 2_000L,
            maxCompletions = 1
        )
        assertTrue(contract.success, contract.message)
        val contractId = contract.data!!.contractId
        assertTrue(service.acceptContract(contractId, claimer).success)

        val sharedKey = UUID.randomUUID()
        val startGate = java.util.concurrent.CountDownLatch(1)
        val deferred = (0 until 8).map {
            async(Dispatchers.IO) {
                startGate.await()
                service.recordProgressAndSettle(
                    contractId = contractId,
                    claimerUuid = claimer,
                    progressDelta = 4L,
                    idempotencyKey = sharedKey
                )
            }
        }
        startGate.countDown()
        val outcomes = deferred.awaitAll()

        val winners = outcomes.filter { it.success }
        val losers = outcomes.filter { !it.success }
        assertEquals(1, winners.size, "Exactly one caller must settle under shared idempotencyKey")
        assertEquals(7, losers.size, "Remaining 7 concurrent callers must be rejected cleanly")
        assertTrue(winners.single().data!!.settledNow)
        assertTrue(service.hasDeliveryIdempotency(claimer, sharedKey))

        data class DbSnap(val issuerBal: Long, val claimerBal: Long, val status: String, val escrowLeft: Long, val idemCount: Int)
        val snap = handle.dbQuery {
            fun balanceOf(u: UUID): Long = connection.prepareStatement("SELECT balance FROM users WHERE uuid = ?").use { st ->
                st.setObject(1, u)
                st.executeQuery().use { rs ->
                    assertTrue(rs.next())
                    rs.getLong("balance")
                }
            }
            val (cStatus, cEscrow) = connection.prepareStatement(
                "SELECT status, remaining_escrow_coins FROM quest_contracts WHERE contract_id = ?"
            ).use { st ->
                st.setObject(1, contractId)
                st.executeQuery().use { rs ->
                    assertTrue(rs.next())
                    rs.getString("status") to rs.getLong("remaining_escrow_coins")
                }
            }
            val idemRows = connection.prepareStatement(
                "SELECT COUNT(*) FROM quest_delivery_idempotency WHERE claimer_uuid = ? AND idempotency_key = ?"
            ).use { st ->
                st.setObject(1, claimer)
                st.setObject(2, sharedKey)
                st.executeQuery().use { rs ->
                    assertTrue(rs.next())
                    rs.getInt(1)
                }
            }
            DbSnap(balanceOf(issuer), balanceOf(claimer), cStatus, cEscrow, idemRows)
        }
        assertEquals(3_000L, snap.issuerBal)
        assertEquals(2_000L, snap.claimerBal)
        assertEquals("COMPLETED", snap.status)
        assertEquals(0L, snap.escrowLeft)
        assertEquals(1, snap.idemCount)
    }
}
