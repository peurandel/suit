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
                    box = lagBuffer.rewindBox(target.entityId, nowMs, shooterLatencyMs, target.box)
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

        val brokenBlocks = trace.blockImpacts
            .filter { it.block.mutableOnPierce && it.blockMutationAllowed }
            .map { it.block }

        val outcomes = mutableListOf<HitOutcome>()
        var shieldAbsorbedOnce = false
        var finalProjectile = trace.nextProjectile

        // Step 2: Check boundary cross into a SHIELD_ENGAGED zone (even when no entity is directly hit!)
        val snapshot = zoneSnapshotCache.snapshot()
        val virtualFallback = zoneSnapshotCache.currentVirtualMothership()
        val endZone = snapshot.primaryZoneAt(
            projectile.dimensionId,
            trace.endPos.x, trace.endPos.y, trace.endPos.z,
            virtualFallback
        )
        val originZone = snapshot.primaryZoneAt(
            projectile.dimensionId,
            projectile.origin.x, projectile.origin.y, projectile.origin.z,
            virtualFallback
        )
        val sameDomeAsOrigin = originZone != null && endZone != null &&
            shieldEngine.resolveShieldRoot(originZone, snapshot).zoneId ==
            shieldEngine.resolveShieldRoot(endZone, snapshot).zoneId

        if (endZone != null && !sameDomeAsOrigin && !isAdminBypass) {
            val endState = zoneEvaluator.effectiveOperationalState(endZone, snapshot, now)
            if (endState == ZoneOperationalState.SHIELD_ENGAGED && shieldEngine.currentHp(shieldEngine.resolveShieldRoot(endZone, snapshot).zoneId) > 0L) {
                val boundaryDecision = zoneEvaluator.evaluateBoundaryCross(
                    dimensionId = projectile.dimensionId,
                    fromX = projectile.origin.x,
                    fromY = projectile.origin.y,
                    fromZ = projectile.origin.z,
                    toX = trace.endPos.x,
                    toY = trace.endPos.y,
                    toZ = trace.endPos.z,
                    kind = BoundaryActionKind.PROJECTILE_ENTRY,
                    now = now
                )
                if (!boundaryDecision.allowed) {
                    val shieldDmg = projectile.ammo.baseDamage *
                        projectile.falloff.multiplierAt(projectile.distanceTraveled) *
                        projectile.damageScale
                    val impact = shieldEngine.absorbHostileHit(
                        targetZone = endZone,
                        rawDamage = shieldDmg,
                        kind = projectile.ammo.shieldDamageKind,
                        evaluator = zoneEvaluator,
                        now = now
                    )
                    if (impact.absorbed) {
                        shieldAbsorbedOnce = true
                        outcomes.add(HitOutcome.AbsorbedByShield(impact.zone ?: endZone, impact))
                        finalProjectile = finalProjectile.copy(active = false)
                        return ResolutionResult(trace.copy(nextProjectile = finalProjectile), outcomes, brokenBlocks)
                    }
                }
            }
        }

        // Step 3: Resolve each entity impact through occlusion -> IFF -> Zone/Shield -> Armor mitigation
        for (impact in trace.entityImpacts) {
            val target = impact.target

            // INV-CMB-003: Rewound shots must pass current-world solid cover occlusion check
            if (shooterLatencyMs > 0L && lagBuffer.isOccludedByCurrentWorld(
                    shooterEye = projectile.origin,
                    rewoundHitPoint = impact.hitPos,
                    currentSolidBlocks = blocks,
                    ammoPenetrationPower = projectile.ammo.penetrationPower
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

        return ResolutionResult(trace.copy(nextProjectile = finalProjectile), outcomes, brokenBlocks)
    }
}
