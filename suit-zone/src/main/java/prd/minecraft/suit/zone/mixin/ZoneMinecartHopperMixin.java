package prd.minecraft.suit.zone.mixin;

import net.minecraft.world.entity.vehicle.minecart.MinecartHopper;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import prd.minecraft.suit.zone.world.ZoneBoundaryGuard;

/**
 * Guards `MinecartHopper.suckInItems` at HEAD (`AUD-11`, `INV-ZONE-001`, `INV-ZONE-005`) so cancelling
 * `HopperBlockEntity.suckInItems` cannot fall through to `MinecartHopper`'s unguarded inflated ground-item
 * suction loop across protected zone or exclusive-lease boundaries.
 */
@Mixin(value = MinecartHopper.class, priority = 500)
public abstract class ZoneMinecartHopperMixin {
    @Inject(method = "suckInItems", at = @At("HEAD"), cancellable = true)
    private void suitBlockZoneMinecartHopperSuck(CallbackInfoReturnable<Boolean> cir) {
        MinecartHopper self = (MinecartHopper) (Object) this;
        if (!ZoneBoundaryGuard.INSTANCE.allowHopperSuck(self.level(), self)) {
            cir.setReturnValue(false);
        }
    }
}
