package prd.minecraft.suit.combat

import java.util.UUID

/**
 * Pure 20-TPS virtual ballistics & swept-segment raycast simulator (`ADR-014` §5.1, `ADR-020` M3).
 *
 * Zero Minecraft entity spawn overhead: simulates lightweight [VirtualProjectile] structs
 * for both swept ballistic arcs and `hitscan` (`velocity == INFINITE`) beams.
 */
object VirtualProjectileEngine {

    data class BlockObstacle(
        val x: Int,
        val y: Int,
        val z: Int,
        val material: MaterialClass,
        val mutableOnPierce: Boolean = false
    ) {
        fun aabb(): AabbBox = AabbBox(
            x.toDouble(), y.toDouble(), z.toDouble(),
            x + 1.0, y + 1.0, z + 1.0
        )
    }

    data class TargetEntity(
        val entityId: UUID,
        val isPlayer: Boolean,
        val isNonHostile: Boolean,
        val box: AabbBox,
        val armorProfile: SuitArmorProfile = SuitArmorProfile.NONE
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
        val active: Boolean = true
    )

    data class EntityImpact(
        val target: TargetEntity,
        val hitPos: Vec3d,
        val hitZone: HitZone,
        val distanceMeters: Double,
        val projectileSpeedBpt: Double,
        val damageScaleAtImpact: Double,
        val t: Double = 0.0
    )

    data class BlockImpact(
        val block: BlockObstacle,
        val hitPos: Vec3d,
        val pierced: Boolean,
        val blockMutationAllowed: Boolean,
        val t: Double = 0.0
    )

    data class StepTrace(
        val startPos: Vec3d,
        val endPos: Vec3d,
        val nextProjectile: VirtualProjectile,
        val entityImpacts: List<EntityImpact>,
        val blockImpacts: List<BlockImpact>
    )

    private sealed interface HitEvent {
        val t: Double
        data class BlockHit(override val t: Double, val block: BlockObstacle) : HitEvent
        data class EntityHit(override val t: Double, val target: TargetEntity) : HitEvent
    }

    /**
     * Advances [projectile] by 1 server tick (or full hitscan ray up to [hitscanMaxRangeMeters]).
     * Evaluates swept segment intersections in strict distance order so walls before targets stop bullets
     * and piercing shots attenuate damage/penetration deterministically (`AUD-30`, `AUD-67`).
     */
    fun simulateStep(
        projectile: VirtualProjectile,
        targets: List<TargetEntity>,
        blocks: List<BlockObstacle>,
        hitscanMaxRangeMeters: Double = 160.0,
        canBreakBlock: (BlockObstacle) -> Boolean = { true }
    ): StepTrace {
        if (!projectile.active || projectile.ticksLived >= projectile.maxTicks) {
            return StepTrace(projectile.position, projectile.position, projectile.copy(active = false), emptyList(), emptyList())
        }
        val start = projectile.position
        val vel = projectile.velocity
        if (!start.x.isFinite() || !start.y.isFinite() || !start.z.isFinite() ||
            !vel.x.isFinite() || !vel.y.isFinite() || !vel.z.isFinite() ||
            !hitscanMaxRangeMeters.isFinite() || hitscanMaxRangeMeters <= 0.0
        ) {
            return StepTrace(start, start, projectile.copy(active = false), emptyList(), emptyList())
        }

        val end: Vec3d
        val nextVel: Vec3d
        val speedBpt: Double

        if (projectile.ammo.hitscan) {
            val dir = vel.normalized()
            if (dir.lengthSquared() <= 1e-12) {
                return StepTrace(start, start, projectile.copy(active = false), emptyList(), emptyList())
            }
            end = start + dir * hitscanMaxRangeMeters
            nextVel = vel
            speedBpt = Double.POSITIVE_INFINITY
        } else {
            end = start + vel
            val dragFactor = (1.0 - projectile.ammo.airDrag).coerceIn(0.0, 1.0)
            nextVel = Vec3d(
                vel.x * dragFactor,
                vel.y * dragFactor - projectile.ammo.gravityDropPerTickSq,
                vel.z * dragFactor
            )
            speedBpt = vel.length()
        }

        val dx = end.x - start.x
        val dy = end.y - start.y
        val dz = end.z - start.z
        val segLength = kotlin.math.sqrt(dx * dx + dy * dy + dz * dz)

        var events: MutableList<HitEvent>? = null
        for (i in blocks.indices) {
            val block = blocks[i]
            if (block.material == MaterialClass.AIR) continue
            val bx = block.x.toDouble()
            val by = block.y.toDouble()
            val bz = block.z.toDouble()
            val t = AabbBox.intersectAabbRaw(
                start.x, start.y, start.z, dx, dy, dz,
                bx, by, bz, bx + 1.0, by + 1.0, bz + 1.0
            )
            if (t >= 0.0) {
                val list = events ?: ArrayList<HitEvent>(4).also { events = it }
                list.add(HitEvent.BlockHit(t, block))
            }
        }
        for (i in targets.indices) {
            val target = targets[i]
            if (target.entityId == projectile.shooterUuid || target.entityId in projectile.hitEntityIds) continue
            val t = target.box.intersectSegmentRaw(start.x, start.y, start.z, dx, dy, dz)
            if (t >= 0.0) {
                val list = events ?: ArrayList<HitEvent>(4).also { events = it }
                list.add(HitEvent.EntityHit(t, target))
            }
        }

        val stillActiveDefault = !projectile.ammo.hitscan
        val hitEvents = events
        if (hitEvents == null) {
            val next = projectile.copy(
                position = end,
                velocity = nextVel,
                distanceTraveled = projectile.distanceTraveled + segLength,
                ticksLived = projectile.ticksLived + 1,
                active = stillActiveDefault && (projectile.ticksLived + 1 < projectile.maxTicks)
            )
            return StepTrace(start, end, next, emptyList(), emptyList())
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
        var stoppedPos = end
        var stillActive = stillActiveDefault

        for (ev in hitEvents) {
            val hitPos = start.lerp(end, ev.t)
            when (ev) {
                is HitEvent.BlockHit -> {
                    val cost = ev.block.material.penetrationCost
                    val canPierce = cost.isFinite() && remainingPen >= cost
                    // AUD-30: Only pierced blocks may mutate/break on pierce!
                    val mutationAllowed = if (canPierce && ev.block.mutableOnPierce) canBreakBlock(ev.block) else false
                    val bList = blockImpacts ?: ArrayList<BlockImpact>(2).also { blockImpacts = it }
                    bList.add(BlockImpact(ev.block, hitPos, pierced = canPierce, blockMutationAllowed = mutationAllowed, t = ev.t))
                    if (!canPierce) {
                        stoppedPos = hitPos
                        stillActive = false
                        break
                    }
                    remainingPen -= cost
                    damageScale *= ev.block.material.damageRetention
                }

                is HitEvent.EntityHit -> {
                    val totalDist = projectile.distanceTraveled + segLength * ev.t
                    val hitZone = ev.target.box.classifyHitZone(hitPos.y)
                    val eList = entityImpacts ?: ArrayList<EntityImpact>(2).also { entityImpacts = it }
                    eList.add(
                        EntityImpact(
                            target = ev.target,
                            hitPos = hitPos,
                            hitZone = hitZone,
                            distanceMeters = totalDist,
                            projectileSpeedBpt = speedBpt,
                            damageScaleAtImpact = damageScale,
                            t = ev.t
                        )
                    )
                    val visited = visitedEntities ?: projectile.hitEntityIds.toMutableSet().also { visitedEntities = it }
                    visited.add(ev.target.entityId)
                    if (piercedCount >= projectile.ammo.maxEntityPierce) {
                        stoppedPos = hitPos
                        stillActive = false
                        break
                    }
                    piercedCount += 1
                    damageScale *= 0.80
                }
            }
        }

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
            active = stillActive && (projectile.ticksLived + 1 < projectile.maxTicks)
        )
        return StepTrace(start, stoppedPos, next, entityImpacts ?: emptyList(), blockImpacts ?: emptyList())
    }

    /**
     * Unified SF damage formula combining distance falloff, `HitZone`, `armor_ignore`,
     * vanilla armor/toughness curve, and Exosuit armor (`Spaced Hull`, `ERA`, velocity-sensitive `STF`) (`ADR-014` §5.1).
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
        val raw = (ammo.baseDamage * falloff.multiplierAt(distanceMeters) * zoneMult * damageScale).coerceAtLeast(0.0)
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
}
