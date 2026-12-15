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
    data class LiveShieldState(
        val hp: Long,
        val maxHp: Long,
        val invulnerable: Boolean,
        val epoch: Long,
        val totalDamageDealt: Long
    )

    private data class ShieldLiveTuple(
        val hp: Long,
        val maxHp: Long,
        val invulnerable: Boolean,
        val epoch: Long = 0L,
        val dirty: Boolean = false,
        val collapsePending: Boolean = false,
        val inFlightCheckpoints: Int = 0,
        val totalDamageDealt: Long = 0L,
        val epochDamageBaseline: Long = 0L,
        val inFlightDamageWatermark: Long = 0L
    )

    private val liveStates = ConcurrentHashMap<UUID, AtomicReference<ShieldLiveTuple>>()
    private val epochDamageWatermarks = ConcurrentHashMap<UUID, ConcurrentHashMap<Long, Long>>()

    fun readLiveState(zoneId: UUID): LiveShieldState? {
        val cur = liveStates[zoneId]?.get() ?: return null
        return LiveShieldState(
            hp = cur.hp,
            maxHp = cur.maxHp,
            invulnerable = cur.invulnerable,
            epoch = cur.epoch,
            totalDamageDealt = cur.totalDamageDealt
        )
    }

    fun currentTotalDamage(zoneId: UUID): Long =
        liveStates[zoneId]?.get()?.totalDamageDealt ?: 0L

    fun recordEpochDamageWatermark(zoneId: UUID, epoch: Long, totalDamageDealt: Long) {
        epochDamageWatermarks
            .computeIfAbsent(zoneId) { ConcurrentHashMap() }[epoch] = totalDamageDealt.coerceAtLeast(0L)
    }

    fun damageWatermarkForEpoch(zoneId: UUID, epoch: Long): Long? =
        epochDamageWatermarks[zoneId]?.get(epoch)

    private fun pruneWatermarksBefore(zoneId: UUID, currentEpoch: Long) {
        val map = epochDamageWatermarks[zoneId] ?: return
        map.keys.removeIf { it < currentEpoch }
    }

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
        epochDamageWatermarks.keys.removeIf { it !in validIds }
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
                    applySnapshotCas(zoneId, raced, dbHp, safeMax, schedule.shieldInvulnerable, schedule.shieldEpoch)
                }
            } else {
                applySnapshotCas(zoneId, ref, dbHp, safeMax, schedule.shieldInvulnerable, schedule.shieldEpoch)
            }
        }
    }

    private fun applySnapshotCas(
        zoneId: UUID,
        ref: AtomicReference<ShieldLiveTuple>,
        dbHp: Long,
        safeMax: Long,
        invulnerable: Boolean,
        scheduleEpoch: Long
    ) {
        val updated = ref.updateAndGet { cur ->
            when {
                scheduleEpoch > cur.epoch -> {
                    val baseline = damageWatermarkForEpoch(zoneId, scheduleEpoch) ?: cur.epochDamageBaseline
                    val deltaDamage = (cur.totalDamageDealt - baseline).coerceAtLeast(0L)
                    val preservedHp = (dbHp - deltaDamage).coerceIn(0L, safeMax)
                    ShieldLiveTuple(
                        hp = preservedHp,
                        maxHp = safeMax,
                        invulnerable = invulnerable,
                        epoch = scheduleEpoch,
                        dirty = deltaDamage > 0L,
                        collapsePending = if (preservedHp > 0L) false else cur.collapsePending,
                        inFlightCheckpoints = 0,
                        totalDamageDealt = cur.totalDamageDealt,
                        epochDamageBaseline = baseline,
                        inFlightDamageWatermark = baseline
                    )
                }
                scheduleEpoch == cur.epoch && !cur.dirty && !cur.collapsePending && cur.inFlightCheckpoints == 0 -> {
                    // Within a single epoch, DB HP can only decrease via checkpoints; never let a stale snapshot heal live HP.
                    val clampedHp = minOf(cur.hp, dbHp).coerceIn(0L, safeMax)
                    cur.copy(
                        hp = clampedHp,
                        maxHp = safeMax,
                        invulnerable = invulnerable
                    )
                }
                else -> cur.copy(
                    hp = cur.hp.coerceIn(0L, safeMax),
                    maxHp = safeMax,
                    invulnerable = invulnerable
                )
            }
        }
        pruneWatermarksBefore(zoneId, updated.epoch)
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
        val updated = ref.updateAndGet { cur ->
            val nextEpoch = if (newEpoch != null && newEpoch >= cur.epoch) newEpoch else cur.epoch
            ShieldLiveTuple(
                hp = clamped,
                maxHp = safeMax,
                invulnerable = invulnerable,
                epoch = nextEpoch,
                dirty = false,
                collapsePending = false,
                inFlightCheckpoints = 0,
                totalDamageDealt = cur.totalDamageDealt,
                epochDamageBaseline = cur.totalDamageDealt,
                inFlightDamageWatermark = cur.totalDamageDealt
            )
        }
        pruneWatermarksBefore(zoneId, updated.epoch)
    }

    /**
     * Applies an additive HP delta from a paid Shield Battery recharge (`C-08`, `BUG-02`, `AUD-01`).
     * Epoch-idempotent: if `cur.epoch >= newEpoch` skips the delta so paid HP is NEVER double-credited.
     * When [committedDbHp] is supplied, subtracts ONLY damage accrued after [capturedDamage] (or the recorded
     * epoch watermark) so damage already accounted for in the recharge DB transaction is NEVER double-subtracted.
     */
    fun applyRechargeDelta(
        zoneId: UUID,
        addedHp: Long,
        maxHp: Long,
        newEpoch: Long,
        invulnerable: Boolean = false,
        committedDbHp: Long? = null,
        capturedDamage: Long? = null
    ) {
        val safeMax = maxHp.coerceAtLeast(0L)
        val safeDelta = addedHp.coerceAtLeast(0L)
        val initialHp = (committedDbHp ?: safeDelta).coerceIn(0L, safeMax)
        val initialBaseline = (capturedDamage ?: 0L).coerceAtLeast(0L)
        val initial = ShieldLiveTuple(
            hp = initialHp,
            maxHp = safeMax,
            invulnerable = invulnerable,
            epoch = newEpoch,
            dirty = false,
            collapsePending = false,
            inFlightCheckpoints = 0,
            totalDamageDealt = initialBaseline,
            epochDamageBaseline = initialBaseline,
            inFlightDamageWatermark = initialBaseline
        )
        val existing = liveStates.putIfAbsent(zoneId, AtomicReference(initial))
        if (existing == null) {
            pruneWatermarksBefore(zoneId, newEpoch)
            return
        }
        val updated = existing.updateAndGet { cur ->
            if (cur.epoch >= newEpoch) {
                // Already reflected at or beyond this epoch (idempotency guard against snapshot-vs-callback double credit).
                cur.copy(
                    hp = cur.hp.coerceIn(0L, safeMax),
                    maxHp = safeMax,
                    invulnerable = invulnerable
                )
            } else if (committedDbHp != null) {
                val clampedDbHp = committedDbHp.coerceIn(0L, safeMax)
                val baseline = capturedDamage ?: damageWatermarkForEpoch(zoneId, newEpoch) ?: cur.epochDamageBaseline
                val deltaDamage = (cur.totalDamageDealt - baseline).coerceAtLeast(0L)
                val updatedHp = (clampedDbHp - deltaDamage).coerceIn(0L, safeMax)
                val needsCheckpoint = deltaDamage > 0L || updatedHp < clampedDbHp
                ShieldLiveTuple(
                    hp = updatedHp,
                    maxHp = safeMax,
                    invulnerable = invulnerable,
                    epoch = newEpoch,
                    dirty = needsCheckpoint,
                    collapsePending = if (updatedHp > 0L) false else cur.collapsePending,
                    inFlightCheckpoints = 0,
                    totalDamageDealt = cur.totalDamageDealt,
                    epochDamageBaseline = baseline,
                    inFlightDamageWatermark = baseline
                )
            } else {
                val updatedHp = (cur.hp + safeDelta).coerceIn(0L, safeMax)
                val nextBaseline = if (cur.dirty) cur.epochDamageBaseline else cur.totalDamageDealt
                ShieldLiveTuple(
                    hp = updatedHp,
                    maxHp = safeMax,
                    invulnerable = invulnerable,
                    epoch = newEpoch,
                    dirty = cur.dirty,
                    collapsePending = if (updatedHp > 0L) false else cur.collapsePending,
                    inFlightCheckpoints = 0,
                    totalDamageDealt = cur.totalDamageDealt,
                    epochDamageBaseline = nextBaseline,
                    inFlightDamageWatermark = nextBaseline
                )
            }
        }
        pruneWatermarksBefore(zoneId, updated.epoch)
    }

    /**
     * Acknowledges successful DB persistence of a drained checkpoint batch, clearing its in-flight guard
     * and advancing `epochDamageBaseline` for matching epochs once all in-flight batches for that zone complete.
     */
    fun markCheckpointsPersisted(checkpoints: Map<UUID, ShieldCheckpoint>) {
        for ((zoneId, cp) in checkpoints) {
            val ref = liveStates[zoneId] ?: continue
            ref.updateAndGet { cur ->
                if (cur.epoch != cp.epoch) {
                    cur
                } else {
                    val nextInFlight = (cur.inFlightCheckpoints - 1).coerceAtLeast(0)
                    val nextBaseline = if (nextInFlight == 0) {
                        maxOf(cur.epochDamageBaseline, cur.inFlightDamageWatermark)
                    } else {
                        cur.epochDamageBaseline
                    }
                    cur.copy(
                        inFlightCheckpoints = nextInFlight,
                        epochDamageBaseline = nextBaseline
                    )
                }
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
            if (expectedEpoch != null && cur.epoch != expectedEpoch) {
                cur
            } else if (cur.dirty && cur.inFlightCheckpoints == 0) {
                cur
            } else {
                cur.copy(
                    dirty = true,
                    inFlightCheckpoints = (cur.inFlightCheckpoints - 1).coerceAtLeast(0)
                )
            }
        }
    }

    fun restoreDirtyCheckpoints(checkpoints: Map<UUID, ShieldCheckpoint>) {
        for ((zoneId, cp) in checkpoints) {
            restoreDirty(zoneId, cp.epoch)
        }
    }

    data class StuckShieldCollapse(
        val zone: ZoneRecord,
        val shieldEpoch: Long
    )

    /**
     * Releases `collapsePending` if async DB `collapseShieldToBreached` failed (`C-08`), allowing retry
     * so a 0-HP shield can NEVER stay permanently stuck in `SHIELD_ENGAGED`.
     */
    fun markCollapseFailed(zoneId: UUID, expectedEpoch: Long? = null) {
        liveStates[zoneId]?.updateAndGet { cur ->
            if (cur.collapsePending && (expectedEpoch == null || cur.epoch == expectedEpoch)) {
                cur.copy(collapsePending = false)
            } else {
                cur
            }
        }
    }

    /**
     * Finds zones whose live shield HP is 0 while DB state is still `SHIELD_ENGAGED` (or `DUEL_COMBAT`)
     * and atomically claims `collapsePending` for a retry (`C-08`) with the live epoch snapshot (`S3-01`).
     */
    fun claimStuckZeroHpCollapseTargets(
        evaluator: ZonePolicyEvaluator,
        now: Instant = Instant.now()
    ): List<StuckShieldCollapse> {
        val snapshot = snapshotCache.snapshot()
        val stuck = mutableListOf<StuckShieldCollapse>()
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
                    stuck.add(StuckShieldCollapse(zone = zone, shieldEpoch = latest.epoch))
                    break
                }
            }
        }
        return stuck
    }

    fun claimStuckZeroHpCollapseZones(
        evaluator: ZonePolicyEvaluator,
        now: Instant = Instant.now()
    ): List<ZoneRecord> =
        claimStuckZeroHpCollapseTargets(evaluator, now).map { it.zone }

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
            return ShieldImpactResult(false, root, 0L, currentHp(root.zoneId), schedule.shieldMaxHp, false, currentEpoch(root.zoneId))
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
                return ShieldImpactResult(true, root, 0L, cur.hp, cur.maxHp, false, cur.epoch)
            }
            val nextHp = (cur.hp - dmg).coerceAtLeast(0L)
            val actualDealt = (cur.hp - nextHp).coerceAtLeast(0L)
            val collapsed = nextHp == 0L && !cur.collapsePending
            val nextDamage = try {
                Math.addExact(cur.totalDamageDealt, actualDealt)
            } catch (_: ArithmeticException) {
                Long.MAX_VALUE
            }
            val next = cur.copy(
                hp = nextHp,
                dirty = cur.dirty || actualDealt > 0L,
                collapsePending = cur.collapsePending || collapsed,
                totalDamageDealt = nextDamage
            )
            if (ref.compareAndSet(cur, next)) {
                return ShieldImpactResult(
                    absorbed = true,
                    zone = root,
                    damageDealt = actualDealt,
                    remainingHp = nextHp,
                    maxHp = next.maxHp,
                    collapsedToBreached = collapsed,
                    shieldEpoch = cur.epoch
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
                val next = cur.copy(
                    dirty = false,
                    inFlightCheckpoints = cur.inFlightCheckpoints + 1,
                    inFlightDamageWatermark = cur.totalDamageDealt
                )
                if (ref.compareAndSet(cur, next)) {
                    out[zoneId] = ShieldCheckpoint(hp = cur.hp, epoch = cur.epoch)
                    break
                }
            }
        }
        return out
    }

    /**
     * Drains all zones whose live HP changed since the last DB checkpoint for async persistence (`SuitCoreRuntime.ioScope`).
     */
    fun drainDirtyCheckpoints(): Map<UUID, Long> =
        drainDirtyCheckpointsWithEpoch().mapValues { it.value.hp }

    fun reset() {
        liveStates.clear()
        epochDamageWatermarks.clear()
    }
}
