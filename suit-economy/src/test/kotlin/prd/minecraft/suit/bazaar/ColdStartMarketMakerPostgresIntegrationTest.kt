package prd.minecraft.suit.bazaar

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import prd.minecraft.suit.core.CoreModuleBootstrap
import prd.minecraft.suit.database.DatabaseConfig
import prd.minecraft.suit.database.DatabaseHandle
import prd.minecraft.suit.database.UserRepository
import java.sql.DriverManager
import java.time.LocalDate
import java.util.UUID

class ColdStartMarketMakerPostgresIntegrationTest {
    companion object {
        private var baseCfg: DatabaseConfig? = null
        private var schema: String? = null
        private var db: DatabaseHandle? = null
        private lateinit var users: UserRepository
        private lateinit var bazaar: BazaarService

        @JvmStatic
        @BeforeAll
        fun setUp() = runBlocking {
            val cfg = DatabaseConfig.fromTestEnv()
            assumeTrue(cfg != null, "PostgreSQL test env (SUIT_TEST_DB_URL) not configured")
            val schemaName = "suit_mm_${UUID.randomUUID().toString().replace("-", "").take(12)}"
            baseCfg = cfg
            schema = schemaName
            val connected = DatabaseHandle.connect(
                cfg!!.copy(schema = schemaName),
                runMigrations = true,
                migrationSpecs = listOf(CoreModuleBootstrap.MIGRATION_SPEC, EconomyModule.MIGRATION_SPEC)
            )
            db = connected
            users = UserRepository(connected)
            bazaar = BazaarService(connected)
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
    fun `ColdStartMarketMaker seeds bid-ask liquidity, enforces daily coin budget, and serves instant player trades`() = runBlocking {
        bazaar.registerItem("minecraft:iron_ingot", "Iron Ingot", "METALS")
        val rule = MarketMakerRule(
            itemId = "minecraft:iron_ingot",
            referencePrice = 100L,
            spreadBps = 500, // bid=95, ask=105
            targetDepth = 20,
            dailyBuyCoinBudget = 1_000L // caps buy qty at floor(1000 / 95) = 10
        )
        assertEquals(95L, rule.bidPrice)
        assertEquals(105L, rule.askPrice)

        val mm = ColdStartMarketMaker(bazaar, users, listOf(rule))
        val day1 = LocalDate.of(2026, 12, 5)
        val first = mm.runCycle(day1)
        assertEquals(1, first.buyOrdersPlaced)
        assertEquals(1, first.sellOrdersPlaced)
        assertEquals(950L, first.buyCoinsCommitted) // 10 * 95 <= 1000 hard cap
        assertEquals(20, first.sellUnitsPosted)

        // Second cycle same day does not exceed daily budget or duplicate sell depth
        val second = mm.runCycle(day1)
        assertEquals(0, second.buyOrdersPlaced)
        assertEquals(0, second.sellOrdersPlaced)
        assertEquals(0L, second.buyCoinsCommitted)

        // Real player instantBuy fills directly against Factory AI SELL liquidity
        val player = UUID.randomUUID()
        users.upsertOnJoin(player, "CbtPlayer")
        bazaar.creditBalance(player, 10_000L)
        val buyOutcome = bazaar.instantBuy(player, "minecraft:iron_ingot", 5)
        assertEquals(5, buyOutcome.filledQuantity)
        assertEquals(525L, buyOutcome.totalSpent) // 5 * 105

        // Real player instantSell fills directly against Factory AI BUY liquidity
        val sellOutcome = bazaar.instantSell(player, "minecraft:iron_ingot", 4)
        assertEquals(4, sellOutcome.filledQuantity)
        assertTrue(sellOutcome.totalEarned > 0L)
    }

    @Test
    fun `AUD-04 AUD-39 8-way concurrent runCycle respects per-item cap, consolidates orders below 100, and recycles SELL proceeds`() = runBlocking {
        // AUD-39 BigDecimal overflow safety
        val hugeRule = MarketMakerRule("minecraft:netherite_block", referencePrice = 1_000_000_000_000_000L, spreadBps = 500)
        assertEquals(950_000_000_000_000L, hugeRule.bidPrice)
        assertEquals(1_050_000_000_000_000L, hugeRule.askPrice)

        bazaar.registerItem("minecraft:copper_ingot", "Copper Ingot", "METALS")
        bazaar.registerItem("minecraft:gold_ingot", "Gold Ingot", "METALS")
        val mmUuid = UUID.randomUUID()
        val copperRule = MarketMakerRule("minecraft:copper_ingot", referencePrice = 100L, spreadBps = 500, targetDepth = 10, dailyBuyCoinBudget = 1_000L)
        val goldRule = MarketMakerRule("minecraft:gold_ingot", referencePrice = 100L, spreadBps = 500, targetDepth = 10, dailyBuyCoinBudget = 1_000L)
        val mm = ColdStartMarketMaker(bazaar, users, listOf(copperRule, goldRule), systemUuid = mmUuid)
        val today = LocalDate.now(java.time.ZoneOffset.UTC)

        // 8-way concurrent runCycle must never double-mint or exceed 1000 per item
        val reports = kotlinx.coroutines.coroutineScope {
            (1..8).map {
                async(kotlinx.coroutines.Dispatchers.IO) { mm.runCycle(today) }
            }.awaitAll()
        }
        val totalBuyCommitted = reports.sumOf { it.buyCoinsCommitted }
        assertEquals(1_900L, totalBuyCommitted, "2 items * 10 * 95 = 1900 exact committed coins under 8-way race")

        // Repeated partial 1-unit instantBuy + runCycle (110 cycles > MAX_ACTIVE_ORDERS_PER_PLAYER=100) must consolidate orders and recycle SELL proceeds
        val buyer = UUID.randomUUID()
        users.upsertOnJoin(buyer, "MmBuyer")
        bazaar.creditBalance(buyer, 1_000_000L)
        repeat(110) {
            val buy = bazaar.instantBuy(buyer, "minecraft:copper_ingot", 1)
            assertEquals(1, buy.filledQuantity)
            mm.runCycle(today)
        }
        val activeOrders = bazaar.listActiveOrdersForOwner(mmUuid, limit = 200)
        assertTrue(activeOrders.size <= 4, "Order consolidation must keep active orders <= 4, got ${activeOrders.size}")
        assertTrue(bazaar.getBalance(mmUuid) > 0L, "SELL proceeds must be recycled into systemUuid balance")

        // New ColdStartMarketMaker instance (simulating server restart on same UTC day) preserves DB-backed daily budget!
        val restartedMm = ColdStartMarketMaker(bazaar, users, listOf(copperRule, goldRule), systemUuid = mmUuid)
        val seller = UUID.randomUUID()
        users.upsertOnJoin(seller, "MmSeller")
        assertEquals(10, bazaar.instantSell(seller, "minecraft:copper_ingot", 10).filledQuantity)
        val afterRestart = restartedMm.runCycle(today)
        assertEquals(0, afterRestart.buyOrdersPlaced, "Restarted MM must not exceed dailyBuyCoinBudget=1000 (950 already spent)")
    }
}
