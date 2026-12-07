package prd.minecraft.suit.combat

import prd.minecraft.suit.thread.ServerSessionGuard
import prd.minecraft.suit.zone.ZoneShieldDamageKind
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.sqrt

enum class FireMode {
    SEMI,
    BURST,
    AUTO
}

enum class FeedType {
    MAGAZINE,
    ROUND_BY_ROUND,
    BELT_FED_DIRECT
}

enum class NormalMode {
    AABB_FACE,
    YAW_4_FACE
}

enum class PenetrationOutcome {
    ERA_INTERCEPTED,
    RICOCHET,
    BLUNT,
    PENETRATE
}

enum class DotKind {
    NONE,
    IGNITE,
    CORROSIVE
}

/**
 * 4-directional horizontal ERA cassette bitmask (`suit_and_weapon_design_v1.1` §2.1, `ADR-023`).
 */
enum class EraDirection(val bit: Int) {
    FRONT(1),
    RIGHT(2),
    BACK(4),
    LEFT(8);

    companion object {
        const val ALL: Int = 0b1111
        const val NONE: Int = 0
    }
}

enum class HitZone(val defaultMultiplier: Double) {
    HEAD(1.75),
    TORSO(1.0),
    LIMB(0.80)
}

enum class AttachmentSlot {
    OPTIC,
    EMITTER,
    STABILIZER,
    CELL_PACK,
    FRAME
}

enum class MaterialClass(
    val penetrationCost: Double,
    val damageRetention: Double,
    val baseThickness: Double = 0.0,
    val ricochetAngleDeg: Double = 90.0,
    val overmatchRatio: Double = 2.5
) {
    AIR(0.0, 1.0, 0.0, 90.0),
    WATER(0.0, 1.0, 0.0, 90.0),
    GLASS_OR_FOLIAGE(0.15, 0.90, 0.0, 90.0),
    WOOD_OR_FENCE(0.45, 0.70, 0.25, 82.0),
    SOFT_METAL(0.85, 0.45, 0.65, 72.0),
    ARMORED_SOLID(Double.POSITIVE_INFINITY, 0.0, 1.80, 68.0)
}

data class InaccuracyProfile(
    val standBonusDeg: Double = 0.0,
    val moveBonusDeg: Double = 0.7,
    val sneakBonusDeg: Double = -0.3,
    val proneBonusDeg: Double = -0.5,
    val airborneBonusDeg: Double = 1.8
) {
    companion object {
        val DEFAULT = InaccuracyProfile()
    }
}

data class RecoilPushProfile(
    val standImpulse: Double = 0.04,
    val sneakImpulse: Double = 0.02,
    val proneImpulse: Double = 0.01,
    val airborneImpulse: Double = 0.08
) {
    companion object {
        val DEFAULT = RecoilPushProfile()
    }
}

data class Vec3d(val x: Double, val y: Double, val z: Double) {
    operator fun plus(other: Vec3d): Vec3d = Vec3d(x + other.x, y + other.y, z + other.z)
    operator fun minus(other: Vec3d): Vec3d = Vec3d(x - other.x, y - other.y, z - other.z)
    operator fun times(scalar: Double): Vec3d = Vec3d(x * scalar, y * scalar, z * scalar)

    fun dot(other: Vec3d): Double = x * other.x + y * other.y + z * other.z
    fun lengthSquared(): Double = x * x + y * y + z * z
    fun length(): Double = sqrt(lengthSquared())
    fun distanceTo(other: Vec3d): Double = (this - other).length()

    fun normalized(): Vec3d {
        val len = length()
        return if (len <= 1e-12) Vec3d(0.0, 0.0, 0.0) else Vec3d(x / len, y / len, z / len)
    }

    fun lerp(other: Vec3d, t: Double): Vec3d = Vec3d(
        x + (other.x - x) * t,
        y + (other.y - y) * t,
        z + (other.z - z) * t
    )
}

data class AabbBox(
    val minX: Double,
    val minY: Double,
    val minZ: Double,
    val maxX: Double,
    val maxY: Double,
    val maxZ: Double
) {
    val height: Double get() = (maxY - minY).coerceAtLeast(1e-6)

    fun center(): Vec3d = Vec3d(
        (minX + maxX) * 0.5,
        (minY + maxY) * 0.5,
        (minZ + maxZ) * 0.5
    )

    fun lerp(other: AabbBox, t: Double): AabbBox = AabbBox(
        minX = minX + (other.minX - minX) * t,
        minY = minY + (other.minY - minY) * t,
        minZ = minZ + (other.minZ - minZ) * t,
        maxX = maxX + (other.maxX - maxX) * t,
        maxY = maxY + (other.maxY - maxY) * t,
        maxZ = maxZ + (other.maxZ - maxZ) * t
    )

    /**
     * Exact slab-method ray segment intersection for `P(t) = start + (end - start) * t`, `t in [0, 1]`.
     * Zero-allocation primitive helper returning `-1.0` on miss (`AUD-67`).
     */
    fun intersectSegmentRaw(
        sx: Double, sy: Double, sz: Double,
        dx: Double, dy: Double, dz: Double
    ): Double = intersectAabbRaw(sx, sy, sz, dx, dy, dz, minX, minY, minZ, maxX, maxY, maxZ)

    fun intersectSegment(start: Vec3d, end: Vec3d): Double? {
        val t = intersectSegmentRaw(
            start.x, start.y, start.z,
            end.x - start.x, end.y - start.y, end.z - start.z
        )
        return if (t < 0.0) null else t
    }

    companion object {
        const val FACE_NEG_X: Int = 0
        const val FACE_POS_X: Int = 1
        const val FACE_NEG_Y: Int = 2
        const val FACE_POS_Y: Int = 3
        const val FACE_NEG_Z: Int = 4
        const val FACE_POS_Z: Int = 5

        fun normalForFaceCode(faceCode: Int): Vec3d = when (faceCode) {
            FACE_NEG_X -> Vec3d(-1.0, 0.0, 0.0)
            FACE_POS_X -> Vec3d(1.0, 0.0, 0.0)
            FACE_NEG_Y -> Vec3d(0.0, -1.0, 0.0)
            FACE_POS_Y -> Vec3d(0.0, 1.0, 0.0)
            FACE_NEG_Z -> Vec3d(0.0, 0.0, -1.0)
            FACE_POS_Z -> Vec3d(0.0, 0.0, 1.0)
            else -> Vec3d(0.0, 1.0, 0.0)
        }

        /**
         * Allocation-free 3-axis slab intersection against primitive AABB coordinates (`AUD-67`).
         * Returns entry parameter `t` in `[0.0, 1.0]`, or `-1.0` if no intersection.
         */
        fun intersectAabbRaw(
            sx: Double, sy: Double, sz: Double,
            dx: Double, dy: Double, dz: Double,
            minX: Double, minY: Double, minZ: Double,
            maxX: Double, maxY: Double, maxZ: Double
        ): Double {
            val interval = DoubleArray(2)
            if (!intersectAabbIntervalRaw(sx, sy, sz, dx, dy, dz, minX, minY, minZ, maxX, maxY, maxZ, interval)) {
                return -1.0
            }
            return interval[0]
        }

        fun intersectAabbIntervalRaw(
            sx: Double, sy: Double, sz: Double,
            dx: Double, dy: Double, dz: Double,
            minX: Double, minY: Double, minZ: Double,
            maxX: Double, maxY: Double, maxZ: Double,
            outInterval: DoubleArray
        ): Boolean = intersectAabbIntervalWithFaceRaw(
            sx, sy, sz, dx, dy, dz,
            minX, minY, minZ, maxX, maxY, maxZ,
            outInterval, null
        )

        /**
         * Allocation-free 3-axis slab intersection that also records the entry face normal code (`0..5`)
         * into `outFace[0]` when provided (`ADR-023` §4.1).
         */
        fun intersectAabbIntervalWithFaceRaw(
            sx: Double, sy: Double, sz: Double,
            dx: Double, dy: Double, dz: Double,
            minX: Double, minY: Double, minZ: Double,
            maxX: Double, maxY: Double, maxZ: Double,
            outInterval: DoubleArray,
            outFace: IntArray?
        ): Boolean {
            var tMin = 0.0
            var tMax = 1.0
            var hitFace = -1

            // X axis
            if (kotlin.math.abs(dx) < 1e-12) {
                if (sx < minX || sx > maxX) return false
            } else {
                val invD = 1.0 / dx
                var t1 = (minX - sx) * invD
                var t2 = (maxX - sx) * invD
                var f1 = FACE_NEG_X
                if (t1 > t2) { val tmp = t1; t1 = t2; t2 = tmp; f1 = FACE_POS_X }
                if (t1 > tMin) { tMin = t1; hitFace = f1 }
                if (t2 < tMax) tMax = t2
                if (tMin > tMax) return false
            }

            // Y axis
            if (kotlin.math.abs(dy) < 1e-12) {
                if (sy < minY || sy > maxY) return false
            } else {
                val invD = 1.0 / dy
                var t1 = (minY - sy) * invD
                var t2 = (maxY - sy) * invD
                var f1 = FACE_NEG_Y
                if (t1 > t2) { val tmp = t1; t1 = t2; t2 = tmp; f1 = FACE_POS_Y }
                if (t1 > tMin) { tMin = t1; hitFace = f1 }
                if (t2 < tMax) tMax = t2
                if (tMin > tMax) return false
            }

            // Z axis
            if (kotlin.math.abs(dz) < 1e-12) {
                if (sz < minZ || sz > maxZ) return false
            } else {
                val invD = 1.0 / dz
                var t1 = (minZ - sz) * invD
                var t2 = (maxZ - sz) * invD
                var f1 = FACE_NEG_Z
                if (t1 > t2) { val tmp = t1; t1 = t2; t2 = tmp; f1 = FACE_POS_Z }
                if (t1 > tMin) { tMin = t1; hitFace = f1 }
                if (t2 < tMax) tMax = t2
                if (tMin > tMax) return false
            }

            outInterval[0] = tMin.coerceIn(0.0, 1.0)
            outInterval[1] = tMax.coerceIn(0.0, 1.0)
            if (outFace != null) {
                if (hitFace < 0) {
                    // Ray started inside the AABB: oppose dominant travel axis
                    val ax = kotlin.math.abs(dx)
                    val ay = kotlin.math.abs(dy)
                    val az = kotlin.math.abs(dz)
                    hitFace = when {
                        ax >= ay && ax >= az -> if (dx >= 0.0) FACE_NEG_X else FACE_POS_X
                        ay >= ax && ay >= az -> if (dy >= 0.0) FACE_NEG_Y else FACE_POS_Y
                        else -> if (dz >= 0.0) FACE_NEG_Z else FACE_POS_Z
                    }
                }
                outFace[0] = hitFace
            }
            return true
        }
    }

    /**
     * Legacy proportional hit zone classifier (works when explicit `eyeY` is unavailable).
     */
    fun classifyHitZone(hitY: Double): HitZone {
        val ratio = ((hitY - minY) / height).coerceIn(0.0, 1.0)
        return when {
            ratio >= 0.78 -> HitZone.HEAD
            ratio >= 0.35 -> HitZone.TORSO
            else -> HitZone.LIMB
        }
    }

    /**
     * Scale-adjusted `eyeHeight ± 0.25 * scale` headshot classifier (`ADR-023` §4.4).
     * Horizontal flight (`Pose.FALL_FLYING`) and non-biological turrets default to `TORSO` (1.0x).
     */
    fun classifyHitZoneEyeAware(
        hitY: Double,
        eyeY: Double?,
        entityScale: Double = 1.0,
        isHorizontalFlight: Boolean = false,
        isTurret: Boolean = false
    ): HitZone {
        if (isHorizontalFlight || isTurret) return HitZone.TORSO
        if (eyeY == null || !eyeY.isFinite()) return classifyHitZone(hitY)
        val halfBand = 0.25 * entityScale.coerceIn(0.25, 4.0)
        if (kotlin.math.abs(hitY - eyeY) <= halfBand) return HitZone.HEAD
        val ratio = ((hitY - minY) / height).coerceIn(0.0, 1.0)
        return if (ratio < 0.35) HitZone.LIMB else HitZone.TORSO
    }
}

data class DistanceDamageFalloff(
    val nearDistanceMeters: Double,
    val farDistanceMeters: Double,
    val minDamageRatio: Double
) {
    fun multiplierAt(distanceMeters: Double): Double {
        val d = distanceMeters.coerceAtLeast(0.0)
        if (d <= nearDistanceMeters) return 1.0
        if (d >= farDistanceMeters || farDistanceMeters <= nearDistanceMeters) return minDamageRatio
        val ratio = (d - nearDistanceMeters) / (farDistanceMeters - nearDistanceMeters)
        return 1.0 - (1.0 - minDamageRatio) * ratio
    }
}

data class SfAmmoDefinition(
    val ammoKey: String,
    val displayName: String,
    val shieldDamageKind: ZoneShieldDamageKind,
    val baseDamage: Double,
    val muzzleVelocityBlocksPerTick: Double,
    val gravityDropPerTickSq: Double,
    val airDrag: Double,
    val armorIgnore: Double,
    val headshotArmorIgnore: Double,
    val headshotMultiplier: Double,
    val penetrationPower: Double,
    val maxEntityPierce: Int,
    val hitscan: Boolean,
    val pelletCount: Int = 1,
    val waterDrag: Double = 0.50,
    val maxRicochets: Int = 1,
    val bluntDamageRatio: Double = 0.10,
    val explosionRadius: Double = 0.0,
    val explosionDamage: Double = 0.0,
    val detonateOnBlunt: Boolean = true,
    val detonateOnRicochet: Boolean = false,
    val dotKind: DotKind = DotKind.NONE,
    val dotDurationMs: Int = 0,
    val dotDamagePerSec: Double = 0.0
) {
    val effectivePelletDamage: Double
        get() = baseDamage / pelletCount.coerceAtLeast(1).toDouble()

    val isExplosive: Boolean
        get() = explosionRadius > 0.0 && explosionDamage > 0.0
}

data class SfWeaponDefinition(
    val weaponKey: String,
    val displayName: String,
    val defaultAmmoKey: String,
    val supportedFireModes: List<FireMode>,
    val rpm: Int,
    val burstCount: Int,
    val magazineCapacity: Int,
    val supportsChamberPlusOne: Boolean,
    val drawTimeMs: Long,
    val tacticalReloadMs: Long,
    val emptyReloadMs: Long,
    val baseSpreadDeg: Double,
    val adsSpreadMultiplier: Double,
    val verticalRecoilDeg: Double,
    val horizontalRecoilDeg: Double,
    val falloff: DistanceDamageFalloff,
    val feedType: FeedType = FeedType.MAGAZINE,
    val compatibleAmmoKeys: List<String> = listOf(defaultAmmoKey),
    val velocityInheritance: Double = 0.15,
    val tacticalFeedMs: Long = tacticalReloadMs,
    val emptyFeedMs: Long = emptyReloadMs,
    val perRoundFeedMs: Long = 420L,
    val burstRpm: Int = 0,
    val burstIntervalMs: Long = 200L,
    val burstContinuousHold: Boolean = false,
    val boltTimeMs: Long = 0L,
    val unscopeOnBolt: Boolean = false,
    val chargeTimeMs: Long = 0L,
    val chargeMaxDamageMult: Double = 1.0,
    val chargeMaxVelocityMult: Double = 1.0,
    val chargeMaxPenMult: Double = 1.0,
    val maxHeat: Double = 0.0,
    val heatPerShot: Double = 0.0,
    val coolPerSec: Double = 0.0,
    val coolInInventory: Boolean = true,
    val weightKg: Double = 3.0,
    val inaccuracy: InaccuracyProfile = InaccuracyProfile.DEFAULT,
    val recoilPush: RecoilPushProfile = RecoilPushProfile.DEFAULT
) {
    fun effectiveCompatibleAmmo(): List<String> =
        if (compatibleAmmoKeys.isEmpty()) listOf(defaultAmmoKey) else compatibleAmmoKeys
}

data class SfAttachmentDefinition(
    val attachmentKey: String,
    val slot: AttachmentSlot,
    val displayName: String,
    val spreadMultiplier: Double = 1.0,
    val recoilMultiplier: Double = 1.0,
    val velocityMultiplier: Double = 1.0,
    val damageMultiplier: Double = 1.0,
    val magazineBonus: Int = 0,
    val drawTimeDeltaMs: Long = 0L,
    val reloadTimeMultiplier: Double = 1.0,
    val weightKg: Double = 0.0,
    val armorPenMultiplier: Double = 1.0,
    val heatMultiplier: Double = 1.0
) {
    init {
        require(spreadMultiplier.isFinite() && spreadMultiplier > 0.0) { "spreadMultiplier must be positive finite" }
        require(recoilMultiplier.isFinite() && recoilMultiplier > 0.0) { "recoilMultiplier must be positive finite" }
        require(velocityMultiplier.isFinite() && velocityMultiplier > 0.0) { "velocityMultiplier must be positive finite" }
        require(damageMultiplier.isFinite() && damageMultiplier > 0.0) { "damageMultiplier must be positive finite" }
        require(reloadTimeMultiplier.isFinite() && reloadTimeMultiplier > 0.0) { "reloadTimeMultiplier must be positive finite" }
        require(armorPenMultiplier.isFinite() && armorPenMultiplier > 0.0) { "armorPenMultiplier must be positive finite" }
        require(heatMultiplier.isFinite() && heatMultiplier > 0.0) { "heatMultiplier must be positive finite" }
    }
}

data class WeaponAttachments(
    val bySlot: Map<AttachmentSlot, SfAttachmentDefinition> = emptyMap()
) {
    init {
        for ((slot, def) in bySlot) {
            require(def.slot == slot) { "Attachment ${def.attachmentKey} belongs to slot ${def.slot}, not $slot" }
        }
    }

    companion object {
        val EMPTY = WeaponAttachments()
    }
}

data class ComposedWeaponStats(
    val weapon: SfWeaponDefinition,
    val magazineCapacity: Int,
    val drawTimeMs: Long,
    val tacticalReloadMs: Long,
    val emptyReloadMs: Long,
    val spreadMultiplier: Double,
    val recoilMultiplier: Double,
    val velocityMultiplier: Double,
    val damageMultiplier: Double,
    val tacticalFeedMs: Long = tacticalReloadMs,
    val emptyFeedMs: Long = emptyReloadMs,
    val perRoundFeedMs: Long = weapon.perRoundFeedMs,
    val totalWeightKg: Double = weapon.weightKg,
    val armorPenMultiplier: Double = 1.0,
    val heatMultiplier: Double = 1.0
) {
    val shotIntervalMs: Long
        get() = (60_000L / weapon.rpm.coerceAtLeast(1)).coerceAtLeast(1L)

    val burstShotIntervalMs: Long
        get() {
            val effectiveRpm = if (weapon.burstRpm > 0) weapon.burstRpm else weapon.rpm
            return (60_000L / effectiveRpm.coerceAtLeast(1)).coerceAtLeast(1L)
        }

    companion object {
        fun compose(weapon: SfWeaponDefinition, attachments: WeaponAttachments): ComposedWeaponStats {
            var spread = 1.0
            var recoil = 1.0
            var velocity = 1.0
            var damage = 1.0
            var magBonus = 0
            var drawDelta = 0L
            var reloadMult = 1.0
            var weightDelta = 0.0
            var penMult = 1.0
            var heatMult = 1.0
            for (att in attachments.bySlot.values) {
                spread *= att.spreadMultiplier
                recoil *= att.recoilMultiplier
                velocity *= att.velocityMultiplier
                damage *= att.damageMultiplier
                magBonus += att.magazineBonus
                drawDelta += att.drawTimeDeltaMs
                reloadMult *= att.reloadTimeMultiplier
                weightDelta += att.weightKg
                penMult *= att.armorPenMultiplier
                heatMult *= att.heatMultiplier
            }
            val tacReload = (weapon.tacticalReloadMs * reloadMult).toLong().coerceAtLeast(100L)
            val empReload = (weapon.emptyReloadMs * reloadMult).toLong().coerceAtLeast(100L)
            val tacFeed = (weapon.tacticalFeedMs.coerceAtMost(weapon.tacticalReloadMs) * reloadMult)
                .toLong().coerceIn(50L, tacReload)
            val empFeed = (weapon.emptyFeedMs.coerceAtMost(weapon.emptyReloadMs) * reloadMult)
                .toLong().coerceIn(50L, empReload)
            val perRound = (weapon.perRoundFeedMs * reloadMult).toLong().coerceAtLeast(50L)
            return ComposedWeaponStats(
                weapon = weapon,
                magazineCapacity = (weapon.magazineCapacity + magBonus).coerceAtLeast(1),
                drawTimeMs = (weapon.drawTimeMs + drawDelta).coerceAtLeast(0L),
                tacticalReloadMs = tacReload,
                emptyReloadMs = empReload,
                spreadMultiplier = spread,
                recoilMultiplier = recoil,
                velocityMultiplier = velocity,
                damageMultiplier = damage,
                tacticalFeedMs = tacFeed,
                emptyFeedMs = empFeed,
                perRoundFeedMs = perRound,
                totalWeightKg = (weapon.weightKg + weightDelta).coerceAtLeast(0.0),
                armorPenMultiplier = penMult,
                heatMultiplier = heatMult
            )
        }
    }
}

/**
 * Exosuit / turret / Polymer entity armor mitigation & penetration profile (`ADR-014` §5.1, `ADR-023` §4.1).
 * Unarmored entities keep `baseThickness = 0.0` and `ricochetAngleDeg = 90.0` so they always take `PENETRATE`.
 */
data class SuitArmorProfile(
    val vanillaArmorPoints: Double = 0.0,
    val vanillaArmorToughness: Double = 0.0,
    val ballisticMitigation: Double = 0.0,
    val stfVelocityMitigation: Double = 0.0,
    val eraBonusMitigation: Double = 0.0,
    val explosionMitigation: Double = 0.0,
    val baseThickness: Double = 0.0,
    val ricochetAngleDeg: Double = 90.0,
    val overmatchRatio: Double = 2.5,
    val normalMode: NormalMode = NormalMode.AABB_FACE,
    val eraCassettesMask: Int = EraDirection.NONE,
    val minEraTriggerPen: Double = 0.20,
    val isExosuitOrArmored: Boolean = false
) {
    fun hasEra(dir: EraDirection): Boolean = (eraCassettesMask and dir.bit) != 0

    companion object {
        val NONE = SuitArmorProfile()
        const val STF_VELOCITY_THRESHOLD_BPT: Double = 3.0
        const val MIN_COS_THETA: Double = 0.25
        const val MAX_RICOCHETS_HARD_CAP: Int = 2
    }
}

/**
 * Optional player preference hook so command/settings modules can toggle camera recoil kick
 * without affecting server-side spray/bloom fairness (`INV-CMB-007`).
 */
fun interface CombatPlayerPreferencePort {
    fun isCameraRecoilKickEnabled(playerUuid: UUID): Boolean
}

/**
 * Tick-aggregated relative rotation recoil throttle (`ADR-023` §6.3, no auto-return packets).
 */
class ThrottledRecoilAggregator(
    private val throttleMs: Long = 100L
) {
    private data class Bucket(var pendingPitch: Double = 0.0, var pendingYaw: Double = 0.0, var lastFlushedMs: Long = Long.MIN_VALUE)
    private val buckets = java.util.concurrent.ConcurrentHashMap<UUID, Bucket>()

    fun accumulate(playerUuid: UUID, pitchDeg: Double, yawDeg: Double) {
        val b = buckets.computeIfAbsent(playerUuid) { Bucket() }
        b.pendingPitch += pitchDeg
        b.pendingYaw += yawDeg
    }

    /**
     * Returns `(pitchDeg, yawDeg)` to send if throttle elapsed and non-trivial, else `null`.
     */
    fun pollFlush(playerUuid: UUID, nowMs: Long): Pair<Double, Double>? {
        val b = buckets[playerUuid] ?: return null
        if (kotlin.math.abs(b.pendingPitch) < 1e-4 && kotlin.math.abs(b.pendingYaw) < 1e-4) return null
        if (b.lastFlushedMs != Long.MIN_VALUE && (nowMs - b.lastFlushedMs) < throttleMs) return null
        val out = b.pendingPitch to b.pendingYaw
        b.pendingPitch = 0.0
        b.pendingYaw = 0.0
        b.lastFlushedMs = nowMs
        return out
    }

    fun isEmpty(): Boolean = buckets.isEmpty()

    fun hasEntry(playerUuid: UUID): Boolean = buckets.containsKey(playerUuid)

    fun clear(playerUuid: UUID) {
        buckets.remove(playerUuid)
    }

    fun clearAll() {
        buckets.clear()
    }
}

/**
 * Thin post-discharge CBT feel adapter boundary (`ADR-020`, `ADR-023`).
 * Keeps vanilla ADS packet zoom, throttled camera recoil kicks, and feel feedback decoupled from pure ballistics.
 */
interface CombatFeelAdapter {
    fun onShotFired(shooterUuid: UUID, weaponKey: String, verticalKickDeg: Double, horizontalKickDeg: Double, adsActive: Boolean) {}
    fun onHitConfirmed(shooterUuid: UUID, targetUuid: UUID, hitZone: HitZone, finalDamage: Double, shieldAbsorbed: Boolean) {}
    fun onRicochet(shooterUuid: UUID, hitPos: Vec3d, reflectedDir: Vec3d) {}
    fun onBluntImpact(shooterUuid: UUID, targetUuid: UUID, bluntDamage: Double, suitHeatAdded: Double) {}
    fun onEraTriggered(shooterUuid: UUID, targetUuid: UUID, direction: EraDirection) {}
    fun onExplosion(shooterUuid: UUID, center: Vec3d, radius: Double) {}
}

object NoOpCombatFeelAdapter : CombatFeelAdapter

/**
 * Thread-confined, target-scoped, re-entrancy-safe scope read by Java Mixin `CombatBallisticIframeMixin` (`INV-CMB-002`, `AUD-27`).
 * Strictly server-thread scoped (`INV-THR-002`):
 * - Consumes bypass on entry into `hurtServer` so nested Thorns / secondary damage events never inherit i-frame bypass.
 * - Tracks per-frame restore callbacks so exceptions inside `hurtServer` still restore `damageCooldownTime`/`lastHurt`.
 */
object CombatDamageContext {
    class ScopeFrame(
        val target: Any?,
        var consumed: Boolean = false,
        var restoreAction: Runnable? = null,
        var hurtDepth: Int = 0
    ) {
        fun restoreOnce() {
            val action = restoreAction
            restoreAction = null
            hurtDepth = 0
            action?.run()
        }
    }

    private val frameStack: ThreadLocal<ArrayDeque<ScopeFrame>?> = ThreadLocal()
    private val activeFrames = AtomicInteger(0)

    @JvmStatic
    fun isBallisticDamageActive(): Boolean {
        if (activeFrames.get() == 0) return false
        val top = frameStack.get()?.lastOrNull() ?: return false
        return !top.consumed
    }

    /**
     * Tracks nested `hurtServer` invocations on the same entity while a bypass is already active,
     * so inner `RETURN` hooks do not prematurely restore the outer call's `damageCooldownTime`.
     */
    @JvmStatic
    fun trackNestedHurtHead(entity: Any) {
        if (activeFrames.get() == 0) return
        val stack = frameStack.get() ?: return
        if (stack.isEmpty()) return
        for (i in stack.lastIndex downTo 0) {
            val frame = stack[i]
            if (frame.restoreAction != null && (frame.target == null || frame.target === entity)) {
                frame.hurtDepth += 1
                return
            }
        }
    }

    /**
     * Called by `CombatBallisticIframeMixin` at `hurtServer` HEAD.
     * Consumes the top frame immediately so secondary/Thorns damage cannot inherit the bypass,
     * and registers [restoreAction] to run on RETURN or in `withBallisticDamage` finally on exception.
     */
    @JvmStatic
    fun tryBeginBypassForEntity(entity: Any, restoreAction: Runnable): Boolean {
        if (activeFrames.get() == 0) return false
        val top = frameStack.get()?.lastOrNull() ?: return false
        if (top.consumed) return false
        if (top.target != null && top.target !== entity) return false
        top.consumed = true
        top.restoreAction = restoreAction
        top.hurtDepth = 1
        return true
    }

    @JvmStatic
    fun finishBypassForEntity(entity: Any) {
        if (activeFrames.get() == 0) return
        val stack = frameStack.get() ?: return
        if (stack.isEmpty()) return
        for (i in stack.lastIndex downTo 0) {
            val frame = stack[i]
            if (frame.restoreAction != null && (frame.target == null || frame.target === entity)) {
                if (frame.hurtDepth > 1) {
                    frame.hurtDepth -= 1
                    return
                }
                frame.restoreOnce()
                return
            }
        }
    }

    inline fun <T> withBallisticDamage(block: () -> T): T = withBallisticDamage(target = null, block = block)

    inline fun <T> withBallisticDamage(target: Any?, block: () -> T): T {
        val frame = enter(target)
        return try {
            block()
        } finally {
            exit(frame)
        }
    }

    @PublishedApi
    internal fun enter(target: Any? = null): ScopeFrame {
        val boundServerThread = ServerSessionGuard.boundServerThreadOrNull()
        if (boundServerThread != null && boundServerThread !== Thread.currentThread()) {
            throw IllegalStateException(
                "INV-THR-002 violation: CombatDamageContext.enter must execute on the Minecraft server thread"
            )
        }
        val frame = ScopeFrame(target)
        val stack = frameStack.get() ?: ArrayDeque<ScopeFrame>(2).also { frameStack.set(it) }
        stack.addLast(frame)
        activeFrames.incrementAndGet()
        return frame
    }

    @PublishedApi
    internal fun exit(frame: ScopeFrame) {
        try {
            frame.restoreOnce()
        } finally {
            val stack = frameStack.get()
            val removed = if (stack != null) {
                if (stack.lastOrNull() === frame) {
                    stack.removeLast()
                    true
                } else {
                    stack.remove(frame)
                }
            } else {
                false
            }
            if (removed) {
                activeFrames.updateAndGet { cur -> if (cur > 0) cur - 1 else 0 }
            }
            if (stack != null && stack.isEmpty()) {
                frameStack.remove()
            }
        }
    }
}
