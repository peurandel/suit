package prd.minecraft.suit.bazaar

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class BazaarReadGuardTest {

    @AfterEach
    fun tearDown() {
        BazaarReadGuard.clearAll()
    }

    @Test
    fun `activeItemCache expires negative entries after 30s and bounds spam while retaining active items`() {
        runBlocking {
            var nowMs = 1_000L
            var lookups = 0
            val activeItems = mutableSetOf("minecraft:iron_ingot", "minecraft:diamond")
            val lookup: suspend (String) -> Boolean = { id ->
                lookups++
                id in activeItems
            }

            // Positive entries remain cached across negative TTL until invalidated
            assertTrue(BazaarReadGuard.isActiveItemCached("minecraft:iron_ingot", { nowMs }, lookup))
            assertTrue(BazaarReadGuard.isActiveItemCached("minecraft:diamond", { nowMs }, lookup))
            assertEquals(2, lookups)

            // Negative entry caches for < 30_000ms and expires at exactly 30_000ms
            assertFalse(BazaarReadGuard.isActiveItemCached("suit:unknown_item", { nowMs }, lookup))
            assertEquals(3, lookups)

            nowMs += BazaarReadGuard.NEGATIVE_ACTIVE_ITEM_TTL_MS - 1L
            assertFalse(BazaarReadGuard.isActiveItemCached("suit:unknown_item", { nowMs }, lookup))
            assertEquals(3, lookups)

            nowMs += 1L
            activeItems.add("suit:unknown_item")
            assertTrue(BazaarReadGuard.isActiveItemCached("suit:unknown_item", { nowMs }, lookup))
            assertEquals(4, lookups)

            // Active entries stayed cached across the elapsed window
            nowMs += BazaarReadGuard.NEGATIVE_ACTIVE_ITEM_TTL_MS * 4L
            assertTrue(BazaarReadGuard.isActiveItemCached("minecraft:iron_ingot", { nowMs }, lookup))
            assertEquals(4, lookups)

            // Spamming invalid IDs beyond MAX_ACTIVE_ITEM_CACHE_ENTRIES never leaks and preserves active items
            for (i in 0 until BazaarReadGuard.MAX_ACTIVE_ITEM_CACHE_ENTRIES + 200) {
                assertFalse(BazaarReadGuard.isActiveItemCached("fake:spam_$i", { nowMs }, lookup))
                assertTrue(
                    BazaarReadGuard.activeItemCacheSize() <= BazaarReadGuard.MAX_ACTIVE_ITEM_CACHE_ENTRIES,
                    "activeItemCache exceeded cap: ${BazaarReadGuard.activeItemCacheSize()}"
                )
            }
            val lookupsAfterSpam = lookups
            assertTrue(BazaarReadGuard.isActiveItemCached("minecraft:iron_ingot", { nowMs }, lookup))
            assertTrue(BazaarReadGuard.isActiveItemCached("minecraft:diamond", { nowMs }, lookup))
            assertEquals(lookupsAfterSpam, lookups, "Negative spam eviction must preserve active=true items")

            // Explicit invalidation forces re-lookup for active items
            BazaarReadGuard.invalidateActiveItemCache("minecraft:iron_ingot")
            assertTrue(BazaarReadGuard.isActiveItemCached("minecraft:iron_ingot", { nowMs }, lookup))
            assertEquals(lookupsAfterSpam + 1, lookups)
        }
    }

    @Test
    fun `BazaarItemResolver rejects suit sf_weapon, sf_ammo, and nbt_storage from fungible bazaar trading`() {
        assertFalse(BazaarItemResolver.isFungibleBazaarItemId("suit:sf_weapon"))
        assertFalse(BazaarItemResolver.isFungibleBazaarItemId("suit:sf_ammo"))
        assertFalse(BazaarItemResolver.isFungibleBazaarItemId("suit:nbt_storage"))
        assertTrue(BazaarItemResolver.isFungibleBazaarItemId("minecraft:iron_ingot"))
    }

    @Test
    fun `M-09 BazaarReadGuard invalidateMarketCache forces fresh market snapshot fetch`() = runBlocking {
        val nowMs = 10_000L
        var fetches = 0
        val fetcher: suspend () -> List<Pair<BazaarItemRecord, OrderBookSummary>> = {
            fetches++
            listOf(
                BazaarItemRecord("minecraft:iron_ingot", "Iron Ingot", "METALS", true) to
                    OrderBookSummary("minecraft:iron_ingot", 100L, 120L, fetches.toLong(), 0L)
            )
        }

        val first = BazaarReadGuard.loadOrFetchMarketSnapshot(bypassCache = false, { nowMs }, fetcher)
        val cached = BazaarReadGuard.loadOrFetchMarketSnapshot(bypassCache = false, { nowMs }, fetcher)
        assertEquals(1, fetches)
        assertEquals(first, cached)

        BazaarReadGuard.invalidateMarketCache()
        val afterInvalidate = BazaarReadGuard.loadOrFetchMarketSnapshot(bypassCache = false, { nowMs }, fetcher)
        assertEquals(2, fetches)
        assertEquals(2L, afterInvalidate.single().second.totalBuyVolume)
    }
}
