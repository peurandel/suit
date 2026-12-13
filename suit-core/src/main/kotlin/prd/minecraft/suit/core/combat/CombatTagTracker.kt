package prd.minecraft.suit.core.combat

import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.damagesource.DamageSource
import net.minecraft.world.entity.LivingEntity
import net.minecraft.world.entity.OwnableEntity
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Core lock-free combat and PvP activity tracker (`ADR-017`, `H-2`, `ADR-016`).
 *
 * Kept in `suit-core` so `suit-zone` safezone flee prevention (`isPvpCombatTagged`) works
 * even when `suit-exosuit` is not loaded, while `suit-exosuit` and `suit-combat` share the
 * exact same timestamps (`INV-MOD-001`, `INV-ZONE-001`).
 */
object CombatTagTracker {
    const val COMBAT_LOCK_MS: Long = 10_000L
    const val PVP_COMBAT_TAG_MS: Long = 10_000L
    private const val PRUNE_INTERVAL_NS: Long = 5_000_000_000L
    private val NANO_ORIGIN: Long = System.nanoTime()

    private val lastCombatTimestampMs = ConcurrentHashMap<UUID, Long>()
    private val lastPvpCombatTimestampMs = ConcurrentHashMap<UUID, Long>()
    private val lastCombatPruneNs = AtomicLong(0L)
    private val lastPvpPruneNs = AtomicLong(0L)

    /** Monotonic non-negative milliseconds immune to NTP wall-clock jumps (`BUG-06`). */
    fun monotonicMillis(): Long = (System.nanoTime() - NANO_ORIGIN) / 1_000_000L

    fun onLivingDamaged(entity: LivingEntity, source: DamageSource, damageTaken: Float, blocked: Boolean) {
        if (!shouldTagOnDamage(damageTaken, blocked, entity.isDeadOrDying)) return
        val victimUuid = (entity as? ServerPlayer)?.uuid
        val attackerUuid = resolveAttackerPlayer(source)?.uuid
        applyCombatTag(victimUuid, attackerUuid, includeVictim = true)
    }

    fun onLivingKilled(entity: LivingEntity, source: DamageSource) {
        val victimUuid = (entity as? ServerPlayer)?.uuid
        val attackerUuid = resolveAttackerPlayer(source)?.uuid
        applyCombatTag(victimUuid, attackerUuid, includeVictim = false)
    }

    private fun resolveAttackerPlayer(source: DamageSource): ServerPlayer? =
        (source.entity as? ServerPlayer)
            ?: ((source.entity as? OwnableEntity)?.owner as? ServerPlayer)

    internal fun shouldTagOnDamage(damageTaken: Float, blocked: Boolean, isDeadOrDying: Boolean): Boolean =
        !isDeadOrDying && (!blocked || damageTaken > 0.0f)

    internal fun applyCombatTag(
        victimUuid: UUID?,
        attackerUuid: UUID?,
        includeVictim: Boolean,
        nowMs: Long = monotonicMillis()
    ) {
        if (includeVictim && victimUuid != null) {
            recordCombatActivity(victimUuid, nowMs)
        }
        // On killing blows (includeVictim = false), never re-tag a dead player who self-killed.
        if (attackerUuid != null && (includeVictim || attackerUuid != victimUuid)) {
            recordCombatActivity(attackerUuid, nowMs)
            // PvP-only combat tag for safezone flee prevention (never triggered by fall/hunger/drowning/PvE!)
            if (victimUuid != null && victimUuid != attackerUuid) {
                if (includeVictim) {
                    recordPvpCombatActivity(victimUuid, nowMs)
                }
                recordPvpCombatActivity(attackerUuid, nowMs)
            }
        }
    }

    fun recordCombatActivity(playerUuid: UUID, nowMs: Long = monotonicMillis()) {
        lastCombatTimestampMs.merge(playerUuid, nowMs, ::maxOf)
        maybePrune(lastCombatTimestampMs, lastCombatPruneNs, nowMs, COMBAT_LOCK_MS)
    }

    fun recordPvpCombatActivity(playerUuid: UUID, nowMs: Long = monotonicMillis()) {
        lastPvpCombatTimestampMs.merge(playerUuid, nowMs, ::maxOf)
        maybePrune(lastPvpCombatTimestampMs, lastPvpPruneNs, nowMs, PVP_COMBAT_TAG_MS)
    }

    private fun maybePrune(
        map: ConcurrentHashMap<UUID, Long>,
        lastPruneNs: AtomicLong,
        nowMs: Long,
        ttlMs: Long
    ) {
        if (map.size <= 512) return
        val nowNs = System.nanoTime()
        val prevNs = lastPruneNs.get()
        if (prevNs != 0L && nowNs - prevNs < PRUNE_INTERVAL_NS) return
        if (lastPruneNs.compareAndSet(prevNs, nowNs)) {
            map.entries.removeIf { (_, ts) -> (nowMs - ts) >= ttlMs }
        }
    }

    fun lastCombatActivityMsOrNull(playerUuid: UUID): Long? = lastCombatTimestampMs[playerUuid]

    fun isCombatTagged(playerUuid: UUID, nowMs: Long = monotonicMillis()): Boolean {
        val last = lastCombatTimestampMs[playerUuid] ?: return false
        return (nowMs - last) in 0L until COMBAT_LOCK_MS
    }

    fun remainingCombatLockMs(playerUuid: UUID, nowMs: Long = monotonicMillis()): Long {
        val last = lastCombatTimestampMs[playerUuid] ?: return 0L
        val elapsed = nowMs - last
        return if (elapsed in 0L until COMBAT_LOCK_MS) COMBAT_LOCK_MS - elapsed else 0L
    }

    fun isPvpCombatTagged(playerUuid: UUID, nowMs: Long = monotonicMillis()): Boolean {
        val last = lastPvpCombatTimestampMs[playerUuid] ?: return false
        return (nowMs - last) in 0L until PVP_COMBAT_TAG_MS
    }

    fun clearPlayer(playerUuid: UUID) {
        lastCombatTimestampMs.remove(playerUuid)
        lastPvpCombatTimestampMs.remove(playerUuid)
    }

    fun clearAll() {
        lastCombatTimestampMs.clear()
        lastPvpCombatTimestampMs.clear()
    }
}
