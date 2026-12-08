package prd.minecraft.suit.exosuit.mixin;

import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.equipment.Equippable;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import prd.minecraft.suit.exosuit.SuitMixinHooks;

/**
 * Intercepts vanilla right-click equipment swapping (`Equippable.swapWithEquipmentSlot`):
 * 1) H-2 / H-5: Prevents right-clicking a vanilla chestplate (e.g. leather chestplate with `swappable=true`)
 *    to hot-swap an actively worn `ExosuitCarrierItem` during combat lock or mid-air flight.
 * 2) C-1 defense-in-depth: Blocks swapping in an encrypted `ExosuitCarrierItem` without a matching key.
 * 3) BK-031: Clears `authorized_wearer_uuid` on a swapped-out carrier right before vanilla `copyAndClear()`.
 */
@Mixin(Equippable.class)
public abstract class EquippableSwapMixin {

    @Shadow
    @Final
    private EquipmentSlot slot;

    @Inject(method = "swapWithEquipmentSlot", at = @At("HEAD"), cancellable = true)
    private void suitGuardEquipmentSwap(
        ItemStack heldStack,
        Player player,
        CallbackInfoReturnable<InteractionResult> cir
    ) {
        if (!SuitMixinHooks.allowEquipmentSwap(this.slot, heldStack, player)) {
            cir.setReturnValue(InteractionResult.FAIL);
        }
    }

    // BK-031: Runs only on server after all vanilla & HEAD denial checks pass, and before copyAndClear() empties wornChest (both count <= 1 and > 1).
    @Inject(
        method = "swapWithEquipmentSlot",
        at = @At(
            value = "INVOKE",
            target = "Lnet/minecraft/world/entity/player/Player;awardStat(Lnet/minecraft/stats/Stat;)V"
        )
    )
    private void suitClearAuthorizedWearerBeforeSwap(
        ItemStack heldStack,
        Player player,
        CallbackInfoReturnable<InteractionResult> cir
    ) {
        SuitMixinHooks.clearAuthorizedWearerBeforeSwap(this.slot, player);
    }
}
