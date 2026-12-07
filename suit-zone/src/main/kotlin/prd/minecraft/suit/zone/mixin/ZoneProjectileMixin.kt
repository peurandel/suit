package prd.minecraft.suit.zone.mixin

import net.minecraft.server.level.ServerPlayer
import net.minecraft.util.Prediction
import net.minecraft.world.entity.projectile.Projectile
import net.minecraft.world.entity.projectile.ProjectileDeflection
import net.minecraft.world.entity.projectile.arrow.AbstractArrow
import net.minecraft.world.entity.projectile.arrow.ThrownTrident
import net.minecraft.world.entity.projectile.throwableitemprojectile.ThrownEnderpearl
import net.minecraft.world.phys.HitResult
import org.spongepowered.asm.mixin.Mixin
import org.spongepowered.asm.mixin.Unique
import org.spongepowered.asm.mixin.injection.At
import org.spongepowered.asm.mixin.injection.Inject
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable
import prd.minecraft.suit.core.world.DimensionKeyCache
import prd.minecraft.suit.zone.world.SuitProjectileOriginDuck
import prd.minecraft.suit.zone.world.ZoneBoundaryGuard

/**
 * Intercepts ALL projectiles (`AbstractArrow`, `ThrownTrident`, `Fireball`, `WitherSkull`, `WindCharge`,
 * `ThrownSplashPotion`, `Snowball`, `FishingHook`, etc.) at the non-overridden dispatch point
 * `Projectile.hitTargetOrDeflectSelf(HitResult)` BEFORE any subclass `onHit`/`onHitEntity`/`onHitBlock` executes
 * (`C-2`, `H-10`, `H-11`, `INV-ZONE-001`, Protoss Shield absorption), and records launch origin for ownerless shots.
 */
@Mixin(Projectile::class)
abstract class ZoneProjectileMixin : SuitProjectileOriginDuck {
    @Unique
    private var suitOriginRecorded: Boolean = false

    @Unique
    private var suitRecordedOriginX: Double = 0.0

    @Unique
    private var suitRecordedOriginY: Double = 0.0

    @Unique
    private var suitRecordedOriginZ: Double = 0.0

    @Unique
    private var suitRecordedOriginDim: String? = null

    override fun suitHasOrigin(): Boolean = suitOriginRecorded

    override fun suitOriginX(): Double = suitRecordedOriginX

    override fun suitOriginY(): Double = suitRecordedOriginY

    override fun suitOriginZ(): Double = suitRecordedOriginZ

    override fun suitOriginDimension(): String? = suitRecordedOriginDim

    @Unique
    private fun suitCaptureOriginIfNeeded() {
        if (!suitOriginRecorded) {
            val self = this as Any as Projectile
            suitRecordedOriginX = self.x
            suitRecordedOriginY = self.y
            suitRecordedOriginZ = self.z
            suitRecordedOriginDim = DimensionKeyCache.dimensionId(self.level())
            suitOriginRecorded = true
        }
    }

    @Inject(method = ["shoot"], at = [At("HEAD")])
    private fun suitRecordOriginOnShoot(
        xd: Double,
        yd: Double,
        zd: Double,
        velocity: Float,
        inaccuracy: Float,
        ci: CallbackInfo
    ) {
        suitCaptureOriginIfNeeded()
    }

    @Inject(method = ["tick"], at = [At("HEAD")])
    private fun suitRecordOriginOnFirstTick(ci: CallbackInfo) {
        suitCaptureOriginIfNeeded()
    }

    @Inject(method = ["hitTargetOrDeflectSelf"], at = [At("HEAD")], cancellable = true)
    private fun suitBlockProtectedProjectileImpact(
        hitResult: HitResult,
        cir: CallbackInfoReturnable<ProjectileDeflection>
    ) {
        val self = this as Any as Projectile
        // ThrownEnderpearl is handled by ZoneTeleportMixin with dedicated teleport policy
        if (self is ThrownEnderpearl) return
        if (!ZoneBoundaryGuard.allowProjectileImpact(self, hitResult)) {
            if (self is ThrownTrident && self.pickup == AbstractArrow.Pickup.ALLOWED) {
                val owner = self.owner as? ServerPlayer
                val stack = self.pickupItemStackOrigin
                if (owner != null && owner.isAlive && !stack.isEmpty) {
                    val copy = stack.copy()
                    if (!owner.inventory.add(copy)) {
                        owner.drop(copy, false, Prediction.SERVER_ONLY)
                    }
                    self.pickup = AbstractArrow.Pickup.DISALLOWED
                }
            }
            self.discard()
            cir.setReturnValue(ProjectileDeflection.NONE)
        }
    }
}
