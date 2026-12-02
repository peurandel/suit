package prd.minecraft.suit.mixin

import net.minecraft.world.entity.projectile.Projectile
import net.minecraft.world.entity.projectile.ProjectileDeflection
import net.minecraft.world.entity.projectile.throwableitemprojectile.ThrownEnderpearl
import net.minecraft.world.phys.HitResult
import org.spongepowered.asm.mixin.Mixin
import org.spongepowered.asm.mixin.injection.At
import org.spongepowered.asm.mixin.injection.Inject
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable
import prd.minecraft.suit.world.ZoneBoundaryGuard

/**
 * Intercepts ALL projectiles (`AbstractArrow`, `ThrownTrident`, `Fireball`, `WitherSkull`, `WindCharge`,
 * `ThrownSplashPotion`, `Snowball`, `FishingHook`, etc.) at the non-overridden dispatch point
 * `Projectile.hitTargetOrDeflectSelf(HitResult)` BEFORE any subclass `onHit`/`onHitEntity`/`onHitBlock` executes
 * (`C-2`, `H-10`, `INV-ZONE-001`, Protoss Shield absorption).
 */
@Mixin(Projectile::class)
abstract class ZoneProjectileMixin {
    @Inject(method = ["hitTargetOrDeflectSelf"], at = [At("HEAD")], cancellable = true)
    private fun suitBlockProtectedProjectileImpact(
        hitResult: HitResult,
        cir: CallbackInfoReturnable<ProjectileDeflection>
    ) {
        val self = this as Any as Projectile
        // ThrownEnderpearl is handled by ZoneTeleportMixin with dedicated teleport policy
        if (self is ThrownEnderpearl) return
        if (!ZoneBoundaryGuard.allowProjectileImpact(self, hitResult)) {
            self.discard()
            cir.setReturnValue(ProjectileDeflection.NONE)
        }
    }
}
