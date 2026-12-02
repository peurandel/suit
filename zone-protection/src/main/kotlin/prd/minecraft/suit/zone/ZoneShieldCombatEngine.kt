package prd.minecraft.suit.zone

import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Lock-free 20 TPS Protoss Plasma Shield runtime engine (`ADR-016`, `INV-THR-001`, `INV-ZONE-004`).
 *
 * - Evaluates and deducts live Shield HP strictly in memory on the server thread (zero DB I/O).
 * - Never auto-regenerates; restoration happens exclusively via resource-consuming Shield Battery
 *   recharges persisted atomically in PostgreSQL ([ZoneService.rechargeShieldBattery]).
 * - Tracks dirty zones for periodic async DB checkpointing and signals single-shot collapse to
 *   `BREACHED` the instant HP crosses `> 0 -> 0`.
 */
class ZoneShieldCombatEngine(
    private val snapshotCache: ZoneSnapshotCache
) {
    private data class LiveShieldState(
        val hp: AtomicLong,
        @Volatile var maxHp: Long,
        @Volatile var invulnerable: Boolean,
        val dirty: AtomicBoolean = AtomicBoolean(false),
        val collapsePending: AtomicBoolean = AtomicBoolean(false)
    )

    private val liveStates = ConcurrentHashMap<UUID, LiveShieldState>()

    /**
     * Resolves the shield-bearing root zone for [zone] (subzones share their parent ship/outpost's dome).
     */
    fun resolveShieldRoot(zone: ZoneRecord, snapshot: ZoneSnapshot): ZoneRecord {
        var cur = zone
        val visited = HashSet<UUID>()
        visited.add(cur.zoneId)
        while (cur.parentZoneId != null) {
            val parent = snapshot.zonesById[cur.parentZoneId] ?: break
            if (!visited.add(parent.zoneId)) break
            cur = parent
        }
        return cur
    }

    /**
     * Synchronizes newly loaded DB snapshot schedules into live shield state.
     * Preserves lower in-memory HP if a local combat tick is dirty and DB has not yet been recharged above it.
     */
    fun syncFromSnapshot(snapshot: ZoneSnapshot) {
        val validIds = snapshot.shieldSchedulesByZone.keys
        liveStates.keys.removeIf { it !in validIds }
        for ((zoneId, schedule) in snapshot.shieldSchedulesByZone) {
            val existing = liveStates[zoneId]
            if (existing == null) {
                liveStates[zoneId] = LiveShieldState(
                    hp = AtomicLong(schedule.shieldHp.coerceIn(0L, schedule.shieldMaxHp)),
                    maxHp = schedule.shieldMaxHp,
                    invulnerable = schedule.shieldInvulnerable
                )
            } else {
                existing.maxHp = schedule.shieldMaxHp
                existing.invulnerable = schedule.shieldInvulnerable
                if (!existing.dirty.get() && !existing.collapsePending.get()) {
                    existing.hp.set(schedule.shieldHp.coerceIn(0L, schedule.shieldMaxHp))
                } else {
                    // Clamp if maxHp was reduced by admin config
                    existing.hp.updateAndGet { cur -> cur.coerceIn(0L, schedule.shieldMaxHp) }
                }
            }
        }
    }

    /**
     * Applies an authoritative DB-committed recharge/config update immediately to live memory.
     */
    fun applyAuthoritativeHp(zoneId: UUID, newHp: Long, maxHp: Long, invulnerable: Boolean = false) {
        val clamped = newHp.coerceIn(0L, maxHp.coerceAtLeast(0L))
        liveStates.compute(zoneId) { _, existing ->
            if (existing == null) {
                LiveShieldState(AtomicLong(clamped), maxHp, invulnerable)
            } else {
                existing.maxHp = maxHp
                existing.invulnerable = invulnerable
                existing.hp.set(clamped)
                existing.dirty.set(false)
                if (clamped > 0L) {
                    existing.collapsePending.set(false)
                }
                existing
            }
        }
    }

    fun currentHp(zoneId: UUID): Long {
        val live = liveStates[zoneId]
        if (live != null) return live.hp.get()
        return snapshotCache.snapshot().shieldSchedulesByZone[zoneId]?.shieldHp ?: 0L
    }

    fun maxHp(zoneId: UUID): Long {
        val live = liveStates[zoneId]
        if (live != null) return live.maxHp
        return snapshotCache.snapshot().shieldSchedulesByZone[zoneId]?.shieldMaxHp ?: 0L
    }

    /**
     * Absorbs a hostile strike against [targetZone]'s Protoss Plasma Shield when the shield is in
     * `SHIELD_ENGAGED` (or `DUEL_COMBAT` while shield HP > 0).
     *
     * Returns [ShieldImpactResult.collapsedToBreached] == `true` ONCE on the exact hit that brings HP to 0.
     */
    fun absorbHostileHit(
        targetZone: ZoneRecord,
        rawDamage: Double,
        kind: ZoneShieldDamageKind,
        evaluator: ZonePolicyEvaluator,
        now: Instant = Instant.now()
    ): ShieldImpactResult {
        val snapshot = snapshotCache.snapshot()
        val root = resolveShieldRoot(targetZone, snapshot)
        val state = evaluator.effectiveOperationalState(root, snapshot, now)
        val schedule = snapshot.shieldSchedulesByZone[root.zoneId]
            ?: return ShieldImpactResult(false, root, 0L, 0L, 0L, false)

        if (state != ZoneOperationalState.SHIELD_ENGAGED && state != ZoneOperationalState.DUEL_COMBAT) {
            return ShieldImpactResult(false, root, 0L, currentHp(root.zoneId), schedule.shieldMaxHp, false)
        }

        val live = liveStates.computeIfAbsent(root.zoneId) {
            LiveShieldState(
                hp = AtomicLong(schedule.shieldHp.coerceIn(0L, schedule.shieldMaxHp)),
                maxHp = schedule.shieldMaxHp,
                invulnerable = schedule.shieldInvulnerable
            )
        }

        if (live.invulnerable || live.maxHp <= 0L) {
            return ShieldImpactResult(true, root, 0L, live.hp.get(), live.maxHp, false)
        }

        val dmg = ZoneShieldEvaluator.effectiveShieldDamage(rawDamage, kind)
        if (dmg <= 0L) {
            return ShieldImpactResult(true, root, 0L, live.hp.get(), live.maxHp, false)
        }

        var prevHp = 0L
        val nextHp = live.hp.updateAndGet { cur ->
            prevHp = cur
            (cur - dmg).coerceAtLeast(0L)
        }
        val actualDealt = (prevHp - nextHp).coerceAtLeast(0L)
        if (actualDealt > 0L) {
            live.dirty.set(true)
        }

        val collapsed = prevHp > 0L && nextHp == 0L && live.collapsePending.compareAndSet(false, true)
        return ShieldImpactResult(
            absorbed = true,
            zone = root,
            damageDealt = actualDealt,
            remainingHp = nextHp,
            maxHp = live.maxHp,
            collapsedToBreached = collapsed
        )
    }

    /**
     * Drains all zones whose live HP changed since the last DB checkpoint for async persistence (`Suit.ioScope`).
     */
    fun drainDirtyCheckpoints(): Map<UUID, Long> {
        val out = LinkedHashMap<UUID, Long>()
        for ((zoneId, state) in liveStates) {
            if (state.dirty.compareAndSet(true, false)) {
                out[zoneId] = state.hp.get()
            }
        }
        return out
    }

    fun reset() {
        liveStates.clear()
    }
}
