package prd.minecraft.suit.exosuit

import net.minecraft.ChatFormatting
import net.minecraft.core.particles.ParticleTypes
import net.minecraft.network.chat.Component
import net.minecraft.server.level.ServerLevel
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.effect.MobEffectInstance
import net.minecraft.world.effect.MobEffects
import net.minecraft.world.entity.EquipmentSlot
import net.minecraft.world.entity.LivingEntity
import net.minecraft.world.entity.OwnableEntity
import net.minecraft.world.entity.Pose
import net.minecraft.world.entity.decoration.ArmorStand
import net.minecraft.world.level.ClipContext
import net.minecraft.world.phys.AABB
import net.minecraft.world.phys.HitResult
import net.minecraft.world.phys.Vec3
import prd.minecraft.suit.core.SuitCoreRuntime
import prd.minecraft.suit.core.gui.SuitTelemetryApi
import prd.minecraft.suit.core.gui.SuitTelemetryApi.HudChannelPriority
import prd.minecraft.suit.core.module.getCapability
import prd.minecraft.suit.core.persistence.PlanetarySecurityPolicyPort
import prd.minecraft.suit.core.persistence.SecurityCrimeReportPort
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

enum class WeaponRejectionReason {
    OVERHEATED,
    INSUFFICIENT_FUEL,
    COOLDOWN
}

data class WeaponActivationResult(
    val allowed: Boolean,
    val nextState: SuitFlightState,
    val rejectionReason: WeaponRejectionReason? = null
)

/**
 * 20 TPS server-side raycast special weapon (Muzzle) & variable tactical active controller.
 *
 * - Fully data-driven (`REQ-3A1-001`, `INV-SPEC-IMMUTABLE`): reads all damage, range, fuel, heat,
 *   cooldown, and effect parameters from the suit's baked vintage [SuitPartDefinition]s and dispatches
 *   strictly via `behavior_key` handlers (zero hardcoded part stats).
 * - Zero projectile entity spawning: pure block clip + living-entity AABB intersection + selective particles.
 * - Enforces `INV-CIPHER-KEY`, `MothershipSafezone`, fuel/heat budgets, and `INV-THR-002` (server thread only).
 */
object SuitWeaponController {
    const val BEHAVIOR_RAYCAST_RAIL = "RAYCAST_RAIL"
    const val BEHAVIOR_RAYCAST_ROTARY = "RAYCAST_ROTARY"
    const val BEHAVIOR_ACOUSTIC_PULSE = "ACOUSTIC_PULSE"
    const val BEHAVIOR_NANO_CORROSIVE_BEAM = "NANO_CORROSIVE_BEAM"

    const val BEHAVIOR_CORROSIVE_AOE = "CORROSIVE_AOE"
    const val BEHAVIOR_PHASE_BLINK = "PHASE_BLINK"
    const val BEHAVIOR_NANO_COATING = "NANO_COATING"
    const val BEHAVIOR_THERMAL_FEEDBACK = "THERMAL_FEEDBACK"

    private data class NanoRampTracker(val targetUuid: UUID, val stacks: Int, val lastHitMs: Long)

    private class PlayerWeaponCooldowns {
        @Volatile
        var lastMuzzleFireMs: Long = Long.MIN_VALUE
        val lastMuzzleFireByPartId = ConcurrentHashMap<String, Long>()
        val lastTacticalUseMs = ConcurrentHashMap<String, Long>()
    }

    private const val COOLDOWN_TTL_MS: Long = 300_000L
    private const val PRUNE_INTERVAL_NS: Long = 5_000_000_000L

    private val playerCooldowns = ConcurrentHashMap<UUID, PlayerWeaponCooldowns>()
    private val nanoBeamRamp = ConcurrentHashMap<UUID, NanoRampTracker>()
    private val lastPruneMonoNs = java.util.concurrent.atomic.AtomicLong(0L)

    /**
     * Pure deterministic fuel/heat/cooldown check for unit testing and server execution (`H-4`, `BUG-06`).
     */
    fun evaluateActivation(
        currentState: SuitFlightState,
        bakedSpec: SuitBakedSpec,
        fuelCost: Int,
        heatGain: Double,
        cooldownMs: Long,
        lastUsedMs: Long?,
        nowMs: Long,
        cooldownNowMs: Long = nowMs
    ): WeaponActivationResult {
        val advanced = ImpulseThrusterPhysics.advanceState(currentState, nowMs, bakedSpec)
        if (lastUsedMs != null && (cooldownNowMs - lastUsedMs) in 0L until cooldownMs) {
            return WeaponActivationResult(false, advanced, WeaponRejectionReason.COOLDOWN)
        }
        if (advanced.overheated || advanced.heat >= bakedSpec.maxHeat || (advanced.heat + heatGain) > bakedSpec.maxHeat) {
            return WeaponActivationResult(false, advanced, WeaponRejectionReason.OVERHEATED)
        }
        if (advanced.fuel < fuelCost) {
            return WeaponActivationResult(false, advanced, WeaponRejectionReason.INSUFFICIENT_FUEL)
        }
        val nextHeat = (advanced.heat + heatGain).coerceAtMost(bakedSpec.maxHeat)
        val nextOverheated = nextHeat >= bakedSpec.maxHeat - 1e-6
        val next = advanced.copy(
            fuel = advanced.fuel - fuelCost,
            heat = nextHeat,
            lastUpdatedMs = nowMs,
            overheated = nextOverheated
        )
        return WeaponActivationResult(true, next, null)
    }

    /**
     * Pure deterministic target eligibility check for suit weapons and AoE modules (`H-10`).
     * Excludes self, dead entities, spectators, creative-mode players, and PvP/friendly-fire protected players.
     */
    fun canTargetEntity(
        isSelf: Boolean,
        isAlive: Boolean,
        isSpectator: Boolean,
        isCreativePlayer: Boolean,
        isPlayerTarget: Boolean,
        canHarmPlayerTarget: Boolean
    ): Boolean {
        if (isSelf || !isAlive || isSpectator || isCreativePlayer) return false
        if (isPlayerTarget && !canHarmPlayerTarget) return false
        return true
    }

    /**
     * Pure deterministic AoE hit validation combining spherical distance and line-of-sight wall occlusion (`H-10`).
     */
    fun isWithinUnobstructedAoe(
        center: Vec3,
        targetCenter: Vec3,
        radius: Double,
        hasClearLineOfSight: (from: Vec3, to: Vec3) -> Boolean
    ): Boolean {
        if (radius <= 0.0) return false
        if (center.distanceToSqr(targetCenter) > radius * radius) return false
        return hasClearLineOfSight(center, targetCenter)
    }

    private fun canShooterHarm(
        shooter: ServerPlayer,
        target: LivingEntity,
        now: java.time.Instant = java.time.Instant.now()
    ): Boolean {
        // M-7: Exclude armor stands, non-pickable/marker entities, invulnerable entities, and own/allied pets.
        if (target is ArmorStand || !target.isPickable || target.isInvulnerable) return false
        val iffResolver = prd.minecraft.suit.social.SocialRuntime.iffResolver
        if (target is OwnableEntity) {
            val owner = target.owner
            if (owner === shooter) return false
            if (owner is ServerPlayer) {
                if (!shooter.canHarmPlayer(owner)) return false
                // Audit C-10: Do not harm friendly party/guild/mercenary/ALLY pets either.
                if (iffResolver.resolve(shooter.uuid, owner.uuid, prd.minecraft.suit.social.IffContext.COMBAT_DAMAGE, now).friendlyFireBlocked) {
                    return false
                }
            }
        }
        val targetPlayer = target as? ServerPlayer
        if (targetPlayer != null && targetPlayer !== shooter) {
            // Audit C-10 / INV-SOC-002: Enforce deterministic Social IFF friendly-fire block on all Suit weapons!
            if (iffResolver.resolve(shooter.uuid, targetPlayer.uuid, prd.minecraft.suit.social.IffContext.COMBAT_DAMAGE, now).friendlyFireBlocked) {
                return false
            }
        }
        return canTargetEntity(
            isSelf = target === shooter,
            isAlive = target.isAlive,
            isSpectator = target.isSpectator,
            isCreativePlayer = targetPlayer?.isCreative == true,
            isPlayerTarget = targetPlayer != null,
            canHarmPlayerTarget = targetPlayer == null || shooter.canHarmPlayer(targetPlayer)
        )
    }

    /**
     * Phase 3P Stage 2 (`ADR-016`, `INV-ZONE-001`): Blocks offensive Suit muzzle/tactical activation when the
     * shooter stands inside ANY PvP-protected safezone (virtual Mothership, DB `MOTHERSHIP`, `ADMIN_PUBLIC`,
     * or guild `SAFE_HARBOR` / `RESTRICTED`), while permitting Asymmetric Bunker Defense for authorized defenders
     * firing outward from inside a `SHIELD_ENGAGED` Protoss dome.
     */
    private fun shooterSafezoneBlockReason(shooter: ServerPlayer, dimId: String): String? {
        if (prd.minecraft.suit.zone.world.ZoneEnforcementController.isZoneAdmin(shooter)) return null
        val evaluator = prd.minecraft.suit.zone.ZoneRuntime.policyEvaluator
        val snapshot = prd.minecraft.suit.zone.ZoneRuntime.snapshotCache.snapshot()
        val now = java.time.Instant.now()
        val primary = evaluator.primaryZoneAt(dimId, shooter.x, shooter.y, shooter.z) ?: return null
        val state = evaluator.effectiveOperationalState(primary, snapshot, now)
        if (state == prd.minecraft.suit.zone.ZoneOperationalState.BREACHED ||
            state == prd.minecraft.suit.zone.ZoneOperationalState.DUEL_COMBAT ||
            state == prd.minecraft.suit.zone.ZoneOperationalState.SHIELD_ENGAGED
        ) {
            // BREACHED/DUEL_COMBAT allow combat; SHIELD_ENGAGED allows authorized defenders to fire outward AND
            // trapped raiders inside to fight lock-in CQB (unauthorized outward shots are rejected in evaluateEntityDamage).
            return null
        }
        val pvpAllowed = evaluator.resolveFlag(primary, prd.minecraft.suit.zone.ZoneFlag.PVP_DAMAGE, snapshot)
        return if (!pvpAllowed) {
            "[${primary.displayName}] 안전구역 내에서는 공격형 무장/전술 모듈을 사용할 수 없습니다."
        } else {
            null
        }
    }

    /**
     * M-7 / Phase 3P Stage 2 (ADR-016) / H-07: Protects players and non-hostile entities across ALL protected zones,
     * and channels hostile Suit weapon fire into active Protoss Plasma Shields (`SHIELD_ENGAGED`), deduplicating
     * per root zone when [dedupShieldRootIds] is supplied (prevents AoE N× shield damage multiplication).
     */
    private fun isProtectedInSafezone(
        level: ServerLevel,
        dimId: String,
        shooter: ServerPlayer,
        target: LivingEntity,
        rawDamage: Double,
        dedupShieldRootIds: MutableSet<UUID>? = null
    ): Boolean {
        val decision = prd.minecraft.suit.zone.ZoneRuntime.policyEvaluator.evaluateEntityDamage(
            attackerUuid = shooter.uuid,
            victimUuid = (target as? ServerPlayer)?.uuid,
            attackerDim = dimId,
            attackerX = shooter.x,
            attackerY = shooter.y,
            attackerZ = shooter.z,
            victimDim = dimId,
            victimX = target.x,
            victimY = target.y,
            victimZ = target.z,
            isVictimPlayer = target is ServerPlayer,
            isVictimNonHostile = prd.minecraft.suit.zone.world.ZoneEnforcementController.isNonHostileProtectedEntity(target),
            victimTrespassZoneId = (target as? ServerPlayer)?.let { prd.minecraft.suit.zone.world.ZoneEnforcementController.trespassZoneIdOf(it.uuid) },
            isAdminBypass = prd.minecraft.suit.zone.world.ZoneEnforcementController.isZoneAdmin(shooter)
        )
        if (!decision.allowed && decision.reason == "shield_absorbed" && decision.zone != null) {
            val snapshot = prd.minecraft.suit.zone.ZoneRuntime.snapshotCache.snapshot()
            val rootId = prd.minecraft.suit.zone.ZoneRuntime.shieldCombatEngine.resolveShieldRoot(decision.zone!!, snapshot).zoneId
            if (dedupShieldRootIds == null || dedupShieldRootIds.add(rootId)) {
                prd.minecraft.suit.zone.world.ZoneEnforcementController.handleShieldImpact(
                    level = level,
                    targetZone = decision.zone!!,
                    impactPos = target.boundingBox.center,
                    rawDamage = rawDamage,
                    kind = prd.minecraft.suit.zone.ZoneShieldDamageKind.SUIT_WEAPON,
                    attacker = shooter
                )
            }
        }
        return !decision.allowed
    }

    /**
     * Channels hostile Suit weapon rays hitting blocks/hull inside a `SHIELD_ENGAGED` zone into its Protoss Plasma Shield.
     * Audit C-10 / BUG-08: Excludes self-guild, active hired mercenaries, `ALLY` guild members, and active mercenaries
     * hired by `ALLY` guilds from draining friendly shields (while respecting `WAR` override)!
     */
    private fun tryAbsorbShieldBlockHit(
        level: ServerLevel,
        dimId: String,
        shooter: ServerPlayer,
        hitPos: Vec3,
        lookDir: Vec3,
        rawDamage: Double
    ) {
        val evaluator = prd.minecraft.suit.zone.ZoneRuntime.policyEvaluator
        val snapshot = prd.minecraft.suit.zone.ZoneRuntime.snapshotCache.snapshot()
        val now = java.time.Instant.now()
        // Probe both exact hit face and slightly inward along ray so +X/+Y/+Z boundary faces resolve into the block's zone
        val inward = hitPos.add(lookDir.scale(0.05))
        val hitZone = evaluator.primaryZoneAt(dimId, hitPos.x, hitPos.y, hitPos.z)
            ?: evaluator.primaryZoneAt(dimId, inward.x, inward.y, inward.z)
            ?: return
        val state = evaluator.effectiveOperationalState(hitZone, snapshot, now)
        if (state != prd.minecraft.suit.zone.ZoneOperationalState.SHIELD_ENGAGED) return

        val hitRoot = prd.minecraft.suit.zone.ZoneRuntime.shieldCombatEngine.resolveShieldRoot(hitZone, snapshot)
        val shooterPrimary = evaluator.primaryZoneAt(dimId, shooter.x, shooter.y, shooter.z)
        val shooterRootId = shooterPrimary?.let {
            prd.minecraft.suit.zone.ZoneRuntime.shieldCombatEngine.resolveShieldRoot(it, snapshot).zoneId
        }
        // Only exterior strikes drain the dome; also skip self-guild, active mercenaries, and ALLY guild/merc friendly fire!
        if (shooterRootId == hitRoot.zoneId) return
        val ownerGuildId = hitRoot.ownerGuildId
        if (ownerGuildId != null &&
            prd.minecraft.suit.social.SocialRuntime.iffResolver.isFriendlyToGuild(shooter.uuid, ownerGuildId, now)
        ) {
            return
        }
        prd.minecraft.suit.zone.world.ZoneEnforcementController.handleShieldImpact(
            level = level,
            targetZone = hitZone,
            impactPos = hitPos,
            rawDamage = rawDamage,
            kind = prd.minecraft.suit.zone.ZoneShieldDamageKind.SUIT_WEAPON,
            attacker = shooter
        )
    }

    private const val BLINK_STEP_BLOCKS: Double = 0.25
    private const val BLINK_SWEEP_INTERVAL_BLOCKS: Double = 0.5
    private const val BLINK_MIN_TRAVEL_BLOCKS: Double = 0.5

    /**
     * Pure deterministic safe blink destination solver (`C-9`, `M-7`).
     *
     * Maps ray samples along `[eyePos, eyePos + lookDir * effectiveDist]` back to candidate player
     * feet positions (preventing upward ceiling/Nether-bedrock clipping where feet would jump to `eyePos`),
     * verifies world-border bounds, vertical world limits (`[minY, maxY]`), full bounding-box collision
     * (`hasNoCollision`) swept along the entire trajectory `[feetPos, candidate]` (preventing 1x1 peephole,
     * slab slit, and stair corner clipping), and unobstructed eye-to-destination line-of-sight (`hasClearPath`).
     * Returns `null` when no safe landing spot exists so the caller aborts without spending resources.
     */
    fun resolveSafeBlinkDestination(
        eyePos: Vec3,
        feetPos: Vec3,
        lookDir: Vec3,
        maxDist: Double,
        rayHitDistance: Double,
        minY: Double,
        maxY: Double,
        bboxWidth: Double,
        bboxHeight: Double,
        isWithinWorldBorder: (AABB) -> Boolean,
        hasNoCollision: (AABB) -> Boolean,
        hasClearPath: (fromEye: Vec3, toCenter: Vec3) -> Boolean = { _, _ -> true }
    ): Vec3? {
        val normalizedLook = if (lookDir.lengthSqr() > 1e-9) lookDir.normalize() else return null
        val eyeHeight = (eyePos.y - feetPos.y).coerceAtLeast(0.0)
        val halfW = (bboxWidth * 0.5).coerceAtLeast(0.1)
        val height = bboxHeight.coerceAtLeast(0.5)
        val maxReach = minOf(maxDist, rayHitDistance).coerceAtLeast(0.0)
        if (maxReach < BLINK_MIN_TRAVEL_BLOCKS) return null

        fun aabbAtFeet(pos: Vec3): AABB = AABB(
            pos.x - halfW,
            pos.y,
            pos.z - halfW,
            pos.x + halfW,
            pos.y + height,
            pos.z + halfW
        )

        fun isValidFeet(candidate: Vec3): Boolean {
            val travelDist = candidate.distanceTo(feetPos)
            if (travelDist < BLINK_MIN_TRAVEL_BLOCKS) return false
            val box = aabbAtFeet(candidate)
            if (box.minY < minY || box.maxY > maxY) return false
            if (!isWithinWorldBorder(box)) return false
            if (!hasNoCollision(box)) return false
            val targetCenter = Vec3(candidate.x, candidate.y + (height * 0.5), candidate.z)
            if (!hasClearPath(eyePos, targetCenter)) return false

            // M-7: Sweep standing AABB along the trajectory at 0.5-block intervals so players cannot
            // phase through 1x1 peepholes, slab slits, or stair corners where only a ray fits.
            val sweepSteps = kotlin.math.ceil(travelDist / BLINK_SWEEP_INTERVAL_BLOCKS).toInt().coerceAtLeast(1)
            for (i in 1 until sweepSteps) {
                val t = i.toDouble() / sweepSteps.toDouble()
                val stepBox = aabbAtFeet(feetPos.lerp(candidate, t))
                if (stepBox.minY < minY || stepBox.maxY > maxY) return false
                if (!isWithinWorldBorder(stepBox)) return false
                if (!hasNoCollision(stepBox)) return false
            }
            return true
        }

        val totalSteps = kotlin.math.floor(maxReach / BLINK_STEP_BLOCKS).toInt()
        for (step in totalSteps downTo 1) {
            val dist = step * BLINK_STEP_BLOCKS
            if (dist < BLINK_MIN_TRAVEL_BLOCKS) break
            val rayPoint = eyePos.add(normalizedLook.scale(dist))

            // Primary candidate preserves eye-to-feet offset so looking up NEVER moves feet into a ceiling.
            val eyeAlignedFeet = Vec3(rayPoint.x, rayPoint.y - eyeHeight, rayPoint.z)
            if (isValidFeet(eyeAlignedFeet)) {
                return eyeAlignedFeet
            }

            // When aiming downward toward a floor, also allow landing with feet directly at the open ray point.
            if (normalizedLook.y < -0.15) {
                val floorFeet = Vec3(rayPoint.x, rayPoint.y, rayPoint.z)
                if (isValidFeet(floorFeet)) {
                    return floorFeet
                }
            }
        }
        return null
    }

    fun tryFireMuzzle(
        player: ServerPlayer,
        nowMs: Long = System.currentTimeMillis(),
        cooldownNowMs: Long = prd.minecraft.suit.core.combat.CombatTagTracker.monotonicMillis(),
        activeSlotIndex0: Int? = null
    ): Boolean {
        if (!SuitFlightController.canOperateAsPlayer(player.isSpectator, player.isAlive, player.isDeadOrDying)) {
            return false
        }
        val chest = player.getItemBySlot(EquipmentSlot.CHEST)
        val carrier = SuitFlightController.getCachedWornCarrier(player, chest, nowMs)
        if (carrier == null) {
            SuitTelemetryApi.publishActionBar(
                player,
                HudChannelPriority.CRITICAL_ALERT,
                2_000L,
                Component.literal("[슈트] 활성 외골격 슈트를 착용해야 사격할 수 있습니다.").withStyle(ChatFormatting.RED)
            )
            return false
        }
        val loadout = carrier.loadout
        if (loadout == null) {
            SuitTelemetryApi.publishActionBar(
                player,
                HudChannelPriority.CRITICAL_ALERT,
                2_000L,
                Component.literal("[슈트] 무기고에서 조립된 슈트만 무장을 사용할 수 있습니다.").withStyle(ChatFormatting.YELLOW)
            )
            return false
        }
        if (!SuitFlightController.isActiveAuthorizedWearer(player, carrier.identity.suitUuid)) {
            SuitTelemetryApi.publishActionBar(
                player,
                HudChannelPriority.CRITICAL_ALERT,
                2_000L,
                Component.literal("[슈트] 중복 식별자 슈트는 무장을 발사할 수 없습니다.").withStyle(ChatFormatting.RED)
            )
            return false
        }
        val requiredKey = carrier.cipher.encryptionUuid
        if (requiredKey != null && !CipherKeyAuthorization.hasMatchingKey(player, requiredKey)) {
            SuitTelemetryApi.publishActionBar(
                player,
                HudChannelPriority.CRITICAL_ALERT,
                2_000L,
                Component.literal("[슈트] 암호화 키가 없어 무장이 잠겨 있습니다.").withStyle(ChatFormatting.RED)
            )
            return false
        }
        val warmupRemaining = SuitFlightController.getRemainingEquipWarmupMs(player, cooldownNowMs)
        if (warmupRemaining > 0L) {
            val sec = String.format("%.1f", warmupRemaining / 1000.0)
            SuitTelemetryApi.publishActionBar(
                player,
                HudChannelPriority.CRITICAL_ALERT,
                1_500L,
                Component.literal("[${carrier.identity.displayName}] 기동 워밍업 중... (${sec}초)").withStyle(ChatFormatting.YELLOW)
            )
            return false
        }

        val part = if (activeSlotIndex0 != null) {
            loadout.resolveActiveSlotPart(activeSlotIndex0)?.takeIf { it.slot == SuitPartSlot.MUZZLE }
        } else {
            loadout.installedActiveSlotParts().firstOrNull { it.second.slot == SuitPartSlot.MUZZLE }?.second
                ?: loadout.muzzlePartId?.let { loadout.resolvePart(it) }
        }
        if (part == null) {
            SuitTelemetryApi.publishActionBar(
                player,
                HudChannelPriority.CRITICAL_ALERT,
                2_000L,
                Component.literal("[슈트] 장착된 무장 포구가 없습니다.").withStyle(ChatFormatting.YELLOW)
            )
            return false
        }
        val level = player.level()
        val dimId = level.dimension().identifier().toString()
        val behavior = part.behaviorKey?.uppercase() ?: BEHAVIOR_RAYCAST_RAIL

        if (behavior == SuitUtilityController.BEHAVIOR_UTILITY_MINING_LASER) {
            return handleMiningLaserMuzzle(
                player = player,
                level = level,
                dimId = dimId,
                chest = chest,
                carrier = carrier,
                part = part,
                nowMs = nowMs,
                cooldownNowMs = cooldownNowMs
            )
        }

        if (SuitBehaviorRegistry.isOffensivePart(part)) {
            shooterSafezoneBlockReason(player, dimId)?.let { reason ->
                SuitTelemetryApi.publishActionBar(
                    player,
                    HudChannelPriority.CRITICAL_ALERT,
                    2_000L,
                    Component.literal(reason).withStyle(ChatFormatting.YELLOW)
                )
                return false
            }
        }
        val isBallisticMuzzle = behavior == BEHAVIOR_RAYCAST_RAIL || behavior == BEHAVIOR_RAYCAST_ROTARY
        val ballisticKeys = if (behavior == BEHAVIOR_RAYCAST_RAIL) {
            "exosuit_etc_rail_mk1" to "exosuit_etc_slug"
        } else {
            "exosuit_rotary_mk1" to "exosuit_rotary_cell"
        }
        val requireBelt = if (isBallisticMuzzle) {
            prd.minecraft.suit.config.DynamicParameterRegistry.snapshot()
                .rawValueOrNull("combat.exosuit_require_belt_ammo")
                ?.equals("true", ignoreCase = true) == true
        } else {
            false
        }
        if (isBallisticMuzzle && requireBelt) {
            val wDef = prd.minecraft.suit.combat.CombatRuntime.definitionRegistry.weapon(ballisticKeys.first)
            val port = prd.minecraft.suit.combat.PlayerInventoryAmmoPort(player.inventory)
            val hasAmmo = wDef?.effectiveCompatibleAmmo()?.any { port.countAvailable(it) > 0 } == true
            if (!hasAmmo) {
                SuitTelemetryApi.publishActionBar(
                    player,
                    HudChannelPriority.CRITICAL_ALERT,
                    1_500L,
                    Component.literal("[${part.displayName}] 링크탄이 부족합니다.").withStyle(ChatFormatting.YELLOW)
                )
                return false
            }
        }
        val eval = evaluateActivation(
            currentState = carrier.runtimeState,
            bakedSpec = carrier.bakedSpec,
            fuelCost = part.weaponFuelCost,
            heatGain = part.weaponHeatGain,
            cooldownMs = part.weaponCooldownMs,
            lastUsedMs = getLastMuzzleFireMs(player.uuid, part.partId),
            nowMs = nowMs,
            cooldownNowMs = cooldownNowMs
        )
        if (!eval.allowed) {
            sendRejection(player, part.displayName, eval.rejectionReason)
            return false
        }

        val range = if (part.weaponRange > 0.0) part.weaponRange else 24.0
        val baseDamage = if (part.weaponDamage > 0.0f) part.weaponDamage else 4.0f
        val eyePos = player.eyePosition
        val look = player.lookAngle

        // ADR-023 §5.2: Unify ballistic Exosuit muzzles (RAYCAST_RAIL, RAYCAST_ROTARY) into :suit-combat.
        // Fire BEFORE mutating carrier fuel/heat/cooldown/recoil so failed shots never consume resources.
        if (isBallisticMuzzle) {
            val fired = prd.minecraft.suit.combat.CombatWorldRuntime.fireExosuitBallisticMuzzle(
                shooter = player,
                level = level,
                partId = part.partId,
                weaponKey = ballisticKeys.first,
                defaultAmmoKey = ballisticKeys.second,
                bakedDamage = baseDamage.toDouble(),
                maxRange = range,
                origin = eyePos,
                aimDir = look,
                nowMs = cooldownNowMs,
                requireBeltAmmo = requireBelt
            )
            if (!fired) {
                val msg = if (requireBelt) "[${part.displayName}] 링크탄이 부족합니다." else "[${part.displayName}] 탄도 정의를 찾을 수 없습니다."
                SuitTelemetryApi.publishActionBar(
                    player,
                    HudChannelPriority.CRITICAL_ALERT,
                    1_500L,
                    Component.literal(msg).withStyle(ChatFormatting.YELLOW)
                )
                return false
            }
            recordMuzzleFireMs(player.uuid, part.partId, cooldownNowMs)
            pruneExpiredCooldowns(cooldownNowMs)
            if (SuitBehaviorRegistry.isOffensivePart(part)) {
                SuitFlightController.recordCombatActivity(player.uuid, cooldownNowMs)
            }
            SuitCarrierCodec.updateRuntimeState(chest, eval.nextState)
            SuitFlightController.notifyCarrierRuntimeUpdated(player, chest, eval.nextState)
            val baseRecoil = if (behavior == BEHAVIOR_RAYCAST_RAIL) 0.45 else 0.14
            val recoilMag = SuitDefenseMitigation.computeRecoilVelocityScale(baseRecoil, loadout)
            if (recoilMag > 0.01) {
                player.deltaMovement = player.deltaMovement.add(look.scale(-recoilMag))
                player.needsSync = true
                player.syncVelocity = true
            }
            SuitTelemetryApi.publishActionBar(
                player,
                HudChannelPriority.SHIELD_COMBAT,
                1_200L,
                Component.literal(
                    "[${part.displayName}] 발사! 연료 ${eval.nextState.fuel}/${carrier.bakedSpec.maxFuel} | 발열 ${eval.nextState.heat.toInt()}°C"
                ).withStyle(ChatFormatting.GOLD)
            )
            return true
        }

        recordMuzzleFireMs(player.uuid, part.partId, cooldownNowMs)
        pruneExpiredCooldowns(cooldownNowMs)
        if (SuitBehaviorRegistry.isOffensivePart(part)) {
            SuitFlightController.recordCombatActivity(player.uuid, cooldownNowMs)
        }
        SuitCarrierCodec.updateRuntimeState(chest, eval.nextState)
        SuitFlightController.notifyCarrierRuntimeUpdated(player, chest, eval.nextState)

        val ray = traceRay(level, player, eyePos, look, range)
        spawnBeamParticles(level, eyePos, ray.hitPos, behavior)

        val target = ray.hitEntity
        if (target != null) {
            if (!isProtectedInSafezone(level, dimId, player, target, baseDamage.toDouble())) {
                val targetLoadout = (target as? ServerPlayer)
                    ?.let { SuitDefenseMitigation.resolveAuthorizedLoadout(it) }
                when (behavior) {
                    BEHAVIOR_ACOUSTIC_PULSE -> {
                        // Acoustic cavitation explicitly bypasses spaced/ballistic armor mitigation (v1.1 design),
                        // attributed to shooter via indirectMagic so pvp=false / friendlyFire=false / kill credit work (H-10).
                        val dmg = SuitDefenseMitigation.applyBallisticMitigation(baseDamage, targetLoadout, bypassArmor = true)
                        if (target.hurtServer(level, level.damageSources().indirectMagic(player, player), dmg)) {
                            target.addEffect(MobEffectInstance(MobEffects.SLOWNESS, 30, 1))
                        }
                    }
                    BEHAVIOR_NANO_CORROSIVE_BEAM -> {
                        val prev = nanoBeamRamp[player.uuid]
                        val nextStacks = if (prev != null && prev.targetUuid == target.uuid && (cooldownNowMs - prev.lastHitMs) in 0L..3_000L) {
                            (prev.stacks + 1).coerceAtMost(3)
                        } else {
                            1
                        }
                        nanoBeamRamp[player.uuid] = NanoRampTracker(target.uuid, nextStacks, cooldownNowMs)
                        val mult = when (nextStacks) {
                            1 -> 1.0f
                            2 -> 2.0f
                            else -> 3.5f
                        }
                        val dmg = SuitDefenseMitigation.applyBallisticMitigation(baseDamage * mult, targetLoadout, bypassArmor = false)
                        prd.minecraft.suit.combat.CombatDamageContext.withBallisticDamage(target) {
                            target.hurtServer(level, level.damageSources().playerAttack(player), dmg)
                        }
                    }
                    else -> {
                        val dmg = SuitDefenseMitigation.applyBallisticMitigation(baseDamage, targetLoadout, bypassArmor = false)
                        prd.minecraft.suit.combat.CombatDamageContext.withBallisticDamage(target) {
                            target.hurtServer(level, level.damageSources().playerAttack(player), dmg)
                        }
                    }
                }
            }
        } else if (SuitBehaviorRegistry.isOffensivePart(part)) {
            tryAbsorbShieldBlockHit(level, dimId, player, ray.hitPos, look, baseDamage.toDouble())
        }

        SuitTelemetryApi.publishActionBar(
            player,
            HudChannelPriority.SHIELD_COMBAT,
            1_200L,
            Component.literal(
                "[${part.displayName}] 발사! 연료 ${eval.nextState.fuel}/${carrier.bakedSpec.maxFuel} | 발열 ${eval.nextState.heat.toInt()}°C"
            ).withStyle(ChatFormatting.GOLD)
        )
        return true
    }

    private fun handleMiningLaserMuzzle(
        player: ServerPlayer,
        level: ServerLevel,
        dimId: String,
        chest: net.minecraft.world.item.ItemStack,
        carrier: SuitCarrierData,
        part: SuitPartDefinition,
        nowMs: Long,
        cooldownNowMs: Long
    ): Boolean {
        val range = if (part.weaponRange > 0.0) part.weaponRange else 16.0
        val eyePos = player.eyePosition
        val look = player.lookAngle
        val ray = traceRay(level, player, eyePos, look, range)
        val thermalDmg = if (part.weaponDamage > 0.0f) {
            part.weaponDamage
        } else {
            SuitUtilityController.MINING_LASER_THERMAL_ENTITY_DAMAGE
        }
        val shieldBufferDamage = thermalDmg.toDouble() * SuitUtilityController.MINING_LASER_SHIELD_BONUS_MULTIPLIER

        val target = ray.hitEntity
        if (target != null) {
            // Thermal entity/shield cutting enforces full safezone, IFF, and 10s combat-unequip lock (AUD-09).
            shooterSafezoneBlockReason(player, dimId)?.let { reason ->
                SuitTelemetryApi.publishActionBar(
                    player,
                    HudChannelPriority.CRITICAL_ALERT,
                    2_000L,
                    Component.literal(reason).withStyle(ChatFormatting.YELLOW)
                )
                return false
            }
            val eval = evaluateActivation(
                currentState = carrier.runtimeState,
                bakedSpec = carrier.bakedSpec,
                fuelCost = part.weaponFuelCost,
                heatGain = part.weaponHeatGain,
                cooldownMs = part.weaponCooldownMs,
                lastUsedMs = getLastMuzzleFireMs(player.uuid, part.partId),
                nowMs = nowMs,
                cooldownNowMs = cooldownNowMs
            )
            if (!eval.allowed) {
                sendRejection(player, part.displayName, eval.rejectionReason)
                return false
            }
            recordMuzzleFireMs(player.uuid, part.partId, cooldownNowMs)
            pruneExpiredCooldowns(cooldownNowMs)
            SuitFlightController.recordCombatActivity(player.uuid, cooldownNowMs)
            SuitCarrierCodec.updateRuntimeState(chest, eval.nextState)
            SuitFlightController.notifyCarrierRuntimeUpdated(player, chest, eval.nextState)
            spawnBeamParticles(level, eyePos, ray.hitPos, SuitUtilityController.BEHAVIOR_UTILITY_MINING_LASER)

            if (!isProtectedInSafezone(level, dimId, player, target, shieldBufferDamage)) {
                val targetLoadout = (target as? ServerPlayer)
                    ?.let { SuitDefenseMitigation.resolveAuthorizedLoadout(it) }
                val dmg = SuitDefenseMitigation.applyBallisticMitigation(thermalDmg, targetLoadout, bypassArmor = false)
                prd.minecraft.suit.combat.CombatDamageContext.withBallisticDamage(target) {
                    target.hurtServer(level, level.damageSources().playerAttack(player), dmg)
                }
            }
            SuitTelemetryApi.publishActionBar(
                player,
                HudChannelPriority.SHIELD_COMBAT,
                1_200L,
                Component.literal(
                    "[${part.displayName}] 열절단 조사! 연료 ${eval.nextState.fuel}/${carrier.bakedSpec.maxFuel} | 발열 ${eval.nextState.heat.toInt()}°C"
                ).withStyle(ChatFormatting.GOLD)
            )
            return true
        }

        // Block mining path: clip block target, check Plasma Shield absorption first, then zone/bedrock/container guards.
        val blockEnd = eyePos.add(look.scale(range))
        val blockHit = level.clip(ClipContext(eyePos, blockEnd, ClipContext.Block.OUTLINE, ClipContext.Fluid.NONE, player))
        if (blockHit.type != HitResult.Type.BLOCK) {
            SuitTelemetryApi.publishActionBar(
                player,
                HudChannelPriority.EXOSUIT_TELEMETRY,
                1_200L,
                Component.literal("[${part.displayName}] 사거리 내 채굴 대상이 없습니다.").withStyle(ChatFormatting.GRAY)
            )
            return false
        }
        val blockPos = blockHit.blockPos
        val blockState = level.getBlockState(blockPos)
        val isAdmin = prd.minecraft.suit.zone.world.ZoneEnforcementController.isZoneAdmin(player)
        val breakDecision = prd.minecraft.suit.zone.ZoneRuntime.policyEvaluator.evaluateBlockBreak(
            actorUuid = player.uuid,
            dimensionId = dimId,
            bx = blockPos.x,
            by = blockPos.y,
            bz = blockPos.z,
            isAdminBypass = isAdmin,
            isBreachableBlock = prd.minecraft.suit.zone.world.ZoneEnforcementController.isBreachableBlock(blockState),
            actorX = player.x,
            actorY = player.y,
            actorZ = player.z
        )
        // If hitting an active hostile Plasma Shield boundary, apply thermal buffer damage & 10s combat lock.
        if (!breakDecision.allowed && breakDecision.reason == "shield_absorbed") {
            shooterSafezoneBlockReason(player, dimId)?.let { reason ->
                SuitTelemetryApi.publishActionBar(
                    player,
                    HudChannelPriority.CRITICAL_ALERT,
                    2_000L,
                    Component.literal(reason).withStyle(ChatFormatting.YELLOW)
                )
                return false
            }
            val eval = evaluateActivation(
                currentState = carrier.runtimeState,
                bakedSpec = carrier.bakedSpec,
                fuelCost = part.weaponFuelCost,
                heatGain = part.weaponHeatGain,
                cooldownMs = part.weaponCooldownMs,
                lastUsedMs = getLastMuzzleFireMs(player.uuid, part.partId),
                nowMs = nowMs,
                cooldownNowMs = cooldownNowMs
            )
            if (!eval.allowed) {
                sendRejection(player, part.displayName, eval.rejectionReason)
                return false
            }
            recordMuzzleFireMs(player.uuid, part.partId, cooldownNowMs)
            pruneExpiredCooldowns(cooldownNowMs)
            SuitFlightController.recordCombatActivity(player.uuid, cooldownNowMs)
            SuitCarrierCodec.updateRuntimeState(chest, eval.nextState)
            SuitFlightController.notifyCarrierRuntimeUpdated(player, chest, eval.nextState)
            spawnBeamParticles(level, eyePos, blockHit.location, SuitUtilityController.BEHAVIOR_UTILITY_MINING_LASER)
            tryAbsorbShieldBlockHit(level, dimId, player, blockHit.location, look, shieldBufferDamage)
            return true
        }

        val blockEntity = level.getBlockEntity(blockPos)
        val isContainer = blockEntity is net.minecraft.world.Container || blockEntity is net.minecraft.world.MenuProvider
        val destroySpeed = blockState.getDestroySpeed(level, blockPos)
        val fabricBreakAllowed = if (breakDecision.allowed) {
            net.fabricmc.fabric.api.event.player.PlayerBlockBreakEvents.BEFORE.invoker()
                .beforeBlockBreak(level, player, blockPos, blockState, blockEntity)
        } else {
            false
        }
        val blockBreakable = !blockState.isAir &&
            destroySpeed in 0.0f..SuitUtilityController.MINING_LASER_MAX_HARDNESS &&
            !isContainer &&
            level.worldBorder.isWithinBounds(blockPos) &&
            !player.blockActionRestricted(level, blockPos, player.gameMode.gameModeForPlayer) &&
            !isMiningLaserDeniedBlock(blockState)
        val dist = eyePos.distanceTo(blockHit.location)
        val miningResult = SuitUtilityController.executeMiningLaser(
            part = part,
            currentState = carrier.runtimeState,
            bakedSpec = carrier.bakedSpec,
            targetDistance = dist,
            canBreakInZone = breakDecision.allowed && fabricBreakAllowed,
            blockBreakable = blockBreakable,
            lastUsedMs = getLastMuzzleFireMs(player.uuid, part.partId),
            nowMs = nowMs,
            cooldownNowMs = cooldownNowMs
        )
        if (!miningResult.allowed) {
            val reasonMsg = when (miningResult.rejectionReason) {
                "ZONE_BREAK_DENIED" -> if (!breakDecision.allowed) breakDecision.reason else "블록 파괴 이벤트에 의해 차단되었습니다."
                "BLOCK_UNBREAKABLE" -> if (isContainer) "컨테이너 블록은 채굴 레이저로 파괴할 수 없습니다." else "파괴할 수 없거나 경도가 너무 높은 블록입니다."
                "OUT_OF_RANGE" -> "사거리 밖 대상입니다."
                else -> miningResult.rejectionReason ?: "채굴 불가"
            }
            SuitTelemetryApi.publishActionBar(
                player,
                HudChannelPriority.CRITICAL_ALERT,
                1_800L,
                Component.literal("[${part.displayName}] $reasonMsg").withStyle(ChatFormatting.YELLOW)
            )
            return false
        }
        recordMuzzleFireMs(player.uuid, part.partId, cooldownNowMs)
        pruneExpiredCooldowns(cooldownNowMs)
        SuitCarrierCodec.updateRuntimeState(chest, miningResult.nextState)
        SuitFlightController.notifyCarrierRuntimeUpdated(player, chest, miningResult.nextState)
        spawnBeamParticles(level, eyePos, blockHit.location, SuitUtilityController.BEHAVIOR_UTILITY_MINING_LASER)
        val virtualPickaxe = net.minecraft.world.item.ItemStack(net.minecraft.world.item.Items.NETHERITE_PICKAXE)
        val drops = net.minecraft.world.level.block.Block.getDrops(blockState, level, blockPos, blockEntity, player, virtualPickaxe)
        if (level.destroyBlock(blockPos, false, player)) {
            for (drop in drops) {
                net.minecraft.world.level.block.Block.popResource(level, blockPos, drop)
            }
            blockState.spawnAfterBreak(level, blockPos, virtualPickaxe, true)
            net.fabricmc.fabric.api.event.player.PlayerBlockBreakEvents.AFTER.invoker()
                .afterBlockBreak(level, player, blockPos, blockState, blockEntity)
        }
        return true
    }

    internal fun isMiningLaserDeniedBlock(state: net.minecraft.world.level.block.state.BlockState): Boolean {
        val block = state.block
        return block == net.minecraft.world.level.block.Blocks.DRAGON_EGG ||
            block == net.minecraft.world.level.block.Blocks.SPAWNER ||
            block == net.minecraft.world.level.block.Blocks.PISTON_HEAD ||
            block is net.minecraft.world.level.block.BedBlock ||
            block is net.minecraft.world.level.block.DoorBlock ||
            block is net.minecraft.world.level.block.CampfireBlock
    }

    /**
     * Activates a unified active hotbar slot (`0..7` = hotbar `1..8`, `ADR-022`), dispatching
     * either `MUZZLE` fire or `TACTICAL` activation according to the mounted part's slot type.
     */
    fun tryActivateActiveSlot(
        player: ServerPlayer,
        activeSlotIndex0: Int,
        nowMs: Long = System.currentTimeMillis(),
        cooldownNowMs: Long = prd.minecraft.suit.core.combat.CombatTagTracker.monotonicMillis()
    ): Boolean {
        if (!SuitFlightController.canOperateAsPlayer(player.isSpectator, player.isAlive, player.isDeadOrDying)) {
            return false
        }
        val chest = player.getItemBySlot(EquipmentSlot.CHEST)
        val carrier = SuitFlightController.getCachedWornCarrier(player, chest, nowMs)
        if (carrier == null) {
            SuitTelemetryApi.publishActionBar(
                player,
                HudChannelPriority.CRITICAL_ALERT,
                2_000L,
                Component.literal("[슈트] 활성 외골격 슈트를 착용해야 합니다.").withStyle(ChatFormatting.RED)
            )
            return false
        }
        val loadout = carrier.loadout
        if (loadout == null || activeSlotIndex0 !in 0 until loadout.activeSlotCapacity) {
            SuitTelemetryApi.publishActionBar(
                player,
                HudChannelPriority.CRITICAL_ALERT,
                2_000L,
                Component.literal("[슈트] 유효하지 않은 활성 슬롯입니다: #${activeSlotIndex0 + 1}").withStyle(ChatFormatting.RED)
            )
            return false
        }
        val part = loadout.resolveActiveSlotPart(activeSlotIndex0)
        if (part == null) {
            SuitTelemetryApi.publishActionBar(
                player,
                HudChannelPriority.CRITICAL_ALERT,
                1_500L,
                Component.literal("[슈트] 슬롯 #${activeSlotIndex0 + 1}에 장착된 부품이 없습니다.").withStyle(ChatFormatting.YELLOW)
            )
            return false
        }
        return when (part.slot) {
            SuitPartSlot.MUZZLE -> tryFireMuzzle(player, nowMs = nowMs, cooldownNowMs = cooldownNowMs, activeSlotIndex0 = activeSlotIndex0)
            SuitPartSlot.TACTICAL -> executeTacticalPart(player, chest, carrier, part, nowMs, cooldownNowMs)
            else -> false
        }
    }

    fun tryActivateTactical(
        player: ServerPlayer,
        slotIndex1Based: Int,
        nowMs: Long = System.currentTimeMillis(),
        cooldownNowMs: Long = prd.minecraft.suit.core.combat.CombatTagTracker.monotonicMillis()
    ): Boolean {
        if (!SuitFlightController.canOperateAsPlayer(player.isSpectator, player.isAlive, player.isDeadOrDying)) {
            return false
        }
        val chest = player.getItemBySlot(EquipmentSlot.CHEST)
        val carrier = SuitFlightController.getCachedWornCarrier(player, chest, nowMs)
        if (carrier == null) {
            SuitTelemetryApi.publishActionBar(
                player,
                HudChannelPriority.CRITICAL_ALERT,
                2_000L,
                Component.literal("[슈트] 활성 외골격 슈트를 착용해야 합니다.").withStyle(ChatFormatting.RED)
            )
            return false
        }
        val loadout = carrier.loadout
        if (loadout == null || slotIndex1Based !in 1..SuitSlotLimits.MAX_ACTIVE_SLOTS) {
            SuitTelemetryApi.publishActionBar(
                player,
                HudChannelPriority.CRITICAL_ALERT,
                2_000L,
                Component.literal("[슈트] 유효하지 않은 전술 슬롯입니다: #$slotIndex1Based").withStyle(ChatFormatting.RED)
            )
            return false
        }
        val tacticals = loadout.installedActiveSlotParts().filter { it.second.slot == SuitPartSlot.TACTICAL }
        val part = tacticals.getOrNull(slotIndex1Based - 1)?.second
            ?: loadout.tacticalPartIds.getOrNull(slotIndex1Based - 1)?.let { loadout.resolvePart(it) }
        if (part == null) {
            SuitTelemetryApi.publishActionBar(
                player,
                HudChannelPriority.CRITICAL_ALERT,
                1_500L,
                Component.literal("[슈트] 전술 슬롯 #${slotIndex1Based}에 장착된 모듈이 없습니다.").withStyle(ChatFormatting.YELLOW)
            )
            return false
        }
        return executeTacticalPart(player, chest, carrier, part, nowMs, cooldownNowMs)
    }

    private fun executeTacticalPart(
        player: ServerPlayer,
        chest: net.minecraft.world.item.ItemStack,
        carrier: SuitCarrierData,
        part: SuitPartDefinition,
        nowMs: Long,
        cooldownNowMs: Long
    ): Boolean {
        val partId = part.partId
        if (!SuitFlightController.isActiveAuthorizedWearer(player, carrier.identity.suitUuid)) {
            SuitTelemetryApi.publishActionBar(
                player,
                HudChannelPriority.CRITICAL_ALERT,
                2_000L,
                Component.literal("[슈트] 중복 식별자 슈트는 전술 모듈을 발동할 수 없습니다.").withStyle(ChatFormatting.RED)
            )
            return false
        }
        val requiredKey = carrier.cipher.encryptionUuid
        if (requiredKey != null && !CipherKeyAuthorization.hasMatchingKey(player, requiredKey)) {
            SuitTelemetryApi.publishActionBar(
                player,
                HudChannelPriority.CRITICAL_ALERT,
                2_000L,
                Component.literal("[슈트] 암호화 키가 없어 전술 모듈이 잠겨 있습니다.").withStyle(ChatFormatting.RED)
            )
            return false
        }
        val warmupRemaining = SuitFlightController.getRemainingEquipWarmupMs(player, cooldownNowMs)
        if (warmupRemaining > 0L) {
            val sec = String.format("%.1f", warmupRemaining / 1000.0)
            SuitTelemetryApi.publishActionBar(
                player,
                HudChannelPriority.CRITICAL_ALERT,
                1_500L,
                Component.literal("[${carrier.identity.displayName}] 기동 워밍업 중... (${sec}초)").withStyle(ChatFormatting.YELLOW)
            )
            return false
        }

        val level = player.level()
        val dimId = level.dimension().identifier().toString()
        if (SuitBehaviorRegistry.isOffensivePart(part)) {
            shooterSafezoneBlockReason(player, dimId)?.let { reason ->
                SuitTelemetryApi.publishActionBar(
                    player,
                    HudChannelPriority.CRITICAL_ALERT,
                    2_000L,
                    Component.literal(reason).withStyle(ChatFormatting.YELLOW)
                )
                return false
            }
        }

        val behaviorKey = part.behaviorKey?.uppercase()

        // C-9 / M-7: pre-validate PHASE_BLINK safe landing destination BEFORE spending fuel, heat, or cooldown.
        var resolvedBlinkDest: Vec3? = null
        if (behaviorKey == BEHAVIOR_PHASE_BLINK) {
            if (player.isPassenger || player.isSleeping) {
                SuitTelemetryApi.publishActionBar(
                    player,
                    HudChannelPriority.CRITICAL_ALERT,
                    1_500L,
                    Component.literal("[${part.displayName}] 탑승 또는 수면 중에는 점멸할 수 없습니다.").withStyle(ChatFormatting.YELLOW)
                )
                return false
            }
            val eye = player.eyePosition
            val feet = player.position()
            val look = player.lookAngle
            val maxDist = if (part.weaponRange > 0.0) part.weaponRange else 12.0
            val end = eye.add(look.scale(maxDist))
            val clip = level.clip(ClipContext(eye, end, ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, player))
            val rayHitDistance = if (clip.type == HitResult.Type.MISS) maxDist else clip.location.distanceTo(eye)
            // Always validate with STANDING dimensions and dimension logicalHeight (blocks Nether roof > 128).
            val dims = player.getDimensions(Pose.STANDING)
            val logicalMaxY = minOf(
                level.maxY.toDouble(),
                (level.minY + level.dimensionType().logicalHeight()).toDouble()
            )
            resolvedBlinkDest = resolveSafeBlinkDestination(
                eyePos = eye,
                feetPos = feet,
                lookDir = look,
                maxDist = maxDist,
                rayHitDistance = rayHitDistance,
                minY = level.minY.toDouble(),
                maxY = logicalMaxY,
                bboxWidth = dims.width.toDouble(),
                bboxHeight = dims.height.toDouble(),
                isWithinWorldBorder = { box -> level.worldBorder.isWithinBounds(box) },
                hasNoCollision = { box -> level.noCollision(player, box) },
                hasClearPath = { fromEye, toCenter ->
                    val pathClip = level.clip(ClipContext(fromEye, toCenter, ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, player))
                    pathClip.type == HitResult.Type.MISS
                }
            )
            if (resolvedBlinkDest == null) {
                SuitTelemetryApi.publishActionBar(
                    player,
                    HudChannelPriority.CRITICAL_ALERT,
                    1_500L,
                    Component.literal("[${part.displayName}] 점멸 가능한 안전 공간이 없습니다. (자원 미소비)").withStyle(ChatFormatting.YELLOW)
                )
                return false
            }
            val blinkZoneCheck = prd.minecraft.suit.zone.ZoneRuntime.policyEvaluator.isZoneProtectedAgainstTeleport(
                playerUuid = player.uuid,
                dimensionId = dimId,
                toX = resolvedBlinkDest.x,
                toY = resolvedBlinkDest.y,
                toZ = resolvedBlinkDest.z,
                isPvpCombatTagged = SuitFlightController.isPvpCombatTagged(player.uuid, cooldownNowMs),
                isAdminBypass = prd.minecraft.suit.zone.world.ZoneEnforcementController.isZoneAdmin(player)
            )
            if (!blinkZoneCheck.allowed) {
                SuitTelemetryApi.publishActionBar(
                    player,
                    HudChannelPriority.CRITICAL_ALERT,
                    2_000L,
                    Component.literal("[보안 구역] ${blinkZoneCheck.reason} (자원 미소비)").withStyle(ChatFormatting.YELLOW)
                )
                return false
            }
        }

        // #12: Pre-validate utility preconditions (zone/target) BEFORE spending fuel, heat, or cooldown.
        var preValidatedRepairTarget: ServerPlayer? = null
        var preValidatedDamagedItem: net.minecraft.world.item.ItemStack? = null
        when (behaviorKey) {
            SuitUtilityController.BEHAVIOR_UTILITY_PRECISION_HOVER -> {
                val isAdmin = prd.minecraft.suit.zone.world.ZoneEnforcementController.isZoneAdmin(player)
                val primaryZone = prd.minecraft.suit.zone.ZoneRuntime.policyEvaluator.primaryZoneAt(dimId, player.x, player.y, player.z)
                val suitPolicy = prd.minecraft.suit.zone.ZoneRuntime.policyEvaluator.evaluateSuitPolicyForZone(
                    player.uuid, primaryZone, prd.minecraft.suit.zone.ZoneRuntime.snapshotCache.snapshot(), isAdmin
                )
                if (!suitPolicy.flightAllowed) {
                    SuitTelemetryApi.publishActionBar(
                        player,
                        HudChannelPriority.CRITICAL_ALERT,
                        1_500L,
                        Component.literal("[${part.displayName}] 비행 제한 구역에서는 정밀 호버를 사용할 수 없습니다.").withStyle(ChatFormatting.YELLOW)
                    )
                    return false
                }
            }
            SuitUtilityController.BEHAVIOR_UTILITY_REPAIR_BEAM -> {
                val range = if (part.weaponRange > 0.0) part.weaponRange else 10.0
                val look = player.lookAngle
                val end = player.eyePosition.add(look.scale(range))
                val box = player.boundingBox.expandTowards(look.scale(range)).inflate(1.0)
                val friendCandidates = level.getEntitiesOfClass(ServerPlayer::class.java, box) { other ->
                    other !== player && other.isAlive && !other.isSpectator
                }.sortedBy { player.eyePosition.distanceToSqr(it.boundingBox.center) }
                val nowInstant = java.time.Instant.now()
                val lookedAlly = friendCandidates.firstOrNull { other ->
                    val hitOpt = other.boundingBox.inflate(0.4).clip(player.eyePosition, end)
                    if (!hitOpt.isPresent) {
                        false
                    } else {
                        hasRepairBeamLineOfSight(
                            eyePos = player.eyePosition,
                            targetCenter = other.boundingBox.center,
                            targetEye = other.eyePosition
                        ) { from, to ->
                            level.clip(ClipContext(from, to, ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, player))
                                .type == HitResult.Type.MISS
                        } &&
                            prd.minecraft.suit.social.SocialRuntime.iffResolver
                                .resolve(player.uuid, other.uuid, prd.minecraft.suit.social.IffContext.COMBAT_DAMAGE, nowInstant)
                                .friendlyFireBlocked
                    }
                }
                val repairTarget = lookedAlly ?: player
                val targetDist = player.eyePosition.distanceTo(repairTarget.boundingBox.center)
                if (!targetDist.isFinite() || targetDist > range) {
                    SuitTelemetryApi.publishActionBar(
                        player,
                        HudChannelPriority.EXOSUIT_TELEMETRY,
                        1_500L,
                        Component.literal("[${part.displayName}] 사거리 내 수리 대상이 없습니다.").withStyle(ChatFormatting.GRAY)
                    )
                    return false
                }
                val armorSlots = listOf(EquipmentSlot.HEAD, EquipmentSlot.CHEST, EquipmentSlot.LEGS, EquipmentSlot.FEET)
                val damagedItem = armorSlots.map { repairTarget.getItemBySlot(it) }.firstOrNull { !it.isEmpty && it.isDamaged }
                if (damagedItem == null) {
                    SuitTelemetryApi.publishActionBar(
                        player,
                        HudChannelPriority.EXOSUIT_TELEMETRY,
                        1_500L,
                        Component.literal("[${part.displayName}] 수리할 손상 방어구가 없습니다.").withStyle(ChatFormatting.GRAY)
                    )
                    return false
                }
                preValidatedRepairTarget = repairTarget
                preValidatedDamagedItem = damagedItem
            }
        }

        val eval = evaluateActivation(
            currentState = carrier.runtimeState,
            bakedSpec = carrier.bakedSpec,
            fuelCost = part.weaponFuelCost,
            heatGain = part.weaponHeatGain,
            cooldownMs = part.weaponCooldownMs,
            lastUsedMs = getLastTacticalUseMs(player.uuid, partId),
            nowMs = nowMs,
            cooldownNowMs = cooldownNowMs
        )
        if (!eval.allowed) {
            sendRejection(player, part.displayName, eval.rejectionReason)
            return false
        }

        playerCooldowns.computeIfAbsent(player.uuid) { PlayerWeaponCooldowns() }.lastTacticalUseMs[partId] = cooldownNowMs
        pruneExpiredCooldowns(cooldownNowMs)
        if (SuitBehaviorRegistry.isOffensivePart(part)) {
            SuitFlightController.recordCombatActivity(player.uuid, cooldownNowMs)
        }
        SuitCarrierCodec.updateRuntimeState(chest, eval.nextState)
        SuitFlightController.notifyCarrierRuntimeUpdated(player, chest, eval.nextState)

        when (behaviorKey) {
            BEHAVIOR_CORROSIVE_AOE -> {
                val range = if (part.weaponRange > 0.0) part.weaponRange else 36.0
                val radius = if (part.effectRadius > 0.0) part.effectRadius else 5.0
                val dmg = if (part.weaponDamage > 0.0f) part.weaponDamage else 4.0f
                val look = player.lookAngle
                val ray = traceRay(level, player, player.eyePosition, look, range)
                // Back off slightly from impact face so wall-hit ray starts outside solid block collider (H-10).
                val center = ray.hitPos.subtract(look.scale(0.15))
                val box = AABB(
                    center.x - radius, center.y - radius, center.z - radius,
                    center.x + radius, center.y + radius, center.z + radius
                )
                val nowInstant = java.time.Instant.now()
                val candidates = level.getEntitiesOfClass(LivingEntity::class.java, box) { entity ->
                    entity !== player && entity.isAlive && entity.isPickable && !entity.isInvulnerable && entity !is ArmorStand
                }
                var affectedCount = 0
                var blockedByZone = false
                val hitShieldRoots = HashSet<UUID>()
                for (target in candidates) {
                    // Audit H-07: Enforce spherical radius and solid-wall LOS BEFORE IFF / safezone / draining shields!
                    val targetCenter = target.boundingBox.center
                    val unobstructed = isWithinUnobstructedAoe(center, targetCenter, radius) { from, to ->
                        level.clip(ClipContext(from, to, ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, player))
                            .type == HitResult.Type.MISS
                    }
                    if (!unobstructed) continue
                    if (!canShooterHarm(player, target, nowInstant)) continue
                    if (isProtectedInSafezone(level, dimId, player, target, dmg.toDouble(), dedupShieldRootIds = hitShieldRoots)) {
                        blockedByZone = true
                        continue
                    }
                    if (target.hurtServer(level, level.damageSources().indirectMagic(player, player), dmg)) {
                        target.addEffect(MobEffectInstance(MobEffects.GLOWING, 120, 0))
                        target.addEffect(MobEffectInstance(MobEffects.WEAKNESS, 120, 0))
                        affectedCount++
                    }
                }
                if (!blockedByZone && affectedCount == 0) {
                    tryAbsorbShieldBlockHit(level, dimId, player, ray.hitPos, look, dmg.toDouble())
                }
                level.sendParticles(ParticleTypes.FLAME, center.x, center.y, center.z, 24, 2.0, 1.0, 2.0, 0.02)
                SuitTelemetryApi.publishActionBar(
                    player,
                    HudChannelPriority.SHIELD_COMBAT,
                    1_500L,
                    Component.literal("[${part.displayName}] 표식 적용 (${affectedCount}기)").withStyle(ChatFormatting.RED)
                )
            }

            BEHAVIOR_PHASE_BLINK -> {
                val dest = resolvedBlinkDest ?: return false
                level.sendParticles(ParticleTypes.PORTAL, player.x, player.y + 1.0, player.z, 20, 0.4, 0.8, 0.4, 0.1)
                player.teleportTo(dest.x, dest.y, dest.z)
                player.resetFallDistance()
                level.sendParticles(ParticleTypes.PORTAL, dest.x, dest.y + 1.0, dest.z, 20, 0.4, 0.8, 0.4, 0.1)
                SuitTelemetryApi.publishActionBar(
                    player,
                    HudChannelPriority.EXOSUIT_TELEMETRY,
                    1_500L,
                    Component.literal("[${part.displayName}] 점멸 완료").withStyle(ChatFormatting.LIGHT_PURPLE)
                )
            }

            BEHAVIOR_NANO_COATING -> {
                val duration = if (part.effectDurationTicks > 0) part.effectDurationTicks else 200
                val amplifier = part.effectAmplifier
                player.addEffect(MobEffectInstance(MobEffects.ABSORPTION, duration, amplifier))
                level.sendParticles(ParticleTypes.END_ROD, player.x, player.y + 1.0, player.z, 16, 0.5, 0.8, 0.5, 0.05)
                SuitTelemetryApi.publishActionBar(
                    player,
                    HudChannelPriority.SHIELD_COMBAT,
                    1_500L,
                    Component.literal("[${part.displayName}] 보호막 전개").withStyle(ChatFormatting.AQUA)
                )
            }

            BEHAVIOR_THERMAL_FEEDBACK -> {
                val range = if (part.weaponRange > 0.0) part.weaponRange else 32.0
                val baseDmg = if (part.weaponDamage > 0.0f) part.weaponDamage else 5.0f
                val look = player.lookAngle
                val ray = traceRay(level, player, player.eyePosition, look, range)
                val target = ray.hitEntity
                if (target != null && !isProtectedInSafezone(level, dimId, player, target, baseDmg.toDouble())) {
                    var feedbackDamage = baseDmg
                    var cooledTargetPair: Pair<net.minecraft.world.item.ItemStack, SuitFlightState>? = null
                    if (target is ServerPlayer) {
                        val targetChest = target.getItemBySlot(EquipmentSlot.CHEST)
                        val targetCarrier = SuitFlightController.getCachedWornCarrier(target, targetChest, nowMs)
                        if (targetCarrier != null) {
                            val targetState = ImpulseThrusterPhysics.advanceState(
                                targetCarrier.runtimeState, nowMs, targetCarrier.bakedSpec
                            )
                            val drainedHeat = targetState.heat
                            val cooledTargetState = targetState.copy(heat = 0.0, overheated = false, lastUpdatedMs = nowMs)
                            cooledTargetPair = targetChest to cooledTargetState
                            feedbackDamage = (drainedHeat * 0.16).toFloat().coerceIn(4.0f, 16.0f)
                        }
                    }
                    if (target.hurtServer(level, level.damageSources().indirectMagic(player, player), feedbackDamage)) {
                        if (target is ServerPlayer && target.isAlive && cooledTargetPair != null) {
                            if (SuitCarrierCodec.updateRuntimeState(cooledTargetPair.first, cooledTargetPair.second)) {
                                SuitFlightController.notifyCarrierRuntimeUpdated(target, cooledTargetPair.first, cooledTargetPair.second)
                            }
                        }
                        level.sendParticles(ParticleTypes.CRIT, target.x, target.y + 1.0, target.z, 18, 0.5, 0.8, 0.5, 0.1)
                        SuitTelemetryApi.publishActionBar(
                            player,
                            HudChannelPriority.SHIELD_COMBAT,
                            1_500L,
                            Component.literal("[${part.displayName}] 적중! 고정 피해 ${String.format("%.1f", feedbackDamage)}")
                                .withStyle(ChatFormatting.GOLD)
                        )
                    } else {
                        SuitTelemetryApi.publishActionBar(
                            player,
                            HudChannelPriority.EXOSUIT_TELEMETRY,
                            1_200L,
                            Component.literal("[${part.displayName}] 대상에게 피해를 줄 수 없습니다.").withStyle(ChatFormatting.GRAY)
                        )
                    }
                } else {
                    SuitTelemetryApi.publishActionBar(
                        player,
                        HudChannelPriority.EXOSUIT_TELEMETRY,
                        1_200L,
                        Component.literal("[${part.displayName}] 사거리 내 대상이 없습니다.").withStyle(ChatFormatting.GRAY)
                    )
                }
            }

            SuitUtilityController.BEHAVIOR_UTILITY_ORE_SCANNER -> {
                val radius = part.effectRadius.toInt().coerceIn(1, 16)
                val ox = player.blockX
                val oy = player.blockY
                val oz = player.blockZ
                val samples = scanOreSamplesInLoadedSections(level, ox, oy, oz, radius)
                val (countsByOre, nearestOre) = SuitUtilityController.summarizeOreScan(
                    originX = ox,
                    originY = oy,
                    originZ = oz,
                    radius = part.effectRadius,
                    candidates = samples
                )
                val summary = if (countsByOre.isEmpty()) {
                    "반경 ${radius}m 내 광맥 없음"
                } else {
                    val top = countsByOre.entries.sortedByDescending { it.value }.take(3)
                        .joinToString(", ") { "${it.key.substringAfter(':')}:${it.value}" }
                    val nearest = nearestOre?.let { " | 최근접 (${it.x},${it.y},${it.z})" } ?: ""
                    "$top$nearest"
                }
                SuitTelemetryApi.publishActionBar(
                    player,
                    HudChannelPriority.EXOSUIT_TELEMETRY,
                    2_500L,
                    Component.literal("[${part.displayName}] $summary").withStyle(ChatFormatting.AQUA)
                )
            }

            SuitUtilityController.BEHAVIOR_UTILITY_PRECISION_HOVER -> {
                val ticks = part.effectDurationTicks.coerceAtLeast(40)
                player.addEffect(MobEffectInstance(MobEffects.SLOW_FALLING, ticks, 0))
                val vel = player.deltaMovement
                player.setDeltaMovement(vel.x * 0.5, 0.0, vel.z * 0.5)
                player.needsSync = true
                player.syncVelocity = true
                SuitTelemetryApi.publishActionBar(
                    player,
                    HudChannelPriority.EXOSUIT_TELEMETRY,
                    1_500L,
                    Component.literal("[${part.displayName}] 정밀 자세 유지 활성화 (${ticks / 20}초)").withStyle(ChatFormatting.AQUA)
                )
            }

            SuitUtilityController.BEHAVIOR_UTILITY_REPAIR_BEAM -> {
                val repairTarget = preValidatedRepairTarget ?: player
                val damagedItem = preValidatedDamagedItem ?: return false
                val restored = SuitUtilityController.computeRepairAmount(part, damagedItem.damageValue)
                if (restored > 0) {
                    damagedItem.damageValue = (damagedItem.damageValue - restored).coerceAtLeast(0)
                    level.sendParticles(ParticleTypes.HAPPY_VILLAGER, repairTarget.x, repairTarget.y + 1.0, repairTarget.z, 10, 0.4, 0.6, 0.4, 0.05)
                    prd.minecraft.suit.core.gui.SuitTelemetryApi.publishActionBar(
                        player,
                        prd.minecraft.suit.core.gui.SuitTelemetryApi.HudChannelPriority.EXOSUIT_TELEMETRY,
                        2_000L,
                        Component.literal("[${part.displayName}] ${repairTarget.name.string} 방어구 내구도 +${restored} 복구")
                            .withStyle(ChatFormatting.GREEN)
                    )
                    if (repairTarget !== player) {
                        val secPort = SuitCoreRuntime.capabilities.getCapability<prd.minecraft.suit.core.persistence.PlanetarySecurityPolicyPort>()
                        val crimePort = SuitCoreRuntime.capabilities.getCapability<prd.minecraft.suit.core.persistence.SecurityCrimeReportPort>()
                        if (secPort != null && crimePort != null && secPort.isOrbitalSecurityActive()) {
                            val primaryZone = prd.minecraft.suit.zone.ZoneRuntime.policyEvaluator.primaryZoneAt(
                                dimId, player.x, player.y, player.z
                            )
                            val isMothershipInterior = primaryZone?.zoneType == prd.minecraft.suit.zone.ZoneType.MOTHERSHIP
                            val sec = secPort.resolveSecurityAt(dimId, player.x, player.y, player.z, isMothershipInterior = isMothershipInterior)
                            val targetStanding = secPort.playerStanding(repairTarget.uuid)
                            if (!sec.isMothershipInterior &&
                                !sec.isOrbitalSpace &&
                                (sec.tier == prd.minecraft.suit.core.persistence.SecurityTier.HIGH_SEC ||
                                    sec.tier == prd.minecraft.suit.core.persistence.SecurityTier.LOW_SEC) &&
                                (targetStanding.isCriminalFlagged || targetStanding.isOutlaw || targetStanding.isMothershipHostile)
                            ) {
                                crimePort.recordAccompliceSupportAsync(player.uuid, repairTarget.uuid, dimId, sec.effectiveSecurityMilli)
                            }
                        }
                    }
                }
            }

            else -> {
                SuitTelemetryApi.publishActionBar(
                    player,
                    HudChannelPriority.EXOSUIT_TELEMETRY,
                    1_500L,
                    Component.literal("[${part.displayName}] 활성화됨").withStyle(ChatFormatting.LIGHT_PURPLE)
                )
            }
        }
        return true
    }

    /**
     * Clears transient combo ramp state on disconnect while preserving active weapon/tactical
     * cooldown timestamps (`H-10`) so relogging cannot reset 6-12s tactical cooldowns.
     */
    fun clearPlayerState(
        playerUuid: UUID,
        nowMs: Long = prd.minecraft.suit.core.combat.CombatTagTracker.monotonicMillis()
    ) {
        nanoBeamRamp.remove(playerUuid)
        pruneExpiredCooldowns(nowMs)
    }

    internal fun recordCooldownForTest(playerUuid: UUID, partId: String?, nowMs: Long) {
        val state = playerCooldowns.computeIfAbsent(playerUuid) { PlayerWeaponCooldowns() }
        if (partId == null) {
            state.lastMuzzleFireMs = nowMs
        } else {
            state.lastTacticalUseMs[partId] = nowMs
        }
    }

    internal fun recordMuzzleFireMs(playerUuid: UUID, partId: String, nowMs: Long) {
        val state = playerCooldowns.computeIfAbsent(playerUuid) { PlayerWeaponCooldowns() }
        state.lastMuzzleFireMs = nowMs
        state.lastMuzzleFireByPartId[partId] = nowMs
    }

    internal fun getLastTacticalUseMs(playerUuid: UUID, partId: String): Long? =
        playerCooldowns[playerUuid]?.lastTacticalUseMs?.get(partId)

    internal fun getLastMuzzleFireMs(playerUuid: UUID, partId: String? = null): Long? {
        val state = playerCooldowns[playerUuid] ?: return null
        if (partId != null) {
            return state.lastMuzzleFireByPartId[partId]
        }
        return state.lastMuzzleFireMs.takeIf { it != Long.MIN_VALUE }
    }

    private fun pruneExpiredCooldowns(nowMs: Long) {
        if (playerCooldowns.size <= 256) return
        val monoNs = System.nanoTime()
        val prevNs = lastPruneMonoNs.get()
        if (monoNs - prevNs < PRUNE_INTERVAL_NS || !lastPruneMonoNs.compareAndSet(prevNs, monoNs)) return
        val iter = playerCooldowns.entries.iterator()
        while (iter.hasNext()) {
            val state = iter.next().value
            state.lastTacticalUseMs.entries.removeIf { (_, ts) -> (nowMs - ts) > COOLDOWN_TTL_MS }
            state.lastMuzzleFireByPartId.entries.removeIf { (_, ts) -> (nowMs - ts) > COOLDOWN_TTL_MS }
            val muzzleExpired = state.lastMuzzleFireMs == Long.MIN_VALUE || (nowMs - state.lastMuzzleFireMs) > COOLDOWN_TTL_MS
            if (muzzleExpired && state.lastMuzzleFireByPartId.isEmpty() && state.lastTacticalUseMs.isEmpty()) {
                iter.remove()
            }
        }
    }

    fun clearAllState() {
        playerCooldowns.clear()
        nanoBeamRamp.clear()
        lastPruneMonoNs.set(0L)
    }

    private data class RayHit(val hitPos: Vec3, val hitEntity: LivingEntity?)

    private fun traceRay(
        level: ServerLevel,
        shooter: ServerPlayer,
        start: Vec3,
        direction: Vec3,
        maxDistance: Double
    ): RayHit {
        val end = start.add(direction.scale(maxDistance))
        val blockHit = level.clip(ClipContext(start, end, ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, shooter))
        var bestPos = if (blockHit.type == HitResult.Type.MISS) end else blockHit.location
        var bestDistSq = start.distanceToSqr(bestPos)
        var bestEntity: LivingEntity? = null

        val searchBox = shooter.boundingBox.expandTowards(direction.scale(maxDistance)).inflate(1.5)
        // OPT-03: Broadphase with cheap primitive checks; defer Social IFF resolution strictly to ray-intersecting closer hits.
        val candidates = level.getEntitiesOfClass(LivingEntity::class.java, searchBox) { entity ->
            entity !== shooter && entity.isAlive && entity.isPickable && !entity.isInvulnerable && entity !is ArmorStand
        }
        if (candidates.isEmpty()) {
            return RayHit(bestPos, null)
        }
        val nowInstant = java.time.Instant.now()
        for (candidate in candidates) {
            val hitOpt = candidate.boundingBox.inflate(0.3).clip(start, bestPos)
            if (hitOpt.isPresent) {
                val hit = hitOpt.get()
                val distSq = start.distanceToSqr(hit)
                if (distSq < bestDistSq && canShooterHarm(shooter, candidate, nowInstant)) {
                    bestDistSq = distSq
                    bestPos = hit
                    bestEntity = candidate
                }
            }
        }
        return RayHit(bestPos, bestEntity)
    }

    private fun spawnBeamParticles(level: ServerLevel, start: Vec3, end: Vec3, behaviorKey: String) {
        val particle = when (behaviorKey) {
            BEHAVIOR_RAYCAST_RAIL -> ParticleTypes.ELECTRIC_SPARK
            BEHAVIOR_ACOUSTIC_PULSE -> ParticleTypes.SONIC_BOOM
            BEHAVIOR_NANO_CORROSIVE_BEAM -> ParticleTypes.END_ROD
            else -> ParticleTypes.CRIT
        }
        val dist = start.distanceTo(end)
        val steps = (dist / 4.0).toInt().coerceIn(2, 8)
        val mid = start.lerp(end, 0.5)
        val cullRadius = 64.0 + dist * 0.5
        val cullRadiusSq = cullRadius * cullRadius
        val recipients = level.players().filter { it.distanceToSqr(mid) <= cullRadiusSq }
        if (recipients.isEmpty()) return
        for (i in 1..steps) {
            val t = i.toDouble() / steps.toDouble()
            val p = start.lerp(end, t)
            for (viewer in recipients) {
                level.sendParticles(viewer, particle, false, false, p.x, p.y, p.z, 1, 0.0, 0.0, 0.0, 0.0)
            }
        }
    }

    private fun isOreBlock(block: net.minecraft.world.level.block.Block): Boolean {
        val key = net.minecraft.core.registries.BuiltInRegistries.BLOCK.getKey(block)
        return key.path.endsWith("_ore") || key.path == "ancient_debris"
    }

    /**
     * #17: Scans loaded chunks within [radius] by skipping any 16x16x16 [LevelChunkSection] that
     * is air-only or has no ore palette entries via `section.maybeHas(...)`.
     */
    private fun scanOreSamplesInLoadedSections(
        level: ServerLevel,
        ox: Int,
        oy: Int,
        oz: Int,
        radius: Int
    ): List<OreScanSample> {
        val samples = mutableListOf<OreScanSample>()
        val radiusSq = radius * radius
        val minCx = (ox - radius) shr 4
        val maxCx = (ox + radius) shr 4
        val minCz = (oz - radius) shr 4
        val maxCz = (oz + radius) shr 4
        val minY = (oy - radius).coerceAtLeast(level.minY)
        val maxY = (oy + radius).coerceAtMost(level.maxY - 1)
        if (minY > maxY) return samples
        val minSecIdx = level.getSectionIndex(minY)
        val maxSecIdx = level.getSectionIndex(maxY)

        for (cx in minCx..maxCx) {
            val chunkBaseX = cx shl 4
            val xStart = maxOf(chunkBaseX, ox - radius)
            val xEnd = minOf(chunkBaseX + 15, ox + radius)
            for (cz in minCz..maxCz) {
                val chunk = level.getChunk(cx, cz, net.minecraft.world.level.chunk.status.ChunkStatus.FULL, false)
                    ?: continue
                val sections = chunk.sections
                val chunkBaseZ = cz shl 4
                val zStart = maxOf(chunkBaseZ, oz - radius)
                val zEnd = minOf(chunkBaseZ + 15, oz + radius)

                for (secIdx in minSecIdx..maxSecIdx) {
                    if (secIdx !in sections.indices) continue
                    val section = sections[secIdx]
                    if (section.hasOnlyAir() || !section.maybeHas { state -> isOreBlock(state.block) }) {
                        continue
                    }
                    val secBaseY = level.getSectionYFromSectionIndex(secIdx) shl 4
                    val yStart = maxOf(secBaseY, minY)
                    val yEnd = minOf(secBaseY + 15, maxY)
                    for (y in yStart..yEnd) {
                        val dy = y - oy
                        val dySq = dy * dy
                        val localY = y and 15
                        for (x in xStart..xEnd) {
                            val dx = x - ox
                            val dxSq = dx * dx
                            if (dxSq + dySq > radiusSq) continue
                            val localX = x and 15
                            for (z in zStart..zEnd) {
                                val dz = z - oz
                                if (dxSq + dySq + dz * dz > radiusSq) continue
                                val block = section.getBlockState(localX, localY, z and 15).block
                                if (isOreBlock(block)) {
                                    val key = net.minecraft.core.registries.BuiltInRegistries.BLOCK.getKey(block)
                                    samples.add(OreScanSample(key.toString(), x, y, z))
                                }
                            }
                        }
                    }
                }
            }
        }
        return samples
    }

    private fun sendRejection(player: ServerPlayer, name: String, reason: WeaponRejectionReason?) {
        val msg = when (reason) {
            WeaponRejectionReason.COOLDOWN -> "[$name] 재장전/쿨다운 중입니다."
            WeaponRejectionReason.OVERHEATED -> "[$name] 슈트 과열 임계치 도달로 사격이 차단되었습니다."
            WeaponRejectionReason.INSUFFICIENT_FUEL -> "[$name] 추진 연료/전력이 부족합니다."
            null -> "[$name] 사용할 수 없습니다."
        }
        SuitTelemetryApi.publishActionBar(
            player,
            HudChannelPriority.CRITICAL_ALERT,
            1_500L,
            Component.literal(msg).withStyle(ChatFormatting.RED)
        )
    }

    internal fun hasRepairBeamLineOfSight(
        eyePos: Vec3,
        targetCenter: Vec3,
        targetEye: Vec3,
        isUnobstructed: (Vec3, Vec3) -> Boolean
    ): Boolean = isUnobstructed(eyePos, targetCenter) || isUnobstructed(eyePos, targetEye)
}
