package prd.minecraft.suit.zone.mixin

import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.entity.projectile.throwableitemprojectile.ThrownEnderpearl
import net.minecraft.world.phys.HitResult
import org.spongepowered.asm.mixin.Mixin
import org.spongepowered.asm.mixin.injection.At
import org.spongepowered.asm.mixin.injection.Inject
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo
import prd.minecraft.suit.zone.world.ZoneBoundaryGuard

/**
 * Blocks ender pearl teleportation into restricted, banned, teleport-protected, or combat-locked safezones (`C-2`, `INV-ZONE-001`).
 */
@Mixin(ThrownEnderpearl::class)
abstract class ZoneTeleportMixin {
    @Inject(method = ["onHit"], at = [At("HEAD")], cancellable = true)
    private fun suitBlockZoneEnderPearl(result: HitResult, ci: CallbackInfo) {
        val self = this as Any as ThrownEnderpearl
        val owner = self.owner as? ServerPlayer ?: return
        val pearlDimId = self.level().dimension().identifier().toString()
        if (!ZoneBoundaryGuard.allowEnderPearlTeleport(owner, self.oldPosition(), pearlDimId) ||
            !ZoneBoundaryGuard.allowEnderPearlTeleport(owner, result.location, pearlDimId)
        ) {
            self.discard()
            ci.cancel()
        }
    }
}
