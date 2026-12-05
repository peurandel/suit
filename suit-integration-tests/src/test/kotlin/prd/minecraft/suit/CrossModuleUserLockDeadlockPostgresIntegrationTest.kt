package prd.minecraft.suit

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import prd.minecraft.suit.bazaar.BazaarService
import prd.minecraft.suit.bazaar.EconomyModule
import prd.minecraft.suit.config.DynamicParameterRegistry
import prd.minecraft.suit.core.CoreModuleBootstrap
import prd.minecraft.suit.database.DatabaseConfig
import prd.minecraft.suit.database.DatabaseHandle
import prd.minecraft.suit.database.UserRepository
import prd.minecraft.suit.exosuit.ExosuitModule
import prd.minecraft.suit.exosuit.SuitArmoryService
import prd.minecraft.suit.exosuit.SuitPartRegistry
import prd.minecraft.suit.research.ResearchContributionSource
import prd.minecraft.suit.research.ResearchModule
import prd.minecraft.suit.research.ResearchService
import prd.minecraft.suit.social.SocialModule
import prd.minecraft.suit.social.SocialService
import prd.minecraft.suit.social.SocialSnapshotCache
import prd.minecraft.suit.storage.StorageModule
import prd.minecraft.suit.storage.StorageResourceKind
import prd.minecraft.suit.storage.StorageService
import prd.minecraft.suit.zone.ZoneBounds
import prd.minecraft.suit.zone.ZoneProtectionModule
import prd.minecraft.suit.zone.ZoneService
import prd.minecraft.suit.zone.ZoneSnapshotCache
import prd.minecraft.suit.zone.ZoneType
import java.sql.DriverManager
import java.time.Instant
import java.util.UUID

/**
 * Verifies INV-MOD-003 / INV-CNC-002 global lock DAG (`users FOR NO KEY UPDATE` -> `guilds` -> `zones` -> module tables)
 * across real `:suit-economy`, `:suit-exosuit`, `:suit-zone`, `:suit-storage`, and `:suit-research` services
 * contending concurrently on the same shared `users` row without PostgreSQL 40P01 deadlocks.
 */
class CrossModuleUserLockDeadlockPostgresIntegrationTest {

    @Test
    fun `real cross-module Bazaar, Armory, ZoneShield, Storage, and Research contention produces zero 40P01 deadlocks`() = runBlocking {
        val baseCfg = DatabaseConfig.fromTestEnv()
        assumeTrue(baseCfg != null, "PostgreSQL test env (SUIT_TEST_DB_URL) not configured")

        val schemaName = "suit_lockdag_${UUID.randomUUID().toString().replace("-", "").take(12)}"
        val cfg = baseCfg!!.copy(schema = schemaName)
        val allSpecs = listOf(
            CoreModuleBootstrap.MIGRATION_SPEC,
            SocialModule.MIGRATION_SPEC,
            ZoneProtectionModule.MIGRATION_SPEC,
            EconomyModule.MIGRATION_SPEC,
            StorageModule.MIGRATION_SPEC,
            ResearchModule.MIGRATION_SPEC,
            ExosuitModule.MIGRATION_SPEC
        )

        try {
            DatabaseHandle.connect(cfg, runMigrations = true, migrationSpecs = allSpecs).use { db ->
                DynamicParameterRegistry.loadFromDatabase(db)
                SuitPartRegistry.loadFromDatabaseOrFallback(db)

                val users = UserRepository(db)
                val socialCache = SocialSnapshotCache()
                val social = SocialService(db, socialCache)
                val zoneCache = ZoneSnapshotCache()
                val zone = ZoneService(db, zoneCache)
                val bazaar = BazaarService(db)
                val armory = SuitArmoryService(db)
                val storage = StorageService(db)
                val research = ResearchService(db)

                val actor = UUID.randomUUID()
                users.upsertOnJoin(actor, "DagActor")

                val initialBalance = 5_000_000L
                bazaar.creditBalance(actor, initialBalance)

                val guild = requireNotNull(social.createGuild(actor, "DagLockGuild", "DLG").data)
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

                val itemIds = (1..6).map { "minecraft:titanium_ingot_$it" }
                itemIds.forEach { bazaar.registerItem(it, "Titanium $it", "METALS") }

                val gate = CompletableDeferred<Unit>()
                val outcomes = coroutineScope {
                    val bazaarJobs = itemIds.map { itemId ->
                        async<Long>(Dispatchers.IO) {
                            gate.await()
                            val order = requireNotNull(bazaar.placeBuyOrder(actor, itemId, quantity = 10, unitPrice = 1_000L))
                            assertTrue(order.id > 0L)
                            10_000L
                        }
                    }
                    val armoryJobs = (1..6).map {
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
                    val shieldJobs = (1..6).map {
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
                    val storageJobs = (1..6).map { slot ->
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
                    val researchJobs = (1..6).map { idx ->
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

                    gate.complete(Unit)
                    (bazaarJobs + armoryJobs + shieldJobs + storageJobs + researchJobs).awaitAll()
                }

                val totalSpent = outcomes.sum()
                val actualRemaining = requireNotNull(users.findByUuid(actor)).balance
                assertEquals(
                    initialBalance - totalSpent,
                    actualRemaining,
                    "Cross-module balance conservation violated under 30-way shared users contention"
                )
            }
        } finally {
            DriverManager.getConnection(baseCfg.jdbcUrl, baseCfg.username, baseCfg.password).use { conn ->
                conn.createStatement().use { st ->
                    st.execute("DROP SCHEMA IF EXISTS \"$schemaName\" CASCADE")
                }
            }
        }
    }
}
