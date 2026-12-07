package prd.minecraft.suit.combat

import prd.minecraft.suit.config.AtmosphereProfile
import java.util.UUID
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random

/**
 * Pure 20-TPS virtual ballistics & swept-segment raycast simulator (`ADR-014` §5.1, `ADR-020` M3, `ADR-023`).
 *
 * Zero Minecraft entity spawn overhead: simulates lightweight [VirtualProjectile] structs
 * for swept ballistic arcs, hitscan beams, shotgun pellet volleys, underwater drag,
 * `AtmosphereProfile` `rho(y)` vacuum drag, 3-state angular armor penetration (`RICOCHET`/`BLUNT`/`PENETRATE`),
 * 4-direction ERA interception, and HE/APHE surface detonation (`INV-CMB-001 ~ 007`).
 */
object VirtualProjectileEngine {

    const val MAX_SHOTS_PER_TICK: Int = 4
    const val MIN_ACTIVE_SPEED_BPT: Double = 0.25
    const val DEFAULT_BLUNT_SUIT_HEAT: Double = 2.5
    const val RICOCHET_SPEED_RETAIN: Double = 0.65
    const val RICOCHET_DAMAGE_RETAIN: Double = 0.45
    const val RICOCHET_PEN_RETAIN: Double = 0.55

    data class BlockCoord(val x: Int, val y: Int, val z: Int)

    data class BlockObstacle(
        val x: Int,
        val y: Int,
        val z: Int,
        val material: MaterialClass,
        val mutableOnPierce: Boolean = false
    )

    data class TargetEntity(
        val entityId: UUID,
        val isPlayer: Boolean,
        val isNonHostile: Boolean,
        val box: AabbBox,
        val armorProfile: SuitArmorProfile = SuitArmorProfile.NONE,
        val eyeY: Double? = null,
        val entityScale: Double = 1.0,
        val yawDeg: Double = 0.0,
        val isHorizontalFlight: Boolean = false,
        val isTurret: Boolean = false
    )

    data class VirtualProjectile(
        val projectileId: UUID,
        val shooterUuid: UUID,
        val dimensionId: String,
        val weaponKey: String,
        val ammo: SfAmmoDefinition,
        val falloff: DistanceDamageFalloff,
        val origin: Vec3d,
        val position: Vec3d,
        val velocity: Vec3d,
        val distanceTraveled: Double = 0.0,
        val remainingPenetration: Double = ammo.penetrationPower,
        val damageScale: Double = 1.0,
        val entitiesPierced: Int = 0,
        val hitEntityIds: Set<UUID> = emptySet(),
        val ticksLived: Int = 0,
        val maxTicks: Int = 100,
        val active: Boolean = true,
        val referenceSpeedBpt: Double = velocity.length().takeIf { it.isFinite() && it > 1e-6 }
            ?: ammo.muzzleVelocityBlocksPerTick,
        val ricochetsUsed: Int = 0,
        val lastRicochetBlock: BlockCoord? = null,
        val inWater: Boolean = false,
        val initialSubTickAlpha: Double = 0.0
    )

    data class ArmorEvaluation(
        val outcome: PenetrationOutcome,
        val incidenceAngleDeg: Double,
        val effectivePenetration: Double,
        val effectiveThickness: Double,
        val surfaceNormal: Vec3d,
        val eraDirection: EraDirection? = null,
        val shouldDetonate: Boolean = false
    )

    data class EntityImpact(
        val target: TargetEntity,
        val hitPos: Vec3d,
        val hitZone: HitZone,
        val distanceMeters: Double,
        val projectileSpeedBpt: Double,
        val damageScaleAtImpact: Double,
        val t: Double = 0.0,
        val hitFaceCode: Int = AabbBox.FACE_POS_Y,
        val armorEvaluation: ArmorEvaluation? = null
    )

    data class BlockImpact(
        val block: BlockObstacle,
        val hitPos: Vec3d,
        val pierced: Boolean,
        val blockMutationAllowed: Boolean,
        val t: Double = 0.0,
        val hitFaceCode: Int = AabbBox.FACE_POS_Y,
        val ricocheted: Boolean = false,
        val detonated: Boolean = false,
        val incidenceAngleDeg: Double = 0.0
    )

    data class DetonationEvent(
        val center: Vec3d,
        val t: Double,
        val radius: Double,
        val baseExplosionDamage: Double,
        val triggerOutcome: PenetrationOutcome,
        val triggerEntityId: UUID? = null
    )

    data class ExplosionTargetImpact(
        val target: TargetEntity,
        val distanceMeters: Double,
        val mitigatedDamage: Double
    )

    data class StepTrace(
        val startPos: Vec3d,
        val endPos: Vec3d,
        val nextProjectile: VirtualProjectile,
        val entityImpacts: List<EntityImpact>,
        val blockImpacts: List<BlockImpact>,
        val fullSegmentLength: Double = startPos.distanceTo(endPos),
        val passedFriendlyTargets: List<TargetEntity> = emptyList(),
        val ricochetSpawn: VirtualProjectile? = null,
        val detonation: DetonationEvent? = null
    )

    private sealed interface HitEvent {
        val t: Double
        val faceCode: Int
        data class BlockHit(override val t: Double, override val faceCode: Int, val block: BlockObstacle) : HitEvent
        data class EntityHit(override val t: Double, override val faceCode: Int, val target: TargetEntity) : HitEvent
    }

    /**
     * Local atmospheric density mirroring `:suit-core` `AtmosphereProfile`:
     * `rho(y) = rho0 * max(0, 1 - max(0, y - yBase) / H)` (`ADR-023` §3.2).
     * Vacuum dimensions (`rho0 == 0.0`) yield `0.0` drag.
     */
    fun localAtmosphericDensity(altitudeY: Double, atmosphere: AtmosphereProfile): Double {
        val heightAboveBase = max(0.0, altitudeY - atmosphere.yBase)
        return atmosphere.rho0 * max(0.0, 1.0 - heightAboveBase / atmosphere.atmosphereHeight)
    }

    /**
     * Resolves outward surface normal and optional 4-direction ERA face (`ADR-023` §4.1).
     * When [hitPos] and [targetCenter] are provided under [NormalMode.YAW_4_FACE], selects the struck plate
     * from the impact offset in the target's yaw frame so shallow grazing angles (`>= 70°`) can ricochet (`INV-CMB-006`).
     */
    fun resolveSurfaceNormalAndEra(
        hitFaceCode: Int,
        incomingDir: Vec3d,
        targetYawDeg: Double,
        normalMode: NormalMode,
        hitPos: Vec3d? = null,
        targetCenter: Vec3d? = null
    ): Pair<Vec3d, EraDirection?> {
        if (normalMode == NormalMode.AABB_FACE ||
            hitFaceCode == AabbBox.FACE_POS_Y ||
            hitFaceCode == AabbBox.FACE_NEG_Y
        ) {
            return AabbBox.normalForFaceCode(hitFaceCode) to null
        }
        val rad = Math.toRadians(targetYawDeg)
        // Minecraft yaw: 0 = +Z (South), 90 = -X (West). Right = cross(fwd, +Y) = (-cos, 0, -sin).
        val fwd = Vec3d(-sin(rad), 0.0, cos(rad))
        val right = Vec3d(-cos(rad), 0.0, -sin(rad))
        val toShooter = Vec3d(-incomingDir.x, 0.0, -incomingDir.z).normalized()
        if (toShooter.lengthSquared() <= 1e-12) {
            return AabbBox.normalForFaceCode(hitFaceCode) to null
        }
        if (hitPos != null && targetCenter != null) {
            val rel = Vec3d(hitPos.x - targetCenter.x, 0.0, hitPos.z - targetCenter.z)
            if (rel.lengthSquared() > 1e-12) {
                val rFwd = rel.dot(fwd)
                val rRight = rel.dot(right)
                val (primaryNormal, primaryEra) = if (abs(rFwd) >= abs(rRight)) {
                    if (rFwd >= 0.0) fwd to EraDirection.FRONT else (fwd * -1.0) to EraDirection.BACK
                } else {
                    if (rRight >= 0.0) right to EraDirection.RIGHT else (right * -1.0) to EraDirection.LEFT
                }
                if (incomingDir.dot(primaryNormal) <= 0.0) {
                    return primaryNormal to primaryEra
                }
            }
        }
        val dFwd = toShooter.dot(fwd)
        val dRight = toShooter.dot(right)
        return if (abs(dFwd) >= abs(dRight)) {
            if (dFwd >= 0.0) fwd to EraDirection.FRONT else (fwd * -1.0) to EraDirection.BACK
        } else {
            if (dRight >= 0.0) right to EraDirection.RIGHT else (right * -1.0) to EraDirection.LEFT
        }
    }

    /**
     * Velocity-coupled effective penetration `P_eff = P_rem * clamp(v / v_init, 0, 1.5)` (`ADR-023` §4.2).
     */
    fun computeEffectivePenetration(
        remainingPenetration: Double,
        currentSpeedBpt: Double,
        referenceSpeedBpt: Double,
        hitscan: Boolean
    ): Double {
        if (remainingPenetration <= 0.0 || !remainingPenetration.isFinite()) return 0.0
        if (hitscan || !currentSpeedBpt.isFinite()) return remainingPenetration
        val denom = referenceSpeedBpt.takeIf { it.isFinite() && it > 1e-6 } ?: return remainingPenetration
        val ratio = (currentSpeedBpt / denom).coerceIn(0.0, 1.5)
        return remainingPenetration * ratio
    }

    /**
     * Evaluates 3-state angular armor penetration (`RICOCHET` / `BLUNT` / `PENETRATE`) + 4-dir ERA (`INV-CMB-006`).
     * Unarmored targets (`baseThickness <= 0.0`) pass straight through as `PENETRATE`.
     */
    fun evaluateArmorImpact(
        ammo: SfAmmoDefinition,
        incomingDir: Vec3d,
        surfaceNormal: Vec3d,
        eraDirection: EraDirection?,
        armor: SuitArmorProfile,
        effectivePenetration: Double,
        ricochetsUsed: Int
    ): ArmorEvaluation {
        val dir = incomingDir.normalized()
        val normal = surfaceNormal.normalized()
        val cosTheta = abs(dir.dot(normal)).coerceIn(0.0, 1.0)
        val angleDeg = Math.toDegrees(acos(cosTheta))

        if (eraDirection != null && armor.hasEra(eraDirection) &&
            (effectivePenetration >= armor.minEraTriggerPen || ammo.isExplosive)
        ) {
            return ArmorEvaluation(
                outcome = PenetrationOutcome.ERA_INTERCEPTED,
                incidenceAngleDeg = angleDeg,
                effectivePenetration = effectivePenetration,
                effectiveThickness = Double.POSITIVE_INFINITY,
                surfaceNormal = normal,
                eraDirection = eraDirection,
                shouldDetonate = false
            )
        }

        val baseT = armor.baseThickness.coerceAtLeast(0.0)
        if (baseT <= 1e-9) {
            return ArmorEvaluation(
                outcome = PenetrationOutcome.PENETRATE,
                incidenceAngleDeg = angleDeg,
                effectivePenetration = effectivePenetration,
                effectiveThickness = 0.0,
                surfaceNormal = normal,
                eraDirection = eraDirection,
                shouldDetonate = ammo.isExplosive
            )
        }

        val effectiveT = baseT / max(cosTheta, SuitArmorProfile.MIN_COS_THETA)
        val maxRic = ammo.maxRicochets.coerceIn(0, SuitArmorProfile.MAX_RICOCHETS_HARD_CAP)
        val overmatch = armor.overmatchRatio.coerceAtLeast(1.0)
        val canRicochet = !ammo.hitscan &&
            ricochetsUsed < maxRic &&
            armor.ricochetAngleDeg < 90.0 &&
            angleDeg >= armor.ricochetAngleDeg &&
            effectivePenetration < baseT * overmatch

        if (canRicochet) {
            return ArmorEvaluation(
                outcome = PenetrationOutcome.RICOCHET,
                incidenceAngleDeg = angleDeg,
                effectivePenetration = effectivePenetration,
                effectiveThickness = effectiveT,
                surfaceNormal = normal,
                eraDirection = eraDirection,
                shouldDetonate = ammo.isExplosive && ammo.detonateOnRicochet
            )
        }

        if (effectivePenetration < effectiveT) {
            return ArmorEvaluation(
                outcome = PenetrationOutcome.BLUNT,
                incidenceAngleDeg = angleDeg,
                effectivePenetration = effectivePenetration,
                effectiveThickness = effectiveT,
                surfaceNormal = normal,
                eraDirection = eraDirection,
                shouldDetonate = ammo.isExplosive && ammo.detonateOnBlunt
            )
        }

        return ArmorEvaluation(
            outcome = PenetrationOutcome.PENETRATE,
            incidenceAngleDeg = angleDeg,
            effectivePenetration = effectivePenetration,
            effectiveThickness = effectiveT,
            surfaceNormal = normal,
            eraDirection = eraDirection,
            shouldDetonate = ammo.isExplosive
        )
    }

    /**
     * Reflects unit direction [incomingDir] across outward unit [surfaceNormal]: `r = d - 2(d·n)n`.
     */
    fun reflectDirection(incomingDir: Vec3d, surfaceNormal: Vec3d): Vec3d {
        val d = incomingDir.normalized()
        val n = surfaceNormal.normalized()
        val dn = d.dot(n)
        return (d - n * (2.0 * dn)).normalized()
    }

    /**
     * Applies angular cone spread (`spreadDeg`) plus upward server spray offset (`verticalSprayOffsetDeg`)
     * around unit direction [aimDir]. Deterministic when seeded [random] is supplied.
     */
    fun applySpreadAndSpray(
        aimDir: Vec3d,
        spreadDeg: Double,
        verticalSprayOffsetDeg: Double = 0.0,
        random: Random = Random.Default
    ): Vec3d {
        val fwd = aimDir.normalized()
        if (fwd.lengthSquared() <= 1e-12) return Vec3d(0.0, 0.0, 1.0)
        val worldUp = if (abs(fwd.y) < 0.99) Vec3d(0.0, 1.0, 0.0) else Vec3d(1.0, 0.0, 0.0)
        // right = normalize(fwd x worldUp)
        val right = Vec3d(
            fwd.y * worldUp.z - fwd.z * worldUp.y,
            fwd.z * worldUp.x - fwd.x * worldUp.z,
            fwd.x * worldUp.y - fwd.y * worldUp.x
        ).normalized()
        // up = right x fwd
        val up = Vec3d(
            right.y * fwd.z - right.z * fwd.y,
            right.z * fwd.x - right.x * fwd.z,
            right.x * fwd.y - right.y * fwd.x
        ).normalized()

        val pitchSprayRad = Math.toRadians(verticalSprayOffsetDeg)
        val radiusRad = if (spreadDeg > 0.0) Math.toRadians(spreadDeg) * sqrt(random.nextDouble()) else 0.0
        val phi = if (spreadDeg > 0.0) random.nextDouble() * 2.0 * PI else 0.0
        val offX = cos(phi) * radiusRad
        val offY = sin(phi) * radiusRad + pitchSprayRad
        return (fwd + right * offX + up * offY).normalized()
    }

    /**
     * Spawns a 1-shot projectile volley (`ammo.pelletCount` projectiles for scatter weapons) with
     * `velocityInheritance`, attachment/charge multipliers, and optional sub-tick start offset (`ADR-023` §3.1, §3.3).
     */
    fun spawnPelletVolley(
        shooterUuid: UUID,
        dimensionId: String,
        stats: ComposedWeaponStats,
        ammo: SfAmmoDefinition,
        origin: Vec3d,
        aimDir: Vec3d,
        shooterVelocityBpt: Vec3d = Vec3d(0.0, 0.0, 0.0),
        spreadDeg: Double = 0.0,
        verticalSprayOffsetDeg: Double = 0.0,
        chargeDamageMult: Double = 1.0,
        chargeVelocityMult: Double = 1.0,
        chargePenMult: Double = 1.0,
        subTickAlpha: Double = 0.0,
        subTickBlocked: Boolean = false,
        maxTicks: Int = 100,
        random: Random = Random.Default
    ): List<VirtualProjectile> {
        val count = ammo.pelletCount.coerceIn(1, 32)
        val vInit = ammo.muzzleVelocityBlocksPerTick * stats.velocityMultiplier * chargeVelocityMult.coerceAtLeast(0.1)
        val kInherit = stats.weapon.velocityInheritance.coerceIn(0.0, 1.0)
        val damageScale = stats.damageMultiplier * chargeDamageMult.coerceAtLeast(0.1)
        val initialPen = ammo.penetrationPower * stats.armorPenMultiplier * chargePenMult.coerceAtLeast(0.1)
        val clampedAlpha = if (subTickBlocked || ammo.hitscan) 0.0 else subTickAlpha.coerceIn(0.0, 0.95)
        val out = ArrayList<VirtualProjectile>(count)
        repeat(count) {
            val dir = applySpreadAndSpray(aimDir, spreadDeg, verticalSprayOffsetDeg, random)
            val vel = if (ammo.hitscan) dir else (dir * vInit + shooterVelocityBpt * kInherit)
            val refSpeed = if (ammo.hitscan) Double.POSITIVE_INFINITY else vInit.coerceAtLeast(1e-6)
            out.add(
                VirtualProjectile(
                    projectileId = UUID.randomUUID(),
                    shooterUuid = shooterUuid,
                    dimensionId = dimensionId,
                    weaponKey = stats.weapon.weaponKey,
                    ammo = ammo,
                    falloff = stats.weapon.falloff,
                    origin = origin,
                    // Always start at origin and sweep (1 + alpha) on tick 0 so [origin, origin + vel * alpha] is never skipped
                    position = origin,
                    velocity = vel,
                    remainingPenetration = initialPen,
                    damageScale = damageScale,
                    maxTicks = maxTicks,
                    referenceSpeedBpt = refSpeed,
                    initialSubTickAlpha = clampedAlpha
                )
            )
        }
        return out
    }

    /**
     * Advances [projectile] by 1 server tick (or full hitscan ray up to [hitscanMaxRangeMeters]).
     * Evaluates swept segment intersections in strict distance order so walls before targets stop bullets
     * and piercing/ricochet/HE-detonation/IFF-passthrough resolve deterministically (`AUD-30`, `AUD-67`, `INV-CMB-006`).
     */
    fun simulateStep(
        projectile: VirtualProjectile,
        targets: List<TargetEntity>,
        blocks: List<BlockObstacle>,
        hitscanMaxRangeMeters: Double = 160.0,
        canBreakBlock: (BlockObstacle) -> Boolean = { true },
        atmosphere: AtmosphereProfile? = null,
        shouldIgnoreEntity: (TargetEntity) -> Boolean = { false }
    ): StepTrace {
        if (!projectile.active || projectile.ticksLived >= projectile.maxTicks) {
            return StepTrace(projectile.position, projectile.position, projectile.copy(active = false), emptyList(), emptyList(), 0.0)
        }
        val start = projectile.position
        val vel = projectile.velocity
        if (!start.x.isFinite() || !start.y.isFinite() || !start.z.isFinite() ||
            !vel.x.isFinite() || !vel.y.isFinite() || !vel.z.isFinite() ||
            !hitscanMaxRangeMeters.isFinite() || hitscanMaxRangeMeters <= 0.0
        ) {
            return StepTrace(start, start, projectile.copy(active = false), emptyList(), emptyList(), 0.0)
        }

        val end: Vec3d
        val speedBpt: Double
        val travelDir: Vec3d

        if (projectile.ammo.hitscan) {
            travelDir = vel.normalized()
            if (travelDir.lengthSquared() <= 1e-12) {
                return StepTrace(start, start, projectile.copy(active = false), emptyList(), emptyList(), 0.0)
            }
            end = start + travelDir * hitscanMaxRangeMeters
            speedBpt = Double.POSITIVE_INFINITY
        } else {
            val stepScale = if (projectile.ticksLived == 0 && projectile.initialSubTickAlpha > 0.0) {
                1.0 + projectile.initialSubTickAlpha.coerceIn(0.0, 0.95)
            } else {
                1.0
            }
            end = start + vel * stepScale
            speedBpt = vel.length()
            travelDir = if (speedBpt > 1e-12) vel * (1.0 / speedBpt) else Vec3d(0.0, -1.0, 0.0)
        }

        val dx = end.x - start.x
        val dy = end.y - start.y
        val dz = end.z - start.z
        val segLength = sqrt(dx * dx + dy * dy + dz * dz)

        val interval = DoubleArray(2)
        val faceOut = IntArray(1)
        var earliestWaterT = Double.POSITIVE_INFINITY
        var events: MutableList<HitEvent>? = null

        for (i in blocks.indices) {
            val block = blocks[i]
            if (block.material == MaterialClass.AIR) continue
            val lastRic = projectile.lastRicochetBlock
            if (lastRic != null && lastRic.x == block.x && lastRic.y == block.y && lastRic.z == block.z) continue
            val bx = block.x.toDouble()
            val by = block.y.toDouble()
            val bz = block.z.toDouble()
            if (AabbBox.intersectAabbIntervalWithFaceRaw(
                    start.x, start.y, start.z, dx, dy, dz,
                    bx, by, bz, bx + 1.0, by + 1.0, bz + 1.0,
                    interval, faceOut
                )
            ) {
                if (block.material == MaterialClass.WATER) {
                    if (interval[0] < earliestWaterT) earliestWaterT = interval[0]
                    continue
                }
                val list = events ?: ArrayList<HitEvent>(4).also { events = it }
                list.add(HitEvent.BlockHit(interval[0], faceOut[0], block))
            }
        }
        for (i in targets.indices) {
            val target = targets[i]
            if (target.entityId == projectile.shooterUuid || target.entityId in projectile.hitEntityIds) continue
            val b = target.box
            if (AabbBox.intersectAabbIntervalWithFaceRaw(
                    start.x, start.y, start.z, dx, dy, dz,
                    b.minX, b.minY, b.minZ, b.maxX, b.maxY, b.maxZ,
                    interval, faceOut
                )
            ) {
                val list = events ?: ArrayList<HitEvent>(4).also { events = it }
                list.add(HitEvent.EntityHit(interval[0], faceOut[0], target))
            }
        }

        val hitWaterFreeFlight = earliestWaterT.isFinite()
        val nextVel: Vec3d
        val slowedOut: Boolean
        if (projectile.ammo.hitscan) {
            nextVel = vel
            slowedOut = false
        } else {
            val effectiveDrag = if (hitWaterFreeFlight) {
                projectile.ammo.waterDrag.coerceIn(0.0, 0.99)
            } else {
                val rho = if (atmosphere != null) localAtmosphericDensity(start.y, atmosphere) else 1.0
                (projectile.ammo.airDrag * rho).coerceIn(0.0, 0.99)
            }
            val dragFactor = (1.0 - effectiveDrag).coerceIn(0.0, 1.0)
            nextVel = Vec3d(
                vel.x * dragFactor,
                vel.y * dragFactor - projectile.ammo.gravityDropPerTickSq,
                vel.z * dragFactor
            )
            slowedOut = hitWaterFreeFlight && nextVel.length() < MIN_ACTIVE_SPEED_BPT
        }

        val stillActiveDefault = !projectile.ammo.hitscan && !slowedOut
        val hitEvents = events
        if (hitEvents == null) {
            val next = projectile.copy(
                position = end,
                velocity = nextVel,
                distanceTraveled = projectile.distanceTraveled + segLength,
                ticksLived = projectile.ticksLived + 1,
                active = stillActiveDefault && (projectile.ticksLived + 1 < projectile.maxTicks),
                lastRicochetBlock = null,
                inWater = hitWaterFreeFlight
            )
            return StepTrace(start, end, next, emptyList(), emptyList(), segLength)
        }
        if (hitEvents.size > 1) {
            hitEvents.sortBy { it.t }
        }

        var remainingPen = projectile.remainingPenetration
        var damageScale = projectile.damageScale
        var piercedCount = projectile.entitiesPierced
        var visitedEntities: MutableSet<UUID>? = null
        var entityImpacts: MutableList<EntityImpact>? = null
        var blockImpacts: MutableList<BlockImpact>? = null
        var passedFriendlies: MutableList<TargetEntity>? = null
        var ricochetSpawn: VirtualProjectile? = null
        var detonation: DetonationEvent? = null
        var stoppedPos = end
        var stoppedT = 1.0
        var stillActive = stillActiveDefault

        for (ev in hitEvents) {
            val hitPos = start.lerp(end, ev.t)
            when (ev) {
                is HitEvent.BlockHit -> {
                    val cost = ev.block.material.penetrationCost
                    val effPen = computeEffectivePenetration(
                        remainingPen, speedBpt, projectile.referenceSpeedBpt, projectile.ammo.hitscan
                    )
                    val canPierce = cost.isFinite() && effPen >= cost
                    val mutationAllowed = if (canPierce && ev.block.mutableOnPierce) canBreakBlock(ev.block) else false

                    if (canPierce) {
                        val bList = blockImpacts ?: ArrayList<BlockImpact>(2).also { blockImpacts = it }
                        bList.add(BlockImpact(ev.block, hitPos, pierced = true, blockMutationAllowed = mutationAllowed, t = ev.t, hitFaceCode = ev.faceCode))
                        remainingPen = (remainingPen - cost).coerceAtLeast(0.0)
                        damageScale *= ev.block.material.damageRetention
                        continue
                    }

                    // Stopped by block: check shallow-angle ricochet & explosive fuze (`INV-CMB-006`)
                    val normal = AabbBox.normalForFaceCode(ev.faceCode)
                    val blockArmor = SuitArmorProfile(
                        baseThickness = ev.block.material.baseThickness.coerceAtLeast(0.5),
                        ricochetAngleDeg = ev.block.material.ricochetAngleDeg,
                        overmatchRatio = ev.block.material.overmatchRatio,
                        normalMode = NormalMode.AABB_FACE
                    )
                    val blockEval = evaluateArmorImpact(
                        ammo = projectile.ammo,
                        incomingDir = travelDir,
                        surfaceNormal = normal,
                        eraDirection = null,
                        armor = blockArmor,
                        effectivePenetration = effPen,
                        ricochetsUsed = projectile.ricochetsUsed
                    )
                    val didDetonate = blockEval.shouldDetonate
                    val didRicochet = blockEval.outcome == PenetrationOutcome.RICOCHET && !didDetonate

                    val bList = blockImpacts ?: ArrayList<BlockImpact>(2).also { blockImpacts = it }
                    bList.add(
                        BlockImpact(
                            block = ev.block,
                            hitPos = hitPos,
                            pierced = false,
                            blockMutationAllowed = false,
                            t = ev.t,
                            hitFaceCode = ev.faceCode,
                            ricocheted = didRicochet,
                            detonated = didDetonate,
                            incidenceAngleDeg = blockEval.incidenceAngleDeg
                        )
                    )
                    if (didDetonate) {
                        detonation = DetonationEvent(
                            center = hitPos + normal * 0.05,
                            t = ev.t,
                            radius = projectile.ammo.explosionRadius,
                            baseExplosionDamage = projectile.ammo.explosionDamage * damageScale,
                            triggerOutcome = blockEval.outcome
                        )
                    } else if (didRicochet) {
                        val reflectedDir = reflectDirection(travelDir, normal)
                        val newSpeed = speedBpt * RICOCHET_SPEED_RETAIN
                        if (newSpeed >= MIN_ACTIVE_SPEED_BPT) {
                            ricochetSpawn = projectile.copy(
                                position = hitPos + normal * 0.02,
                                velocity = reflectedDir * newSpeed,
                                distanceTraveled = projectile.distanceTraveled + segLength * ev.t,
                                remainingPenetration = remainingPen * RICOCHET_PEN_RETAIN,
                                damageScale = damageScale * RICOCHET_DAMAGE_RETAIN,
                                ricochetsUsed = projectile.ricochetsUsed + 1,
                                lastRicochetBlock = BlockCoord(ev.block.x, ev.block.y, ev.block.z),
                                ticksLived = projectile.ticksLived + 1,
                                active = (projectile.ticksLived + 1) < projectile.maxTicks,
                                inWater = earliestWaterT < ev.t
                            )
                        }
                    }
                    stoppedPos = hitPos
                    stoppedT = ev.t
                    stillActive = false
                    break
                }

                is HitEvent.EntityHit -> {
                    // IFF Passthrough: friendly target does NOT stop projectile or consume entity pierce (`INV-CMB-001`)
                    if (shouldIgnoreEntity(ev.target)) {
                        val fList = passedFriendlies ?: ArrayList<TargetEntity>(2).also { passedFriendlies = it }
                        fList.add(ev.target)
                        val visited = visitedEntities ?: projectile.hitEntityIds.toMutableSet().also { visitedEntities = it }
                        visited.add(ev.target.entityId)
                        continue
                    }

                    val totalDist = projectile.distanceTraveled + segLength * ev.t
                    val hitZone = ev.target.box.classifyHitZoneEyeAware(
                        hitY = hitPos.y,
                        eyeY = ev.target.eyeY,
                        entityScale = ev.target.entityScale,
                        isHorizontalFlight = ev.target.isHorizontalFlight,
                        isTurret = ev.target.isTurret
                    )
                    val (normal, eraDir) = resolveSurfaceNormalAndEra(
                        hitFaceCode = ev.faceCode,
                        incomingDir = travelDir,
                        targetYawDeg = ev.target.yawDeg,
                        normalMode = ev.target.armorProfile.normalMode,
                        hitPos = hitPos,
                        targetCenter = ev.target.box.center()
                    )
                    val effPen = computeEffectivePenetration(
                        remainingPen, speedBpt, projectile.referenceSpeedBpt, projectile.ammo.hitscan
                    )
                    val armorEval = evaluateArmorImpact(
                        ammo = projectile.ammo,
                        incomingDir = travelDir,
                        surfaceNormal = normal,
                        eraDirection = eraDir,
                        armor = ev.target.armorProfile,
                        effectivePenetration = effPen,
                        ricochetsUsed = projectile.ricochetsUsed
                    )

                    val eList = entityImpacts ?: ArrayList<EntityImpact>(2).also { entityImpacts = it }
                    eList.add(
                        EntityImpact(
                            target = ev.target,
                            hitPos = hitPos,
                            hitZone = hitZone,
                            distanceMeters = totalDist,
                            projectileSpeedBpt = speedBpt,
                            damageScaleAtImpact = damageScale,
                            t = ev.t,
                            hitFaceCode = ev.faceCode,
                            armorEvaluation = armorEval
                        )
                    )
                    val visited = visitedEntities ?: projectile.hitEntityIds.toMutableSet().also { visitedEntities = it }
                    visited.add(ev.target.entityId)

                    when (armorEval.outcome) {
                        PenetrationOutcome.ERA_INTERCEPTED -> {
                            stoppedPos = hitPos
                            stoppedT = ev.t
                            stillActive = false
                            break
                        }

                        PenetrationOutcome.RICOCHET -> {
                            if (armorEval.shouldDetonate) {
                                detonation = DetonationEvent(
                                    center = hitPos + normal * 0.05,
                                    t = ev.t,
                                    radius = projectile.ammo.explosionRadius,
                                    baseExplosionDamage = projectile.ammo.explosionDamage * damageScale,
                                    triggerOutcome = PenetrationOutcome.RICOCHET,
                                    triggerEntityId = ev.target.entityId
                                )
                            } else {
                                val reflectedDir = reflectDirection(travelDir, normal)
                                val newSpeed = speedBpt * RICOCHET_SPEED_RETAIN
                                if (newSpeed >= MIN_ACTIVE_SPEED_BPT) {
                                    ricochetSpawn = projectile.copy(
                                        position = hitPos + normal * 0.02,
                                        velocity = reflectedDir * newSpeed,
                                        distanceTraveled = totalDist,
                                        remainingPenetration = remainingPen * RICOCHET_PEN_RETAIN,
                                        damageScale = damageScale * RICOCHET_DAMAGE_RETAIN,
                                        hitEntityIds = visited.toSet(),
                                        ricochetsUsed = projectile.ricochetsUsed + 1,
                                        lastRicochetBlock = null,
                                        ticksLived = projectile.ticksLived + 1,
                                        active = (projectile.ticksLived + 1) < projectile.maxTicks,
                                        inWater = earliestWaterT < ev.t
                                    )
                                }
                            }
                            stoppedPos = hitPos
                            stoppedT = ev.t
                            stillActive = false
                            break
                        }

                        PenetrationOutcome.BLUNT -> {
                            if (armorEval.shouldDetonate) {
                                detonation = DetonationEvent(
                                    center = hitPos + normal * 0.05,
                                    t = ev.t,
                                    radius = projectile.ammo.explosionRadius,
                                    baseExplosionDamage = projectile.ammo.explosionDamage * damageScale,
                                    triggerOutcome = PenetrationOutcome.BLUNT,
                                    triggerEntityId = ev.target.entityId
                                )
                            }
                            stoppedPos = hitPos
                            stoppedT = ev.t
                            stillActive = false
                            break
                        }

                        PenetrationOutcome.PENETRATE -> {
                            if (armorEval.shouldDetonate) {
                                // Explosive rounds always stop on first target hit (TaCZ rule)
                                detonation = DetonationEvent(
                                    center = hitPos,
                                    t = ev.t,
                                    radius = projectile.ammo.explosionRadius,
                                    baseExplosionDamage = projectile.ammo.explosionDamage * damageScale,
                                    triggerOutcome = PenetrationOutcome.PENETRATE,
                                    triggerEntityId = ev.target.entityId
                                )
                                stoppedPos = hitPos
                                stoppedT = ev.t
                                stillActive = false
                                break
                            }
                            remainingPen = (remainingPen - armorEval.effectiveThickness).coerceAtLeast(0.0)
                            if (piercedCount >= projectile.ammo.maxEntityPierce) {
                                stoppedPos = hitPos
                                stoppedT = ev.t
                                stillActive = false
                                break
                            }
                            piercedCount += 1
                            damageScale *= 0.80
                        }
                    }
                }
            }
        }

        val inWaterBeforeStop = earliestWaterT < stoppedT
        val traveledThisStep = start.distanceTo(stoppedPos)
        val next = projectile.copy(
            position = stoppedPos,
            velocity = nextVel,
            distanceTraveled = projectile.distanceTraveled + traveledThisStep,
            remainingPenetration = remainingPen,
            damageScale = damageScale,
            entitiesPierced = piercedCount,
            hitEntityIds = visitedEntities ?: projectile.hitEntityIds,
            ticksLived = projectile.ticksLived + 1,
            active = stillActive && (projectile.ticksLived + 1 < projectile.maxTicks),
            lastRicochetBlock = null,
            inWater = inWaterBeforeStop
        )
        return StepTrace(
            startPos = start,
            endPos = stoppedPos,
            nextProjectile = next,
            entityImpacts = entityImpacts ?: emptyList(),
            blockImpacts = blockImpacts ?: emptyList(),
            fullSegmentLength = segLength,
            passedFriendlyTargets = passedFriendlies ?: emptyList(),
            ricochetSpawn = ricochetSpawn,
            detonation = detonation
        )
    }

    /**
     * Unified SF damage formula combining distance falloff, `HitZone`, `armor_ignore`,
     * vanilla armor/toughness curve, and Exosuit armor (`Spaced Hull`, `ERA`, velocity-sensitive `STF`)
     * (`ADR-014` §5.1, `ADR-023` §4.2). Divides `baseDamage` across `pelletCount` for scatter ammo.
     */
    fun computeMitigatedDamage(
        ammo: SfAmmoDefinition,
        falloff: DistanceDamageFalloff,
        distanceMeters: Double,
        hitZone: HitZone,
        damageScale: Double,
        armor: SuitArmorProfile,
        projectileSpeedBpt: Double
    ): Double {
        val zoneMult = when (hitZone) {
            HitZone.HEAD -> ammo.headshotMultiplier
            HitZone.TORSO -> HitZone.TORSO.defaultMultiplier
            HitZone.LIMB -> HitZone.LIMB.defaultMultiplier
        }
        val raw = (ammo.effectivePelletDamage * falloff.multiplierAt(distanceMeters) * zoneMult * damageScale)
            .coerceAtLeast(0.0)
        if (!raw.isFinite() || raw <= 0.0) return 0.0

        val armorIgnore = (if (hitZone == HitZone.HEAD) ammo.headshotArmorIgnore else ammo.armorIgnore).coerceIn(0.0, 1.0)
        val bypassPortion = raw * armorIgnore
        val mitigatedPortion = raw * (1.0 - armorIgnore)

        // Vanilla Minecraft armor mitigation curve on non-bypassed portion (AUD-30: safe for armorPts > 100 or negative toughness)
        val armorPts = armor.vanillaArmorPoints.coerceAtLeast(0.0)
        val toughness = armor.vanillaArmorToughness.coerceAtLeast(0.0)
        val defenseFactor = maxOf(
            armorPts * 0.2,
            armorPts - (4.0 * mitigatedPortion) / (toughness + 8.0)
        ).coerceIn(0.0, 20.0)
        val afterVanilla = mitigatedPortion * (1.0 - defenseFactor / 25.0)

        // Exosuit armor mitigation: STF only triggers at real projectile velocity >= 3.0 block/tick (`ADR-014` §5.1)
        val stfActive = if (!projectileSpeedBpt.isFinite() || projectileSpeedBpt >= SuitArmorProfile.STF_VELOCITY_THRESHOLD_BPT) {
            armor.stfVelocityMitigation
        } else {
            0.0
        }
        val suitTotalMitigation = (armor.ballisticMitigation + stfActive + armor.eraBonusMitigation).coerceIn(0.0, 0.85)
        val afterSuit = afterVanilla * (1.0 - suitTotalMitigation)

        return (bypassPortion + afterSuit).coerceAtLeast(0.0)
    }

    /**
     * Blunt (non-penetration) shock damage (`ADR-023` §4.2): `raw * bluntDamageRatio` (default 10%).
     */
    fun computeBluntDamage(
        ammo: SfAmmoDefinition,
        falloff: DistanceDamageFalloff,
        distanceMeters: Double,
        damageScale: Double
    ): Double {
        val raw = (ammo.effectivePelletDamage * falloff.multiplierAt(distanceMeters) * damageScale).coerceAtLeast(0.0)
        if (!raw.isFinite() || raw <= 0.0) return 0.0
        return (raw * ammo.bluntDamageRatio.coerceIn(0.0, 1.0)).coerceAtLeast(0.0)
    }

    /**
     * Evaluates spherical explosion AoE with linear falloff `1 - 0.7 * d/R`, LoS solid-block occlusion,
     * fixed `1.0x` HitZone, and Exosuit `explosionMitigation` (capped at `0.85`) (`ADR-023` §4.3).
     */
    fun computeExplosionImpacts(
        center: Vec3d,
        radius: Double,
        baseExplosionDamage: Double,
        targets: List<TargetEntity>,
        blocks: List<BlockObstacle> = emptyList(),
        isOccluded: ((Vec3d, Vec3d) -> Boolean)? = null
    ): List<ExplosionTargetImpact> {
        if (!radius.isFinite() || radius <= 0.0 || !baseExplosionDamage.isFinite() || baseExplosionDamage <= 0.0) {
            return emptyList()
        }
        val rSq = radius * radius
        val out = ArrayList<ExplosionTargetImpact>()
        for (target in targets) {
            val targetCenter = target.box.center()
            val dSq = (targetCenter - center).lengthSquared()
            if (dSq > rSq) continue
            val occluded = isOccluded?.invoke(center, targetCenter)
                ?: isOccludedBySolidBlock(center, targetCenter, blocks)
            if (occluded) continue
            val dist = sqrt(dSq)
            val falloffMult = (1.0 - 0.7 * (dist / radius)).coerceIn(0.3, 1.0)
            val expMit = target.armorProfile.explosionMitigation.coerceIn(0.0, 0.85)
            val dmg = (baseExplosionDamage * falloffMult * (1.0 - expMit)).coerceAtLeast(0.0)
            if (dmg > 0.0) {
                out.add(ExplosionTargetImpact(target, dist, dmg))
            }
        }
        return out
    }

    private fun isOccludedBySolidBlock(from: Vec3d, to: Vec3d, blocks: List<BlockObstacle>): Boolean {
        val dx = to.x - from.x
        val dy = to.y - from.y
        val dz = to.z - from.z
        for (i in blocks.indices) {
            val b = blocks[i]
            if (b.material != MaterialClass.ARMORED_SOLID && b.material != MaterialClass.SOFT_METAL) continue
            val bx = b.x.toDouble()
            val by = b.y.toDouble()
            val bz = b.z.toDouble()
            val t = AabbBox.intersectAabbRaw(from.x, from.y, from.z, dx, dy, dz, bx, by, bz, bx + 1.0, by + 1.0, bz + 1.0)
            if (t > 1e-4 && t < 1.0 - 1e-4) return true
        }
        return false
    }
}
