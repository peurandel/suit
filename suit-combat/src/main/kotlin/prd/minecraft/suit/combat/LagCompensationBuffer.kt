package prd.minecraft.suit.combat

import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Bounded 4-tick (200 ms) lag compensation AABB ring buffer (`ADR-014` §5.3, `INV-CMB-003`).
 *
 * Enforces two strict anti-exploit invariants:
 * 1. Latency rewind is strictly clamped to `0..MAX_REWIND_MS` (`150 ms`).
 * 2. Even when rewinding a target's AABB, the shot MUST pass current-world solid block occlusion
 *    validation ([isOccludedByCurrentWorld]) so players cannot shoot through newly placed/solid cover.
 */
class LagCompensationBuffer {

    companion object {
        const val RING_SIZE: Int = 4
        const val MAX_REWIND_MS: Long = 150L
    }

    data class TimedSample(
        val timestampMs: Long,
        val box: AabbBox
    )

    private class EntityRing {
        private val samples = arrayOfNulls<TimedSample>(RING_SIZE)
        private var writeIdx = 0
        private var count = 0

        @Synchronized
        fun record(timestampMs: Long, box: AabbBox) {
            samples[writeIdx] = TimedSample(timestampMs, box)
            writeIdx = (writeIdx + 1) % RING_SIZE
            if (count < RING_SIZE) count += 1
        }

        @Synchronized
        fun orderedSamples(): List<TimedSample> {
            if (count == 0) return emptyList()
            val out = ArrayList<TimedSample>(count)
            val start = if (count < RING_SIZE) 0 else writeIdx
            for (i in 0 until count) {
                samples[(start + i) % RING_SIZE]?.let { out.add(it) }
            }
            out.sortBy { it.timestampMs }
            return out
        }
    }

    private val rings = ConcurrentHashMap<UUID, EntityRing>()

    fun recordSample(entityId: UUID, timestampMs: Long, box: AabbBox) {
        rings.computeIfAbsent(entityId) { EntityRing() }.record(timestampMs, box)
    }

    fun removeEntity(entityId: UUID) {
        rings.remove(entityId)
    }

    fun clear() {
        rings.clear()
    }

    /**
     * Resolves the entity's AABB rewound by `shooterLatencyMs.coerceIn(0L, 150L)` (`INV-CMB-003`).
     * Falls back to [currentBox] if no historical samples exist.
     */
    fun rewindBox(
        entityId: UUID,
        nowMs: Long,
        shooterLatencyMs: Long,
        currentBox: AabbBox
    ): AabbBox {
        val clampedRewind = shooterLatencyMs.coerceIn(0L, MAX_REWIND_MS)
        if (clampedRewind == 0L) return currentBox

        val samples = rings[entityId]?.orderedSamples() ?: return currentBox
        if (samples.isEmpty()) return currentBox

        val targetTime = nowMs - clampedRewind
        if (targetTime <= samples.first().timestampMs) return samples.first().box
        if (targetTime >= samples.last().timestampMs) return samples.last().box

        for (i in 0 until samples.size - 1) {
            val a = samples[i]
            val b = samples[i + 1]
            if (targetTime >= a.timestampMs && targetTime <= b.timestampMs) {
                val span = (b.timestampMs - a.timestampMs).toDouble()
                val alpha = if (span <= 0.0) 0.0 else ((targetTime - a.timestampMs).toDouble() / span).coerceIn(0.0, 1.0)
                return a.box.lerp(b.box, alpha)
            }
        }
        return samples.last().box
    }

    /**
     * Returns `true` if a solid non-pierceable current-world block lies strictly between [shooterEye]
     * and [rewoundHitPoint], blocking lag-compensated hits through current cover (`INV-CMB-003`).
     */
    fun isOccludedByCurrentWorld(
        shooterEye: Vec3d,
        rewoundHitPoint: Vec3d,
        currentSolidBlocks: List<VirtualProjectileEngine.BlockObstacle>,
        ammoPenetrationPower: Double
    ): Boolean {
        for (block in currentSolidBlocks) {
            if (block.material == MaterialClass.AIR) continue
            val t = block.aabb().intersectSegment(shooterEye, rewoundHitPoint) ?: continue
            if (t < 1.0 - 1e-6) {
                val cost = block.material.penetrationCost
                if (!cost.isFinite() || ammoPenetrationPower < cost) {
                    return true
                }
            }
        }
        return false
    }
}
