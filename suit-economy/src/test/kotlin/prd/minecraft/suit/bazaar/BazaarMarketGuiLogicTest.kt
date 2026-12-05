package prd.minecraft.suit.bazaar

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import prd.minecraft.suit.bazaar.gui.BazaarMarketGui

class BazaarMarketGuiLogicTest {

    private fun entry(id: String, name: String, category: String): Pair<BazaarItemRecord, OrderBookSummary> =
        BazaarItemRecord(id, name, category, active = true) to OrderBookSummary(
            itemId = id,
            bestBuyPrice = 100L,
            bestSellPrice = 110L,
            totalBuyVolume = 64L,
            totalSellVolume = 64L
        )

    @Test
    fun `dynamic categories scale beyond 5 tabs and paginate cleanly without exceeding 54-slot bounds`() {
        val entries = (1..8).map { i ->
            entry("minecraft:item_$i", "아이템 $i", "CAT_${'A' + (i - 1)}")
        }
        val categories = BazaarMarketGui.extractCategories(entries)
        assertEquals(9, categories.size) // ALL + 8 dynamic categories
        assertEquals(BazaarMarketGui.CATEGORY_ALL, categories.first())

        val page0 = BazaarMarketGui.pageSlice(categories, 0, BazaarMarketGui.CATEGORIES_PER_PAGE)
        val page1 = BazaarMarketGui.pageSlice(categories, 1, BazaarMarketGui.CATEGORIES_PER_PAGE)
        assertEquals(2, page0.totalPages)
        assertEquals(5, page0.items.size)
        assertEquals(4, page1.items.size)
        assertTrue(BazaarMarketGui.CATEGORY_SLOTS.all { it in 0..44 })
        assertTrue(BazaarMarketGui.ITEM_GRID_SLOTS.all { it in 0..44 })
        assertEquals(35, BazaarMarketGui.ITEM_GRID_SLOTS.toSet().size)
        // Category column, divider column, and right item grid must be completely disjoint
        assertTrue((BazaarMarketGui.CATEGORY_SLOTS.toSet() intersect BazaarMarketGui.ITEM_GRID_SLOTS.toSet()).isEmpty())
        assertTrue((BazaarMarketGui.DIVIDER_SLOTS.toSet() intersect BazaarMarketGui.ITEM_GRID_SLOTS.toSet()).isEmpty())
    }

    @Test
    fun `category filter and search query narrow items and paginate 35 per page`() {
        val entries = (1..40).map { i ->
            entry("minecraft:ore_$i", "광석 $i", if (i <= 38) "ORES" else "FUEL")
        }
        val ores = BazaarMarketGui.filterEntries(entries, "ORES", "")
        assertEquals(38, ores.size)

        val p0 = BazaarMarketGui.pageSlice(ores, 0, BazaarMarketGui.ITEMS_PER_PAGE)
        val p1 = BazaarMarketGui.pageSlice(ores, 1, BazaarMarketGui.ITEMS_PER_PAGE)
        assertEquals(2, p0.totalPages)
        assertEquals(35, p0.items.size)
        assertEquals(3, p1.items.size)

        val searched = BazaarMarketGui.filterEntries(entries, BazaarMarketGui.CATEGORY_ALL, "ore_39")
        assertEquals(1, searched.size)
        assertEquals("minecraft:ore_39", searched.single().first.itemId)
    }

    @Test
    fun `instant trade preset buttons cover 1, 64, 128, 256 and preserve slippage math`() {
        assertEquals(listOf(1, 64, 128, 256), BazaarMarketGui.BUY_AMOUNTS.map { it.first })
        assertEquals(listOf(1, 64, 128, 256), BazaarMarketGui.SELL_AMOUNTS.map { it.first })
        assertEquals(105L, BazaarMarketGui.computeBuySlippageCap(100L))
        assertEquals(95L, BazaarMarketGui.computeSellSlippageFloor(100L))
    }
}
