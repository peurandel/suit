package prd.minecraft.suit.exosuit.mixin;

import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.ArmorSlot;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import prd.minecraft.suit.exosuit.SuitMixinHooks;

/**
 * Guards armor slot placement and removal for `ExosuitCarrierItem`:
 * - `mayPlace`: Blocks unauthorized players from dragging or shift-clicking an encrypted carrier
 *   into the armor slot (`INV-CIPHER-KEY`, C-1).
 * - `mayPickup`: Blocks removing an actively worn carrier during combat lock or mid-air flight
 *   (`H-2`, `H-5`).
 * - `setByPlayer`: Clears `authorized_wearer_uuid` on explicit chestplate removal.
 */
@Mixin(ArmorSlot.class)
public abstract class ArmorSlotCipherMixin {

    @Shadow
    @Final
    private LivingEntity owner;

    @Shadow
    @Final
    private EquipmentSlot slot;

    @Inject(method = "mayPlace", at = @At("HEAD"), cancellable = true)
    private void suitBlockUnauthorizedEncryptedEquip(ItemStack stack, CallbackInfoReturnable<Boolean> cir) {
        if (!SuitMixinHooks.allowArmorSlotPlace(this.owner, stack)) {
            cir.setReturnValue(false);
        }
    }

    @Inject(method = "mayPickup", at = @At("HEAD"), cancellable = true)
    private void suitBlockUnequipDuringCombatOrMidAir(Player player, CallbackInfoReturnable<Boolean> cir) {
        if (this.slot == EquipmentSlot.CHEST
            && !SuitMixinHooks.allowChestUnequip(player, ((Slot) (Object) this).getItem())) {
            cir.setReturnValue(false);
        }
    }

    @Inject(method = "setByPlayer", at = @At("TAIL"))
    private void suitClearAuthorizedWearerOnExplicitUnequip(
        ItemStack newStack,
        ItemStack oldStack,
        CallbackInfo ci
    ) {
        SuitMixinHooks.onArmorSlotSetByPlayer(this.slot, this.owner, newStack, oldStack);
    }
}
