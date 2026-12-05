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
        val damageScaleAtImpact: Double
    )

    data class BlockImpact(
        val block: BlockObstacle,
        val hitPos: Vec3d,
        val pierced: Boolean,
        val blockMutationAllowed: Boolean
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
     * and piercing shots attenuate damage/penetration deterministically.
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
        val end: Vec3d
        val nextVel: Vec3d
        val speedBpt: Double

        if (projectile.ammo.hitscan || !projectile.velocity.length().isFinite()) {
            val dir = projectile.velocity.normalized()
            end = start + dir * hitscanMaxRangeMeters
            nextVel = projectile.velocity
            speedBpt = Double.POSITIVE_INFINITY
        } else {
            end = start + projectile.velocity
            val dragFactor = (1.0 - projectile.ammo.airDrag).coerceIn(0.0, 1.0)
            nextVel = Vec3d(
                projectile.velocity.x * dragFactor,
                projectile.velocity.y * dragFactor - projectile.ammo.gravityDropPerTickSq,
                projectile.velocity.z * dragFactor
            )
            speedBpt = projectile.velocity.length()
        }

        val segLength = start.distanceTo(end)

        val events = mutableListOf<HitEvent>()
        for (block in blocks) {
            if (block.material == MaterialClass.AIR) continue
            val t = block.aabb().intersectSegment(start, end)
            if (t != null) events.add(HitEvent.BlockHit(t, block))
        }
        for (target in targets) {
            if (target.entityId == projectile.shooterUuid || target.entityId in projectile.hitEntityIds) continue
            val t = target.box.intersectSegment(start, end)
            if (t != null) events.add(HitEvent.EntityHit(t, target))
        }
        events.sortBy { it.t }

        var remainingPen = projectile.remainingPenetration
        var damageScale = projectile.damageScale
        var piercedCount = projectile.entitiesPierced
        val visitedEntities = projectile.hitEntityIds.toMutableSet()
        val entityImpacts = mutableListOf<EntityImpact>()
        val blockImpacts = mutableListOf<BlockImpact>()
        var stoppedPos = end
        var stillActive = !projectile.ammo.hitscan

        for (ev in events) {
            val hitPos = start.lerp(end, ev.t)
            when (ev) {
                is HitEvent.BlockHit -> {
                    val cost = ev.block.material.penetrationCost
                    val canPierce = cost.isFinite() && remainingPen >= cost
                    val mutationAllowed = if (ev.block.mutableOnPierce) canBreakBlock(ev.block) else false
                    blockImpacts.add(BlockImpact(ev.block, hitPos, pierced = canPierce, blockMutationAllowed = mutationAllowed))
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
                    entityImpacts.add(
                        EntityImpact(
                            target = ev.target,
                            hitPos = hitPos,
                            hitZone = hitZone,
                            distanceMeters = totalDist,
                            projectileSpeedBpt = speedBpt,
                            damageScaleAtImpact = damageScale
                        )
                    )
                    visitedEntities.add(ev.target.entityId)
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
            hitEntityIds = visitedEntities,
            ticksLived = projectile.ticksLived + 1,
            active = stillActive && (projectile.ticksLived + 1 < projectile.maxTicks)
        )
        return StepTrace(start, stoppedPos, next, entityImpacts, blockImpacts)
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
        if (raw <= 0.0) return 0.0

        val armorIgnore = (if (hitZone == HitZone.HEAD) ammo.headshotArmorIgnore else ammo.armorIgnore).coerceIn(0.0, 1.0)
        val bypassPortion = raw * armorIgnore
        val mitigatedPortion = raw * (1.0 - armorIgnore)

        // Vanilla Minecraft armor mitigation curve on non-bypassed portion
        val defenseFactor = (armor.vanillaArmorPoints - (4.0 * mitigatedPortion) / (armor.vanillaArmorToughness + 8.0))
            .coerceIn(armor.vanillaArmorPoints * 0.2, 20.0)
            .coerceAtLeast(0.0)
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
