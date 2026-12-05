package prd.minecraft.suit.mothership

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import prd.minecraft.suit.core.CoreModuleBootstrap
import prd.minecraft.suit.core.economy.SuitEconomyApi
import prd.minecraft.suit.database.DatabaseConfig
import prd.minecraft.suit.database.DatabaseHandle
import prd.minecraft.suit.database.UserRepository
import prd.minecraft.suit.vessel.VesselClass
import prd.minecraft.suit.vessel.VesselCoreModule
import prd.minecraft.suit.vessel.VesselOwnerType
import java.sql.Connection
import java.sql.DriverManager
import java.time.Instant
import java.util.UUID

class MothershipPostgresConcurrencyIntegrationTest {
    companion object {
        private var baseCfg: DatabaseConfig? = null
        private var schema: String? = null
        private var db: DatabaseHandle? = null
        private lateinit var users: UserRepository
        private lateinit var service: MothershipService

        @JvmStatic
        @BeforeAll
        fun setUp() = runBlocking {
            val cfg = DatabaseConfig.fromTestEnv()
            assumeTrue(cfg != null, "PostgreSQL test env (SUIT_TEST_DB_URL) not configured")
            val schemaName = "suit_ms_${UUID.randomUUID().toString().replace("-", "").take(12)}"
            baseCfg = cfg
            schema = schemaName
            val connected = DatabaseHandle.connect(
                cfg!!.copy(schema = schemaName),
                runMigrations = true,
                migrationSpecs = listOf(
                    CoreModuleBootstrap.MIGRATION_SPEC,
                    VesselCoreModule.MIGRATION_SPEC,
                    MothershipModule.MIGRATION_SPEC
                )
            )
            db = connected
            users = UserRepository(connected)
            service = MothershipService(connected)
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
    fun `council enforces strict 1-person-1-vote under 16-way duplicate vote storm and finalizes cleanly`() = runBlocking {
        val proposer = UUID.randomUUID()
        val voterA = UUID.randomUUID()
        val voterB = UUID.randomUUID()
        users.upsertOnJoin(proposer, "CouncilProposer")
        users.upsertOnJoin(voterA, "CouncilVoterA")
        users.upsertOnJoin(voterB, "CouncilVoterB")

        val now = Instant.now()
        val closesAt = now.plusSeconds(3600)
        val created = service.createProposal(proposer, "세율 1% 인하안", "바자 세율 1% 인하", quorumVotes = 2, closesAt = closesAt)
        assertTrue(created.success, created.message)
        val proposalId = created.data!!.proposalId

        // 16 concurrent votes from voterA must count strictly once!
        val gate = CompletableDeferred<Unit>()
        val storm = coroutineScope {
            (1..16).map {
                async(Dispatchers.IO) {
                    gate.await()
                    service.castVote(proposalId, voterA, CouncilVoteChoice.YES, nowOverride = now.plusSeconds(10))
                }
            }.also { gate.complete(Unit) }.awaitAll()
        }
        assertEquals(1, storm.count { it.success })

        assertTrue(service.castVote(proposalId, voterB, CouncilVoteChoice.YES, nowOverride = now.plusSeconds(20)).success)
        val finalized = service.finalizeProposal(proposalId, nowOverride = closesAt.plusSeconds(1))
        assertTrue(finalized.success)
        assertEquals(CouncilProposalStatus.PASSED, finalized.data!!.status)
        assertEquals(2, finalized.data!!.yesVotes)
        assertEquals(0, finalized.data!!.noVotes)
    }

    @Test
    fun `shipyard commissioning conserves balance under 10-way contention and replays idempotently`() = runBlocking {
        val buyer = UUID.randomUUID()
        users.upsertOnJoin(buyer, "ShipyardBuyer")
        db!!.dbQuery {
            val conn = connection.connection as Connection
            SuitEconomyApi.creditLocked(conn, buyer, 300_000L)
        }

        // 10 concurrent commissions at 100,000 coins each against 300,000 balance -> exactly 3 succeed
        val gate = CompletableDeferred<Unit>()
        val results = coroutineScope {
            (1..10).map { i ->
                async(Dispatchers.IO) {
                    gate.await()
                    service.commissionVessel(
                        buyerUuid = buyer,
                        ownerType = VesselOwnerType.PLAYER,
                        ownerId = buyer,
                        vesselClass = VesselClass.PERSONAL_CRAFT,
                        displayName = "Skiff #$i",
                        hullTier = 1,
                        costCoins = 100_000L,
                        idempotencyKey = UUID.randomUUID()
                    )
                }
            }.also { gate.complete(Unit) }.awaitAll()
        }

        val winners = results.filter { it.success }
        assertEquals(3, winners.size, "Exactly 3 commissions must fit inside 300,000 coin balance")
        assertEquals(0L, requireNotNull(users.findByUuid(buyer)).balance)

        // Idempotent replay does not charge again and returns the original vessel
        val firstOrder = winners.first().data!!
        val replay = service.commissionVessel(
            buyerUuid = buyer,
            ownerType = VesselOwnerType.PLAYER,
            ownerId = buyer,
            vesselClass = VesselClass.PERSONAL_CRAFT,
            displayName = firstOrder.order.displayName,
            hullTier = 1,
            costCoins = 100_000L,
            idempotencyKey = firstOrder.order.idempotencyKey
        )
        assertTrue(replay.success)
        assertTrue(replay.data!!.idempotentReplay)
        assertEquals(firstOrder.vessel.vesselUuid, replay.data!!.vessel.vesselUuid)
    }

    @Test
    fun `MothershipHubService mounts public civic services cleanly`() {
        val hub = InMemoryMothershipHubService()
        hub.mountService(MothershipHubMount(MothershipHubServiceKind.BAZAAR, "suit-economy", "모선 바자", "/bazaar"))
        hub.mountService(MothershipHubMount(MothershipHubServiceKind.RESEARCH_LAB, "suit-research", "모선 연구소", "/research"))
        assertTrue(hub.isMounted(MothershipHubServiceKind.BAZAAR))
        assertTrue(hub.isMounted(MothershipHubServiceKind.RESEARCH_LAB))
        assertEquals(2, hub.mountedServices().size)
    }
}
