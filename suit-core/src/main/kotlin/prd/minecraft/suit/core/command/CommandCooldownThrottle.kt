package prd.minecraft.suit.core.command

import prd.minecraft.suit.core.combat.CombatTagTracker
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Per-player command cooldown guard to throttle DB-backed command spam (`#17`).
 */
class CommandCooldownThrottle(
    private val cooldownMs: Long = DEFAULT_COOLDOWN_MS,
    private val maxEntries: Int = DEFAULT_MAX_ENTRIES
) {
    private val lastUsedAtMs = ConcurrentHashMap<UUID, Long>()

    /**
     * Returns `0L` if the command is allowed (recording [nowMs]), or the remaining cooldown in milliseconds (> 0).
     */
    fun tryAcquire(playerUuid: UUID, nowMs: Long = CombatTagTracker.monotonicMillis()): Long {
        if (lastUsedAtMs.size >= maxEntries) {
            lastUsedAtMs.entries.removeIf { (_, ts) -> nowMs - ts >= cooldownMs }
        }
        var remainingMs = 0L
        lastUsedAtMs.compute(playerUuid) { _, prev ->
            if (prev != null && nowMs - prev < cooldownMs) {
                remainingMs = cooldownMs - (nowMs - prev)
                prev
            } else {
                remainingMs = 0L
                nowMs
            }
        }
        return remainingMs
    }

    fun reset() {
        lastUsedAtMs.clear()
    }

    companion object {
        const val DEFAULT_COOLDOWN_MS = 1_000L
        const val DEFAULT_MAX_ENTRIES = 4_096
    }
}
