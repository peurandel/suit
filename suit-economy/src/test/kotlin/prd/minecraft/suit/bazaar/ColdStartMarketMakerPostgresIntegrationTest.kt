package prd.minecraft.suit.bazaar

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
import prd.minecraft.suit.database.DatabaseConfig
import prd.minecraft.suit.database.DatabaseHandle
import prd.minecraft.suit.database.UserRepository
import java.sql.DriverManager
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference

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

        // Second cycle same day does not exceed daily budget, duplicate sell depth, or emit idle users UPDATE (D-2 WAL fix)
        val lastSeenBefore = users.findByUuid(ColdStartMarketMaker.FACTORY_AI_UUID)?.lastSeenAt
        Thread.sleep(20L)
        val second = mm.runCycle(day1)
        assertEquals(0, second.buyOrdersPlaced)
        assertEquals(0, second.sellOrdersPlaced)
        assertEquals(0L, second.buyCoinsCommitted)
        val lastSeenAfter = users.findByUuid(ColdStartMarketMaker.FACTORY_AI_UUID)?.lastSeenAt
        assertEquals(lastSeenBefore, lastSeenAfter)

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

        // System ITEM settlements (110 CANCEL_SELL_RETURN + MAKER_BUY_ITEMS) must be drained to 0 AVAILABLE!
        val leftoverAvailableItems = bazaar.listAvailableSettlementsForOwner(mmUuid, limit = 1_000)
            .filter { it.kind == SettlementKind.ITEM }
        assertEquals(0, leftoverAvailableItems.size, "runCycle must drain headless system AVAILABLE ITEM settlements")
    }

    @Test
    fun `INV-MM-001 UTC midnight rollover BUY consolidation counts only net new coins and does not starve sibling rules`() = runBlocking {
        val mutableNow = AtomicReference(Instant.parse("2026-12-05T23:55:00Z"))
        val testClock = object : Clock() {
            override fun getZone(): ZoneId = ZoneOffset.UTC
            override fun withZone(zone: ZoneId): Clock = this
            override fun instant(): Instant = mutableNow.get()
        }
        val clockedBazaar = BazaarService(requireNotNull(db), clock = testClock)

        val ironId = "minecraft:rollover_iron_${UUID.randomUUID().toString().take(8)}"
        val goldId = "minecraft:rollover_gold_${UUID.randomUUID().toString().take(8)}"
        val singleId = "minecraft:rollover_single_${UUID.randomUUID().toString().take(8)}"
        clockedBazaar.registerItem(ironId, "Rollover Iron", "METALS")
        clockedBazaar.registerItem(goldId, "Rollover Gold", "METALS")
        clockedBazaar.registerItem(singleId, "Rollover Single", "METALS")

        val mmUuid = UUID.randomUUID()
        // bidPrice = 95 for referencePrice=100, spreadBps=500
        val ironRule = MarketMakerRule(ironId, referencePrice = 100L, spreadBps = 500, targetDepth = 100, dailyBuyCoinBudget = 4_750L)
        val goldRule = MarketMakerRule(goldId, referencePrice = 100L, spreadBps = 500, targetDepth = 50, dailyBuyCoinBudget = 4_750L)
        val day1 = LocalDate.of(2026, 12, 5)
        val day2 = LocalDate.of(2026, 12, 6)

        val mmDay1 = ColdStartMarketMaker(clockedBazaar, users, listOf(ironRule, goldRule), systemUuid = mmUuid)
        val rDay1 = mmDay1.runCycle(day1)
        assertEquals(2, rDay1.buyOrdersPlaced)
        assertEquals(9_500L, rDay1.buyCoinsCommitted) // 50 iron @ 95 + 50 gold @ 95

        // Roll across UTC midnight to Day 2
        mutableNow.set(Instant.parse("2026-12-06T00:05:00Z"))
        val rDay2First = mmDay1.runCycle(day2)
        // iron carries 50 from Day 1 + adds 50 new -> consolidated Day-2 order has initial=100 @ 95 (9,500 gross, 4,750 net!)
        assertEquals(1, rDay2First.buyOrdersPlaced)
        assertEquals(4_750L, rDay2First.buyCoinsCommitted)

        // Player now fills all 50 gold on Day 2; restarted MM on Day 2 must NOT think iron spent 9,500 and starve gold!
        mutableNow.set(Instant.parse("2026-12-06T00:06:00Z"))
        val seller = UUID.randomUUID()
        users.upsertOnJoin(seller, "RolloverSeller")
        assertEquals(50, clockedBazaar.instantSell(seller, goldId, 50).filledQuantity)

        val day2Start = day2.atStartOfDay().toInstant(ZoneOffset.UTC)
        val day2End = day2.plusDays(1).atStartOfDay().toInstant(ZoneOffset.UTC)
        val dbNetDay2 = clockedBazaar.sumCommittedBuyCoinsByItem(mmUuid, day2Start, day2End)
        assertEquals(4_750L, dbNetDay2[ironId], "Carryover consolidation must subtract Day-2 CANCEL_BUY_REFUND (9500 - 4750 = 4750)")

        val restartedDay2 = ColdStartMarketMaker(clockedBazaar, users, listOf(ironRule, goldRule), systemUuid = mmUuid)
        val rDay2Second = restartedDay2.runCycle(day2)
        assertEquals(1, rDay2Second.buyOrdersPlaced, "Sibling rule gold must NOT be starved by iron's Day-1 carryover")
        assertEquals(4_750L, rDay2Second.buyCoinsCommitted)

        // Single-item rollover: 1 fill on Day 2 must only consume 95 of 6,080 Day-2 budget, not all 6,080!
        val singleMmUuid = UUID.randomUUID()
        val singleRule = MarketMakerRule(singleId, referencePrice = 100L, spreadBps = 500, targetDepth = 64, dailyBuyCoinBudget = 6_080L)
        mutableNow.set(Instant.parse("2026-12-05T23:55:00Z"))
        val singleMm = ColdStartMarketMaker(clockedBazaar, users, listOf(singleRule), systemUuid = singleMmUuid)
        assertEquals(6_080L, singleMm.runCycle(day1).buyCoinsCommitted)

        mutableNow.set(Instant.parse("2026-12-06T00:05:00Z"))
        assertEquals(1, clockedBazaar.instantSell(seller, singleId, 1).filledQuantity)
        assertEquals(95L, singleMm.runCycle(day2).buyCoinsCommitted)

        mutableNow.set(Instant.parse("2026-12-06T00:10:00Z"))
        assertEquals(10, clockedBazaar.instantSell(seller, singleId, 10).filledQuantity)
        val restartedSingle = ColdStartMarketMaker(clockedBazaar, users, listOf(singleRule), systemUuid = singleMmUuid)
        val secondRefill = restartedSingle.runCycle(day2)
        assertEquals(1, secondRefill.buyOrdersPlaced, "Single-item Day-2 budget must remain available after 1-unit carryover consolidation")
        assertEquals(950L, secondRefill.buyCoinsCommitted)
    }

    @Test
    fun `INV-MM-001 consumeAvailableItemSettlements drains AVAILABLE items without touching DELIVERING rows`() = runBlocking {
        val itemId = "minecraft:drain_item_${UUID.randomUUID().toString().take(8)}"
        bazaar.registerItem(itemId, "Drain Item", "TEST")
        val sysUuid = UUID.randomUUID()
        users.upsertOnJoin(sysUuid, "DrainSys")

        // Create 3 AVAILABLE item settlements and reserve 1 into DELIVERING
        val s1 = bazaar.createFallbackItemSettlement(sysUuid, itemId, 10, SettlementReason.CANCEL_SELL_RETURN)
        val s2 = bazaar.createFallbackItemSettlement(sysUuid, itemId, 20, SettlementReason.MAKER_BUY_ITEMS)
        val s3 = bazaar.createFallbackItemSettlement(sysUuid, itemId, 30, SettlementReason.CANCEL_SELL_RETURN)
        val reserved = bazaar.reserveItemSettlement(sysUuid, s2)
        assertTrue(reserved != null)

        val drained = bazaar.consumeAvailableItemSettlements(sysUuid, batchLimit = 500)
        assertEquals(2, drained, "Only the 2 AVAILABLE ITEM settlements must be drained")

        val allRows = bazaar.listSettlementsForOwner(sysUuid, limit = 50).associateBy { it.id }
        assertEquals(SettlementStatus.DELIVERED, allRows.getValue(s1).status)
        assertEquals(SettlementStatus.DELIVERING, allRows.getValue(s2).status, "DELIVERING row must never be auto-modified (INV-CNC-005)")
        assertEquals(SettlementStatus.DELIVERED, allRows.getValue(s3).status)
    }

    @Test
    fun `INV-MM-001 50-rule active order cap stays bounded under concurrent sweeps without skipping rules`() = runBlocking {
        val prefix = UUID.randomUUID().toString().take(8)
        val itemIds = (0 until 50).map { i -> "minecraft:cap50_${prefix}_$i" }
        itemIds.forEachIndexed { i, id -> bazaar.registerItem(id, "Cap50 #$i", "TEST") }

        val mmUuid = UUID.randomUUID()
        val rules = itemIds.map { id ->
            MarketMakerRule(id, referencePrice = 100L, spreadBps = 500, targetDepth = 5, dailyBuyCoinBudget = 10_000L)
        }
        val mm = ColdStartMarketMaker(bazaar, users, rules, systemUuid = mmUuid)
        val today = LocalDate.now(ZoneOffset.UTC)

        // Initial seed: exactly 100 active orders (50 BUY + 50 SELL = MAX_ACTIVE_ORDERS_PER_PLAYER)
        val initial = mm.runCycle(today)
        assertEquals(50, initial.buyOrdersPlaced)
        assertEquals(50, initial.sellOrdersPlaced)
        assertEquals(100, bazaar.listActiveOrdersForOwner(mmUuid, limit = 200).size)

        val buyer = UUID.randomUUID()
        users.upsertOnJoin(buyer, "Cap50Buyer")
        bazaar.creditBalance(buyer, 5_000_000L)

        // Partially fill rules #0..#9 and #49 by 1 unit each so runCycle attempts cancelOrder on all of them
        // while sweepJob concurrently sweeps the remaining 4 units on #0..#9 (triggering cancelOrder == null races).
        for (i in 0 until 10) {
            assertEquals(1, bazaar.instantBuy(buyer, itemIds[i], 1).filledQuantity)
        }
        assertEquals(1, bazaar.instantBuy(buyer, itemIds[49], 1).filledQuantity)

        val gate = CompletableDeferred<Unit>()
        coroutineScope {
            val cycleJob = async(Dispatchers.IO) {
                gate.await()
                mm.runCycle(today)
            }
            val sweepJob = async(Dispatchers.IO) {
                gate.await()
                for (i in 0 until 10) {
                    bazaar.instantBuy(buyer, itemIds[i], 4)
                }
            }
            gate.complete(Unit)
            cycleJob.await()
            sweepJob.await()
        }

        // Follow-up stabilization cycle must restore all 50 rules to full depth with <= 100 active orders and 0 leftover ITEM settlements
        mm.runCycle(today)
        val finalOrders = bazaar.listActiveOrdersForOwner(mmUuid, limit = 200)
        assertEquals(100, finalOrders.size, "All 50 rules (50 BUY + 50 SELL) must remain active at cap 100")
        val sellDepthByItem = finalOrders.filter { it.side == OrderSide.SELL }.associate { it.itemId to it.remainingAmount }
        for (id in itemIds) {
            assertEquals(5, sellDepthByItem[id], "Item $id must be restored to full targetDepth=5")
        }
        val leftoverItems = bazaar.listAvailableSettlementsForOwner(mmUuid, limit = 1_000)
            .filter { it.kind == SettlementKind.ITEM }
        assertEquals(0, leftoverItems.size)
    }
}
