package prd.minecraft.suit.combat

import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * Bounded 4-tick (200 ms) lag compensation AABB ring buffer (`ADR-014` §5.3, `INV-CMB-003`, `AUD-29`).
 *
 * Enforces strict anti-exploit invariants:
 * 1. Latency rewind is strictly clamped to `0..MAX_REWIND_MS` (`150 ms`).
 * 2. Cross-dimension, stale (`> MAX_REWIND_MS + 100ms`), and teleport-jump (`> MAX_TELEPORT_JUMP_BLOCKS`) samples
 *    fall back safely to `currentBox`.
 * 3. Current-world cover occlusion accumulates `penetrationCost` across all intersecting solid blocks sorted by `t`.
 */
class LagCompensationBuffer {

    companion object {
        const val RING_SIZE: Int = 4
        const val MAX_REWIND_MS: Long = 150L
        const val MAX_SAMPLE_AGE_MS: Long = MAX_REWIND_MS + 100L
        const val MAX_TELEPORT_JUMP_BLOCKS: Double = 16.0
        private const val PRUNE_INTERVAL_CALLS: Int = 256
        private const val DEFAULT_IDLE_PRUNE_MS: Long = 60_000L
    }

    data class TimedSample(
        val timestampMs: Long,
        val box: AabbBox,
        val dimensionId: String? = null
    )

    private class EntityRing {
        private val samples = arrayOfNulls<TimedSample>(RING_SIZE)
        private var writeIdx = 0
        private var count = 0
        @Volatile
        var lastTimestampMs: Long = Long.MIN_VALUE
            private set

        @Synchronized
        fun record(timestampMs: Long, box: AabbBox, dimensionId: String?) {
            samples[writeIdx] = TimedSample(timestampMs, box, dimensionId)
            writeIdx = (writeIdx + 1) and (RING_SIZE - 1)
            if (count < RING_SIZE) count += 1
            if (timestampMs > lastTimestampMs) lastTimestampMs = timestampMs
        }

        @Synchronized
        fun rewind(nowMs: Long, targetTime: Long, currentBox: AabbBox, dimensionId: String?): AabbBox {
            if (count == 0) return currentBox
            val start = if (count < RING_SIZE) 0 else writeIdx
            var oldest: TimedSample? = null
            var newest: TimedSample? = null
            var prev: TimedSample? = null
            var bracketA: TimedSample? = null
            var bracketB: TimedSample? = null
            var inOrder = true
            var lastTs = Long.MIN_VALUE

            for (i in 0 until count) {
                val sample = samples[(start + i) and (RING_SIZE - 1)] ?: continue
                if (dimensionId != null && sample.dimensionId != null && sample.dimensionId != dimensionId) {
                    continue
                }
                val ts = sample.timestampMs
                if (ts < lastTs) inOrder = false
                lastTs = ts
                if (oldest == null || ts < oldest.timestampMs) oldest = sample
                if (newest == null || ts >= newest.timestampMs) newest = sample
                if (inOrder && prev != null && bracketA == null && targetTime >= prev.timestampMs && targetTime <= ts) {
                    bracketA = prev
                    bracketB = sample
                }
                prev = sample
            }

            if (newest == null || oldest == null) return currentBox
            if (nowMs - newest.timestampMs > MAX_SAMPLE_AGE_MS || newest.timestampMs > nowMs) {
                return currentBox
            }
            if (targetTime <= oldest.timestampMs) {
                return if (oldest.box.center().distanceTo(currentBox.center()) > MAX_TELEPORT_JUMP_BLOCKS) {
                    currentBox
                } else {
                    oldest.box
                }
            }
            if (targetTime >= newest.timestampMs) {
                // Interpolate smoothly between newest sample and currentBox (rejecting teleport jumps)
                if (newest.box.center().distanceTo(currentBox.center()) > MAX_TELEPORT_JUMP_BLOCKS) {
                    return currentBox
                }
                val span = (nowMs - newest.timestampMs).toDouble()
                val alpha = if (span <= 0.0) 1.0 else ((targetTime - newest.timestampMs).toDouble() / span).coerceIn(0.0, 1.0)
                return newest.box.lerp(currentBox, alpha)
            }

            if (!inOrder) {
                var bestA: TimedSample? = null
                var bestB: TimedSample? = null
                for (i in 0 until count) {
                    val sample = samples[(start + i) and (RING_SIZE - 1)] ?: continue
                    if (dimensionId != null && sample.dimensionId != null && sample.dimensionId != dimensionId) continue
                    val ts = sample.timestampMs
                    if (ts < targetTime && (bestA == null || ts >= bestA.timestampMs)) {
                        bestA = sample
                    }
                    if (ts >= targetTime && (bestB == null || ts < bestB.timestampMs)) {
                        bestB = sample
                    }
                }
                bracketA = bestA
                bracketB = bestB
            }

            val a = bracketA ?: return currentBox
            val b = bracketB ?: return currentBox
            if (a.box.center().distanceTo(b.box.center()) > MAX_TELEPORT_JUMP_BLOCKS) {
                return currentBox
            }
            val span = (b.timestampMs - a.timestampMs).toDouble()
            val alpha = if (span <= 0.0) 0.0 else ((targetTime - a.timestampMs).toDouble() / span).coerceIn(0.0, 1.0)
            val rewound = a.box.lerp(b.box, alpha)
            return if (rewound.center().distanceTo(currentBox.center()) > MAX_TELEPORT_JUMP_BLOCKS) {
                currentBox
            } else {
                rewound
            }
        }
    }

    private val rings = ConcurrentHashMap<UUID, EntityRing>()
    private val recordCounter = AtomicInteger(0)

    fun recordSample(entityId: UUID, timestampMs: Long, box: AabbBox, dimensionId: String? = null) {
        rings.computeIfAbsent(entityId) { EntityRing() }.record(timestampMs, box, dimensionId)
        if ((recordCounter.incrementAndGet() and (PRUNE_INTERVAL_CALLS - 1)) == 0) {
            pruneStale(timestampMs)
        }
    }

    fun pruneStale(nowMs: Long, maxIdleMs: Long = DEFAULT_IDLE_PRUNE_MS) {
        val cutoff = nowMs - maxIdleMs
        rings.entries.removeIf { (_, ring) -> ring.lastTimestampMs < cutoff }
    }

    fun removeEntity(entityId: UUID) {
        rings.remove(entityId)
    }

    fun clear() {
        rings.clear()
    }

    /**
     * Resolves the entity's AABB rewound by `shooterLatencyMs.coerceIn(0L, 150L)` (`INV-CMB-003`, `AUD-29`).
     * Falls back to [currentBox] if no valid in-dimension/fresh/non-teleport samples exist.
     */
    fun rewindBox(
        entityId: UUID,
        nowMs: Long,
        shooterLatencyMs: Long,
        currentBox: AabbBox,
        dimensionId: String? = null
    ): AabbBox {
        val clampedRewind = shooterLatencyMs.coerceIn(0L, MAX_REWIND_MS)
        if (clampedRewind == 0L) return currentBox

        val ring = rings[entityId] ?: return currentBox
        return ring.rewind(nowMs, nowMs - clampedRewind, currentBox, dimensionId)
    }

    /**
     * Returns `true` if solid current-world cover strictly between [shooterEye] and [rewoundHitPoint]
     * exhausts [ammoPenetrationPower] cumulatively across all intersecting blocks (`INV-CMB-003`, `AUD-29`).
     */
    fun isOccludedByCurrentWorld(
        shooterEye: Vec3d,
        rewoundHitPoint: Vec3d,
        currentSolidBlocks: List<VirtualProjectileEngine.BlockObstacle>,
        ammoPenetrationPower: Double
    ): Boolean {
        val dx = rewoundHitPoint.x - shooterEye.x
        val dy = rewoundHitPoint.y - shooterEye.y
        val dz = rewoundHitPoint.z - shooterEye.z

        var hits: MutableList<Pair<Double, Double>>? = null
        for (i in currentSolidBlocks.indices) {
            val block = currentSolidBlocks[i]
            if (block.material == MaterialClass.AIR) continue
            val bx = block.x.toDouble()
            val by = block.y.toDouble()
            val bz = block.z.toDouble()
            val t = AabbBox.intersectAabbRaw(
                shooterEye.x, shooterEye.y, shooterEye.z, dx, dy, dz,
                bx, by, bz, bx + 1.0, by + 1.0, bz + 1.0
            )
            if (t >= 0.0 && t < 1.0 - 1e-6) {
                val cost = block.material.penetrationCost
                if (!cost.isFinite()) return true
                val list = hits ?: ArrayList<Pair<Double, Double>>(4).also { hits = it }
                list.add(t to cost)
            }
        }
        val ordered = hits ?: return false
        if (ordered.size > 1) ordered.sortBy { it.first }
        var remainingPen = ammoPenetrationPower
        for ((_, cost) in ordered) {
            if (remainingPen < cost) return true
            remainingPen -= cost
        }
        return false
    }
}
