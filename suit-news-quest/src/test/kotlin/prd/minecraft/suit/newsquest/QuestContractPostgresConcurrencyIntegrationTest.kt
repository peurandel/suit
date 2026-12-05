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
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import prd.minecraft.suit.core.CoreModuleBootstrap
import prd.minecraft.suit.core.economy.SuitEconomyApi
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
            val conn = connection.connection as Connection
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
            val conn = connection.connection as Connection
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
            val conn = connection.connection as Connection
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

        // AUD-42: Cross-issuer idempotency key reuse must fail cleanly (not replay issuerA's contract!)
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
        assertFalse(crossIssuer.success)
    }
}
