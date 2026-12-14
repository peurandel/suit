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
import prd.minecraft.suit.config.DynamicParameterRegistry
import prd.minecraft.suit.core.CoreModuleBootstrap
import prd.minecraft.suit.core.economy.SuitEconomyApi
import prd.minecraft.suit.database.DatabaseConfig
import prd.minecraft.suit.core.module.CapabilityRegistry
import prd.minecraft.suit.core.module.registerCapability
import prd.minecraft.suit.core.permission.SuitPermissionApi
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
        fun setUp(): Unit = runBlocking {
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
            DynamicParameterRegistry.loadFromDatabase(connected)
            DynamicParameterRegistry.updateParameter(
                db = connected,
                paramKey = "mothership.governance.master_mode",
                newValue = "PER_SERVICE",
                reason = "test setup: enable per-service governance",
                allowedTiers = null
            )
            DynamicParameterRegistry.updateParameter(
                db = connected,
                paramKey = "mothership.governance.mode.council_appointments",
                newValue = "COUNCIL",
                reason = "test setup: allow non-operator general council proposals",
                allowedTiers = null
            )
        }

        @JvmStatic
        @AfterAll
        fun tearDown() {
            DynamicParameterRegistry.resetToDefaults()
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
        val finalizedData = requireNotNull(finalized.data)
        assertEquals(CouncilProposalStatus.PASSED, finalizedData.status)
        assertEquals(2, finalizedData.yesVotes)
        assertEquals(0, finalizedData.noVotes)
    }

    @Test
    fun `shipyard commissioning conserves balance under 10-way contention and replays idempotently`() = runBlocking {
        val buyer = UUID.randomUUID()
        users.upsertOnJoin(buyer, "ShipyardBuyer")
        db!!.dbQuery {
            val conn = connection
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
        val firstOrder = requireNotNull(winners.first().data)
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
        val replayData = requireNotNull(replay.data)
        assertTrue(replayData.idempotentReplay)
        assertEquals(firstOrder.vessel.vesselUuid, replayData.vessel.vesselUuid)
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

    @Test
    fun `AUD-34 and AUD-47 shipyard scopes idempotencyKey per buyer and rejects invalid fuel or ownerType mismatches`() = runBlocking {
        val buyerA = UUID.randomUUID()
        val buyerB = UUID.randomUUID()
        users.upsertOnJoin(buyerA, "BuyerA")
        users.upsertOnJoin(buyerB, "BuyerB")
        db!!.dbQuery {
            val conn = connection
            SuitEconomyApi.creditLocked(conn, buyerA, 200_000L)
            SuitEconomyApi.creditLocked(conn, buyerB, 200_000L)
        }

        val sharedKey = UUID.randomUUID()
        val resA = service.commissionVessel(
            buyerUuid = buyerA,
            ownerType = VesselOwnerType.PLAYER,
            ownerId = buyerA,
            vesselClass = VesselClass.PERSONAL_CRAFT,
            displayName = "CraftA",
            hullTier = 1,
            costCoins = 50_000L,
            idempotencyKey = sharedKey
        )
        val resB = service.commissionVessel(
            buyerUuid = buyerB,
            ownerType = VesselOwnerType.PLAYER,
            ownerId = buyerB,
            vesselClass = VesselClass.PERSONAL_CRAFT,
            displayName = "CraftB",
            hullTier = 1,
            costCoins = 50_000L,
            idempotencyKey = sharedKey
        )
        assertTrue(resA.success, resA.message)
        assertTrue(resB.success, "Distinct buyers must succeed independently with the same idempotencyKey: ${resB.message}")
        assertTrue(resA.data!!.vessel.vesselUuid != resB.data!!.vessel.vesselUuid)
        assertEquals(150_000L, requireNotNull(users.findByUuid(buyerA)).balance)
        assertEquals(150_000L, requireNotNull(users.findByUuid(buyerB)).balance)

        // Invalid maxFuel <= 0 rejected
        val badFuel = service.commissionVessel(
            buyerUuid = buyerA,
            ownerType = VesselOwnerType.PLAYER,
            ownerId = buyerA,
            vesselClass = VesselClass.PERSONAL_CRAFT,
            displayName = "BadFuel",
            hullTier = 1,
            costCoins = 10_000L,
            maxFuel = 0L,
            idempotencyKey = UUID.randomUUID()
        )
        assertTrue(!badFuel.success)

        // Mismatched ownerType/vesselClass (GUILD owning PERSONAL_CRAFT) rejected
        val badClass = service.commissionVessel(
            buyerUuid = buyerA,
            ownerType = VesselOwnerType.GUILD,
            ownerId = UUID.randomUUID(),
            vesselClass = VesselClass.PERSONAL_CRAFT,
            displayName = "BadClass",
            hullTier = 1,
            costCoins = 10_000L,
            idempotencyKey = UUID.randomUUID()
        )
        assertTrue(!badClass.success)
    }

    @Test
    fun `AUD-15 commissionVessel for GUILD_SHIP enforces fail-closed SuitPermissionApi check`() = runBlocking {
        val buyer = UUID.randomUUID()
        val guildId = UUID.randomUUID()
        users.upsertOnJoin(buyer, "GuildShipBuyer")
        db!!.dbQuery {
            val conn = connection
            SuitEconomyApi.creditLocked(conn, buyer, 500_000L)
        }

        // 1. No SuitPermissionApi registered -> fail-closed
        val emptyCaps = CapabilityRegistry()
        val failClosedService = MothershipService(db!!, capabilities = emptyCaps)
        val noCapRes = failClosedService.commissionVessel(
            buyerUuid = buyer,
            ownerType = VesselOwnerType.GUILD,
            ownerId = guildId,
            vesselClass = VesselClass.GUILD_SHIP,
            displayName = "NoCapShip",
            hullTier = 1,
            costCoins = 100_000L,
            idempotencyKey = UUID.randomUUID()
        )
        assertTrue(!noCapRes.success, "Missing SuitPermissionApi must fail closed for GUILD_SHIP")

        // 2. SuitPermissionApi denies ZONE_MANAGE -> rejected without debit
        var allowZoneManage = false
        val caps = CapabilityRegistry()
        caps.registerCapability<SuitPermissionApi>(object : SuitPermissionApi {
            override fun areCombatAllies(actorUuid: UUID, targetUuid: UUID): Boolean = false
            override fun guildIdOf(playerUuid: UUID): UUID? = guildId
            override fun hasGuildPermission(playerUuid: UUID, targetGuildId: UUID, permissionBit: Long): Boolean =
                playerUuid == buyer && targetGuildId == guildId && allowZoneManage
        })
        val guardedService = MothershipService(db!!, capabilities = caps)
        val deniedRes = guardedService.commissionVessel(
            buyerUuid = buyer,
            ownerType = VesselOwnerType.GUILD,
            ownerId = guildId,
            vesselClass = VesselClass.GUILD_SHIP,
            displayName = "DeniedShip",
            hullTier = 1,
            costCoins = 100_000L,
            idempotencyKey = UUID.randomUUID()
        )
        assertTrue(!deniedRes.success, "Unauthorized guild member must be rejected")
        assertEquals(500_000L, requireNotNull(users.findByUuid(buyer)).balance)

        // 3. SuitPermissionApi grants ZONE_MANAGE -> succeeds
        allowZoneManage = true
        val allowedRes = guardedService.commissionVessel(
            buyerUuid = buyer,
            ownerType = VesselOwnerType.GUILD,
            ownerId = guildId,
            vesselClass = VesselClass.GUILD_SHIP,
            displayName = "AuthorizedFrigate",
            hullTier = 2,
            costCoins = 100_000L,
            idempotencyKey = UUID.randomUUID()
        )
        assertTrue(allowedRes.success, allowedRes.message)
        assertEquals(400_000L, requireNotNull(users.findByUuid(buyer)).balance)
    }
}
