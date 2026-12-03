package prd.minecraft.suit.zone

import org.slf4j.LoggerFactory
import prd.minecraft.suit.database.DatabaseHandle
import prd.minecraft.suit.social.GuildDisbandGuard
import prd.minecraft.suit.social.GuildDisbandListener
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
    private var activeDatabaseHandle: DatabaseHandle? = null

    @Volatile
    var shieldBatteryCostProvider: ShieldBatteryCostProvider = ShieldBatteryCostProvider.DEFAULT

    @Volatile
    var duelVerifier: ZoneDuelVerifier = ZoneDuelVerifier.DENY_ALL

    private val evictionHandlers = CopyOnWriteArrayList<ZoneEvictionHandler>()

    init {
        // H-05: Register zone-protection disband guard & post-commit cache sync into :social SPI
        SocialRuntime.registerGuildDisbandHooks(
            key = "zone-protection",
            guard = GuildDisbandGuard { jdbc, guildId ->
                ZoneService.validateAndPrepareGuildDisband(jdbc, guildId)
            },
            listener = GuildDisbandListener { _ ->
                val db = activeDatabaseHandle
                if (db != null) {
                    snapshotCache.refreshBestEffort(db)
                } else {
                    snapshotCache.markDirty()
                }
            }
        )
    }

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

    suspend fun preloadFromDatabase(db: DatabaseHandle): ZoneSnapshot {
        activeDatabaseHandle = db
        return snapshotCache.refreshFromDatabase(db)
    }

    fun createService(db: DatabaseHandle): ZoneService {
        activeDatabaseHandle = db
        return ZoneService(db, snapshotCache, shieldCombatEngine, duelVerifier)
    }

    fun resetForShutdown() {
        activeDatabaseHandle = null
        snapshotCache.reset()
        shieldCombatEngine.reset()
    }
}
