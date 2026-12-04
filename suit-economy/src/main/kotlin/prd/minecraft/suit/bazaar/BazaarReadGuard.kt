package prd.minecraft.suit.bazaar

import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Process-wide per-player read throttle, single-flight guard, and brief TTL market-summary cache (`M-07`, `INV-THR-001`).
 * Prevents single-player command/GUI spam (`/bazaar`, `/bazaar history`, `/bazaar orders`, tab switching)
 * from exhausting the HikariCP PostgreSQL connection pool.
 */
object BazaarReadGuard {
    const val READ_COOLDOWN_MS: Long = 1_000L
    const val MARKET_SUMMARY_CACHE_TTL_MS: Long = 2_000L

    private val lastReadMs = ConcurrentHashMap<UUID, Long>()
    private val inFlightReads = ConcurrentHashMap.newKeySet<UUID>()

    data class CachedMarketSnapshot(
        val entries: List<Pair<BazaarItemRecord, OrderBookSummary>>,
        val loadedAtMs: Long
    )

    @Volatile
    private var marketCache: CachedMarketSnapshot? = null

    fun tryAcquireRead(
        playerUuid: UUID,
        nowMs: Long = System.currentTimeMillis(),
        bypassCooldown: Boolean = false
    ): Boolean {
        if (!inFlightReads.add(playerUuid)) {
            return false
        }
        if (!bypassCooldown) {
            val prev = lastReadMs[playerUuid]
            if (prev != null && (nowMs - prev) < READ_COOLDOWN_MS) {
                inFlightReads.remove(playerUuid)
                return false
            }
        }
        lastReadMs[playerUuid] = nowMs
        return true
    }

    fun releaseRead(playerUuid: UUID) {
        inFlightReads.remove(playerUuid)
    }

    fun getCachedMarketSnapshot(nowMs: Long = System.currentTimeMillis()): List<Pair<BazaarItemRecord, OrderBookSummary>>? {
        val snap = marketCache ?: return null
        return if ((nowMs - snap.loadedAtMs) <= MARKET_SUMMARY_CACHE_TTL_MS) snap.entries else null
    }

    fun putCachedMarketSnapshot(
        entries: List<Pair<BazaarItemRecord, OrderBookSummary>>,
        nowMs: Long = System.currentTimeMillis()
    ) {
        marketCache = CachedMarketSnapshot(entries, nowMs)
    }

    fun invalidateMarketCache() {
        marketCache = null
    }

    fun clearPlayer(playerUuid: UUID) {
        lastReadMs.remove(playerUuid)
        inFlightReads.remove(playerUuid)
    }

    fun clearAll() {
        lastReadMs.clear()
        inFlightReads.clear()
        marketCache = null
    }
}
