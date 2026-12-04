package prd.minecraft.suit.zone.mixin

import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.Container
import net.minecraft.world.entity.animal.equine.AbstractHorse
import org.spongepowered.asm.mixin.Mixin
import org.spongepowered.asm.mixin.injection.At
import org.spongepowered.asm.mixin.injection.Inject
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo
import prd.minecraft.suit.zone.world.ZoneBoundaryGuard

/**
 * ServerPlayer-level zone hooks:
 * - Enforces container access & `WITHDRAW_ONLY` session activation on `openHorseInventory` (`H-13`).
 * - Enforces `ZoneFlag.ITEM_PICKUP_DROP` on hotbar `drop(boolean)` BEFORE inventory removal (`M-15`).
 */
@Mixin(ServerPlayer::class)
abstract class ZoneHorseInventoryMixin {
    @Inject(method = ["openHorseInventory"], at = [At("HEAD")], cancellable = true)
    private fun suitGuardMountedHorseInventory(
        horse: AbstractHorse,
        container: Container,
        ci: CallbackInfo
    ) {
        val self = this as Any as ServerPlayer
        if (!ZoneBoundaryGuard.allowHorseInventoryOpen(self, horse)) {
            ci.cancel()
        }
    }

    @Inject(method = ["drop(Z)V"], at = [At("HEAD")], cancellable = true)
    private fun suitGuardHotbarItemDrop(dropStack: Boolean, ci: CallbackInfo) {
        val self = this as Any as ServerPlayer
        if (!ZoneBoundaryGuard.allowItemPickupDrop(self, self.x, self.y, self.z, notify = true)) {
            self.inventoryMenu.sendAllDataToRemote()
            ci.cancel()
        }
    }
}
