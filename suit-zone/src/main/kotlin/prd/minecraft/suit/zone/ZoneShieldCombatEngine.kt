package prd.minecraft.suit.zone

import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference

/**
 * Lock-free 20 TPS Protoss Plasma Shield runtime engine (`ADR-016`, `INV-THR-001`, `INV-ZONE-004`).
 *
 * - Evaluates and deducts live Shield HP strictly in memory on the server thread (zero DB I/O).
 * - Never auto-regenerates; restoration happens exclusively via resource-consuming Shield Battery
 *   recharges persisted atomically in PostgreSQL ([ZoneService.rechargeShieldBattery]).
 * - Packs `(hp, maxHp, invulnerable, epoch, dirty, collapsePending)` in a single immutable
 *   [ShieldLiveTuple] inside an [AtomicReference] so hits, recharges, snapshot syncs, and checkpoint
 *   drains transition atomically via CAS with zero torn reads (`BUG-02`).
 */
class ZoneShieldCombatEngine(
    private val snapshotCache: ZoneSnapshotCache
) {
    private data class ShieldLiveTuple(
        val hp: Long,
        val maxHp: Long,
        val invulnerable: Boolean,
        val epoch: Long = 0L,
        val dirty: Boolean = false,
        val collapsePending: Boolean = false,
        val pendingDamage: Long = 0L
    )

    private val liveStates = ConcurrentHashMap<UUID, AtomicReference<ShieldLiveTuple>>()

    /**
     * Resolves the shield-bearing root zone for [zone] (subzones share their parent ship/outpost's dome).
     */
    fun resolveShieldRoot(zone: ZoneRecord, snapshot: ZoneSnapshot): ZoneRecord {
        if (zone.parentZoneId == null) return zone
        var cur = zone
        val visited = HashSet<UUID>(4)
        visited.add(cur.zoneId)
        while (cur.parentZoneId != null) {
            val parent = snapshot.zonesById[cur.parentZoneId] ?: break
            if (!visited.add(parent.zoneId)) break
            cur = parent
        }
        return cur
    }

    /**
     * Synchronizes newly loaded DB snapshot schedules into live shield state via atomic CAS (`BUG-02`).
     * - If DB `shieldEpoch` advanced beyond live `epoch`, adopts the authoritative DB HP & epoch (`C-08`).
     * - Within the same epoch, preserves lower in-memory HP if a local combat tick is dirty.
     */
    fun syncFromSnapshot(snapshot: ZoneSnapshot) {
        val validIds = snapshot.shieldSchedulesByZone.keys
        liveStates.keys.removeIf { it !in validIds }
        for ((zoneId, schedule) in snapshot.shieldSchedulesByZone) {
            val safeMax = schedule.shieldMaxHp.coerceAtLeast(0L)
            val dbHp = schedule.shieldHp.coerceIn(0L, safeMax)
            val ref = liveStates[zoneId]
            if (ref == null) {
                val created = ShieldLiveTuple(
                    hp = dbHp,
                    maxHp = safeMax,
                    invulnerable = schedule.shieldInvulnerable,
                    epoch = schedule.shieldEpoch
                )
                val raced = liveStates.putIfAbsent(zoneId, AtomicReference(created))
                if (raced != null) {
                    applySnapshotCas(raced, dbHp, safeMax, schedule.shieldInvulnerable, schedule.shieldEpoch)
                }
            } else {
                applySnapshotCas(ref, dbHp, safeMax, schedule.shieldInvulnerable, schedule.shieldEpoch)
            }
        }
    }

    private fun applySnapshotCas(
        ref: AtomicReference<ShieldLiveTuple>,
        dbHp: Long,
        safeMax: Long,
        invulnerable: Boolean,
        scheduleEpoch: Long
    ) {
        ref.updateAndGet { cur ->
            when {
                scheduleEpoch > cur.epoch -> {
                    val preservedHp = (dbHp - cur.pendingDamage).coerceIn(0L, safeMax)
                    ShieldLiveTuple(
                        hp = preservedHp,
                        maxHp = safeMax,
                        invulnerable = invulnerable,
                        epoch = scheduleEpoch,
                        dirty = cur.pendingDamage > 0L,
                        collapsePending = if (preservedHp > 0L) false else cur.collapsePending,
                        pendingDamage = cur.pendingDamage
                    )
                }
                scheduleEpoch == cur.epoch && !cur.dirty && !cur.collapsePending -> cur.copy(
                    hp = dbHp,
                    maxHp = safeMax,
                    invulnerable = invulnerable
                )
                else -> cur.copy(
                    hp = cur.hp.coerceIn(0L, safeMax),
                    maxHp = safeMax,
                    invulnerable = invulnerable
                )
            }
        }
    }

    /**
     * Applies an authoritative DB-committed config or collapse update immediately to live memory (`C-08`).
     */
    fun applyAuthoritativeHp(
        zoneId: UUID,
        newHp: Long,
        maxHp: Long,
        invulnerable: Boolean = false,
        newEpoch: Long? = null
    ) {
        val safeMax = maxHp.coerceAtLeast(0L)
        val clamped = newHp.coerceIn(0L, safeMax)
        val ref = liveStates.computeIfAbsent(zoneId) {
            AtomicReference(ShieldLiveTuple(clamped, safeMax, invulnerable, epoch = newEpoch ?: 0L))
        }
        ref.updateAndGet { cur ->
            val nextEpoch = if (newEpoch != null && newEpoch >= cur.epoch) newEpoch else cur.epoch
            ShieldLiveTuple(
                hp = clamped,
                maxHp = safeMax,
                invulnerable = invulnerable,
                epoch = nextEpoch,
                dirty = false,
                collapsePending = false,
                pendingDamage = 0L
            )
        }
    }

    /**
     * Applies an additive HP delta from a paid Shield Battery recharge (`C-08`, `BUG-02`, `AUD-01`).
     * Epoch-idempotent: if `cur.epoch >= newEpoch` skips the delta so paid HP is NEVER double-credited;
     * if `newEpoch > cur.epoch + 1` (out-of-order concurrent recharge callback), anchors against
     * `committedDbHp - cur.pendingDamage` so skipped epochs never lose earlier paid HP in live memory or DB.
     */
    fun applyRechargeDelta(
        zoneId: UUID,
        addedHp: Long,
        maxHp: Long,
        newEpoch: Long,
        invulnerable: Boolean = false,
        committedDbHp: Long? = null
    ) {
        val safeMax = maxHp.coerceAtLeast(0L)
        val safeDelta = addedHp.coerceAtLeast(0L)
        val initialHp = (committedDbHp ?: safeDelta).coerceIn(0L, safeMax)
        val initial = ShieldLiveTuple(
            hp = initialHp,
            maxHp = safeMax,
            invulnerable = invulnerable,
            epoch = newEpoch,
            dirty = false,
            collapsePending = false,
            pendingDamage = 0L
        )
        val existing = liveStates.putIfAbsent(zoneId, AtomicReference(initial)) ?: return
        existing.updateAndGet { cur ->
            if (cur.epoch >= newEpoch) {
                // Already reflected at or beyond this epoch (idempotency guard against snapshot-vs-callback double credit).
                cur.copy(
                    hp = cur.hp.coerceIn(0L, safeMax),
                    maxHp = safeMax,
                    invulnerable = invulnerable
                )
            } else {
                val updatedHp = if (committedDbHp != null && newEpoch > cur.epoch + 1L) {
                    maxOf(cur.hp + safeDelta, committedDbHp - cur.pendingDamage).coerceIn(0L, safeMax)
                } else {
                    (cur.hp + safeDelta).coerceIn(0L, safeMax)
                }
                val needsCheckpoint = cur.pendingDamage > 0L || (committedDbHp != null && updatedHp < committedDbHp)
                ShieldLiveTuple(
                    hp = updatedHp,
                    maxHp = safeMax,
                    invulnerable = invulnerable,
                    epoch = newEpoch,
                    dirty = needsCheckpoint,
                    collapsePending = if (updatedHp > 0L) false else cur.collapsePending,
                    pendingDamage = cur.pendingDamage
                )
            }
        }
    }

    /**
     * Restores `dirty = true` when an async DB checkpoint persistence fails (`BUG-02`), so combat damage
     * is retried on the next flush instead of being silently lost. Skips stale epochs superseded by newer writes.
     */
    fun restoreDirty(zoneId: UUID, expectedEpoch: Long? = null) {
        val ref = liveStates[zoneId] ?: return
        ref.updateAndGet { cur ->
            if (cur.dirty) {
                cur
            } else if (expectedEpoch != null && cur.epoch != expectedEpoch) {
                cur
            } else {
                cur.copy(dirty = true)
            }
        }
    }

    fun restoreDirtyCheckpoints(checkpoints: Map<UUID, ShieldCheckpoint>) {
        for ((zoneId, cp) in checkpoints) {
            restoreDirty(zoneId, cp.epoch)
        }
    }

    /**
     * Releases `collapsePending` if async DB `collapseShieldToBreached` failed (`C-08`), allowing retry
     * so a 0-HP shield can NEVER stay permanently stuck in `SHIELD_ENGAGED`.
     */
    fun markCollapseFailed(zoneId: UUID) {
        liveStates[zoneId]?.updateAndGet { cur ->
            if (cur.collapsePending) cur.copy(collapsePending = false) else cur
        }
    }

    /**
     * Finds zones whose live shield HP is 0 while DB state is still `SHIELD_ENGAGED` (or `DUEL_COMBAT`)
     * and atomically claims `collapsePending` for a retry (`C-08`).
     */
    fun claimStuckZeroHpCollapseZones(
        evaluator: ZonePolicyEvaluator,
        now: Instant = Instant.now()
    ): List<ZoneRecord> {
        val snapshot = snapshotCache.snapshot()
        val stuck = mutableListOf<ZoneRecord>()
        for ((zoneId, ref) in liveStates) {
            val cur = ref.get()
            if (cur.invulnerable || cur.maxHp <= 0L || cur.hp > 0L) continue
            val zone = snapshot.zonesById[zoneId] ?: continue
            val effective = evaluator.effectiveOperationalState(zone, snapshot, now)
            if (effective != ZoneOperationalState.SHIELD_ENGAGED && effective != ZoneOperationalState.DUEL_COMBAT) {
                if (cur.collapsePending) {
                    ref.updateAndGet { t -> if (t.collapsePending) t.copy(collapsePending = false) else t }
                }
                continue
            }
            while (true) {
                val latest = ref.get()
                if (latest.invulnerable || latest.maxHp <= 0L || latest.hp > 0L || latest.collapsePending) break
                if (ref.compareAndSet(latest, latest.copy(collapsePending = true))) {
                    stuck.add(zone)
                    break
                }
            }
        }
        return stuck
    }

    fun currentHp(zoneId: UUID): Long {
        val live = liveStates[zoneId]
        if (live != null) return live.get().hp
        return snapshotCache.snapshot().shieldSchedulesByZone[zoneId]?.shieldHp ?: 0L
    }

    fun currentEpoch(zoneId: UUID): Long {
        val live = liveStates[zoneId]
        if (live != null) return live.get().epoch
        return snapshotCache.snapshot().shieldSchedulesByZone[zoneId]?.shieldEpoch ?: 0L
    }

    fun maxHp(zoneId: UUID): Long {
        val live = liveStates[zoneId]
        if (live != null) return live.get().maxHp
        return snapshotCache.snapshot().shieldSchedulesByZone[zoneId]?.shieldMaxHp ?: 0L
    }

    /**
     * Absorbs a hostile strike against [targetZone]'s Protoss Plasma Shield when the shield is in
     * `SHIELD_ENGAGED` (or `DUEL_COMBAT` while shield HP > 0).
     *
     * Returns [ShieldImpactResult.collapsedToBreached] == `true` ONCE on the exact hit that brings HP to 0
     * (or on a subsequent hit if a prior collapse attempt failed and cleared `collapsePending` — `C-08`).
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

        val ref = liveStates.computeIfAbsent(root.zoneId) {
            val safeMax = schedule.shieldMaxHp.coerceAtLeast(0L)
            AtomicReference(
                ShieldLiveTuple(
                    hp = schedule.shieldHp.coerceIn(0L, safeMax),
                    maxHp = safeMax,
                    invulnerable = schedule.shieldInvulnerable,
                    epoch = schedule.shieldEpoch
                )
            )
        }

        val dmg = ZoneShieldEvaluator.effectiveShieldDamage(rawDamage, kind)
        while (true) {
            val cur = ref.get()
            if (cur.invulnerable || cur.maxHp <= 0L || dmg <= 0L) {
                return ShieldImpactResult(true, root, 0L, cur.hp, cur.maxHp, false)
            }
            val nextHp = (cur.hp - dmg).coerceAtLeast(0L)
            val actualDealt = (cur.hp - nextHp).coerceAtLeast(0L)
            val collapsed = nextHp == 0L && !cur.collapsePending
            val next = cur.copy(
                hp = nextHp,
                dirty = cur.dirty || actualDealt > 0L,
                collapsePending = cur.collapsePending || collapsed,
                pendingDamage = (cur.pendingDamage + actualDealt).coerceAtMost(cur.maxHp)
            )
            if (ref.compareAndSet(cur, next)) {
                return ShieldImpactResult(
                    absorbed = true,
                    zone = root,
                    damageDealt = actualDealt,
                    remainingHp = nextHp,
                    maxHp = next.maxHp,
                    collapsedToBreached = collapsed
                )
            }
        }
    }

    /**
     * Atomically drains all dirty zones along with their consistent `(hp, epoch)` snapshot (`C-08`, `BUG-02`).
     */
    fun drainDirtyCheckpointsWithEpoch(): Map<UUID, ShieldCheckpoint> {
        val out = LinkedHashMap<UUID, ShieldCheckpoint>()
        for ((zoneId, ref) in liveStates) {
            while (true) {
                val cur = ref.get()
                if (!cur.dirty) break
                if (ref.compareAndSet(cur, cur.copy(dirty = false, pendingDamage = 0L))) {
                    out[zoneId] = ShieldCheckpoint(hp = cur.hp, epoch = cur.epoch)
                    break
                }
            }
        }
        return out
    }

    /**
     * Drains all zones whose live HP changed since the last DB checkpoint for async persistence (`Suit.ioScope`).
     */
    fun drainDirtyCheckpoints(): Map<UUID, Long> =
        drainDirtyCheckpointsWithEpoch().mapValues { it.value.hp }

    fun reset() {
        liveStates.clear()
    }
}
