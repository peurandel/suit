package prd.minecraft.suit.zone.mixin;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.entity.vehicle.minecart.MinecartHopper;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.HopperBlock;
import net.minecraft.world.level.block.entity.Hopper;
import net.minecraft.world.level.block.entity.HopperBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import prd.minecraft.suit.zone.world.ZoneBoundaryGuard;

/**
 * Blocks cross-boundary hopper siphoning/injection and ALL hopper interaction with containers
 * inside `EVICTION_GRACE` (`WITHDRAW_ONLY`) subzones (`C-2`, `INV-ZONE-001`, `INV-ZONE-005`).
 *
 * Written in Java because Sponge Mixin rejects Kotlin `companion object` non-private static `Companion` fields
 * when targeting static methods (`ejectItems`, `suckInItems`).
 */
@Mixin(value = HopperBlockEntity.class, priority = 500)
public abstract class ZoneHopperMixin {
    @Inject(method = "ejectItems", at = @At("HEAD"), cancellable = true)
    private static void suitBlockZoneHopperEject(
        Level level,
        BlockPos pos,
        HopperBlockEntity hopper,
        CallbackInfoReturnable<Boolean> cir
    ) {
        BlockState state = hopper.getBlockState();
        if (!state.hasProperty(HopperBlock.FACING)) {
            return;
        }
        Direction facing = state.getValue(HopperBlock.FACING);
        BlockPos targetPos = pos.relative(facing);
        if (!ZoneBoundaryGuard.INSTANCE.allowHopperTransfer(level, pos, targetPos)) {
            cir.setReturnValue(false);
        }
    }

    @Inject(method = "suckInItems", at = @At("HEAD"), cancellable = true)
    private static void suitBlockZoneHopperSuck(
        Level level,
        Hopper hopper,
        CallbackInfoReturnable<Boolean> cir
    ) {
        if (hopper instanceof MinecartHopper) {
            return;
        }
        if (!ZoneBoundaryGuard.INSTANCE.allowHopperSuck(level, hopper)) {
            cir.setReturnValue(false);
        }
    }
}
