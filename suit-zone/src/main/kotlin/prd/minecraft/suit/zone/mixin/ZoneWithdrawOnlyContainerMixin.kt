package prd.minecraft.suit.zone.mixin

import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.entity.player.Player
import net.minecraft.world.inventory.AbstractContainerMenu
import net.minecraft.world.inventory.ContainerInput
import org.spongepowered.asm.mixin.Mixin
import org.spongepowered.asm.mixin.injection.At
import org.spongepowered.asm.mixin.injection.Inject
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo
import prd.minecraft.suit.zone.world.ZoneBoundaryGuard

/**
 * Enforces precise `WITHDRAW_ONLY` container click filtering during `LeasePhase.EVICTION_GRACE`
 * (`INV-ZONE-005`, `ADR-016`): tenants may withdraw items from containers to their inventory,
 * while deposits, swaps, shift-click inserts, and drags into container slots are blocked.
 */
@Mixin(AbstractContainerMenu::class)
abstract class ZoneWithdrawOnlyContainerMixin {
    @Inject(method = ["doClick"], at = [At("HEAD")], cancellable = true)
    private fun suitEnforceWithdrawOnlyContainerClick(
        slotIndex: Int,
        button: Int,
        inputType: ContainerInput,
        player: Player,
        ci: CallbackInfo
    ) {
        val serverPlayer = player as? ServerPlayer ?: return
        val self = this as Any as AbstractContainerMenu
        if (!ZoneBoundaryGuard.isContainerClickAllowed(self, slotIndex, inputType, serverPlayer)) {
            self.sendAllDataToRemote()
            ci.cancel()
        }
    }
}
