package prd.minecraft.suit.combat

import prd.minecraft.suit.social.IffContext
import prd.minecraft.suit.social.SocialIffResolver
import prd.minecraft.suit.zone.BoundaryActionKind
import prd.minecraft.suit.zone.ShieldImpactResult
import prd.minecraft.suit.zone.ZoneOperationalState
import prd.minecraft.suit.zone.ZonePolicyEvaluator
import prd.minecraft.suit.zone.ZoneRecord
import prd.minecraft.suit.zone.ZoneShieldCombatEngine
import prd.minecraft.suit.zone.ZoneSnapshotCache
import java.time.Instant
import java.util.UUID

/**
 * Unified server-side SF combat resolution pipeline (`ADR-014` §5.3, `ADR-016`, `ADR-020` M3).
 *
 * Guarantees:
 * - `INV-CMB-001`: Every ballistic shot passes `:suit-social` [SocialIffResolver] (`FRIEND` never bypasses IFF)
 *   and `:suit-zone` [ZonePolicyEvaluator] (bidirectional safezone, asymmetric bunker defense, Lock-in CQB).
 * - `INV-CMB-003`: Optional lag compensation is strictly clamped to `0..150ms` and validated against current-world cover.
 * - `INV-CMB-005`: Hostile shots crossing a `SHIELD_ENGAGED` boundary are absorbed ONCE by [ZoneShieldCombatEngine]
 *   with the ammo's [ZoneShieldDamageKind] multiplier and never reach interior victims; block-mutating pierce
 *   is gated by [ZonePolicyEvaluator.evaluateBlockBreak].
 */
class CombatResolutionPipeline(
    private val iffResolver: SocialIffResolver,
    private val zoneSnapshotCache: ZoneSnapshotCache,
    private val zoneEvaluator: ZonePolicyEvaluator,
    private val shieldEngine: ZoneShieldCombatEngine,
    private val lagBuffer: LagCompensationBuffer = LagCompensationBuffer(),
    private val feelAdapter: CombatFeelAdapter = NoOpCombatFeelAdapter
) {
    sealed class HitOutcome {
        data class DamageApplied(
            val targetId: UUID,
            val hitPos: Vec3d,
            val hitZone: HitZone,
            val distanceMeters: Double,
            val finalDamage: Double
        ) : HitOutcome()

        data class BlockedByIff(
            val targetId: UUID,
            val reason: String
        ) : HitOutcome()

        data class BlockedByZone(
            val targetId: UUID,
            val zone: ZoneRecord?,
            val reason: String
        ) : HitOutcome()

        data class AbsorbedByShield(
            val zone: ZoneRecord,
            val impact: ShieldImpactResult
        ) : HitOutcome()

        data class BlockedByWallOcclusion(
            val targetId: UUID
        ) : HitOutcome()
    }

    data class ResolutionResult(
        val trace: VirtualProjectileEngine.StepTrace,
        val outcomes: List<HitOutcome>,
        val brokenBlocks: List<VirtualProjectileEngine.BlockObstacle>
    )

    /**
     * Resolves one simulation step (or full hitscan ray) of [projectile] through IFF, Zone, Shield,
     * lag-compensation occlusion, and unified SF armor mitigation.
     */
    fun resolveStep(
        projectile: VirtualProjectileEngine.VirtualProjectile,
        targets: List<VirtualProjectileEngine.TargetEntity>,
        blocks: List<VirtualProjectileEngine.BlockObstacle>,
        nowMs: Long,
        shooterLatencyMs: Long = 0L,
        now: Instant = Instant.ofEpochMilli(nowMs),
        isAdminBypass: Boolean = false
    ): ResolutionResult {
        val rewoundTargets = if (shooterLatencyMs > 0L) {
            targets.map { target ->
                target.copy(
                    box = lagBuffer.rewindBox(target.entityId, nowMs, shooterLatencyMs, target.box, projectile.dimensionId)
                )
            }
        } else {
            targets
        }

        // Step 1: Simulate swept/hitscan ray with ZonePolicyEvaluator.evaluateBlockBreak guard (`INV-CMB-005`)
        val trace = VirtualProjectileEngine.simulateStep(
            projectile = projectile,
            targets = rewoundTargets,
            blocks = blocks,
            canBreakBlock = { block ->
                zoneEvaluator.evaluateBlockBreak(
                    actorUuid = projectile.shooterUuid,
                    dimensionId = projectile.dimensionId,
                    bx = block.x,
                    by = block.y,
                    bz = block.z,
                    isBreachableBlock = false,
                    isAdminBypass = isAdminBypass,
                    now = now,
                    actorX = projectile.origin.x,
                    actorY = projectile.origin.y,
                    actorZ = projectile.origin.z
                ).allowed
            }
        )

        val outcomes = mutableListOf<HitOutcome>()
        var shieldAbsorbedOnce = false
        var finalProjectile = trace.nextProjectile

        // Step 2 (AUD-28): Swept segment [trace.startPos, trace.endPos] intersection against all SHIELD_ENGAGED domes
        // Prevents tunneling completely across a dome in 1 tick while keeping pre-shield entity/block hits intact.
        val snapshot = zoneSnapshotCache.snapshot()
        val virtualFallback = zoneSnapshotCache.currentVirtualMothership()
        val originZone = snapshot.primaryZoneAt(
            projectile.dimensionId,
            projectile.origin.x, projectile.origin.y, projectile.origin.z,
            virtualFallback
        )
        val originRootId = originZone?.let { shieldEngine.resolveShieldRoot(it, snapshot).zoneId }

        val shieldHit = if (!isAdminBypass) {
            findEarliestShieldEntry(
                dimensionId = projectile.dimensionId,
                start = trace.startPos,
                end = trace.endPos,
                origin = projectile.origin,
                originRootId = originRootId,
                snapshot = snapshot,
                now = now
            )
        } else {
            null
        }
        val stoppedLength = trace.startPos.distanceTo(trace.endPos)
        // Rescale tShield (over [trace.startPos, trace.endPos]) into the full unclipped step parameter space
        // used by BlockImpact.t and EntityImpact.t (`INV-CMB-005`).
        val shieldCutoffT = if (shieldHit != null) {
            if (trace.fullSegmentLength > 1e-12) {
                (stoppedLength * shieldHit.first) / trace.fullSegmentLength
            } else {
                shieldHit.first
            }
        } else {
            Double.POSITIVE_INFINITY
        }

        // AUD-30 & AUD-28: Only pierced blocks strictly in front of any shield dome cutoff can break
        val brokenBlocks = trace.blockImpacts
            .filter { it.pierced && it.block.mutableOnPierce && it.blockMutationAllowed && it.t < shieldCutoffT }
            .map { it.block }

        // Step 3: Resolve each entity impact strictly in front of shieldCutoffT through occlusion -> IFF -> Zone/Shield -> Armor mitigation
        for (impact in trace.entityImpacts) {
            if (impact.t >= shieldCutoffT) break
            val target = impact.target

            // INV-CMB-003 & AUD-29: Rewound shots must pass current-world solid cover occlusion check from trace.startPos
            if (shooterLatencyMs > 0L && lagBuffer.isOccludedByCurrentWorld(
                    shooterEye = trace.startPos,
                    rewoundHitPoint = impact.hitPos,
                    currentSolidBlocks = blocks,
                    ammoPenetrationPower = projectile.remainingPenetration
                )
            ) {
                outcomes.add(HitOutcome.BlockedByWallOcclusion(target.entityId))
                continue
            }

            // INV-CMB-001: Deterministic Social IFF check (`FRIEND` never bypasses IFF)
            if (target.isPlayer) {
                val iff = iffResolver.resolve(
                    actorUuid = projectile.shooterUuid,
                    targetUuid = target.entityId,
                    context = IffContext.COMBAT_DAMAGE,
                    now = now
                )
                if (iff.friendlyFireBlocked) {
                    outcomes.add(HitOutcome.BlockedByIff(target.entityId, iff.detail))
                    continue
                }
            }

            // INV-CMB-001 & INV-CMB-005: Zone bidirectional protection, asymmetric bunker defense, Lock-in CQB, SHIELD_ENGAGED
            val zoneDecision = zoneEvaluator.evaluateEntityDamage(
                attackerUuid = projectile.shooterUuid,
                victimUuid = target.entityId,
                attackerDim = projectile.dimensionId,
                attackerX = projectile.origin.x,
                attackerY = projectile.origin.y,
                attackerZ = projectile.origin.z,
                victimDim = projectile.dimensionId,
                victimX = impact.hitPos.x,
                victimY = impact.hitPos.y,
                victimZ = impact.hitPos.z,
                isVictimPlayer = target.isPlayer,
                isVictimNonHostile = target.isNonHostile,
                isAdminBypass = isAdminBypass,
                now = now
            )

            if (!zoneDecision.allowed) {
                if (zoneDecision.reason == "shield_absorbed" && zoneDecision.zone != null) {
                    if (!shieldAbsorbedOnce) {
                        val shieldRaw = projectile.ammo.baseDamage *
                            projectile.falloff.multiplierAt(impact.distanceMeters) *
                            impact.damageScaleAtImpact
                        val shieldImpact = shieldEngine.absorbHostileHit(
                            targetZone = zoneDecision.zone!!,
                            rawDamage = shieldRaw,
                            kind = projectile.ammo.shieldDamageKind,
                            evaluator = zoneEvaluator,
                            now = now
                        )
                        if (shieldImpact.absorbed) {
                            shieldAbsorbedOnce = true
                            outcomes.add(HitOutcome.AbsorbedByShield(shieldImpact.zone ?: zoneDecision.zone!!, shieldImpact))
                            feelAdapter.onHitConfirmed(
                                shooterUuid = projectile.shooterUuid,
                                targetUuid = target.entityId,
                                hitZone = impact.hitZone,
                                finalDamage = shieldImpact.damageDealt.toDouble(),
                                shieldAbsorbed = true
                            )
                        }
                    }
                    finalProjectile = finalProjectile.copy(active = false)
                    break
                }
                outcomes.add(HitOutcome.BlockedByZone(target.entityId, zoneDecision.zone, zoneDecision.reason))
                continue
            }

            // Unified damage calculation (`HitZone` + `DistanceDamageFalloff` + `armor_ignore` + Suit armor)
            val finalDamage = VirtualProjectileEngine.computeMitigatedDamage(
                ammo = projectile.ammo,
                falloff = projectile.falloff,
                distanceMeters = impact.distanceMeters,
                hitZone = impact.hitZone,
                damageScale = impact.damageScaleAtImpact,
                armor = target.armorProfile,
                projectileSpeedBpt = impact.projectileSpeedBpt
            )
            outcomes.add(
                HitOutcome.DamageApplied(
                    targetId = target.entityId,
                    hitPos = impact.hitPos,
                    hitZone = impact.hitZone,
                    distanceMeters = impact.distanceMeters,
                    finalDamage = finalDamage
                )
            )
            feelAdapter.onHitConfirmed(
                shooterUuid = projectile.shooterUuid,
                targetUuid = target.entityId,
                hitZone = impact.hitZone,
                finalDamage = finalDamage,
                shieldAbsorbed = false
            )
        }

        // Step 4 (AUD-28): Apply swept shield absorption once at exact dome entry distance after pre-shield hits
        if (shieldHit != null && !shieldAbsorbedOnce) {
            val (tShield, shieldZone, entryPos) = shieldHit
            val hitDistMeters = projectile.distanceTraveled + stoppedLength * tShield
            // Compute remaining damage scale after any blocks/entities pierced strictly before shieldCutoffT
            var scaleAtShield = projectile.damageScale
            for (b in trace.blockImpacts) {
                if (b.t < shieldCutoffT && b.pierced) scaleAtShield *= b.block.material.damageRetention
            }
            for (e in trace.entityImpacts) {
                if (e.t < shieldCutoffT) scaleAtShield *= 0.80
            }
            val shieldDmg = projectile.ammo.baseDamage *
                projectile.falloff.multiplierAt(hitDistMeters) *
                scaleAtShield
            val impact = shieldEngine.absorbHostileHit(
                targetZone = shieldZone,
                rawDamage = shieldDmg,
                kind = projectile.ammo.shieldDamageKind,
                evaluator = zoneEvaluator,
                now = now
            )
            if (impact.absorbed) {
                shieldAbsorbedOnce = true
                outcomes.add(HitOutcome.AbsorbedByShield(impact.zone ?: shieldZone, impact))
                finalProjectile = finalProjectile.copy(
                    position = entryPos,
                    distanceTraveled = hitDistMeters,
                    active = false
                )
            }
        }

        return ResolutionResult(trace.copy(nextProjectile = finalProjectile), outcomes, brokenBlocks)
    }

    @Volatile
    private var cachedShieldIndex: Pair<prd.minecraft.suit.zone.ZoneSnapshot, Map<String, List<ZoneRecord>>>? = null

    private fun shieldCandidatesByDimension(
        snapshot: prd.minecraft.suit.zone.ZoneSnapshot
    ): Map<String, List<ZoneRecord>> {
        val cached = cachedShieldIndex
        if (cached != null && cached.first === snapshot) {
            return cached.second
        }
        val byDim = HashMap<String, MutableList<ZoneRecord>>()
        for (zone in snapshot.zonesById.values) {
            if (zone.operationalState == ZoneOperationalState.SHIELD_ENGAGED ||
                snapshot.shieldSchedulesByZone.containsKey(zone.zoneId)
            ) {
                byDim.getOrPut(zone.dimensionId) { ArrayList() }.add(zone)
            }
        }
        cachedShieldIndex = snapshot to byDim
        return byDim
    }

    private fun findEarliestShieldEntry(
        dimensionId: String,
        start: Vec3d,
        end: Vec3d,
        origin: Vec3d,
        originRootId: UUID?,
        snapshot: prd.minecraft.suit.zone.ZoneSnapshot,
        now: Instant
    ): Triple<Double, ZoneRecord, Vec3d>? {
        val candidates = shieldCandidatesByDimension(snapshot)[dimensionId] ?: return null
        val dx = end.x - start.x
        val dy = end.y - start.y
        val dz = end.z - start.z
        val interval = DoubleArray(2)
        var bestT = Double.POSITIVE_INFINITY
        var bestZone: ZoneRecord? = null
        var bestPos: Vec3d? = null

        for (zone in candidates) {
            val root = shieldEngine.resolveShieldRoot(zone, snapshot)
            if (originRootId != null && root.zoneId == originRootId) continue
            if (zoneEvaluator.effectiveOperationalState(zone, snapshot, now) != ZoneOperationalState.SHIELD_ENGAGED) continue
            if (shieldEngine.currentHp(root.zoneId) <= 0L) continue

            val b = zone.bounds
            if (!AabbBox.intersectAabbIntervalRaw(
                    start.x, start.y, start.z, dx, dy, dz,
                    b.minBlockX.toDouble(), b.minBlockY.toDouble(), b.minBlockZ.toDouble(),
                    b.maxBlockX + 1.0, b.maxBlockY + 1.0, b.maxBlockZ + 1.0,
                    interval
                )
            ) {
                continue
            }
            val tAabb = interval[0]
            val tAabbMax = interval[1]
            if (tAabb >= bestT) continue

            val tEntry = if (b is prd.minecraft.suit.zone.ZoneBounds.Aabb3D) {
                tAabb
            } else {
                findFineZoneEntryT(zone, start, end, tAabb, tAabbMax) ?: continue
            }
            if (tEntry >= bestT) continue

            val probeT = (tEntry + 1e-4).coerceAtMost(1.0)
            val entryPos = start.lerp(end, probeT)
            val boundaryDecision = zoneEvaluator.evaluateBoundaryCross(
                dimensionId = dimensionId,
                fromX = origin.x,
                fromY = origin.y,
                fromZ = origin.z,
                toX = entryPos.x,
                toY = entryPos.y,
                toZ = entryPos.z,
                kind = BoundaryActionKind.PROJECTILE_ENTRY,
                now = now
            )
            if (!boundaryDecision.allowed && boundaryDecision.reason == "shield_absorbed") {
                bestT = tEntry
                bestZone = zone
                bestPos = entryPos
            }
        }
        return if (bestZone != null && bestPos != null) Triple(bestT, bestZone, bestPos) else null
    }

    private fun findFineZoneEntryT(
        zone: ZoneRecord,
        start: Vec3d,
        end: Vec3d,
        tMin: Double,
        tMax: Double
    ): Double? {
        val pMin = start.lerp(end, tMin)
        if (zone.bounds.contains(pMin.x, pMin.y, pMin.z)) return tMin

        val span = (tMax - tMin).coerceAtLeast(0.0)
        if (span <= 1e-12) return null

        val coarseSteps = 16
        var lo = tMin
        var hi: Double? = null
        for (i in 1..coarseSteps) {
            val t = tMin + span * (i.toDouble() / coarseSteps)
            val p = start.lerp(end, t)
            if (zone.bounds.contains(p.x, p.y, p.z)) {
                hi = t
                break
            }
            lo = t
        }
        var right = hi ?: return null
        var left = lo
        repeat(16) {
            val mid = 0.5 * (left + right)
            val p = start.lerp(end, mid)
            if (zone.bounds.contains(p.x, p.y, p.z)) {
                right = mid
            } else {
                left = mid
            }
        }
        return right
    }
}
