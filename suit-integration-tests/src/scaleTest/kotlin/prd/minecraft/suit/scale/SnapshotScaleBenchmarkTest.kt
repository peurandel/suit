package prd.minecraft.suit.scale

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import prd.minecraft.suit.IsolatedPostgresSchema
import prd.minecraft.suit.bazaar.BazaarService
import prd.minecraft.suit.bazaar.EconomyModule
import prd.minecraft.suit.bazaar.listActiveItemsWithOrderBookSummaries
import prd.minecraft.suit.core.CoreModuleBootstrap
import prd.minecraft.suit.database.jdbcConnection
import prd.minecraft.suit.social.SocialModule
import prd.minecraft.suit.social.SocialSnapshotCache
import prd.minecraft.suit.zone.ZoneProtectionModule
import prd.minecraft.suit.zone.ZoneSnapshotCache
import java.util.UUID

/**
 * Opt-in synthetic PostgreSQL scale benchmark (`A-09`).
 *
 * Run via:
 * ```bash
 * SUIT_TEST_DB_URL="jdbc:postgresql://127.0.0.1:5432/suit_test" \
 * SUIT_TEST_DB_USER="suit_test" \
 * SUIT_TEST_DB_PASSWORD="..." \
 * ./gradlew :suit-integration-tests:scaleBenchmark --no-daemon \
 *   -Dsuit.scale.zones=10000 -Dsuit.scale.orders=50000 -Dsuit.scale.guilds=1000
 * ```
 *
 * Strictly uses `SUIT_TEST_DB_*` via [IsolatedPostgresSchema.openOrSkip] — never `SUIT_DB_*`.
 * Lives under `src/scaleTest/kotlin` so it is excluded from default `test`/`check` and CI's `RS-001` gate.
 */
class SnapshotScaleBenchmarkTest {
    private val logger = LoggerFactory.getLogger(SnapshotScaleBenchmarkTest::class.java)

    private fun intProp(name: String, defaultValue: Int): Int {
        val raw = System.getProperty(name)?.trim()
        val parsed = if (raw.isNullOrEmpty()) defaultValue else raw.toInt()
        require(parsed >= 1) { "$name must be >= 1, got $parsed" }
        return parsed
    }

    private fun usedHeapBytesAfterGc(): Long {
        val rt = Runtime.getRuntime()
        repeat(2) {
            System.gc()
            Thread.sleep(25L)
        }
        return (rt.totalMemory() - rt.freeMemory()).coerceAtLeast(0L)
    }

    private fun toMb(bytes: Long): Double = bytes / (1024.0 * 1024.0)

    private fun elapsedMs(startNs: Long): Double = (System.nanoTime() - startNs) / 1_000_000.0

    @Test
    fun `A-09 synthetic scale benchmark measures SocialSnapshotCache ZoneSnapshotCache and Bazaar market summary`() {
        runBlocking {
            val zoneCount = intProp("suit.scale.zones", 10_000)
            val orderCount = intProp("suit.scale.orders", 50_000)
            val guildCount = intProp("suit.scale.guilds", 1_000)
            val itemCount = 50
            val userCount = maxOf(guildCount, 500)
            val maxBatchSize = 10_000
            val sanityCeilingMs = 20_000.0

            val specs = listOf(
                CoreModuleBootstrap.MIGRATION_SPEC,
                SocialModule.MIGRATION_SPEC,
                ZoneProtectionModule.MIGRATION_SPEC,
                EconomyModule.MIGRATION_SPEC
            )

            IsolatedPostgresSchema.openOrSkip("suit_scale", migrationSpecs = specs, maxPoolSize = 8).use { iso ->
                val handle = iso.handle
                val seedStartNs = System.nanoTime()

                // 1. Seed users, guilds, default roles, leader memberships, and diplomacy pairs.
                handle.dbQuery {
                    val conn = jdbcConnection()
                    conn.prepareStatement(
                        """
                        INSERT INTO users (uuid, username, balance)
                        SELECT md5('scale-user-' || g)::uuid, 'scale_u_' || g, 1000000
                        FROM generate_series(1, ?) AS g
                        """.trimIndent()
                    ).use { st ->
                        st.setInt(1, userCount)
                        st.executeUpdate()
                    }

                    conn.prepareStatement(
                        """
                        INSERT INTO guilds (guild_id, name, tag, leader_uuid)
                        SELECT md5('scale-guild-' || g)::uuid,
                               'ScaleGuild_' || g,
                               'G' || g,
                               md5('scale-user-' || g)::uuid
                        FROM generate_series(1, ?) AS g
                        """.trimIndent()
                    ).use { st ->
                        st.setInt(1, guildCount)
                        st.executeUpdate()
                    }

                    conn.prepareStatement(
                        """
                        INSERT INTO guild_roles (role_id, guild_id, name, permissions_mask, priority, is_default)
                        SELECT md5('scale-role-' || g)::uuid,
                               md5('scale-guild-' || g)::uuid,
                               'Leader',
                               0,
                               100,
                               TRUE
                        FROM generate_series(1, ?) AS g
                        """.trimIndent()
                    ).use { st ->
                        st.setInt(1, guildCount)
                        st.executeUpdate()
                    }

                    conn.prepareStatement(
                        """
                        INSERT INTO guild_members (user_uuid, guild_id, role_id)
                        SELECT md5('scale-user-' || g)::uuid,
                               md5('scale-guild-' || g)::uuid,
                               md5('scale-role-' || g)::uuid
                        FROM generate_series(1, ?) AS g
                        """.trimIndent()
                    ).use { st ->
                        st.setInt(1, guildCount)
                        st.executeUpdate()
                    }

                    val pairCount = guildCount / 2
                    if (pairCount > 0) {
                        conn.prepareStatement(
                            """
                            INSERT INTO guild_diplomacy (guild_a, guild_b, status)
                            SELECT LEAST(ga, gb), GREATEST(ga, gb),
                                   CASE WHEN p % 2 = 0 THEN 'ALLY' ELSE 'WAR' END
                            FROM (
                                SELECT p,
                                       md5('scale-guild-' || (p * 2 - 1))::uuid AS ga,
                                       md5('scale-guild-' || (p * 2))::uuid AS gb
                                FROM generate_series(1, ?) AS p
                            ) pairs
                            WHERE ga <> gb
                            """.trimIndent()
                        ).use { st ->
                            st.setInt(1, pairCount)
                            st.executeUpdate()
                        }
                    }
                }

                // 2. Seed zones (48x48 AABB_3D -> 3x3 = 9 chunks each) + 1 flag per zone in chunks <= 10k.
                var zStart = 1
                while (zStart <= zoneCount) {
                    val zEnd = minOf(zStart + maxBatchSize - 1, zoneCount)
                    handle.dbQuery {
                        val conn = jdbcConnection()
                        conn.prepareStatement(
                            """
                            INSERT INTO zones (
                                zone_id, zone_key, display_name, zone_type, owner_guild_id,
                                dimension_id, shape_type, min_x, min_y, min_z, max_x, max_y, max_z,
                                priority, operational_state, trespass_policy, trespass_grace_seconds
                            )
                            SELECT md5('scale-zone-' || g)::uuid,
                                   'scale_zone_' || g,
                                   'Scale Zone ' || g,
                                   'GUILD_OUTPOST',
                                   md5('scale-guild-' || (((g - 1) % ?) + 1))::uuid,
                                   'minecraft:overworld',
                                   'AABB_3D',
                                   ((g - 1) % 100) * 64,
                                   0,
                                   ((g - 1) / 100) * 64,
                                   ((g - 1) % 100) * 64 + 47,
                                   255,
                                   ((g - 1) / 100) * 64 + 47,
                                   10,
                                   'SAFE_HARBOR',
                                   'ALLOW_PASS',
                                   0
                            FROM generate_series(?, ?) AS g
                            """.trimIndent()
                        ).use { st ->
                            st.setInt(1, guildCount)
                            st.setInt(2, zStart)
                            st.setInt(3, zEnd)
                            st.executeUpdate()
                        }

                        conn.prepareStatement(
                            """
                            INSERT INTO zone_flags (zone_id, flag_name, flag_value)
                            SELECT md5('scale-zone-' || g)::uuid, 'BLOCK_BREAK', 'DENY'
                            FROM generate_series(?, ?) AS g
                            """.trimIndent()
                        ).use { st ->
                            st.setInt(1, zStart)
                            st.setInt(2, zEnd)
                            st.executeUpdate()
                        }
                    }
                    zStart = zEnd + 1
                }

                // 3. Seed bazaar catalog (50 items) and active orders in batches well below statement_timeout=25s.
                handle.dbQuery {
                    val conn = jdbcConnection()
                    conn.prepareStatement(
                        """
                        INSERT INTO bazaar_items (item_id, display_name, category, active)
                        SELECT 'minecraft:scale_item_' || i, 'Scale Item ' || i, 'GENERAL', TRUE
                        FROM generate_series(1, ?) AS i
                        """.trimIndent()
                    ).use { st ->
                        st.setInt(1, itemCount)
                        st.executeUpdate()
                    }
                }

                var oStart = 1
                while (oStart <= orderCount) {
                    val oEnd = minOf(oStart + maxBatchSize - 1, orderCount)
                    handle.dbQuery {
                        val conn = jdbcConnection()
                        conn.prepareStatement(
                            """
                            INSERT INTO bazaar_orders (
                                owner_uuid, item_id, side, unit_price, initial_amount, filled_amount, status
                            )
                            SELECT md5('scale-user-' || (((g - 1) % ?) + 1))::uuid,
                                   'minecraft:scale_item_' || (((g - 1) % ?) + 1),
                                   CASE WHEN g % 2 = 0 THEN 'BUY' ELSE 'SELL' END,
                                   100 + (g % 500),
                                   64,
                                   g % 16,
                                   'ACTIVE'
                            FROM generate_series(?, ?) AS g
                            """.trimIndent()
                        ).use { st ->
                            st.setInt(1, userCount)
                            st.setInt(2, itemCount)
                            st.setInt(3, oStart)
                            st.setInt(4, oEnd)
                            st.executeUpdate()
                        }
                    }
                    oStart = oEnd + 1
                }

                handle.dbQuery {
                    jdbcConnection().createStatement().use { st ->
                        st.execute("ANALYZE guilds, guild_roles, guild_members, guild_diplomacy, zones, zone_flags, bazaar_items, bazaar_orders")
                    }
                }
                val seedMs = elapsedMs(seedStartNs)

                // 4. SocialSnapshotCache cold/warm reload + post-GC heap delta
                val socialCache = SocialSnapshotCache()
                val socialHeapBefore = usedHeapBytesAfterGc()
                val socialColdStart = System.nanoTime()
                val socialColdOk = socialCache.refreshBestEffort(handle)
                val socialColdMs = elapsedMs(socialColdStart)
                val socialHeapAfter = usedHeapBytesAfterGc()
                val socialHeapDeltaMb = toMb(socialHeapAfter - socialHeapBefore)

                assertTrue(socialColdOk, "SocialSnapshotCache cold refreshBestEffort must succeed")
                val loadedGuildIds = socialCache.snapshot().guildMemberByUser.values.mapTo(HashSet<UUID>()) { it.guildId }
                assertEquals(guildCount, loadedGuildIds.size, "Expected $guildCount distinct guilds in SocialSnapshot")

                socialCache.markDirty()
                val socialWarmStart = System.nanoTime()
                val socialWarmOk = socialCache.refreshBestEffort(handle)
                val socialWarmMs = elapsedMs(socialWarmStart)
                assertTrue(socialWarmOk, "SocialSnapshotCache warm refreshBestEffort must succeed")

                // 5. ZoneSnapshotCache cold/warm reload + post-GC heap delta
                val zoneCache = ZoneSnapshotCache()
                val zoneHeapBefore = usedHeapBytesAfterGc()
                val zoneColdStart = System.nanoTime()
                val zoneColdOk = zoneCache.refreshBestEffort(handle)
                val zoneColdMs = elapsedMs(zoneColdStart)
                val zoneHeapAfter = usedHeapBytesAfterGc()
                val zoneHeapDeltaMb = toMb(zoneHeapAfter - zoneHeapBefore)

                assertTrue(zoneColdOk, "ZoneSnapshotCache cold refreshBestEffort must succeed")
                assertEquals(zoneCount, zoneCache.snapshot().zonesById.size, "Expected $zoneCount zones in ZoneSnapshot")

                zoneCache.markDirty()
                val zoneWarmStart = System.nanoTime()
                val zoneWarmOk = zoneCache.refreshBestEffort(handle)
                val zoneWarmMs = elapsedMs(zoneWarmStart)
                assertTrue(zoneWarmOk, "ZoneSnapshotCache warm refreshBestEffort must succeed")

                // 6. Active Bazaar market summary query over all active orders
                val bazaar = BazaarService(handle)
                val bazaarColdStart = System.nanoTime()
                val summariesCold = bazaar.listActiveItemsWithOrderBookSummaries()
                val bazaarColdMs = elapsedMs(bazaarColdStart)

                val bazaarWarmStart = System.nanoTime()
                val summariesWarm = bazaar.listActiveItemsWithOrderBookSummaries()
                val bazaarWarmMs = elapsedMs(bazaarWarmStart)

                assertEquals(itemCount, summariesCold.size, "Expected $itemCount active bazaar catalog items")
                assertEquals(itemCount, summariesWarm.size, "Expected $itemCount active bazaar catalog items on warm read")
                val totalRemainingVolume = summariesWarm.sumOf { (_, s) -> s.totalBuyVolume + s.totalSellVolume }
                assertTrue(totalRemainingVolume > 0L, "Expected positive remaining volume across $orderCount orders")

                logger.info(
                    "A-09 Scale Benchmark (guilds={}, zones={}, orders={}, items={}): " +
                        "seed={}ms | social cold={}ms warm={}ms heapDelta={}MB | " +
                        "zone cold={}ms warm={}ms heapDelta={}MB | " +
                        "bazaarSummary cold={}ms warm={}ms totalVol={}",
                    guildCount,
                    zoneCount,
                    orderCount,
                    itemCount,
                    "%.1f".format(seedMs),
                    "%.1f".format(socialColdMs),
                    "%.1f".format(socialWarmMs),
                    "%.2f".format(socialHeapDeltaMb),
                    "%.1f".format(zoneColdMs),
                    "%.1f".format(zoneWarmMs),
                    "%.2f".format(zoneHeapDeltaMb),
                    "%.1f".format(bazaarColdMs),
                    "%.1f".format(bazaarWarmMs),
                    totalRemainingVolume
                )

                assertTrue(socialColdMs < sanityCeilingMs, "SocialSnapshotCache cold reload exceeded ${sanityCeilingMs}ms: $socialColdMs")
                assertTrue(socialWarmMs < sanityCeilingMs, "SocialSnapshotCache warm reload exceeded ${sanityCeilingMs}ms: $socialWarmMs")
                assertTrue(zoneColdMs < sanityCeilingMs, "ZoneSnapshotCache cold reload exceeded ${sanityCeilingMs}ms: $zoneColdMs")
                assertTrue(zoneWarmMs < sanityCeilingMs, "ZoneSnapshotCache warm reload exceeded ${sanityCeilingMs}ms: $zoneWarmMs")
                assertTrue(bazaarColdMs < sanityCeilingMs, "Bazaar market summary cold query exceeded ${sanityCeilingMs}ms: $bazaarColdMs")
                assertTrue(bazaarWarmMs < sanityCeilingMs, "Bazaar market summary warm query exceeded ${sanityCeilingMs}ms: $bazaarWarmMs")
            }
        }
    }
}
