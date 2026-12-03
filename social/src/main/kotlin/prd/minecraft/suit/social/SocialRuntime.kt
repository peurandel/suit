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

    private val disbandGuards = ConcurrentHashMap<String, GuildDisbandGuard>()
    private val disbandListeners = ConcurrentHashMap<String, GuildDisbandListener>()

    fun registerGuildDisbandHooks(
        key: String,
        guard: GuildDisbandGuard,
        listener: GuildDisbandListener
    ) {
        disbandGuards[key] = guard
        disbandListeners[key] = listener
    }

    fun unregisterGuildDisbandHooks(key: String) {
        disbandGuards.remove(key)
        disbandListeners.remove(key)
    }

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
            disbandGuards = { disbandGuards.values + extraDisbandGuards },
            disbandListeners = { disbandListeners.values + extraDisbandListeners }
        )

    fun resetForShutdown() {
        partyManager.clearAll()
        snapshotCache.reset()
    }
}
