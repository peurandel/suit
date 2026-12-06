package prd.minecraft.suit.bazaar.gui

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import prd.minecraft.suit.bazaar.BazaarItemRecord
import prd.minecraft.suit.bazaar.OrderBookSummary

class BazaarMarketGuiTest {

    private fun entry(id: String, name: String, category: String): Pair<BazaarItemRecord, OrderBookSummary> =
        BazaarItemRecord(itemId = id, displayName = name, category = category, active = true) to
            OrderBookSummary(itemId = id, bestBuyPrice = 90L, bestSellPrice = 100L, totalBuyVolume = 10, totalSellVolume = 20)

    @Test
    fun `filterEntries routes dedicated and custom DB categories cleanly and supports case-insensitive search`() {
        val sample = listOf(
            entry("minecraft:diamond", "티타늄 코어", "EXOSUIT_PARTS"),
            entry("minecraft:redstone", "플라즈마 셀", "AMMO_FUEL"),
            entry("minecraft:iron_ingot", "나노 합금", "MATERIALS"),
            entry("minecraft:amethyst_shard", "나노 카트리지", "GENERAL"),
            entry("minecraft:ender_pearl", "워프 코일", "VESSEL_CUSTOM")
        )

        assertEquals(5, BazaarMarketGui.filterEntries(sample, BazaarMarketGui.CATEGORY_ALL, null).size)
        assertEquals(
            listOf("minecraft:diamond"),
            BazaarMarketGui.filterEntries(sample, BazaarMarketGui.CATEGORY_EXOSUIT_PARTS, null).map { it.first.itemId }
        )
        assertEquals(
            listOf("minecraft:redstone"),
            BazaarMarketGui.filterEntries(sample, BazaarMarketGui.CATEGORY_AMMO_FUEL, null).map { it.first.itemId }
        )
        assertEquals(
            listOf("minecraft:iron_ingot"),
            BazaarMarketGui.filterEntries(sample, BazaarMarketGui.CATEGORY_MATERIALS, null).map { it.first.itemId }
        )
        // Custom DB category ("VESSEL_CUSTOM") is automatically surfaced under GENERAL + ALL
        assertEquals(
            listOf("minecraft:amethyst_shard", "minecraft:ender_pearl"),
            BazaarMarketGui.filterEntries(sample, BazaarMarketGui.CATEGORY_GENERAL, null).map { it.first.itemId }
        )
        // Search matches display name, itemId, and custom category name
        assertEquals(
            listOf("minecraft:iron_ingot", "minecraft:amethyst_shard"),
            BazaarMarketGui.filterEntries(sample, BazaarMarketGui.CATEGORY_ALL, "나노").map { it.first.itemId }
        )
        assertEquals(
            listOf("minecraft:ender_pearl"),
            BazaarMarketGui.filterEntries(sample, BazaarMarketGui.CATEGORY_ALL, "vessel_custom").map { it.first.itemId }
        )
    }

    @Test
    fun `grid layout, instant buy capacity, and slippage bounds match GUI v2 specification`() {
        assertEquals(28, BazaarMarketGui.CATALOG_GRID_SLOTS.size)
        assertEquals(listOf(1, 16, 64, 128, 256), BazaarMarketGui.BUY_AMOUNTS.map { it.first })
        assertEquals(listOf(1, 16, 64, 128, 256), BazaarMarketGui.SELL_AMOUNTS.map { it.first })
        assertEquals(2304, BazaarMarketGui.maxInstantBuyCapacity(64))
        assertEquals(576, BazaarMarketGui.maxInstantBuyCapacity(16))
        assertEquals(36, BazaarMarketGui.maxInstantBuyCapacity(1))
        assertEquals(105L, BazaarMarketGui.computeBuySlippageCap(100L))
        assertEquals(95L, BazaarMarketGui.computeSellSlippageFloor(100L))
        assertTrue(BazaarMarketGui.CATALOG_GRID_SLOTS.none { it in BazaarMarketGui.DIVIDER_SLOTS })
    }
}
