package prd.minecraft.suit.core.combat

import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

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

    private val lastCombatTimestampMs = ConcurrentHashMap<UUID, Long>()
    private val lastPvpCombatTimestampMs = ConcurrentHashMap<UUID, Long>()

    fun recordCombatActivity(playerUuid: UUID, nowMs: Long = System.currentTimeMillis()) {
        lastCombatTimestampMs.merge(playerUuid, nowMs, ::maxOf)
        if (lastCombatTimestampMs.size > 512) {
            lastCombatTimestampMs.entries.removeIf { (_, ts) -> (nowMs - ts) >= COMBAT_LOCK_MS }
        }
    }

    fun recordPvpCombatActivity(playerUuid: UUID, nowMs: Long = System.currentTimeMillis()) {
        lastPvpCombatTimestampMs.merge(playerUuid, nowMs, ::maxOf)
        if (lastPvpCombatTimestampMs.size > 512) {
            lastPvpCombatTimestampMs.entries.removeIf { (_, ts) -> (nowMs - ts) >= PVP_COMBAT_TAG_MS }
        }
    }

    fun lastCombatActivityMsOrNull(playerUuid: UUID): Long? = lastCombatTimestampMs[playerUuid]

    fun isCombatTagged(playerUuid: UUID, nowMs: Long = System.currentTimeMillis()): Boolean {
        val last = lastCombatTimestampMs[playerUuid] ?: return false
        return (nowMs - last) in 0L until COMBAT_LOCK_MS
    }

    fun remainingCombatLockMs(playerUuid: UUID, nowMs: Long = System.currentTimeMillis()): Long {
        val last = lastCombatTimestampMs[playerUuid] ?: return 0L
        val elapsed = nowMs - last
        return if (elapsed in 0L until COMBAT_LOCK_MS) COMBAT_LOCK_MS - elapsed else 0L
    }

    fun isPvpCombatTagged(playerUuid: UUID, nowMs: Long = System.currentTimeMillis()): Boolean {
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
