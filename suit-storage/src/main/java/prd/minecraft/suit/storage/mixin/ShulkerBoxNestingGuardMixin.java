package prd.minecraft.suit.storage.mixin;

import net.minecraft.core.Direction;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.entity.ShulkerBoxBlockEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Enforces `Item.canFitInsideContainerItems()` for hopper/dropper insertion into vanilla Shulker Boxes
 * so `NbtStorageBlockItem` cannot be nested inside Shulker Boxes via automation (`INV-STR-003`).
 */
@Mixin(ShulkerBoxBlockEntity.class)
public abstract class ShulkerBoxNestingGuardMixin {

    @Inject(method = "canPlaceItemThroughFace", at = @At("HEAD"), cancellable = true)
    private void suitStorageGuardContainerNesting(int index, ItemStack stack, Direction direction, CallbackInfoReturnable<Boolean> cir) {
        if (!stack.isEmpty() && !stack.getItem().canFitInsideContainerItems()) {
            cir.setReturnValue(false);
        }
    }
}
