package prd.minecraft.suit

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import prd.minecraft.suit.auction.AuctionCategory
import prd.minecraft.suit.auction.AuctionDurationBucket
import prd.minecraft.suit.auction.AuctionListRequest
import prd.minecraft.suit.auction.AuctionListingMode
import prd.minecraft.suit.auction.AuctionService
import prd.minecraft.suit.bazaar.*
import prd.minecraft.suit.config.DynamicParameterRegistry
import prd.minecraft.suit.core.CoreModuleBootstrap
import prd.minecraft.suit.core.SuitCoreRuntime
import prd.minecraft.suit.core.command.SuitClaimCommand
import prd.minecraft.suit.core.event.SuitEventBus
import prd.minecraft.suit.core.module.CapabilityRegistry
import prd.minecraft.suit.core.module.SuitModuleContext
import prd.minecraft.suit.core.module.SuitModuleRegistry
import prd.minecraft.suit.core.registry.SuitContentRegistry
import prd.minecraft.suit.database.DatabaseConfig
import prd.minecraft.suit.database.DatabaseHandle
import prd.minecraft.suit.database.UserRepository
import prd.minecraft.suit.exosuit.ExosuitAuctionInspector
import prd.minecraft.suit.exosuit.ExosuitCarrierItem
import prd.minecraft.suit.exosuit.ExosuitModule
import prd.minecraft.suit.exosuit.ExosuitModuleBootstrap
import prd.minecraft.suit.exosuit.SuitArmoryService
import prd.minecraft.suit.exosuit.SuitCarrierCodec
import prd.minecraft.suit.exosuit.SuitPartRegistry
import prd.minecraft.suit.exosuit.SuitService
import prd.minecraft.suit.newsquest.NewsQuestModule
import prd.minecraft.suit.newsquest.NewsQuestModuleBootstrap
import prd.minecraft.suit.newsquest.QuestDeliveryRefundService
import prd.minecraft.suit.storage.StorageModule
import prd.minecraft.suit.storage.StorageModuleBootstrap
import prd.minecraft.suit.storage.StorageService
import java.sql.DriverManager
import java.sql.Timestamp
import java.time.Instant
import java.util.UUID

/**
 * Cross-module `/claim` (`UnifiedClaimPort`) aggregation & safety verification (`INV-CLM-001`, `INV-CNC-005`).
 */
class UnifiedClaimIntegrationTest {

    private val schemasToDrop = mutableListOf<String>()

    companion object {
        @JvmStatic
        @org.junit.jupiter.api.BeforeAll
        fun bootstrapMinecraft() {
            net.minecraft.SharedConstants.tryDetectVersion()
            net.minecraft.server.Bootstrap.bootStrap()
            net.minecraft.core.registries.BuiltInRegistries.DATA_COMPONENT_INITIALIZERS
                .build(net.minecraft.data.registries.VanillaRegistries.createWorldLookup())
                .forEach { it.apply() }
        }
    }

    @AfterEach
    fun tearDown() {
        DynamicParameterRegistry.resetToDefaults()
        SuitPartRegistry.resetToDefaults()
        val base = DatabaseConfig.fromTestEnv() ?: return
        DriverManager.getConnection(base.jdbcUrl, base.username, base.password).use { conn ->
            conn.createStatement().use { st ->
                for (schema in schemasToDrop) {
                    runCatching { st.execute("DROP SCHEMA IF EXISTS \"$schema\" CASCADE") }
                }
            }
        }
        schemasToDrop.clear()
    }

    @Test
    fun `INV-CLM-001 UnifiedClaimPort aggregates bazaar, auction, cargo, exosuit, and quest-refund while never auto-reissuing DELIVERING stale rows`() = runBlocking {
        val base = DatabaseConfig.fromTestEnv()
        assumeTrue(base != null, "SUIT_TEST_DB_* must be set")
        val schema = "suit_uclaim_${UUID.randomUUID().toString().replace("-", "").take(10)}"
        schemasToDrop.add(schema)

        val specs = listOf(
            CoreModuleBootstrap.MIGRATION_SPEC,
            EconomyModule.MIGRATION_SPEC,
            StorageModule.MIGRATION_SPEC,
            ExosuitModule.MIGRATION_SPEC,
            NewsQuestModule.MIGRATION_SPEC
        )
        DatabaseHandle.connect(base!!.copy(schema = schema, maxPoolSize = 12), runMigrations = true, migrationSpecs = specs).use { db ->
            DynamicParameterRegistry.loadFromDatabase(db)
            SuitPartRegistry.loadFromDatabaseOrFallback(db)

            val caps = CapabilityRegistry()
            val ctx = object : SuitModuleContext {
                override val registry = SuitModuleRegistry()
                override val capabilities = caps
                override val events = SuitEventBus { SuitCoreRuntime.ioScope }
                override val content = SuitContentRegistry()
            }
            EconomyModuleBootstrap().onInitialize(ctx)
            StorageModuleBootstrap().onInitialize(ctx)
            ExosuitModuleBootstrap().onInitialize(ctx)
            NewsQuestModuleBootstrap().onInitialize(ctx)

            val users = UserRepository(db)
            val actor = UUID.randomUUID()
            val counterparty = UUID.randomUUID()
            users.upsertOnJoin(actor, "ClaimHero")
            users.upsertOnJoin(counterparty, "CounterParty")

            // 1. Seed Bazaar settlements: 1 AVAILABLE COIN (+9,800), 1 AVAILABLE ITEM, 1 DELIVERING stale ITEM
            val bazaar = BazaarService(db, BazaarPricingConfig(tradeTaxRate = 0.02))
            bazaar.registerItem("minecraft:diamond", "다이아몬드")
            bazaar.creditBalance(actor, 500_000L)
            bazaar.creditBalance(counterparty, 500_000L)
            requireNotNull(bazaar.placeSellOrder(actor, "minecraft:diamond", 10, 1_000L))
            requireNotNull(bazaar.instantBuy(counterparty, "minecraft:diamond", 10, 1_000L))

            requireNotNull(bazaar.placeBuyOrder(actor, "minecraft:diamond", 5, 500L))
            requireNotNull(bazaar.instantSell(counterparty, "minecraft:diamond", 5, 500L))

            requireNotNull(bazaar.placeBuyOrder(actor, "minecraft:diamond", 2, 400L))
            requireNotNull(bazaar.instantSell(counterparty, "minecraft:diamond", 2, 400L))
            val latestBazaarItemId = db.readOnlyJdbc { conn ->
                conn.prepareStatement(
                    "SELECT id FROM bazaar_settlements WHERE owner_uuid = ? AND kind = 'ITEM' AND status = 'AVAILABLE' ORDER BY id DESC LIMIT 1"
                ).use { st ->
                    st.setObject(1, actor)
                    st.executeQuery().use { rs -> rs.next(); rs.getLong(1) }
                }
            }
            assertNotNull(bazaar.reserveItemSettlement(actor, latestBazaarItemId))

            // 2. Seed Auction deliveries: 1 AVAILABLE COIN (+9,800), 1 AVAILABLE ITEM, 1 DELIVERING stale ITEM
            val auction = AuctionService(
                db = db,
                capabilities = caps,
                isSanctionedChecker = { false },
                circuitBreakerTrippedChecker = { false to null }
            )
            val sellListing = auction.listItem(
                AuctionListRequest(
                    sellerUuid = actor,
                    idempotencyKey = UUID.randomUUID(),
                    category = AuctionCategory.TOOL_ARMOR,
                    listingMode = AuctionListingMode.BIN,
                    itemId = "minecraft:netherite_sword",
                    itemCount = 1,
                    itemDisplayName = "영광의 검",
                    itemPayloadBytes = """{id:"minecraft:netherite_sword",count:1}""".toByteArray(),
                    startingPrice = 10_000L,
                    binPrice = 10_000L,
                    duration = AuctionDurationBucket.H12
                )
            ).data!!
            assertTrue(auction.buyNow(sellListing.listingId, counterparty).success)

            repeat(2) { idx ->
                val buyListing = auction.listItem(
                    AuctionListRequest(
                        sellerUuid = counterparty,
                        idempotencyKey = UUID.randomUUID(),
                        category = AuctionCategory.MISC,
                        listingMode = AuctionListingMode.BIN,
                        itemId = "minecraft:nether_star",
                        itemCount = 1,
                        itemDisplayName = "별 #$idx",
                        itemPayloadBytes = """{id:"minecraft:nether_star",count:1}""".toByteArray(),
                        startingPrice = 2_000L,
                        binPrice = 2_000L,
                        duration = AuctionDurationBucket.H12
                    )
                ).data!!
                assertTrue(auction.buyNow(buyListing.listingId, actor).success)
            }
            val staleAuctionItemId = auction.listAvailableItemDeliveries(actor).last().deliveryId
            assertNotNull(auction.reserveItemDelivery(actor, staleAuctionItemId))

            // 3. Seed Cargo storage_deliveries: 1 AVAILABLE, 1 DELIVERING stale
            val storage = StorageService(db)
            val container = storage.ensureMothershipPersonalContainer(actor, defaultSlots = 64)
            db.dbQuery {
                val conn = connection
                val availId = UUID.randomUUID()
                val staleId = UUID.randomUUID()
                val nowTs = Timestamp.from(Instant.now())
                conn.prepareStatement(
                    """
                    INSERT INTO storage_deliveries (
                        delivery_id, entry_id, container_uuid, actor_uuid, resource_kind, resource_key, payload_bytes,
                        initial_quantity, quantity, status, delivery_token, reserved_at, created_at
                    ) VALUES (?, NULL, ?, ?, 'ITEM_STACK', 'minecraft:iron_ingot', ?::bytea, 3, 3, 'AVAILABLE', NULL, NULL, ?)
                    """.trimIndent()
                ).use { st ->
                    st.setObject(1, availId)
                    st.setObject(2, container.containerUuid)
                    st.setObject(3, actor)
                    st.setBytes(4, ByteArray(0))
                    st.setTimestamp(5, nowTs)
                    st.executeUpdate()
                }
                conn.prepareStatement(
                    """
                    INSERT INTO storage_deliveries (
                        delivery_id, entry_id, container_uuid, actor_uuid, resource_kind, resource_key, payload_bytes,
                        initial_quantity, quantity, status, delivery_token, reserved_at, created_at
                    ) VALUES (?, NULL, ?, ?, 'ITEM_STACK', 'minecraft:gold_ingot', ?::bytea, 2, 2, 'DELIVERING', ?, ?, ?)
                    """.trimIndent()
                ).use { st ->
                    st.setObject(1, staleId)
                    st.setObject(2, container.containerUuid)
                    st.setObject(3, actor)
                    st.setBytes(4, ByteArray(0))
                    st.setObject(5, UUID.randomUUID())
                    st.setTimestamp(6, nowTs)
                    st.setTimestamp(7, nowTs)
                    st.executeUpdate()
                }
            }

            // 4. Seed Exosuit suits (1 AVAILABLE, 1 DELIVERING) + armory_deliveries (1 AVAILABLE, 1 DELIVERING)
            val suitSvc = SuitService(db)
            suitSvc.mintSuit(actor)
            val suitStale = suitSvc.mintSuit(actor)
            assertNotNull(suitSvc.reserveSuitDelivery(actor, suitStale.suitUuid))

            val armorySvc = SuitArmoryService(db)
            val coreAvail = requireNotNull(armorySvc.purchaseCoreAndReserve(actor, "core_standard_mk1"))
            assertNotNull(armorySvc.finishArmoryDelivery(coreAvail.delivery.deliveryId, coreAvail.delivery.deliveryToken, 0))
            assertNotNull(armorySvc.purchaseCoreAndReserve(actor, "core_standard_mk1"))

            // 5. Seed NewsQuest quest_delivery_refunds (1 DELIVERING stale + 1 AVAILABLE)
            val questRefundSvc = QuestDeliveryRefundService(db)
            questRefundSvc.recordRefundAvailable(actor, null, "minecraft:emerald", 2, "stale refund")
            assertNotNull(questRefundSvc.reserveNextAvailable(actor))
            questRefundSvc.recordRefundAvailable(actor, null, "minecraft:diamond", 4, "available refund")

            // Aggregate via UnifiedClaimPort (/claim)
            val totals = SuitClaimCommand.collectUnifiedSummaries(db, actor, caps)
            assertEquals(listOf("bazaar", "auction", "cargo", "exosuit", "quest-refund"), totals.entries.map { it.first.domainId })

            val byDomain = totals.entries.associate { it.first.domainId to it.second }
            assertEquals(1, byDomain["bazaar"]!!.availableItemCount)
            assertEquals(9_800L, byDomain["bazaar"]!!.availableCoinAmount)
            assertEquals(1, byDomain["bazaar"]!!.staleDeliveringCount)

            assertEquals(1, byDomain["auction"]!!.availableItemCount)
            assertEquals(9_800L, byDomain["auction"]!!.availableCoinAmount)
            assertEquals(1, byDomain["auction"]!!.staleDeliveringCount)

            assertEquals(1, byDomain["cargo"]!!.availableItemCount)
            assertEquals(0L, byDomain["cargo"]!!.availableCoinAmount)
            assertEquals(1, byDomain["cargo"]!!.staleDeliveringCount)

            assertEquals(2, byDomain["exosuit"]!!.availableItemCount)
            assertEquals(0L, byDomain["exosuit"]!!.availableCoinAmount)
            assertEquals(2, byDomain["exosuit"]!!.staleDeliveringCount)

            assertEquals(1, byDomain["quest-refund"]!!.availableItemCount)
            assertEquals(0L, byDomain["quest-refund"]!!.availableCoinAmount)
            assertEquals(1, byDomain["quest-refund"]!!.staleDeliveringCount)

            assertEquals(6, totals.totalAvailableItems)
            assertEquals(19_600L, totals.totalAvailableCoins)
            assertEquals(6, totals.totalStaleDelivering)

            // Re-reading NEVER mutates or auto-reissues DELIVERING stale rows (INV-CLM-001)
            val secondRead = SuitClaimCommand.collectUnifiedSummaries(db, actor, caps)
            assertEquals(totals.totalAvailableItems, secondRead.totalAvailableItems)
            assertEquals(totals.totalAvailableCoins, secondRead.totalAvailableCoins)
            assertEquals(totals.totalStaleDelivering, secondRead.totalStaleDelivering)
        }
    }

    @Test
    fun `S2-01 auction listing via ExosuitAuctionInspector transfers active suit ownership and logs suit_events on buyNow`() = runBlocking {
        val base = DatabaseConfig.fromTestEnv()
        assumeTrue(base != null, "SUIT_TEST_DB_* must be set")
        val schema = "suit_s201_${UUID.randomUUID().toString().replace("-", "").take(10)}"
        schemasToDrop.add(schema)

        val specs = listOf(
            CoreModuleBootstrap.MIGRATION_SPEC,
            EconomyModule.MIGRATION_SPEC,
            ExosuitModule.MIGRATION_SPEC
        )
        DatabaseHandle.connect(base!!.copy(schema = schema, maxPoolSize = 12), runMigrations = true, migrationSpecs = specs).use { db ->
            DynamicParameterRegistry.loadFromDatabase(db)
            SuitPartRegistry.loadFromDatabaseOrFallback(db)

            val caps = CapabilityRegistry()
            val ctx = object : SuitModuleContext {
                override val registry = SuitModuleRegistry()
                override val capabilities = caps
                override val events = SuitEventBus { SuitCoreRuntime.ioScope }
                override val content = SuitContentRegistry()
            }
            EconomyModuleBootstrap().onInitialize(ctx)
            ExosuitModuleBootstrap().onInitialize(ctx)

            val users = UserRepository(db)
            val seller = UUID.randomUUID()
            val buyer = UUID.randomUUID()
            users.upsertOnJoin(seller, "SuitSeller")
            users.upsertOnJoin(buyer, "SuitBuyer")

            val bazaar = BazaarService(db, BazaarPricingConfig())
            bazaar.creditBalance(seller, 100_000L)
            bazaar.creditBalance(buyer, 100_000L)

            val suitSvc = SuitService(db)
            val minted = suitSvc.mintSuit(seller)
            val res = requireNotNull(suitSvc.reserveSuitDelivery(seller, minted.suitUuid))
            assertTrue(suitSvc.finishSuitDelivery(minted.suitUuid, res.deliveryToken, delivered = true))

            val carrierData = ExosuitCarrierItem.buildCarrierDataFromReservation(res, nowMs = 1_000L)
            val carrierStack = net.minecraft.world.item.ItemStack(net.minecraft.world.item.Items.NETHERITE_CHESTPLATE)
            SuitCarrierCodec.writeToStack(carrierStack, carrierData)

            val inspection = ExosuitAuctionInspector().inspect("suit:exosuit_carrier", carrierStack)
            assertTrue(inspection.accepted, inspection.rejectReason)
            val parsedSpec = com.google.gson.JsonParser.parseString(inspection.specSummaryJson).asJsonObject
            assertEquals(minted.suitUuid.toString(), parsedSpec.get("suitUuid")?.asString)

            val auction = AuctionService(
                db = db,
                capabilities = caps,
                isSanctionedChecker = { false },
                circuitBreakerTrippedChecker = { false to null }
            )
            val listRes = auction.listItem(
                AuctionListRequest(
                    sellerUuid = seller,
                    idempotencyKey = UUID.randomUUID(),
                    category = AuctionCategory.SUIT,
                    listingMode = AuctionListingMode.BIN,
                    itemId = "suit:exosuit_carrier",
                    itemCount = 1,
                    itemDisplayName = inspection.displayName ?: "Auction Suit",
                    itemPayloadBytes = """{id:"suit:exosuit_carrier",count:1}""".toByteArray(),
                    specSummaryJson = inspection.specSummaryJson,
                    suitLoadoutCode = inspection.suitLoadoutCode,
                    cosmeticHintJson = inspection.cosmeticHintJson,
                    startingPrice = 5_000L,
                    binPrice = 5_000L,
                    duration = AuctionDurationBucket.H12
                )
            )
            assertTrue(listRes.success, listRes.message)
            val listing = listRes.data!!

            val buyRes = auction.buyNow(listing.listingId, buyer)
            assertTrue(buyRes.success, buyRes.message)

            val transferredSuit = requireNotNull(suitSvc.getSuit(minted.suitUuid))
            assertEquals(buyer, transferredSuit.ownerUuid, "Auction purchase must transfer suits.owner_uuid to buyer")

            val eventCount = db.readOnlyJdbc { conn ->
                conn.prepareStatement(
                    "SELECT COUNT(*) FROM suit_events WHERE suit_uuid = ? AND actor_uuid = ? AND detail LIKE ?"
                ).use { st ->
                    st.setObject(1, minted.suitUuid)
                    st.setObject(2, buyer)
                    st.setString(3, "Auction #${listing.listingId} ownership transfer%")
                    st.executeQuery().use { rs ->
                        rs.next()
                        rs.getInt(1)
                    }
                }
            }
            assertEquals(1, eventCount)
        }
    }
}
