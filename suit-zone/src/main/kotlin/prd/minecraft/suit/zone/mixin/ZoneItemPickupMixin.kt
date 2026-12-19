package prd.minecraft.suit.zone.mixin

import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.entity.item.ItemEntity
import net.minecraft.world.entity.player.Player
import org.spongepowered.asm.mixin.Mixin
import org.spongepowered.asm.mixin.injection.At
import org.spongepowered.asm.mixin.injection.Inject
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo
import prd.minecraft.suit.zone.world.ZoneBoundaryGuard

/**
 * Enforces `ZoneFlag.ITEM_PICKUP_DROP` when a player attempts to pick up ground items inside a protected zone (`M-15`).
 */
@Mixin(ItemEntity::class)
abstract class ZoneItemPickupMixin {
    @Inject(method = ["playerTouch"], at = [At("HEAD")], cancellable = true)
    private fun suitGuardZoneItemPickup(player: Player, ci: CallbackInfo) {
        val serverPlayer = player as? ServerPlayer ?: return
        val self = this as Any as ItemEntity
        if (self.hasPickUpDelay()) return
        if (!ZoneBoundaryGuard.allowItemPickupDrop(serverPlayer, self.x, self.y, self.z, notify = false)) {
            ci.cancel()
        }
    }
}
