package prd.minecraft.suit.zone

import org.slf4j.LoggerFactory
import prd.minecraft.suit.database.DatabaseHandle
import prd.minecraft.suit.social.SocialRuntime
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Process-wide runtime facade for `:zone-protection`, exposing O(1) [policyEvaluator],
 * [snapshotCache], and pluggable [ZoneEvictionHandler] SPI to downstream modules
 * (`:combat-ballistics`, `:suit-game`).
 */
object ZoneRuntime {
    private val logger = LoggerFactory.getLogger("suit-zone-protection")

    val snapshotCache: ZoneSnapshotCache = ZoneSnapshotCache()
    val policyEvaluator: ZonePolicyEvaluator = ZonePolicyEvaluator(snapshotCache, SocialRuntime.iffResolver)
    val shieldCombatEngine: ZoneShieldCombatEngine = ZoneShieldCombatEngine(snapshotCache).also { engine ->
        snapshotCache.addPublishListener { snap -> engine.syncFromSnapshot(snap) }
    }

    @Volatile
    var shieldBatteryCostProvider: ShieldBatteryCostProvider = ShieldBatteryCostProvider.DEFAULT

    @Volatile
    var duelVerifier: ZoneDuelVerifier = ZoneDuelVerifier.DENY_ALL

    private val evictionHandlers = CopyOnWriteArrayList<ZoneEvictionHandler>()

    val compositeEvictionHandler: ZoneEvictionHandler = ZoneEvictionHandler { event ->
        logger.info(
            "Lease eviction finalized (leaseId={}, zone={}, tenant={}, type={})",
            event.leaseId,
            event.zoneKey,
            event.tenantUuid,
            event.leaseType
        )
        for (handler in evictionHandlers) {
            runCatching { handler.onLeaseEvictionFinalized(event) }
                .onFailure { ex -> logger.error("ZoneEvictionHandler failed for lease {}", event.leaseId, ex) }
        }
    }

    fun registerEvictionHandler(handler: ZoneEvictionHandler) {
        evictionHandlers.add(handler)
    }

    suspend fun preloadFromDatabase(db: DatabaseHandle): ZoneSnapshot =
        snapshotCache.refreshFromDatabase(db)

    fun createService(db: DatabaseHandle): ZoneService =
        ZoneService(db, snapshotCache, shieldCombatEngine, duelVerifier)

    fun resetForShutdown() {
        snapshotCache.reset()
        shieldCombatEngine.reset()
    }
}
