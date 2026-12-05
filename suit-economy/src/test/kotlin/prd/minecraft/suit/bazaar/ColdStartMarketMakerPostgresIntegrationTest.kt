package prd.minecraft.suit.bazaar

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
}
