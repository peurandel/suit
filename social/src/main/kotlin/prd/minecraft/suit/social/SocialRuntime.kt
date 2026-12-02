package prd.minecraft.suit.social

import prd.minecraft.suit.database.DatabaseHandle

/**
 * Process-wide runtime facade for `:social`, exposing lock-free O(1) [iffResolver] and [partyManager]
 * to downstream modules (`:zone-protection`, `:combat-ballistics`, `:suit-game`).
 */
object SocialRuntime {
    val partyManager: PartyManager = PartyManager()
    val snapshotCache: SocialSnapshotCache = SocialSnapshotCache()
    val iffResolver: SocialIffResolver = SocialIffResolver(partyManager, snapshotCache)

    suspend fun preloadFromDatabase(db: DatabaseHandle): SocialSnapshot =
        snapshotCache.refreshFromDatabase(db)

    fun createService(db: DatabaseHandle): SocialService =
        SocialService(db, snapshotCache)

    fun resetForShutdown() {
        partyManager.clearAll()
        snapshotCache.reset()
    }
}
