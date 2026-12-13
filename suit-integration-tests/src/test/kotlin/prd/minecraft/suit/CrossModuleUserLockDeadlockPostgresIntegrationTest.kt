package prd.minecraft.suit

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import prd.minecraft.suit.bazaar.BazaarService
import prd.minecraft.suit.bazaar.EconomyModule
import prd.minecraft.suit.combat.CombatBallisticsModule
import prd.minecraft.suit.config.DynamicParameterRegistry
import prd.minecraft.suit.core.CoreModuleBootstrap
import prd.minecraft.suit.core.authz.SuitAuthzEngine
import prd.minecraft.suit.core.module.CapabilityRegistry
import prd.minecraft.suit.core.module.registerCapability
import prd.minecraft.suit.core.persistence.MothershipTreasuryPort
import prd.minecraft.suit.database.UserRepository
import prd.minecraft.suit.discord.DiscordAccountLinkService
import prd.minecraft.suit.discord.DiscordModule
import prd.minecraft.suit.exosuit.ExosuitModule
import prd.minecraft.suit.exosuit.SuitArmoryService
import prd.minecraft.suit.exosuit.SuitDockService
import prd.minecraft.suit.exosuit.SuitPartRegistry
import prd.minecraft.suit.exosuit.SuitService
import prd.minecraft.suit.guildships.GuildShipService
import prd.minecraft.suit.guildships.GuildShipsModule
import prd.minecraft.suit.mothership.MothershipModule
import prd.minecraft.suit.mothership.MothershipService
import prd.minecraft.suit.mothership.MothershipTreasuryService
import prd.minecraft.suit.newsquest.NewsQuestModule
import prd.minecraft.suit.newsquest.QuestContractService
import prd.minecraft.suit.newsquest.QuestIssuerType
import prd.minecraft.suit.newsquest.QuestObjectiveType
import prd.minecraft.suit.ops.OpsModule
import prd.minecraft.suit.ops.OpsSanctionService
import prd.minecraft.suit.ops.SanctionType
import prd.minecraft.suit.planets.PlanetSecuritySnapshotCache
import prd.minecraft.suit.planets.PlanetsModule
import prd.minecraft.suit.planets.SecurityLawConfig
import prd.minecraft.suit.planets.SecurityStandingService
import prd.minecraft.suit.research.ResearchContributionSource
import prd.minecraft.suit.research.ResearchModule
import prd.minecraft.suit.research.ResearchService
import prd.minecraft.suit.social.SocialModule
import prd.minecraft.suit.social.SocialService
import prd.minecraft.suit.social.SocialSnapshotCache
import prd.minecraft.suit.storage.StorageModule
import prd.minecraft.suit.storage.StorageResourceKind
import prd.minecraft.suit.storage.StorageService
import prd.minecraft.suit.vessel.VesselClass
import prd.minecraft.suit.vessel.VesselCoordinates
import prd.minecraft.suit.vessel.VesselCoreModule
import prd.minecraft.suit.vessel.VesselOwnerType
import prd.minecraft.suit.vessel.VesselService
import prd.minecraft.suit.zone.ZoneBounds
import prd.minecraft.suit.zone.ZoneProtectionModule
import prd.minecraft.suit.zone.ZoneService
import prd.minecraft.suit.zone.ZoneSnapshotCache
import prd.minecraft.suit.zone.ZoneType
import java.time.Duration
import java.time.Instant
import java.util.UUID
import prd.minecraft.suit.bazaar.claimAllAvailableCoinSettlements
import prd.minecraft.suit.bazaar.creditBalance
import prd.minecraft.suit.bazaar.instantBuy
import prd.minecraft.suit.bazaar.instantSell
import prd.minecraft.suit.bazaar.placeBuyOrder
import prd.minecraft.suit.bazaar.placeSellOrder
import prd.minecraft.suit.bazaar.registerItem
import prd.minecraft.suit.social.createGuild
import prd.minecraft.suit.zone.configureShieldParams
import prd.minecraft.suit.zone.createRootZone
import prd.minecraft.suit.zone.rechargeShieldBattery

/**
 * Verifies INV-MOD-003 / INV-CNC-002 global lock DAG (`users FOR NO KEY UPDATE` -> `mothership_treasury` ->
 * `guilds` -> `zones` -> module tables) across ALL 15 standalone modules contending concurrently on the same
 * shared `users` / `mothership_treasury` rows without PostgreSQL 40P01 deadlocks (`AUD-40`, `BK-139`, `RS-004`).
 */
class CrossModuleUserLockDeadlockPostgresIntegrationTest {

    @Test
    fun `real 15-module cross-service contention on shared users row produces zero 40P01 deadlocks and conserves balance`() = runBlocking {
        val allSpecs = listOf(
            CoreModuleBootstrap.MIGRATION_SPEC,
            SocialModule.MIGRATION_SPEC,
            ZoneProtectionModule.MIGRATION_SPEC,
            CombatBallisticsModule.MIGRATION_SPEC,
            EconomyModule.MIGRATION_SPEC,
            StorageModule.MIGRATION_SPEC,
            VesselCoreModule.MIGRATION_SPEC,
            MothershipModule.MIGRATION_SPEC,
            ResearchModule.MIGRATION_SPEC,
            NewsQuestModule.MIGRATION_SPEC,
            OpsModule.MIGRATION_SPEC,
            DiscordModule.MIGRATION_SPEC,
            ExosuitModule.MIGRATION_SPEC,
            GuildShipsModule.MIGRATION_SPEC,
            PlanetsModule.MIGRATION_SPEC
        )

        SuitAuthzEngine.registerCoreNamespaces()
        OpsModule.registerZanzibarNamespaces()
        SuitAuthzEngine.validateSchemasFailClosed()

        try {
            IsolatedPostgresSchema.openOrSkip("suit_lockdag", migrationSpecs = allSpecs, maxPoolSize = 16).use { env ->
                val db = env.handle
                DynamicParameterRegistry.loadFromDatabase(db)
                SuitPartRegistry.loadFromDatabaseOrFallback(db)

                val caps = CapabilityRegistry()
                val treasury = MothershipTreasuryService(db)
                caps.registerCapability<MothershipTreasuryPort>(treasury)

                val users = UserRepository(db)
                val socialCache = SocialSnapshotCache()
                val social = SocialService(db, socialCache)
                val zoneCache = ZoneSnapshotCache()
                val zone = ZoneService(db, zoneCache)
                val bazaar = BazaarService(db)
                val armory = SuitArmoryService(db)
                val suitService = SuitService(db)
                val dockService = SuitDockService(db)
                val storage = StorageService(db)
                val research = ResearchService(db)
                val vessel = VesselService(db)
                val mothership = MothershipService(db, vessel)
                val quests = QuestContractService(db)
                val guildShips = GuildShipService(db)
                val opsSanctions = OpsSanctionService(db)
                val discordLinks = DiscordAccountLinkService(db)
                val fineLaw = SecurityLawConfig(
                    orbitalSecurityEnabled = true,
                    fineSinkMode = "TREASURY",
                    fineBaseCoinsPer100Milli = 1_000L,
                    fineEscalationFactor = 1.0,
                    fineDailyCapMilli = 20_000,
                    fineCooldownSeconds = 0L
                )
                val securityStanding = SecurityStandingService(
                    db = db,
                    snapshotCache = PlanetSecuritySnapshotCache(),
                    capabilities = caps,
                    lawProvider = { fineLaw }
                )

                val actor = UUID.randomUUID()
                val rivalLeader = UUID.randomUUID()
                users.upsertOnJoin(actor, "DagActor")
                users.upsertOnJoin(rivalLeader, "DagRival")

                val initialBalance = 10_000_000L
                bazaar.creditBalance(actor, initialBalance)
                assertTrue(securityStanding.adminSetStanding(rivalLeader, actor, -5_000, "dag seed standing").success)
                treasury.deposit("SEED_RESERVE", 100_000L, rivalLeader, null, "seed reserve")

                val guild = requireNotNull(social.createGuild(actor, "DagLockGuild", "DLG").data)
                val rivalGuild = requireNotNull(social.createGuild(rivalLeader, "DagRivalGuild", "DRG").data)

                val ship = requireNotNull(
                    zone.createRootZone(
                        actorUuid = actor,
                        isAdmin = false,
                        rawZoneKey = "dag_lock_ship",
                        rawDisplayName = "DAG Lock Ship",
                        zoneType = ZoneType.GUILD_SHIP,
                        dimensionId = "minecraft:overworld",
                        bounds = ZoneBounds.Aabb3D(7000, 0, 7000, 7064, 128, 7064),
                        ownerGuildId = guild.guildId
                    ).data
                )
                val rivalShip = requireNotNull(
                    zone.createRootZone(
                        actorUuid = rivalLeader,
                        isAdmin = false,
                        rawZoneKey = "dag_rival_ship",
                        rawDisplayName = "DAG Rival Ship",
                        zoneType = ZoneType.GUILD_SHIP,
                        dimensionId = "minecraft:overworld",
                        bounds = ZoneBounds.Aabb3D(7200, 0, 7200, 7264, 128, 7264),
                        ownerGuildId = rivalGuild.guildId
                    ).data
                )
                assertTrue(zone.configureShieldParams(actor, true, ship.zoneId, 100_000L, 100L, false).success)

                val cargo = storage.ensureMothershipPersonalContainer(actor, defaultSlots = 64)
                val nodeKey = "dag_lock_node_${UUID.randomUUID().toString().take(8)}"
                assertTrue(
                    research.createNode(
                        nodeKey = nodeKey,
                        seasonId = "s_dag",
                        tier = 1,
                        requiredPoints = 100_000L,
                        minUnlockAt = Instant.now(),
                        maxDonationRatio = 1.0
                    ).success
                )
                assertTrue(research.activateNode(nodeKey).success)

                val itemIds = (1..4).map { "minecraft:titanium_ingot_$it" }
                itemIds.forEach { bazaar.registerItem(it, "Titanium $it", "METALS") }

                // Seed a SELL order filled by rival so actor has an AVAILABLE COIN settlement to claim concurrently (AUD-40)
                val sellItem = "minecraft:coin_claim_ingot"
                bazaar.registerItem(sellItem, "Coin Claim Ingot", "METALS")
                bazaar.creditBalance(rivalLeader, 500_000L)
                requireNotNull(bazaar.placeSellOrder(actor, sellItem, quantity = 10, unitPrice = 1_000L))
                requireNotNull(bazaar.instantBuy(rivalLeader, sellItem, requestedQuantity = 10, maxUnitPrice = 2_000L))

                // Pre-mint & deliver 3 suits for SuitDockService.dockSuit contention (AUD-32 requires DELIVERED) and 3 vessels for VesselService.executeWarp
                val dockSuits = (1..3).map {
                    val minted = suitService.mintSuit(actor)
                    val delivery = requireNotNull(suitService.reserveSuitDelivery(actor, minted.suitUuid))
                    assertTrue(suitService.finishSuitDelivery(minted.suitUuid, delivery.deliveryToken, delivered = true))
                    minted
                }
                val warpVessels = (1..3).map { i ->
                    requireNotNull(
                        vessel.registerVessel(
                            vesselClass = VesselClass.PERSONAL_CRAFT,
                            ownerType = VesselOwnerType.PLAYER,
                            ownerId = actor,
                            displayName = "DagWarp#$i",
                            hullTier = 1,
                            maxFuel = 2_000L,
                            initialFuel = 2_000L
                        ).data
                    )
                }

                val gate = CompletableDeferred<Unit>()
                val outcomes = coroutineScope {
                    // Net delta (positive = spent, negative = credited)
                    val bazaarJobs = itemIds.map { itemId ->
                        async<Long>(Dispatchers.IO) {
                            gate.await()
                            val order = requireNotNull(bazaar.placeBuyOrder(actor, itemId, quantity = 10, unitPrice = 1_000L))
                            assertTrue(order.id > 0L)
                            10_000L
                        }
                    }
                    val coinClaimJobs = (1..3).map {
                        async<Long>(Dispatchers.IO) {
                            gate.await()
                            val (_, coinsClaimed) = bazaar.claimAllAvailableCoinSettlements(actor)
                            -coinsClaimed
                        }
                    }
                    val armoryJobs = (1..4).map {
                        async<Long>(Dispatchers.IO) {
                            gate.await()
                            val res = requireNotNull(
                                armory.purchaseCoreAndReserve(
                                    buyerUuid = actor,
                                    corePartId = "core_standard_mk1",
                                    priceOverride = 25_000L,
                                    idempotencyKey = UUID.randomUUID()
                                )
                            )
                            res.core.purchasePrice
                        }
                    }
                    val shieldJobs = (1..4).map {
                        async<Long>(Dispatchers.IO) {
                            gate.await()
                            val res = zone.rechargeShieldBattery(
                                actorUuid = actor,
                                isAdmin = false,
                                zoneId = ship.zoneId,
                                requestedHp = 10L
                            )
                            assertTrue(res.success, "Shield recharge failed: ${res.message}")
                            res.data!!.costPaid
                        }
                    }
                    val storageJobs = (1..4).map { slot ->
                        async<Long>(Dispatchers.IO) {
                            gate.await()
                            val res = storage.depositEntry(
                                containerUuid = cargo.containerUuid,
                                actorUuid = actor,
                                slotIndex = slot,
                                resourceKind = StorageResourceKind.ITEM_STACK,
                                resourceKey = "minecraft:iron_ingot",
                                payloadBytes = "{}".toByteArray(),
                                quantity = 1,
                                isAuthorized = true
                            )
                            assertTrue(res.success, "Storage deposit failed: ${res.message}")
                            0L
                        }
                    }
                    val researchJobs = (1..4).map { idx ->
                        async<Long>(Dispatchers.IO) {
                            gate.await()
                            val res = research.addProgress(
                                nodeKey = nodeKey,
                                actorUuid = actor,
                                sourceType = ResearchContributionSource.INGAME_RESOURCE,
                                pointsDelta = 100L,
                                receiptId = "dag-receipt-$idx-${UUID.randomUUID()}"
                            )
                            assertTrue(res.success, "Research progress failed: ${res.message}")
                            0L
                        }
                    }
                    val mothershipJobs = (1..3).map { idx ->
                        async<Long>(Dispatchers.IO) {
                            gate.await()
                            val res = mothership.commissionVessel(
                                buyerUuid = actor,
                                ownerType = VesselOwnerType.PLAYER,
                                ownerId = actor,
                                vesselClass = VesselClass.PERSONAL_CRAFT,
                                displayName = "DagSkiff#$idx",
                                hullTier = 1,
                                costCoins = 50_000L,
                                idempotencyKey = UUID.randomUUID()
                            )
                            assertTrue(res.success, "Mothership commission failed: ${res.message}")
                            50_000L
                        }
                    }
                    val questJobs = (1..3).map { idx ->
                        async<Long>(Dispatchers.IO) {
                            gate.await()
                            val res = quests.publishEscrowedContract(
                                issuerType = QuestIssuerType.PLAYER,
                                issuerUuid = actor,
                                title = "DAG Quest #$idx",
                                objectiveType = QuestObjectiveType.DELIVERY,
                                objectiveTarget = "minecraft:iron_ingot",
                                targetAmount = 10L,
                                rewardCoins = 5_000L,
                                maxCompletions = 2,
                                perAccountLimit = 1,
                                idempotencyKey = UUID.randomUUID()
                            )
                            assertTrue(res.success, "Quest publish failed: ${res.message}")
                            10_000L
                        }
                    }
                    val vesselWarpJobs = warpVessels.mapIndexed { idx, v ->
                        async<Long>(Dispatchers.IO) {
                            gate.await()
                            val res = vessel.executeWarp(
                                actorUuid = actor,
                                vesselUuid = v.vesselUuid,
                                destination = VesselCoordinates("suit:frontier_dag", 100.0 * (idx + 1), 64.0, 0.0),
                                cooldown = Duration.ofMinutes(5)
                            )
                            assertTrue(res.success, "Vessel warp failed: ${res.message}")
                            0L
                        }
                    }
                    val duelJobs = (1..2).map {
                        async<Long>(Dispatchers.IO) {
                            gate.await()
                            val res = guildShips.proposeDuel(
                                proposerUuid = actor,
                                challengerGuildId = guild.guildId,
                                defenderGuildId = rivalGuild.guildId,
                                targetZoneId = rivalShip.zoneId,
                                duration = Duration.ofMinutes(15)
                            )
                            assertTrue(res.success, "GuildShip proposeDuel failed: ${res.message}")
                            0L
                        }
                    }
                    val dockJobs = dockSuits.mapIndexed { idx, s ->
                        async<Long>(Dispatchers.IO) {
                            gate.await()
                            val res = dockService.dockSuit(
                                ownerUuid = actor,
                                suitUuid = s.suitUuid,
                                dimensionId = "minecraft:overworld",
                                posX = 10.0 * idx,
                                posY = 64.0,
                                posZ = 0.0,
                                encryptionUuid = null,
                                carrierNbtJson = "{}"
                            )
                            assertTrue(res.success, "SuitDock dockSuit failed: ${res.message}")
                            0L
                        }
                    }

                    val opsJobs = (1..3).map { idx ->
                        async<Long>(Dispatchers.IO) {
                            gate.await()
                            val res = opsSanctions.issueSanction(
                                issuerUuid = null,
                                targetUuid = actor,
                                type = SanctionType.CHAT_MUTE,
                                duration = Duration.ofMinutes(15),
                                rawReason = "15-mod dag mute #$idx",
                                bypassAuthCheckForConsole = true
                            )
                            assertTrue(res.success, "Ops sanction failed: ${res.message}")
                            0L
                        }
                    }
                    val discordJobs = (1..3).map {
                        async<Long>(Dispatchers.IO) {
                            gate.await()
                            val res = discordLinks.issueOtpChallenge(actor)
                            assertTrue(res.success, "Discord OTP failed: ${res.message}")
                            0L
                        }
                    }
                    val treasuryJobs = (1..3).map { idx ->
                        async<Long>(Dispatchers.IO) {
                            gate.await()
                            val afterBal = treasury.deposit(
                                sourceTag = "DAG_PATRON",
                                amount = 2_500L,
                                actorUuid = actor,
                                referenceId = null,
                                reason = "15-mod treasury deposit #$idx"
                            )
                            assertTrue(afterBal > 0L)
                            0L
                        }
                    }
                    val planetsFineJobs = (1..3).map {
                        async<Long>(Dispatchers.IO) {
                            gate.await()
                            val res = securityStanding.payFineRecovery(
                                userUuid = actor,
                                requestedRecoverMilli = 100,
                                idempotencyKey = UUID.randomUUID()
                            )
                            assertTrue(res.success, "Planets payFineRecovery failed: ${res.message}")
                            res.data!!.coinsPaid
                        }
                    }

                    gate.complete(Unit)
                    (
                        bazaarJobs + coinClaimJobs + armoryJobs + shieldJobs + storageJobs +
                            researchJobs + mothershipJobs + questJobs + vesselWarpJobs + duelJobs + dockJobs +
                            opsJobs + discordJobs + treasuryJobs + planetsFineJobs
                        ).awaitAll()
                }

                val netDelta = outcomes.sum()
                val actualRemaining = requireNotNull(users.findByUuid(actor)).balance
                assertEquals(
                    initialBalance - netDelta,
                    actualRemaining,
                    "Cross-module balance conservation violated under 15-module shared users contention"
                )
            }
        } finally {
            SuitAuthzEngine.snapshotCache.clear()
            DynamicParameterRegistry.resetToDefaults()
            SuitPartRegistry.resetToDefaults()
        }
    }

    @Test
    fun `barrier Planets security and treasury contention causes no deadlock and conserves coins`() = runBlocking {
        val specs = listOf(
            CoreModuleBootstrap.MIGRATION_SPEC,
            SocialModule.MIGRATION_SPEC,
            ZoneProtectionModule.MIGRATION_SPEC,
            VesselCoreModule.MIGRATION_SPEC,
            MothershipModule.MIGRATION_SPEC,
            PlanetsModule.MIGRATION_SPEC
        )
        try {
            IsolatedPostgresSchema.openOrSkip("suit_sec_dag", migrationSpecs = specs, maxPoolSize = 16).use { env ->
                val db = env.handle
                DynamicParameterRegistry.loadFromDatabase(db)
                val caps = CapabilityRegistry()
                val treasury = MothershipTreasuryService(db)
                caps.registerCapability<MothershipTreasuryPort>(treasury)

                val users = UserRepository(db)
                val admin = UUID.randomUUID()
                val userA = UUID.randomUUID()
                users.upsertOnJoin(admin, "SecDagAdmin")
                users.upsertOnJoin(userA, "SecDagActor")

                val initialUserBalance = 10_000_000L
                db.dbQuery {
                    connection.prepareStatement(
                        "UPDATE users SET balance = ? WHERE uuid = ?"
                    ).use { st ->
                        st.setLong(1, initialUserBalance)
                        st.setObject(2, userA)
                        st.executeUpdate()
                    }
                }

                val law = SecurityLawConfig(
                    orbitalSecurityEnabled = true,
                    fineSinkMode = "TREASURY",
                    fineBaseCoinsPer100Milli = 1_000L,
                    fineEscalationFactor = 1.0,
                    fineDailyCapMilli = 20_000,
                    fineCooldownSeconds = 0L
                )
                val standing = SecurityStandingService(
                    db = db,
                    snapshotCache = PlanetSecuritySnapshotCache(),
                    capabilities = caps,
                    lawProvider = { law }
                )

                // Seed 3 statutory amnesty deals at -12.0, complete payment on 1 for probation completion contention, then move standing to -5.0 for concurrent fine recovery
                assertTrue(standing.adminSetStanding(admin, userA, -12_000, "hostile for amnesty").success)
                val deal1 = standing.openStatutoryAmnestyDeal(userA, idempotencyKey = UUID.randomUUID()).data!!
                val deal2 = standing.openStatutoryAmnestyDeal(userA, idempotencyKey = UUID.randomUUID()).data!!
                val probationDeal = standing.openStatutoryAmnestyDeal(userA, idempotencyKey = UUID.randomUUID()).data!!
                val probationStart = Instant.now()
                val probationPaid = standing.payAmnestyIndemnity(userA, probationDeal.dealId, nowOverride = probationStart)
                assertTrue(probationPaid.success, probationPaid.message)
                val balanceAfterProbationSeed = requireNotNull(users.findByUuid(userA)).balance
                val initialTreasurySeed = 100_000L
                treasury.deposit("INIT_RESERVE", initialTreasurySeed, admin, null, "seed")
                val treasuryBeforeRace = treasury.balance()
                assertTrue(standing.adminSetStanding(admin, userA, -5_000, "fine-eligible").success)

                val barrier = CompletableDeferred<Unit>()
                val completionNow = probationStart.plus(Duration.ofHours(probationDeal.probationHours.toLong() + 1L))
                val (fineSpent, amnestySpent, treasuryNetDelta) = coroutineScope {
                    val fineJobs = (1..4).map {
                        async<Long>(Dispatchers.IO) {
                            barrier.await()
                            val res = standing.payFineRecovery(userA, requestedRecoverMilli = 100, idempotencyKey = UUID.randomUUID())
                            assertTrue(res.success, "payFineRecovery failed: ${res.message}")
                            res.data!!.coinsPaid
                        }
                    }
                    val amnestyPayJobs = listOf(deal1.dealId, deal2.dealId).map { dealId ->
                        async<Long>(Dispatchers.IO) {
                            barrier.await()
                            val res = standing.payAmnestyIndemnity(userA, dealId)
                            assertTrue(res.success, "payAmnestyIndemnity failed: ${res.message}")
                            res.data!!.indemnityCoins
                        }
                    }
                    val probationJob = async(Dispatchers.IO) {
                        barrier.await()
                        val res = standing.completeAmnestyProbation(userA, probationDeal.dealId, nowOverride = completionNow)
                        assertTrue(res.success, "completeAmnestyProbation failed: ${res.message}")
                    }
                    val depositJobs = (1..4).map { idx ->
                        async<Long>(Dispatchers.IO) {
                            barrier.await()
                            treasury.deposit("PATRON_GRANT", 5_000L, userA, null, "deposit #$idx")
                            5_000L
                        }
                    }
                    val escrowJobs = (1..3).map { idx ->
                        async<Long>(Dispatchers.IO) {
                            barrier.await()
                            val ok = treasury.escrowForEvent(2_000L, userA, UUID.randomUUID(), "escrow #$idx")
                            assertTrue(ok, "escrowForEvent #$idx failed unexpectedly")
                            -2_000L
                        }
                    }

                    barrier.complete(Unit)
                    val fines = fineJobs.awaitAll().sum()
                    val amnesties = amnestyPayJobs.awaitAll().sum()
                    probationJob.await()
                    val tDelta = depositJobs.awaitAll().sum() + escrowJobs.awaitAll().sum()
                    Triple(fines, amnesties, tDelta)
                }

                val expectedUserBalance = balanceAfterProbationSeed - fineSpent - amnestySpent
                val actualUserBalance = requireNotNull(users.findByUuid(userA)).balance
                assertEquals(expectedUserBalance, actualUserBalance, "User coin conservation violated under Planets/Treasury contention")

                val expectedTreasuryBalance = treasuryBeforeRace + fineSpent + amnestySpent + treasuryNetDelta
                assertEquals(expectedTreasuryBalance, treasury.balance(), "Mothership treasury conservation violated under Planets/Treasury contention")
            }
        } finally {
            DynamicParameterRegistry.resetToDefaults()
        }
    }

    @Test
    fun `INV-AUC-001 INV-AUC-004 Auction house, BazaarTreasurySweep, and real MothershipTreasury serialize with zero 40P01 deadlocks and exact coin conservation`() = runBlocking {
        val specs = listOf(
            CoreModuleBootstrap.MIGRATION_SPEC,
            EconomyModule.MIGRATION_SPEC,
            VesselCoreModule.MIGRATION_SPEC,
            MothershipModule.MIGRATION_SPEC
        )
        try {
            IsolatedPostgresSchema.openOrSkip("suit_auc_ms_dag", migrationSpecs = specs, maxPoolSize = 16).use { env ->
                val db = env.handle
                DynamicParameterRegistry.loadFromDatabase(db)
                val caps = CapabilityRegistry()
                val treasury = MothershipTreasuryService(db)
                caps.registerCapability<MothershipTreasuryPort>(treasury)

                val users = UserRepository(db)
                val seller = UUID.randomUUID()
                val bidderA = UUID.randomUUID()
                val bidderB = UUID.randomUUID()
                val buyer = UUID.randomUUID()
                users.upsertOnJoin(seller, "AucDagSeller")
                users.upsertOnJoin(bidderA, "AucDagBidA")
                users.upsertOnJoin(bidderB, "AucDagBidB")
                users.upsertOnJoin(buyer, "AucDagBuyer")

                val bazaar = BazaarService(db, prd.minecraft.suit.bazaar.BazaarPricingConfig(tradeTaxRate = 0.02))
                bazaar.registerItem("minecraft:netherite_ingot", "네더라이트 주괴", "METALS")
                listOf(seller, bidderA, bidderB, buyer).forEach { bazaar.creditBalance(it, 1_000_000L) }

                // Seed 3 Bazaar trades (10_000 each -> 200 tax each = 600 total) and claim settlements cleanly before Auction wave
                bazaar.placeBuyOrder(bidderA, "minecraft:netherite_ingot", 30, 1_000L)
                bazaar.instantSell(seller, "minecraft:netherite_ingot", 10, 1_000L)
                bazaar.instantSell(seller, "minecraft:netherite_ingot", 10, 1_000L)
                bazaar.instantSell(seller, "minecraft:netherite_ingot", 10, 1_000L)
                bazaar.claimAllAvailableCoinSettlements(seller)
                bazaar.claimAllAvailableCoinSettlements(bidderA)

                val auction = prd.minecraft.suit.auction.AuctionService(
                    db = db,
                    capabilities = caps,
                    isSanctionedChecker = { false },
                    circuitBreakerTrippedChecker = { false to null }
                )
                val sweeper = prd.minecraft.suit.bazaar.BazaarTreasurySweepService(db, caps)

                fun mkReq(
                    owner: UUID,
                    mode: prd.minecraft.suit.auction.AuctionListingMode,
                    start: Long,
                    bin: Long?,
                    requestShowroom: Boolean = start >= 50_000L,
                    duration: prd.minecraft.suit.auction.AuctionDurationBucket = prd.minecraft.suit.auction.AuctionDurationBucket.H24
                ) = prd.minecraft.suit.auction.AuctionListRequest(
                    sellerUuid = owner,
                    idempotencyKey = UUID.randomUUID(),
                    category = prd.minecraft.suit.auction.AuctionCategory.SUIT,
                    listingMode = mode,
                    itemId = "suit:exosuit_carrier",
                    itemCount = 1,
                    itemDisplayName = "DAG 아크 슈트",
                    itemPayloadBytes = """{id:"suit:exosuit_carrier",count:1}""".toByteArray(),
                    startingPrice = start,
                    binPrice = bin,
                    duration = duration,
                    requestShowroom = requestShowroom
                )

                // Listing #1: AUCTION (24h) for concurrent placeBid race; Listing #2: BIN (24h) for buyNow; Listing #3: expiring AUCTION (12h)
                val t0 = Instant.parse("2026-12-01T00:00:00Z")
                val bidRes = auction.listItem(mkReq(seller, prd.minecraft.suit.auction.AuctionListingMode.AUCTION, 1_000L, null, requestShowroom = false), nowOverride = t0)
                assertTrue(bidRes.success, bidRes.message)
                val bidListing = bidRes.data!!
                val binRes = auction.listItem(mkReq(seller, prd.minecraft.suit.auction.AuctionListingMode.BIN, 60_000L, 60_000L, requestShowroom = true), nowOverride = t0)
                assertTrue(binRes.success, binRes.message)
                val binListing = binRes.data!!
                val expRes = auction.listItem(
                    mkReq(
                        seller,
                        prd.minecraft.suit.auction.AuctionListingMode.AUCTION,
                        50_000L,
                        null,
                        requestShowroom = true,
                        duration = prd.minecraft.suit.auction.AuctionDurationBucket.H12
                    ),
                    nowOverride = t0
                )
                assertTrue(expRes.success, expRes.message)
                val expListing = expRes.data!!
                assertTrue(auction.placeBid(expListing.listingId, bidderB, 50_000L, nowOverride = t0.plusSeconds(10)).success)

                val totalCoinsBeforeWave = listOf(seller, bidderA, bidderB, buyer).sumOf { users.findByUuid(it)!!.balance } +
                    treasury.balance() + 50_000L // 50_000 held in expListing active bid escrow

                val barrier = CompletableDeferred<Unit>()
                val directDepositTotal = coroutineScope {
                    val bidJobs = listOf(2_000L, 4_000L, 6_000L, 8_000L).mapIndexed { idx, amt ->
                        val who = if (idx % 2 == 0) bidderA else bidderB
                        async(Dispatchers.IO) {
                            barrier.await()
                            auction.placeBid(bidListing.listingId, who, amt, nowOverride = t0.plusSeconds(30))
                        }
                    }
                    val buyJob = async(Dispatchers.IO) {
                        barrier.await()
                        auction.buyNow(binListing.listingId, buyer, nowOverride = t0.plusSeconds(30))
                    }
                    val listJob = async(Dispatchers.IO) {
                        barrier.await()
                        auction.listItem(mkReq(seller, prd.minecraft.suit.auction.AuctionListingMode.BIN, 55_000L, 55_000L), nowOverride = t0.plusSeconds(30))
                    }
                    val expireJob = async(Dispatchers.IO) {
                        barrier.await()
                        auction.expireDueListings(batchSize = 20, nowOverride = expListing.expiresAt.plusSeconds(1))
                    }
                    val sweepJobs = (1..4).map {
                        async(Dispatchers.IO) {
                            barrier.await()
                            sweeper.sweepOnce(10)
                        }
                    }
                    val treasuryJobs = (1..3).map { idx ->
                        async<Long>(Dispatchers.IO) {
                            barrier.await()
                            treasury.deposit("COUNCIL_GRANT", 1_000L, seller, null, "auc dag #$idx")
                            1_000L
                        }
                    }

                    barrier.complete(Unit)
                    bidJobs.awaitAll()
                    val buyRes = buyJob.await()
                    assertTrue(buyRes.success, buyRes.message)
                    val listRes = listJob.await()
                    assertTrue(listRes.success, listRes.message)
                    expireJob.await()
                    sweepJobs.awaitAll()
                    treasuryJobs.awaitAll().sum()
                }

                // Drain any remainder sweep & verify exact 600 coins swept (zero missed trades)
                while (sweeper.sweepOnce(100).tradesSwept > 0) {}
                val sweptRowCoins = db.readOnlyJdbc { conn ->
                    conn.prepareStatement("SELECT total_swept_coins FROM bazaar_treasury_sweeps WHERE sweep_id = 'BAZAAR_MAIN'").use { st ->
                        st.executeQuery().use { rs -> rs.next(); rs.getLong(1) }
                    }
                }
                assertEquals(600L, sweptRowCoins, "All 3 Bazaar trades (200 * 3 = 600) must be swept cleanly")

                val userBalancesAfter = listOf(seller, bidderA, bidderB, buyer).sumOf { users.findByUuid(it)!!.balance }
                val activeBidEscrowAfter = db.readOnlyJdbc { conn ->
                    conn.prepareStatement("SELECT COALESCE(SUM(highest_bid), 0) FROM auction_listings WHERE status = 'ACTIVE' AND highest_bid IS NOT NULL").use { st ->
                        st.executeQuery().use { rs -> rs.next(); rs.getLong(1) }
                    }
                }
                val unclaimedAuctionCoins = db.readOnlyJdbc { conn ->
                    conn.prepareStatement("SELECT COALESCE(SUM(coin_amount), 0) FROM auction_deliveries WHERE kind = 'COIN' AND status = 'AVAILABLE'").use { st ->
                        st.executeQuery().use { rs -> rs.next(); rs.getLong(1) }
                    }
                }
                val totalAfterWave = userBalancesAfter + activeBidEscrowAfter + unclaimedAuctionCoins + treasury.balance()
                assertEquals(
                    totalCoinsBeforeWave + directDepositTotal + sweptRowCoins,
                    totalAfterWave,
                    "Global coin conservation violated across Auction + BazaarSweep + MothershipTreasury contention"
                )
            }
        } finally {
            DynamicParameterRegistry.resetToDefaults()
        }
    }
}
