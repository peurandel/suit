package prd.minecraft.suit.bazaar

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import prd.minecraft.suit.core.combat.CombatTagTracker
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Process-wide per-player read throttle, single-flight guard, global single-flight market-summary cache,
 * and active-item lookup cache (`M-07`, `BUG-06`, `BUG-10-E`, `OPT-04`, `INV-THR-001`).
 */
object BazaarReadGuard {
    const val READ_COOLDOWN_MS: Long = 1_000L
    const val MARKET_SUMMARY_CACHE_TTL_MS: Long = 2_000L

    enum class ReadBucket {
        DEFAULT,
        MARKET,
        SETTLEMENT
    }

    private data class BucketKey(val playerUuid: UUID, val bucket: ReadBucket)

    private val lastReadMs = ConcurrentHashMap<BucketKey, Long>()
    private val inFlightReads = ConcurrentHashMap.newKeySet<BucketKey>()
    private val activeItemCache = ConcurrentHashMap<String, Boolean>()

    data class CachedMarketSnapshot(
        val entries: List<Pair<BazaarItemRecord, OrderBookSummary>>,
        val loadedAtMs: Long,
        val version: Long = 0L
    )

    private val marketFetchMutex = Mutex()
    private val marketCacheVersion = AtomicLong(0L)

    @Volatile
    private var marketCache: CachedMarketSnapshot? = null

    fun monotonicMillis(): Long = CombatTagTracker.monotonicMillis()

    fun tryAcquireRead(
        playerUuid: UUID,
        nowMs: Long = monotonicMillis(),
        bypassCooldown: Boolean = false,
        bucket: ReadBucket = ReadBucket.DEFAULT
    ): Boolean {
        val key = BucketKey(playerUuid, bucket)
        if (!inFlightReads.add(key)) {
            return false
        }
        if (!bypassCooldown) {
            val prev = lastReadMs[key]
            if (prev != null && (nowMs - prev) in 0L until READ_COOLDOWN_MS) {
                inFlightReads.remove(key)
                return false
            }
        }
        lastReadMs[key] = nowMs
        return true
    }

    fun releaseRead(playerUuid: UUID, bucket: ReadBucket = ReadBucket.DEFAULT) {
        inFlightReads.remove(BucketKey(playerUuid, bucket))
    }

    fun getCachedMarketSnapshot(nowMs: Long = monotonicMillis()): List<Pair<BazaarItemRecord, OrderBookSummary>>? {
        val snap = marketCache ?: return null
        return if ((nowMs - snap.loadedAtMs) in 0L..MARKET_SUMMARY_CACHE_TTL_MS) snap.entries else null
    }

    fun putCachedMarketSnapshot(
        entries: List<Pair<BazaarItemRecord, OrderBookSummary>>,
        nowMs: Long = monotonicMillis(),
        version: Long = marketCacheVersion.incrementAndGet()
    ) {
        synchronized(this) {
            val cur = marketCache
            if (cur != null && version < cur.version) return
            if (version < marketCacheVersion.get()) return
            marketCache = CachedMarketSnapshot(entries, nowMs, version)
        }
    }

    /**
     * Global Single-Flight Coalescing for market summaries (`BUG-06`):
     * prevents cache-expiry stampedes from exhausting HikariCP and guards cache writes with a monotonic version.
     */
    suspend fun loadOrFetchMarketSnapshot(
        bypassCache: Boolean = false,
        nowProvider: () -> Long = ::monotonicMillis,
        fetcher: suspend () -> List<Pair<BazaarItemRecord, OrderBookSummary>>
    ): List<Pair<BazaarItemRecord, OrderBookSummary>> {
        if (!bypassCache) {
            getCachedMarketSnapshot(nowProvider())?.let { return it }
        }
        val observedVersion = marketCacheVersion.get()
        return marketFetchMutex.withLock {
            val nowMs = nowProvider()
            if (!bypassCache) {
                getCachedMarketSnapshot(nowMs)?.let { return@withLock it }
            } else {
                val cur = marketCache
                if (cur != null && cur.version > observedVersion && (nowMs - cur.loadedAtMs) in 0L..MARKET_SUMMARY_CACHE_TTL_MS) {
                    return@withLock cur.entries
                }
            }
            val fetchVersion = marketCacheVersion.incrementAndGet()
            val fresh = fetcher()
            putCachedMarketSnapshot(fresh, nowProvider(), fetchVersion)
            fresh
        }
    }

    fun invalidateMarketCache() {
        synchronized(this) {
            marketCacheVersion.incrementAndGet()
            marketCache = null
        }
    }

    suspend fun isActiveItemCached(service: BazaarService, itemId: String): Boolean {
        activeItemCache[itemId]?.let { return it }
        val active = service.isActiveItem(itemId)
        activeItemCache[itemId] = active
        return active
    }

    fun invalidateActiveItemCache(itemId: String? = null) {
        if (itemId == null) {
            activeItemCache.clear()
        } else {
            activeItemCache.remove(itemId)
        }
    }

    fun clearPlayer(playerUuid: UUID) {
        for (b in ReadBucket.entries) {
            val key = BucketKey(playerUuid, b)
            lastReadMs.remove(key)
            inFlightReads.remove(key)
        }
    }

    fun clearAll() {
        lastReadMs.clear()
        inFlightReads.clear()
        activeItemCache.clear()
        invalidateMarketCache()
    }
}
