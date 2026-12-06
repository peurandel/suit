package prd.minecraft.suit.combat

import prd.minecraft.suit.zone.ZoneShieldDamageKind
import java.util.UUID
import kotlin.math.sqrt

enum class FireMode {
    SEMI,
    BURST,
    AUTO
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

enum class MaterialClass(val penetrationCost: Double, val damageRetention: Double) {
    AIR(0.0, 1.0),
    GLASS_OR_FOLIAGE(0.15, 0.90),
    WOOD_OR_FENCE(0.45, 0.70),
    SOFT_METAL(0.85, 0.45),
    ARMORED_SOLID(Double.POSITIVE_INFINITY, 0.0)
}

data class Vec3d(val x: Double, val y: Double, val z: Double) {
    operator fun plus(other: Vec3d): Vec3d = Vec3d(x + other.x, y + other.y, z + other.z)
    operator fun minus(other: Vec3d): Vec3d = Vec3d(x - other.x, y - other.y, z - other.z)
    operator fun times(scalar: Double): Vec3d = Vec3d(x * scalar, y * scalar, z * scalar)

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
        ): Boolean {
            var tMin = 0.0
            var tMax = 1.0

            // X axis
            if (kotlin.math.abs(dx) < 1e-12) {
                if (sx < minX || sx > maxX) return false
            } else {
                val invD = 1.0 / dx
                var t1 = (minX - sx) * invD
                var t2 = (maxX - sx) * invD
                if (t1 > t2) { val tmp = t1; t1 = t2; t2 = tmp }
                if (t1 > tMin) tMin = t1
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
                if (t1 > t2) { val tmp = t1; t1 = t2; t2 = tmp }
                if (t1 > tMin) tMin = t1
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
                if (t1 > t2) { val tmp = t1; t1 = t2; t2 = tmp }
                if (t1 > tMin) tMin = t1
                if (t2 < tMax) tMax = t2
                if (tMin > tMax) return false
            }

            outInterval[0] = tMin.coerceIn(0.0, 1.0)
            outInterval[1] = tMax.coerceIn(0.0, 1.0)
            return true
        }
    }

    /**
     * Scales hit zone proportionally to actual bounding box height (works seamlessly with Exosuit `scaleModifier`).
     */
    fun classifyHitZone(hitY: Double): HitZone {
        val ratio = ((hitY - minY) / height).coerceIn(0.0, 1.0)
        return when {
            ratio >= 0.78 -> HitZone.HEAD
            ratio >= 0.35 -> HitZone.TORSO
            else -> HitZone.LIMB
        }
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
    val hitscan: Boolean
)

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
    val falloff: DistanceDamageFalloff
)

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
    val reloadTimeMultiplier: Double = 1.0
) {
    init {
        require(spreadMultiplier.isFinite() && spreadMultiplier > 0.0) { "spreadMultiplier must be positive finite" }
        require(recoilMultiplier.isFinite() && recoilMultiplier > 0.0) { "recoilMultiplier must be positive finite" }
        require(velocityMultiplier.isFinite() && velocityMultiplier > 0.0) { "velocityMultiplier must be positive finite" }
        require(damageMultiplier.isFinite() && damageMultiplier > 0.0) { "damageMultiplier must be positive finite" }
        require(reloadTimeMultiplier.isFinite() && reloadTimeMultiplier > 0.0) { "reloadTimeMultiplier must be positive finite" }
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
    val damageMultiplier: Double
) {
    val shotIntervalMs: Long
        get() = (60_000L / weapon.rpm.coerceAtLeast(1)).coerceAtLeast(1L)

    companion object {
        fun compose(weapon: SfWeaponDefinition, attachments: WeaponAttachments): ComposedWeaponStats {
            var spread = 1.0
            var recoil = 1.0
            var velocity = 1.0
            var damage = 1.0
            var magBonus = 0
            var drawDelta = 0L
            var reloadMult = 1.0
            for (att in attachments.bySlot.values) {
                spread *= att.spreadMultiplier
                recoil *= att.recoilMultiplier
                velocity *= att.velocityMultiplier
                damage *= att.damageMultiplier
                magBonus += att.magazineBonus
                drawDelta += att.drawTimeDeltaMs
                reloadMult *= att.reloadTimeMultiplier
            }
            return ComposedWeaponStats(
                weapon = weapon,
                magazineCapacity = (weapon.magazineCapacity + magBonus).coerceAtLeast(1),
                drawTimeMs = (weapon.drawTimeMs + drawDelta).coerceAtLeast(0L),
                tacticalReloadMs = (weapon.tacticalReloadMs * reloadMult).toLong().coerceAtLeast(100L),
                emptyReloadMs = (weapon.emptyReloadMs * reloadMult).toLong().coerceAtLeast(100L),
                spreadMultiplier = spread,
                recoilMultiplier = recoil,
                velocityMultiplier = velocity,
                damageMultiplier = damage
            )
        }
    }
}

/**
 * Exosuit / target armor mitigation profile combined with `armor_ignore` (`ADR-014` §5.1).
 */
data class SuitArmorProfile(
    val vanillaArmorPoints: Double = 0.0,
    val vanillaArmorToughness: Double = 0.0,
    val ballisticMitigation: Double = 0.0,
    val stfVelocityMitigation: Double = 0.0,
    val eraBonusMitigation: Double = 0.0
) {
    companion object {
        val NONE = SuitArmorProfile()
        const val STF_VELOCITY_THRESHOLD_BPT: Double = 3.0
    }
}

/**
 * Thin post-discharge CBT feel adapter boundary (`ADR-020`).
 * Keeps vanilla ADS packet zoom, camera recoil kicks, and 150ms feel feedback cleanly decoupled from pure ballistics.
 */
interface CombatFeelAdapter {
    fun onShotFired(shooterUuid: UUID, weaponKey: String, verticalKickDeg: Double, horizontalKickDeg: Double, adsActive: Boolean) {}
    fun onHitConfirmed(shooterUuid: UUID, targetUuid: UUID, hitZone: HitZone, finalDamage: Double, shieldAbsorbed: Boolean) {}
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

    private val frameStack: ThreadLocal<ArrayDeque<ScopeFrame>> = ThreadLocal.withInitial { ArrayDeque() }

    @JvmStatic
    fun isBallisticDamageActive(): Boolean {
        val top = frameStack.get().lastOrNull() ?: return false
        return !top.consumed
    }

    /**
     * Tracks nested `hurtServer` invocations on the same entity while a bypass is already active,
     * so inner `RETURN` hooks do not prematurely restore the outer call's `damageCooldownTime`.
     */
    @JvmStatic
    fun trackNestedHurtHead(entity: Any) {
        val stack = frameStack.get()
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
        val top = frameStack.get().lastOrNull() ?: return false
        if (top.consumed) return false
        if (top.target != null && top.target !== entity) return false
        top.consumed = true
        top.restoreAction = restoreAction
        top.hurtDepth = 1
        return true
    }

    @JvmStatic
    fun finishBypassForEntity(entity: Any) {
        val stack = frameStack.get()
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
        val frame = ScopeFrame(target)
        frameStack.get().addLast(frame)
        return frame
    }

    @PublishedApi
    internal fun exit(frame: ScopeFrame) {
        try {
            frame.restoreOnce()
        } finally {
            val stack = frameStack.get()
            if (stack.lastOrNull() === frame) {
                stack.removeLast()
            } else {
                stack.remove(frame)
            }
            if (stack.isEmpty()) {
                frameStack.remove()
            }
        }
    }
}
