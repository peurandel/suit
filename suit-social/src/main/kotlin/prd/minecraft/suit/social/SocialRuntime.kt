package prd.minecraft.suit.social

import prd.minecraft.suit.database.DatabaseHandle
import java.util.concurrent.ConcurrentHashMap

/**
 * Process-wide runtime facade for `:social`, exposing lock-free O(1) [iffResolver] and [partyManager]
 * to downstream modules (`:zone-protection`, `:combat-ballistics`, `:suit-game`).
 */
object SocialRuntime {
    val snapshotCache: SocialSnapshotCache = SocialSnapshotCache()
    val partyManager: PartyManager = PartyManager(
        isBlockedPredicate = { a, b -> snapshotCache.snapshot().isBlockedEitherWay(a, b) }
    )
    val iffResolver: SocialIffResolver = SocialIffResolver(partyManager, snapshotCache)

    private data class RegisteredDisbandGuard(
        val key: String,
        val priority: Int,
        val guard: GuildDisbandGuard
    )

    private data class RegisteredDisbandListener(
        val key: String,
        val priority: Int,
        val listener: GuildDisbandListener
    )

    private val disbandGuards = ConcurrentHashMap<String, RegisteredDisbandGuard>()
    private val disbandListeners = ConcurrentHashMap<String, RegisteredDisbandListener>()

    @JvmOverloads
    fun registerGuildDisbandHooks(
        key: String,
        guard: GuildDisbandGuard,
        listener: GuildDisbandListener,
        priority: Int = 0
    ) {
        disbandGuards[key] = RegisteredDisbandGuard(key, priority, guard)
        disbandListeners[key] = RegisteredDisbandListener(key, priority, listener)
    }

    fun unregisterGuildDisbandHooks(key: String) {
        disbandGuards.remove(key)
        disbandListeners.remove(key)
    }

    internal fun orderedDisbandGuards(): List<GuildDisbandGuard> =
        disbandGuards.values
            .sortedWith(compareBy<RegisteredDisbandGuard> { it.priority }.thenBy { it.key })
            .map { it.guard }

    internal fun orderedDisbandListeners(): List<GuildDisbandListener> =
        disbandListeners.values
            .sortedWith(compareBy<RegisteredDisbandListener> { it.priority }.thenBy { it.key })
            .map { it.listener }

    suspend fun preloadFromDatabase(db: DatabaseHandle): SocialSnapshot =
        snapshotCache.refreshFromDatabase(db)

    fun createService(
        db: DatabaseHandle,
        extraDisbandGuards: Collection<GuildDisbandGuard> = emptyList(),
        extraDisbandListeners: Collection<GuildDisbandListener> = emptyList()
    ): SocialService =
        SocialService(
            db = db,
            snapshotCache = snapshotCache,
            disbandGuards = { orderedDisbandGuards() + extraDisbandGuards },
            disbandListeners = { orderedDisbandListeners() + extraDisbandListeners }
        )

    fun resetForShutdown() {
        partyManager.clearAll()
        snapshotCache.reset()
    }
}
