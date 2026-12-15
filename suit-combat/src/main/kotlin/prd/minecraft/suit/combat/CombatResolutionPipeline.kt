package prd.minecraft.suit.combat

import prd.minecraft.suit.config.AtmosphereProfile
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
 * Unified server-side SF combat resolution pipeline (`ADR-014` §5.3, `ADR-016`, `ADR-020` M3, `ADR-023`).
 *
 * Guarantees:
 * - `INV-CMB-001`: Every ballistic & explosion hit passes `:suit-social` [SocialIffResolver] (`FRIEND` never bypasses IFF)
 *   and `:suit-zone` [ZonePolicyEvaluator]. Friendly players let bullets pass through without consuming `maxEntityPierce`.
 * - `INV-CMB-003`: Optional lag compensation is strictly clamped to `0..150ms` and validated against current-world cover.
 * - `INV-CMB-005`: Hostile shots & explosions crossing a `SHIELD_ENGAGED` boundary are absorbed ONCE by
 *   [ZoneShieldCombatEngine] with the ammo's [ZoneShieldDamageKind] multiplier and never reach interior victims.
 * - `INV-CMB-006`: Deterministic 3-state angular armor penetration (`RICOCHET`/`BLUNT`/`PENETRATE`),
 *   4-dir ERA interception, and HE/APHE non-penetration surface detonation.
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
            val finalDamage: Double,
            val dotKind: DotKind = DotKind.NONE,
            val dotDurationMs: Int = 0,
            val dotDamagePerSec: Double = 0.0,
            val isExplosionSplash: Boolean = false
        ) : HitOutcome()

        data class BluntImpact(
            val targetId: UUID,
            val hitPos: Vec3d,
            val bluntDamage: Double,
            val suitHeatAdded: Double,
            val incidenceAngleDeg: Double
        ) : HitOutcome()

        data class Ricocheted(
            val targetId: UUID?,
            val hitPos: Vec3d,
            val incidenceAngleDeg: Double,
            val spawnedContinuation: VirtualProjectileEngine.VirtualProjectile?
        ) : HitOutcome()

        data class EraIntercepted(
            val targetId: UUID,
            val hitPos: Vec3d,
            val direction: EraDirection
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
        val brokenBlocks: List<VirtualProjectileEngine.BlockObstacle>,
        val spawnedProjectiles: List<VirtualProjectileEngine.VirtualProjectile> = emptyList(),
        val explosionCenter: Vec3d? = null
    )

    /**
     * Resolves one simulation step (or full hitscan ray) of [projectile] through IFF passthrough,
     * Zone, Shield, lag-compensation occlusion, 3-state angular armor penetration, ricochet, ERA, and HE AoE.
     */
    fun resolveStep(
        projectile: VirtualProjectileEngine.VirtualProjectile,
        targets: List<VirtualProjectileEngine.TargetEntity>,
        blocks: List<VirtualProjectileEngine.BlockObstacle>,
        nowMs: Long,
        shooterLatencyMs: Long = 0L,
        now: Instant = Instant.ofEpochMilli(nowMs),
        isAdminBypass: Boolean = false,
        atmosphere: AtmosphereProfile? = null,
        iffPassthrough: Boolean = true,
        hitscanMaxRangeMeters: Double = 160.0,
        explosionBlocksProvider: ((center: Vec3d, radius: Double) -> List<VirtualProjectileEngine.BlockObstacle>)? = null,
        onEraConsumed: ((targetId: UUID, dir: EraDirection) -> Unit)? = null
    ): ResolutionResult {
        val rewoundTargets = if (shooterLatencyMs > 0L) {
            targets.map { target ->
                if (target.isPlayer) {
                    val rewound = lagBuffer.rewindBox(target.entityId, nowMs, shooterLatencyMs, target.box, projectile.dimensionId)
                    val deltaY = rewound.minY - target.box.minY
                    target.copy(
                        box = rewound,
                        eyeY = target.eyeY?.let { it + deltaY }
                    )
                } else {
                    target
                }
            }
        } else {
            targets
        }

        // Cache IFF lookup per player target during this step to avoid double resolution
        var friendlyReasons: MutableMap<UUID, String>? = null
        val ignoreFriendly: (VirtualProjectileEngine.TargetEntity) -> Boolean = if (iffPassthrough) {
            { target ->
                if (target.isPlayer) {
                    val iff = iffResolver.resolve(
                        actorUuid = projectile.shooterUuid,
                        targetUuid = target.entityId,
                        context = IffContext.COMBAT_DAMAGE,
                        now = now
                    )
                    if (iff.friendlyFireBlocked) {
                        val map = friendlyReasons ?: HashMap<UUID, String>(4).also { friendlyReasons = it }
                        map[target.entityId] = iff.detail
                        true
                    } else {
                        false
                    }
                } else {
                    false
                }
            }
        } else {
            { false }
        }

        // Step 1: Simulate swept/hitscan ray with ZonePolicyEvaluator.evaluateBlockBreak guard (`INV-CMB-005`)
        val trace = VirtualProjectileEngine.simulateStep(
            projectile = projectile,
            targets = rewoundTargets,
            blocks = blocks,
            hitscanMaxRangeMeters = hitscanMaxRangeMeters,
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
            },
            atmosphere = atmosphere,
            shouldIgnoreEntity = ignoreFriendly
        )

        val outcomes = mutableListOf<HitOutcome>()
        val spawned = mutableListOf<VirtualProjectileEngine.VirtualProjectile>()
        var shieldAbsorbedOnce = false
        var finalProjectile = trace.nextProjectile

        // Emit audit BlockedByIff entries for friendly teammates that the projectile safely passed through
        for (friendly in trace.passedFriendlyTargets) {
            outcomes.add(HitOutcome.BlockedByIff(friendly.entityId, friendlyReasons?.get(friendly.entityId) ?: "friendly_fire_blocked"))
        }

        // Step 2 (AUD-28): Swept segment [trace.startPos, trace.endPos] intersection against all SHIELD_ENGAGED domes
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
        val shieldCutoffT = if (shieldHit != null) {
            if (trace.fullSegmentLength > 1e-12) {
                (stoppedLength * shieldHit.first) / trace.fullSegmentLength
            } else {
                shieldHit.first
            }
        } else {
            Double.POSITIVE_INFINITY
        }

        val brokenBlocks = trace.blockImpacts
            .filter { it.pierced && it.block.mutableOnPierce && it.blockMutationAllowed && it.t < shieldCutoffT }
            .map { it.block }

        // Block ricochet strictly in front of any shield dome
        val blockRic = trace.blockImpacts.firstOrNull { it.ricocheted && it.t < shieldCutoffT }
        if (blockRic != null) {
            val cont = trace.ricochetSpawn
            if (cont != null) spawned.add(cont)
            outcomes.add(HitOutcome.Ricocheted(null, blockRic.hitPos, blockRic.incidenceAngleDeg, cont))
            if (cont != null) {
                feelAdapter.onRicochet(projectile.shooterUuid, blockRic.hitPos, cont.velocity.normalized())
            }
        }

        // Step 3: Resolve each entity impact strictly in front of shieldCutoffT
        var detonationSuppressed = false
        val triggerEntityId = trace.detonation?.triggerEntityId
        for (impact in trace.entityImpacts) {
            if (impact.t >= shieldCutoffT) break
            val target = impact.target

            // INV-CMB-003 & AUD-29: Rewound shots must pass current-world solid cover occlusion check from trace.startPos
            if (shooterLatencyMs > 0L && target.isPlayer && lagBuffer.isOccludedByCurrentWorld(
                    shooterEye = trace.startPos,
                    rewoundHitPoint = impact.hitPos,
                    currentSolidBlocks = blocks,
                    ammoPenetrationPower = projectile.remainingPenetration
                )
            ) {
                if (triggerEntityId == target.entityId) detonationSuppressed = true
                outcomes.add(HitOutcome.BlockedByWallOcclusion(target.entityId))
                continue
            }

            // INV-CMB-001: Deterministic Social IFF check (when iffPassthrough == false)
            if (!iffPassthrough && target.isPlayer) {
                val iff = iffResolver.resolve(
                    actorUuid = projectile.shooterUuid,
                    targetUuid = target.entityId,
                    context = IffContext.COMBAT_DAMAGE,
                    now = now
                )
                if (iff.friendlyFireBlocked) {
                    if (triggerEntityId == target.entityId) detonationSuppressed = true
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
                victimTrespassZoneId = target.trespassZoneId,
                isAdminBypass = isAdminBypass,
                now = now
            )

            if (!zoneDecision.allowed) {
                if (triggerEntityId == target.entityId) detonationSuppressed = true
                if (zoneDecision.reason == "shield_absorbed" && zoneDecision.zone != null) {
                    if (!shieldAbsorbedOnce && canProjectileDamageShield(projectile, zoneDecision.zone!!, now)) {
                        val baseShieldDmg = if (projectile.ammo.isExplosive) {
                            maxOf(projectile.ammo.effectivePelletDamage, projectile.ammo.explosionDamage)
                        } else {
                            projectile.ammo.effectivePelletDamage
                        }
                        val shieldRaw = baseShieldDmg *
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
                    } else if (!canProjectileDamageShield(projectile, zoneDecision.zone!!, now)) {
                        shieldAbsorbedOnce = true
                    }
                    finalProjectile = finalProjectile.copy(active = false)
                    break
                }
                outcomes.add(HitOutcome.BlockedByZone(target.entityId, zoneDecision.zone, zoneDecision.reason))
                continue
            }

            val eval = impact.armorEvaluation
            when (eval?.outcome ?: PenetrationOutcome.PENETRATE) {
                PenetrationOutcome.ERA_INTERCEPTED -> {
                    val dir = eval?.eraDirection ?: EraDirection.FRONT
                    onEraConsumed?.invoke(target.entityId, dir)
                    outcomes.add(HitOutcome.EraIntercepted(target.entityId, impact.hitPos, dir))
                    feelAdapter.onEraTriggered(projectile.shooterUuid, target.entityId, dir)
                }

                PenetrationOutcome.RICOCHET -> {
                    val cont = if (eval?.shouldDetonate == true) null else trace.ricochetSpawn
                    if (cont != null) spawned.add(cont)
                    outcomes.add(HitOutcome.Ricocheted(target.entityId, impact.hitPos, eval?.incidenceAngleDeg ?: 0.0, cont))
                    if (cont != null) {
                        feelAdapter.onRicochet(projectile.shooterUuid, impact.hitPos, cont.velocity.normalized())
                    }
                }

                PenetrationOutcome.BLUNT -> {
                    if (eval?.shouldDetonate != true) {
                        val bluntDmg = VirtualProjectileEngine.computeBluntDamage(
                            ammo = projectile.ammo,
                            falloff = projectile.falloff,
                            distanceMeters = impact.distanceMeters,
                            damageScale = impact.damageScaleAtImpact
                        )
                        val heatAdded = if (target.armorProfile.isExosuitOrArmored) {
                            VirtualProjectileEngine.DEFAULT_BLUNT_SUIT_HEAT
                        } else {
                            0.0
                        }
                        outcomes.add(
                            HitOutcome.BluntImpact(
                                targetId = target.entityId,
                                hitPos = impact.hitPos,
                                bluntDamage = bluntDmg,
                                suitHeatAdded = heatAdded,
                                incidenceAngleDeg = eval?.incidenceAngleDeg ?: 0.0
                            )
                        )
                        feelAdapter.onBluntImpact(projectile.shooterUuid, target.entityId, bluntDmg, heatAdded)
                    }
                }

                PenetrationOutcome.PENETRATE -> {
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
                            finalDamage = finalDamage,
                            dotKind = projectile.ammo.dotKind,
                            dotDurationMs = projectile.ammo.dotDurationMs,
                            dotDamagePerSec = projectile.ammo.dotDamagePerSec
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
            }
        }

        // Step 4: Resolve HE/APHE explosion AoE if detonation occurred strictly before shieldCutoffT (`INV-CMB-001`, `INV-CMB-005`)
        var resolvedExplosionCenter: Vec3d? = null
        val det = trace.detonation
        if (det != null && det.t < shieldCutoffT && !shieldAbsorbedOnce && !detonationSuppressed) {
            resolvedExplosionCenter = det.center
            feelAdapter.onExplosion(projectile.shooterUuid, det.center, det.radius)
            val expBlocks = explosionBlocksProvider?.invoke(det.center, det.radius) ?: blocks
            val splashHits = VirtualProjectileEngine.computeExplosionImpacts(
                center = det.center,
                radius = det.radius,
                baseExplosionDamage = det.baseExplosionDamage,
                targets = rewoundTargets,
                blocks = expBlocks
            )
            for (splash in splashHits) {
                val t = splash.target
                if (t.isPlayer && t.entityId != projectile.shooterUuid) {
                    val iff = iffResolver.resolve(projectile.shooterUuid, t.entityId, IffContext.COMBAT_DAMAGE, now)
                    if (iff.friendlyFireBlocked) {
                        outcomes.add(HitOutcome.BlockedByIff(t.entityId, iff.detail))
                        continue
                    }
                }
                val zDec = zoneEvaluator.evaluateEntityDamage(
                    attackerUuid = projectile.shooterUuid,
                    victimUuid = t.entityId,
                    attackerDim = projectile.dimensionId,
                    attackerX = projectile.origin.x,
                    attackerY = projectile.origin.y,
                    attackerZ = projectile.origin.z,
                    victimDim = projectile.dimensionId,
                    victimX = t.box.center().x,
                    victimY = t.box.center().y,
                    victimZ = t.box.center().z,
                    isVictimPlayer = t.isPlayer,
                    isVictimNonHostile = t.isNonHostile,
                    victimTrespassZoneId = t.trespassZoneId,
                    isAdminBypass = isAdminBypass,
                    now = now
                )
                if (!zDec.allowed) {
                    if (zDec.reason == "shield_absorbed" && zDec.zone != null && !shieldAbsorbedOnce) {
                        if (canProjectileDamageShield(projectile, zDec.zone!!, now)) {
                            val sImp = shieldEngine.absorbHostileHit(
                                targetZone = zDec.zone!!,
                                rawDamage = det.baseExplosionDamage,
                                kind = projectile.ammo.shieldDamageKind,
                                evaluator = zoneEvaluator,
                                now = now
                            )
                            if (sImp.absorbed) {
                                shieldAbsorbedOnce = true
                                outcomes.add(HitOutcome.AbsorbedByShield(sImp.zone ?: zDec.zone!!, sImp))
                            }
                        } else {
                            shieldAbsorbedOnce = true
                        }
                    } else if (zDec.reason != "shield_absorbed") {
                        outcomes.add(HitOutcome.BlockedByZone(t.entityId, zDec.zone, zDec.reason))
                    }
                    continue
                }
                outcomes.add(
                    HitOutcome.DamageApplied(
                        targetId = t.entityId,
                        hitPos = t.box.center(),
                        hitZone = HitZone.TORSO, // Explosion AoE uses fixed 1.0x HitZone (`ADR-023` §4.3)
                        distanceMeters = splash.distanceMeters,
                        finalDamage = splash.mitigatedDamage,
                        dotKind = projectile.ammo.dotKind,
                        dotDurationMs = projectile.ammo.dotDurationMs,
                        dotDamagePerSec = projectile.ammo.dotDamagePerSec,
                        isExplosionSplash = true
                    )
                )
                feelAdapter.onHitConfirmed(
                    shooterUuid = projectile.shooterUuid,
                    targetUuid = t.entityId,
                    hitZone = HitZone.TORSO,
                    finalDamage = splash.mitigatedDamage,
                    shieldAbsorbed = false
                )
            }
        }

        // Step 5 (AUD-28): Apply swept shield absorption once at exact dome entry distance after pre-shield hits
        if (shieldHit != null && !shieldAbsorbedOnce) {
            val (tShield, shieldZone, entryPos) = shieldHit
            val hitDistMeters = projectile.distanceTraveled + stoppedLength * tShield
            var scaleAtShield = projectile.damageScale
            for (b in trace.blockImpacts) {
                if (b.t < shieldCutoffT && b.pierced) scaleAtShield *= b.block.material.damageRetention
            }
            for (e in trace.entityImpacts) {
                if (e.t < shieldCutoffT) scaleAtShield *= 0.80
            }
            val baseShieldDmg = if (projectile.ammo.isExplosive) {
                maxOf(projectile.ammo.effectivePelletDamage, projectile.ammo.explosionDamage)
            } else {
                projectile.ammo.effectivePelletDamage
            }
            val shieldDmg = baseShieldDmg *
                projectile.falloff.multiplierAt(hitDistMeters) *
                scaleAtShield
            if (canProjectileDamageShield(projectile, shieldZone, now)) {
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
            } else {
                shieldAbsorbedOnce = true
                finalProjectile = finalProjectile.copy(
                    position = entryPos,
                    distanceTraveled = hitDistMeters,
                    active = false
                )
            }
        }

        return ResolutionResult(
            trace = trace.copy(nextProjectile = finalProjectile),
            outcomes = outcomes,
            brokenBlocks = brokenBlocks,
            spawnedProjectiles = spawned,
            explosionCenter = resolvedExplosionCenter
        )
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

            val entrySpan = if (b is prd.minecraft.suit.zone.ZoneBounds.Aabb3D) {
                tAabb to tAabbMax
            } else {
                findFineZoneEntryInterval(zone, start, end, tAabb, tAabbMax) ?: continue
            }
            val tEntry = entrySpan.first
            val tExit = entrySpan.second
            if (tEntry >= bestT) continue

            val spanWidth = tExit - tEntry
            val probeT = (if (spanWidth > 1e-12) minOf(tEntry + 1e-4, tEntry + 0.5 * spanWidth) else tEntry)
                .coerceIn(0.0, 1.0)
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
            if (!boundaryDecision.allowed) {
                bestT = tEntry
                bestZone = zone
                bestPos = entryPos
            }
        }
        return if (bestZone != null && bestPos != null) Triple(bestT, bestZone, bestPos) else null
    }

    private fun canProjectileDamageShield(
        projectile: VirtualProjectileEngine.VirtualProjectile,
        shieldZone: ZoneRecord,
        now: Instant
    ): Boolean {
        if (zoneEvaluator.isFriendlyToShieldRoot(projectile.shooterUuid, shieldZone, now)) {
            return false
        }
        if (zoneEvaluator.isOriginInProtectedSafezone(
                projectile.dimensionId,
                projectile.origin.x,
                projectile.origin.y,
                projectile.origin.z,
                now
            )
        ) {
            return false
        }
        return true
    }

    internal fun findFineZoneEntryInterval(
        zone: ZoneRecord,
        start: Vec3d,
        end: Vec3d,
        tMin: Double,
        tMax: Double
    ): Pair<Double, Double>? {
        val b = zone.bounds
        val yLow = b.minBlockY.toDouble()
        val yHigh = b.maxBlockY + 1.0
        val dy = end.y - start.y
        var yMinT = tMin
        var yMaxT = tMax
        if (kotlin.math.abs(dy) <= 1e-12) {
            if (start.y < yLow || start.y >= yHigh) return null
        } else {
            var ty0 = (yLow - start.y) / dy
            var ty1 = (yHigh - start.y) / dy
            if (ty0 > ty1) {
                val tmp = ty0
                ty0 = ty1
                ty1 = tmp
            }
            yMinT = maxOf(yMinT, ty0)
            yMaxT = minOf(yMaxT, ty1)
            if (yMinT > yMaxT) return null
        }

        val dx = end.x - start.x
        val dz = end.z - start.z
        return when (b) {
            is prd.minecraft.suit.zone.ZoneBounds.Dimension,
            is prd.minecraft.suit.zone.ZoneBounds.Aabb3D -> yMinT to yMaxT
            is prd.minecraft.suit.zone.ZoneBounds.CylinderY -> {
                val ox = start.x - b.centerX
                val oz = start.z - b.centerZ
                val a = dx * dx + dz * dz
                if (a <= 1e-12) {
                    if (ox * ox + oz * oz <= b.radiusSquared) yMinT to yMaxT else null
                } else {
                    val bHalf = ox * dx + oz * dz
                    val c = ox * ox + oz * oz - b.radiusSquared
                    val disc = bHalf * bHalf - a * c
                    if (disc < -1e-12) {
                        null
                    } else {
                        val sqrtDisc = kotlin.math.sqrt(disc.coerceAtLeast(0.0))
                        val lo = maxOf(yMinT, (-bHalf - sqrtDisc) / a)
                        val hi = minOf(yMaxT, (-bHalf + sqrtDisc) / a)
                        if (lo <= hi) lo to hi else null
                    }
                }
            }
            is prd.minecraft.suit.zone.ZoneBounds.Polygon2DWithY -> {
                val ts = ArrayList<Double>(b.vertices.size + 4)
                ts.add(yMinT)
                ts.add(yMaxT)
                val verts = b.vertices
                val lenSq = dx * dx + dz * dz
                val rayLen = kotlin.math.sqrt(lenSq)
                for (i in verts.indices) {
                    val pA = verts[i]
                    val pB = verts[(i + 1) % verts.size]
                    val ex = pB.x - pA.x
                    val ez = pB.z - pA.z
                    val rx = pA.x - start.x
                    val rz = pA.z - start.z
                    val det = ex * dz - dx * ez
                    if (kotlin.math.abs(det) > 1e-12) {
                        val t = (ex * rz - rx * ez) / det
                        val u = (dx * rz - rx * dz) / det
                        if (t >= yMinT - 1e-9 && t <= yMaxT + 1e-9 && u >= -1e-9 && u <= 1.0 + 1e-9) {
                            ts.add(t.coerceIn(yMinT, yMaxT))
                        }
                    } else if (lenSq > 1e-12 && kotlin.math.abs(rx * dz - rz * dx) <= 1e-9 * rayLen) {
                        val tA = (-rx * dx - rz * dz) / lenSq
                        val tB = ((pB.x - start.x) * dx + (pB.z - start.z) * dz) / lenSq
                        if (tA in yMinT..yMaxT) ts.add(tA)
                        if (tB in yMinT..yMaxT) ts.add(tB)
                    }
                }
                ts.sort()
                val unique = ArrayList<Double>(ts.size)
                for (t in ts) {
                    if (unique.isEmpty() || t - unique.last() > 1e-11) {
                        unique.add(t)
                    }
                }
                for (i in 0 until unique.size - 1) {
                    val t0 = unique[i]
                    val t1 = unique[i + 1]
                    val tMid = 0.5 * (t0 + t1)
                    if (b.containsHorizontal(start.x + dx * tMid, start.z + dz * tMid)) {
                        return t0 to t1
                    }
                }
                for (t in unique) {
                    if (b.containsHorizontal(start.x + dx * t, start.z + dz * t)) {
                        return t to t
                    }
                }
                null
            }
        }
    }
}
