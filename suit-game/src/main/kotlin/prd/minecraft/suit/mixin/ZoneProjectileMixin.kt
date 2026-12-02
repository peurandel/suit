package prd.minecraft.suit.mixin

import net.minecraft.world.entity.projectile.Projectile
import net.minecraft.world.phys.EntityHitResult
import org.spongepowered.asm.mixin.Mixin
import org.spongepowered.asm.mixin.injection.At
import org.spongepowered.asm.mixin.injection.Inject
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo
import prd.minecraft.suit.world.ZoneBoundaryGuard

/**
 * Blocks bidirectional projectile hits across protected safezones and against protected non-hostile entities
 * (`C-2`, `H-10`, `INV-ZONE-001`).
 */
@Mixin(Projectile::class)
abstract class ZoneProjectileMixin {
    @Inject(method = ["onHitEntity"], at = [At("HEAD")], cancellable = true)
    private fun suitBlockProtectedProjectileHit(result: EntityHitResult, ci: CallbackInfo) {
        val self = this as Any as Projectile
        if (!ZoneBoundaryGuard.allowProjectileHit(self, result.entity)) {
            self.discard()
            ci.cancel()
        }
    }
}
