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
import prd.minecraft.suit.database.UserRepository
import prd.minecraft.suit.exosuit.ExosuitModule
import prd.minecraft.suit.exosuit.SuitArmoryService
import prd.minecraft.suit.exosuit.SuitDockService
import prd.minecraft.suit.exosuit.SuitPartRegistry
import prd.minecraft.suit.exosuit.SuitService
import prd.minecraft.suit.guildships.GuildShipService
import prd.minecraft.suit.guildships.GuildShipsModule
import prd.minecraft.suit.mothership.MothershipModule
import prd.minecraft.suit.mothership.MothershipService
import prd.minecraft.suit.newsquest.NewsQuestModule
import prd.minecraft.suit.newsquest.QuestContractService
import prd.minecraft.suit.newsquest.QuestIssuerType
import prd.minecraft.suit.newsquest.QuestObjectiveType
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
import prd.minecraft.suit.bazaar.placeBuyOrder
import prd.minecraft.suit.bazaar.placeSellOrder
import prd.minecraft.suit.bazaar.registerItem
import prd.minecraft.suit.social.createGuild
import prd.minecraft.suit.zone.configureShieldParams
import prd.minecraft.suit.zone.createRootZone
import prd.minecraft.suit.zone.rechargeShieldBattery

/**
 * Verifies INV-MOD-003 / INV-CNC-002 global lock DAG (`users FOR NO KEY UPDATE` -> `guilds` -> `zones` -> module tables)
 * across ALL 12 standalone modules contending concurrently on the same shared `users` row without PostgreSQL 40P01 deadlocks
 * (`AUD-40`, `AUD-44`, `AUD-48`).
 */
class CrossModuleUserLockDeadlockPostgresIntegrationTest {

    @Test
    fun `real 12-module cross-service contention on shared users row produces zero 40P01 deadlocks and conserves balance`() = runBlocking {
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
            ExosuitModule.MIGRATION_SPEC,
            GuildShipsModule.MIGRATION_SPEC
        )

        try {
            IsolatedPostgresSchema.openOrSkip("suit_lockdag", migrationSpecs = allSpecs, maxPoolSize = 16).use { env ->
                val db = env.handle
                DynamicParameterRegistry.loadFromDatabase(db)
                SuitPartRegistry.loadFromDatabaseOrFallback(db)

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

                val actor = UUID.randomUUID()
                val rivalLeader = UUID.randomUUID()
                users.upsertOnJoin(actor, "DagActor")
                users.upsertOnJoin(rivalLeader, "DagRival")

                val initialBalance = 10_000_000L
                bazaar.creditBalance(actor, initialBalance)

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

                    gate.complete(Unit)
                    (
                        bazaarJobs + coinClaimJobs + armoryJobs + shieldJobs + storageJobs +
                            researchJobs + mothershipJobs + questJobs + vesselWarpJobs + duelJobs + dockJobs
                        ).awaitAll()
                }

                val netDelta = outcomes.sum()
                val actualRemaining = requireNotNull(users.findByUuid(actor)).balance
                assertEquals(
                    initialBalance - netDelta,
                    actualRemaining,
                    "Cross-module balance conservation violated under 12-module shared users contention"
                )
            }
        } finally {
            DynamicParameterRegistry.resetToDefaults()
            SuitPartRegistry.resetToDefaults()
        }
    }
}
