package prd.minecraft.suit.bazaar

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import prd.minecraft.suit.database.DatabaseConfig
import prd.minecraft.suit.database.DatabaseHandle
import prd.minecraft.suit.database.UserRepository
import java.sql.DriverManager
import java.util.UUID

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class BazaarQueryIntegrationTest {
    private var baseConfig: DatabaseConfig? = null
    private var isolatedSchema: String? = null
    private var handle: DatabaseHandle? = null

    @BeforeAll
    fun setUp() {
        val testConfig = DatabaseConfig.fromTestEnv()
        assumeTrue(
            testConfig != null,
            "Skipping PostgreSQL query integration tests: SUIT_TEST_DB_URL / USER / PASSWORD not set"
        )
        baseConfig = testConfig
        val schemaName = "suit_q_${UUID.randomUUID().toString().replace("-", "").take(12)}"
        isolatedSchema = schemaName
        handle = DatabaseHandle.connect(testConfig!!.copy(schema = schemaName), runMigrations = true)
    }

    @AfterAll
    fun tearDown() {
        handle?.close()
        val cfg = baseConfig ?: return
        val schema = isolatedSchema ?: return
        DriverManager.getConnection(cfg.jdbcUrl, cfg.username, cfg.password).use { conn ->
            conn.createStatement().use { stmt ->
                stmt.execute("DROP SCHEMA IF EXISTS \"$schema\" CASCADE")
            }
        }
    }

    @Test
    fun `lists active items, order book summary, owner active orders, and newest-first settlements`() = runBlocking {
        val db = requireNotNull(handle)
        val users = UserRepository(db)
        val bazaar = BazaarService(db)

        val makerA = UUID.randomUUID()
        val makerB = UUID.randomUUID()
        users.upsertOnJoin(makerA, "MakerA")
        users.upsertOnJoin(makerB, "MakerB")
        bazaar.creditBalance(makerA, 100_000L)

        bazaar.registerItem("minecraft:iron_ingot", "Iron Ingot", "METALS", active = true)
        bazaar.registerItem("minecraft:coal", "Coal", "FUEL", active = false)

        val activeItems = bazaar.listActiveItems()
        assertEquals(9, activeItems.size)
        assertTrue(activeItems.any { it.itemId == "minecraft:iron_ingot" })
        assertTrue(activeItems.none { it.itemId == "minecraft:coal" })

        val emptySummary = bazaar.getOrderBookSummary("minecraft:iron_ingot")
        assertNull(emptySummary.bestBuyPrice)
        assertNull(emptySummary.bestSellPrice)
        assertEquals(0L, emptySummary.totalBuyVolume)
        assertEquals(0L, emptySummary.totalSellVolume)

        val buyOrder = requireNotNull(bazaar.placeBuyOrder(makerA, "minecraft:iron_ingot", 20, 100L))
        bazaar.placeSellOrder(makerB, "minecraft:iron_ingot", 30, 120L)

        val summary = bazaar.getOrderBookSummary("minecraft:iron_ingot")
        assertEquals(100L, summary.bestBuyPrice)
        assertEquals(120L, summary.bestSellPrice)
        assertEquals(20L, summary.totalBuyVolume)
        assertEquals(30L, summary.totalSellVolume)

        val makerAOrders = bazaar.listActiveOrdersForOwner(makerA)
        assertEquals(listOf(buyOrder.id), makerAOrders.map { it.id })

        // Create two settlements and verify newestFirst ordering
        val firstId = bazaar.createFallbackItemSettlement(
            ownerUuid = makerA,
            itemId = "minecraft:iron_ingot",
            quantity = 5,
            reason = SettlementReason.INSTANT_BUY_REMAINDER
        )
        val secondId = bazaar.createFallbackItemSettlement(
            ownerUuid = makerA,
            itemId = "minecraft:iron_ingot",
            quantity = 10,
            reason = SettlementReason.INSTANT_BUY_REMAINDER
        )
        val newestFirst = bazaar.listSettlementsForOwner(makerA, newestFirst = true)
        assertEquals(listOf(secondId, firstId), newestFirst.map { it.id })
    }
}

