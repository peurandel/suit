package prd.minecraft.suit.config

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import prd.minecraft.suit.bazaar.BazaarService
import prd.minecraft.suit.database.DatabaseConfig
import prd.minecraft.suit.database.DatabaseHandle
import prd.minecraft.suit.database.UserRepository
import prd.minecraft.suit.exosuit.SuitBakedSpec
import prd.minecraft.suit.exosuit.SuitBlueprint
import prd.minecraft.suit.exosuit.SuitBlueprintCodec
import prd.minecraft.suit.exosuit.SuitBlueprintRegistry
import prd.minecraft.suit.exosuit.SuitCarrierData
import prd.minecraft.suit.exosuit.SuitCarrierIdentity
import prd.minecraft.suit.exosuit.SuitCipherSlot
import prd.minecraft.suit.exosuit.SuitFlightState
import prd.minecraft.suit.exosuit.SuitService
import prd.minecraft.suit.thread.ServerSessionGuard
import prd.minecraft.suit.world.MothershipSafezone
import java.sql.DriverManager
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicReference

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class Phase25PostgresIntegrationTest {
    private class MutableClock(initial: Instant) : Clock() {
        private val current = AtomicReference(initial)
        override fun getZone(): ZoneId = ZoneOffset.UTC
        override fun withZone(zone: ZoneId): Clock = this
        override fun instant(): Instant = current.get()
        fun advanceSeconds(seconds: Long) {
            current.updateAndGet { it.plusSeconds(seconds) }
        }
    }

    private var baseConfig: DatabaseConfig? = null
    private var isolatedSchema: String? = null
    private var handle: DatabaseHandle? = null

    @BeforeAll
    fun setUp() {
        val cfg = DatabaseConfig.fromTestEnv()
        assumeTrue(
            cfg != null,
            "Skipping Phase 2.5 PostgreSQL integration tests: SUIT_TEST_DB_URL / USER / PASSWORD not set"
        )
        baseConfig = cfg
        val schemaName = "suit_p25_${UUID.randomUUID().toString().replace("-", "").take(12)}"
        isolatedSchema = schemaName
        handle = DatabaseHandle.connect(cfg!!.copy(schema = schemaName), runMigrations = true)
    }

    @AfterEach
    fun resetRegistriesAndServerGuard() {
        ServerSessionGuard.clearServerThread()
        DynamicParameterRegistry.resetToDefaults()
        SuitBlueprintRegistry.resetToDefaults()
    }

    @AfterAll
    fun tearDown() {
        ServerSessionGuard.clearServerThread()
        handle?.close()
        val cfg = baseConfig ?: return
        val schemaName = isolatedSchema ?: return
        DriverManager.getConnection(cfg.jdbcUrl, cfg.username, cfg.password).use { conn ->
            conn.createStatement().use { stmt ->
                stmt.execute("DROP SCHEMA IF EXISTS \"$schemaName\" CASCADE")
            }
        }
    }

    @Test
    fun `INV-THR-001 and INV-SPEC-IMMUTABLE V4 suit_blueprints import update and retirement preserve minted vintage spec without server thread DB queries`(): Unit =
        runBlocking {
            val db = requireNotNull(handle)
            val users = UserRepository(db)
            val suits = SuitService(db)

            val loaded = SuitBlueprintRegistry.loadFromDatabase(db)
            assertTrue(loaded.containsKey("standard_mk1"))

            val pilot = UUID.randomUUID()
            users.upsertOnJoin(pilot, "VintagePilot")

            val guildBpV1 = SuitBlueprint(
                blueprintId = "guild_vanguard",
                revision = 1,
                displayName = "길드 선봉 슈트",
                purchasePrice = 20_000L,
                projectionItemId = "minecraft:leather_chestplate",
                tintRgb = 0x2288FF,
                trimPattern = "minecraft:silence",
                trimMaterial = "minecraft:gold",
                bakedSpec = SuitBakedSpec(
                    maxFuel = 2_000,
                    impulseFuelCost = 30,
                    impulseHeatGain = 15.0,
                    maxHeat = 125.0,
                    passiveCoolingPerSecond = 10.0,
                    maxImpulseCharges = 3,
                    chargeRegenMs = 3_000L,
                    alpha = 0.25,
                    beta = 0.4,
                    baseThrustSpeed = 1.60,
                    verticalLift = 0.85
                ),
                active = true
            )

            val savedV1 = SuitBlueprintRegistry.registerOrUpdateBlueprint(db, guildBpV1)
            assertEquals(1, savedV1.revision)

            val mintedRecord = suits.mintSuitFromBlueprint(pilot, savedV1)
            assertEquals(1, mintedRecord.blueprintRevision)
            assertEquals(2_000, mintedRecord.maxFuel)

            // Freeze mint-time carrier snapshot (as ItemStack CUSTOM_DATA["suit"] holds)
            val mintedCarrier = SuitCarrierData(
                identity = SuitCarrierIdentity(
                    suitUuid = mintedRecord.suitUuid,
                    blueprintId = savedV1.blueprintId,
                    blueprintRevision = savedV1.revision,
                    displayName = savedV1.displayName,
                    projectionItemId = savedV1.projectionItemId,
                    tintRgb = savedV1.tintRgb,
                    trimPattern = savedV1.trimPattern,
                    trimMaterial = savedV1.trimMaterial
                ),
                bakedSpec = savedV1.bakedSpec,
                runtimeState = SuitFlightState.initial(savedV1.bakedSpec, 1_000L),
                cipher = SuitCipherSlot.UNENCRYPTED
            )

            // Revise blueprint (nerfed fuel & higher price) and then retire it
            val nerfedV2 = guildBpV1.copy(
                purchasePrice = 30_000L,
                bakedSpec = guildBpV1.bakedSpec.copy(maxFuel = 900, baseThrustSpeed = 1.05)
            )
            val savedV2 = SuitBlueprintRegistry.registerOrUpdateBlueprint(db, nerfedV2)
            assertEquals(2, savedV2.revision)
            assertTrue(SuitBlueprintRegistry.retireBlueprint(db, "guild_vanguard"))

            val encodedV2 = requireNotNull(SuitBlueprintRegistry.exportEncodedBlueprint(db, "guild_vanguard"))
            assertEquals(savedV2.copy(active = false), SuitBlueprintCodec.decode(encodedV2, active = false))

            val importedV3 = SuitBlueprintRegistry.importEncodedBlueprint(db, encodedV2)
            assertEquals(3, importedV3.revision)
            assertTrue(importedV3.active)

            // Already-minted carrier retains original rev 1 vintage spec untouched
            assertEquals(1, mintedCarrier.identity.blueprintRevision)
            assertEquals(2_000, mintedCarrier.bakedSpec.maxFuel)
            assertEquals(1.60, mintedCarrier.bakedSpec.baseThrustSpeed, 1e-9)

            // Server thread can resolve cached blueprints without DB calls, while direct dbQuery is blocked (INV-THR-001)
            ServerSessionGuard.bindServerThread(Thread.currentThread())
            assertEquals(3, SuitBlueprintRegistry.resolve("guild_vanguard")?.revision)
            assertThrows(IllegalStateException::class.java) {
                runBlocking { db.dbQuery { } }
            }
            Unit
        }

    @Test
    fun `INV-THR-001 system_parameters enforces bounds writes audit log and publishes lock-free snapshot`(): Unit =
        runBlocking {
            val db = requireNotNull(handle)
            val users = UserRepository(db)
            val councilAdmin = UUID.randomUUID()
            users.upsertOnJoin(councilAdmin, "CouncilAdmin")

            val initialSnapshot = DynamicParameterRegistry.loadFromDatabase(db)
            assertEquals(0.02, initialSnapshot.bazaarPricing.tradeTaxRate, 1e-9)
            assertEquals(0.0, initialSnapshot.bazaarPricing.storageFeeRatePerHour, 1e-9)
            assertEquals(1.0, initialSnapshot.atmosphereForDimension("minecraft:overworld").rho0, 1e-9)
            assertEquals(0.0, initialSnapshot.atmosphereForDimension("suit:unregistered_orbit").rho0, 1e-9)

            // Council tax update succeeds and appends audit log
            DynamicParameterRegistry.updateParameter(
                db = db,
                paramKey = "bazaar.trade_tax_rate",
                newValue = "0.15",
                actorUuid = councilAdmin,
                reason = "Council Tax Resolution #1"
            )
            assertEquals(0.15, DynamicParameterRegistry.snapshot().bazaarPricing.tradeTaxRate, 1e-9)

            val audits = DynamicParameterRegistry.listAuditLogs(db, "bazaar.trade_tax_rate")
            assertEquals(1, audits.size)
            assertEquals("0.02", audits.single().oldValue)
            assertEquals("0.15", audits.single().newValue)
            assertEquals(councilAdmin, audits.single().actorUuid)
            assertEquals("Council Tax Resolution #1", audits.single().reason)

            // Out-of-bounds update (max = 0.50) must be rejected without mutating DB or snapshot
            assertThrows(IllegalArgumentException::class.java) {
                runBlocking {
                    DynamicParameterRegistry.updateParameter(
                        db = db,
                        paramKey = "bazaar.trade_tax_rate",
                        newValue = "0.85",
                        actorUuid = councilAdmin,
                        reason = "Invalid spike"
                    )
                }
            }
            assertEquals(0.15, DynamicParameterRegistry.snapshot().bazaarPricing.tradeTaxRate, 1e-9)

            // Dynamic per-dimension atmosphere registration & Mothership safezone toggle
            DynamicParameterRegistry.upsertParameter(
                db = db,
                paramKey = "atmosphere.suit:titan.rho0",
                category = "ATMOSPHERE",
                accessTier = ParameterAccessTier.DEV_DEBUG,
                valueType = ParameterValueType.DOUBLE,
                paramValue = "2.4",
                minValue = "0.0",
                maxValue = "10.0",
                actorUuid = councilAdmin,
                reason = "Enable Titan dense atmosphere"
            )
            DynamicParameterRegistry.updateParameter(
                db = db,
                paramKey = "mothership.safezone.enabled",
                newValue = "false",
                actorUuid = councilAdmin,
                reason = "Mothership raid event"
            )

            ServerSessionGuard.bindServerThread(Thread.currentThread())
            val live = DynamicParameterRegistry.snapshot()
            assertEquals(2.4, live.atmosphereForDimension("suit:titan").rho0, 1e-9)
            assertFalse(MothershipSafezone.isInside("minecraft:overworld", 0.0, 0.0))
        }

    @Test
    fun `INV-CONS-001 and INV-CONS-005 and INV-CNC-001 concurrent bazaar fills during live tax and storage fee updates preserve coin conservation and DB fee bounds`(): Unit =
        runBlocking {
            val db = requireNotNull(handle)
            val users = UserRepository(db)
            val clock = MutableClock(Instant.parse("2026-11-28T00:00:00Z"))
            DynamicParameterRegistry.loadFromDatabase(db)
            val initialTaxAuditCount = DynamicParameterRegistry.listAuditLogs(db, "bazaar.trade_tax_rate").size
            val initialFeeAuditCount = DynamicParameterRegistry.listAuditLogs(db, "bazaar.storage_fee_rate_per_hour").size

            val bazaar = BazaarService(
                db = db,
                clock = clock,
                pricingProvider = { DynamicParameterRegistry.snapshot().bazaarPricing }
            )

            val admin = UUID.randomUUID()
            val sellerMaker = UUID.randomUUID()
            val buyerMaker = UUID.randomUUID()
            val taker = UUID.randomUUID()
            users.upsertOnJoin(admin, "TaxAdmin")
            users.upsertOnJoin(sellerMaker, "SellerMaker")
            users.upsertOnJoin(buyerMaker, "BuyerMaker")
            users.upsertOnJoin(taker, "ConcurrentTaker")

            bazaar.registerItem("minecraft:iron_ingot", "Iron Ingot", "METALS", active = true)
            bazaar.registerItem("minecraft:copper_ingot", "Copper Ingot", "METALS", active = true)
            bazaar.creditBalance(buyerMaker, 500_000L)
            bazaar.creditBalance(taker, 500_000L)

            // Seed 12 SELL orders (10 qty @ 100 each) and 12 BUY orders (10 qty @ 100 each)
            repeat(12) {
                bazaar.placeSellOrder(sellerMaker, "minecraft:iron_ingot", 10, 100L)
                assertNotNull(bazaar.placeBuyOrder(buyerMaker, "minecraft:copper_ingot", 10, 100L))
            }
            clock.advanceSeconds(3600L) // 1 hour aged sell orders for storage fee interaction

            val taxSchedule = listOf("0.02", "0.10", "0.25", "0.05", "0.30", "0.02")
            val storageSchedule = listOf("0.05", "0.15", "0.02", "0.20", "0.10", "0.0")
            val totalJobs = 20 // 8 instantBuy + 8 instantSell + 4 param-mutators
            val ready = CountDownLatch(totalJobs)
            val start = CountDownLatch(1)

            val buyJobs = (1..8).map {
                async(Dispatchers.IO) {
                    ready.countDown()
                    start.await()
                    bazaar.instantBuy(taker, "minecraft:iron_ingot", 15)
                }
            }
            val sellJobs = (1..8).map {
                async(Dispatchers.IO) {
                    ready.countDown()
                    start.await()
                    bazaar.instantSell(taker, "minecraft:copper_ingot", 15)
                }
            }
            val paramJobs = (0 until 4).map { idx ->
                async(Dispatchers.IO) {
                    ready.countDown()
                    start.await()
                    DynamicParameterRegistry.updateParameter(
                        db = db,
                        paramKey = "bazaar.trade_tax_rate",
                        newValue = taxSchedule[idx],
                        actorUuid = admin,
                        reason = "Live council update $idx"
                    )
                    DynamicParameterRegistry.updateParameter(
                        db = db,
                        paramKey = "bazaar.storage_fee_rate_per_hour",
                        newValue = storageSchedule[idx],
                        actorUuid = admin,
                        reason = "Live storage update $idx"
                    )
                }
            }

            ready.await()
            start.countDown()

            val buyResults = buyJobs.awaitAll()
            val sellResults = sellJobs.awaitAll()
            paramJobs.awaitAll()

            val totalBoughtQty = buyResults.sumOf { it.filledQuantity }
            val totalSoldQty = sellResults.sumOf { it.filledQuantity }
            assertEquals(120, totalBoughtQty)
            assertEquals(120, totalSoldQty)

            // Verify trade ledger fee conservation & settlement conservation
            val allTrades = buyResults.flatMap { it.trades } + sellResults.flatMap { it.trades }
            for (trade in allTrades) {
                assertTrue(trade.storageFee >= 0L)
                assertTrue(trade.tradeTax >= 0L)
                assertTrue(trade.storageFee + trade.tradeTax <= trade.totalPrice)
            }

            val sellerSettlementCoins = bazaar.listSettlementsForOwner(sellerMaker).sumOf { it.coinAmount }
            val sellTrades = buyResults.flatMap { it.trades }
            val expectedSellerProceeds = sellTrades.sumOf { it.totalPrice - it.storageFee - it.tradeTax }
            assertEquals(expectedSellerProceeds, sellerSettlementCoins)

            val buyTrades = sellResults.flatMap { it.trades }
            val expectedTakerEarned = buyTrades.sumOf { it.totalPrice - it.tradeTax }
            assertEquals(expectedTakerEarned, sellResults.sumOf { it.totalEarned })
            assertEquals(500_000L - buyResults.sumOf { it.totalSpent } + expectedTakerEarned, bazaar.getBalance(taker))

            // Audit log recorded all 8 concurrent updates cleanly
            val taxAudits = DynamicParameterRegistry.listAuditLogs(db, "bazaar.trade_tax_rate")
            val feeAudits = DynamicParameterRegistry.listAuditLogs(db, "bazaar.storage_fee_rate_per_hour")
            assertEquals(initialTaxAuditCount + 4, taxAudits.size)
            assertEquals(initialFeeAuditCount + 4, feeAudits.size)
        }
}
