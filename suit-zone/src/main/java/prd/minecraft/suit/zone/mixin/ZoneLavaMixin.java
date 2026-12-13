package prd.minecraft.suit.zone.mixin;

import com.llamalad7.mixinextras.injector.v2.WrapWithCondition;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LevelAccessor;
import net.minecraft.world.level.LevelReader;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.material.LavaFluid;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import prd.minecraft.suit.zone.world.ZoneBoundaryGuard;

/**
 * Blocks vertical lava-to-stone casting (`LavaFluid.spreadTo` executes BEFORE `super.spreadTo`)
 * and ALL lava random-tick fire ignition paths (`hasFlammableNeighbours` and `isFlammable` -> `pos.above()`)
 * across protected zone boundaries (`C-2`, `H-16`, `INV-ZONE-001`).
 */
@Mixin(LavaFluid.class)
public abstract class ZoneLavaMixin {
    @Inject(method = "spreadTo", at = @At("HEAD"), cancellable = true)
    private void suitBlockLavaRoofCast(
        LevelAccessor level,
        BlockPos pos,
        BlockState blockState,
        Direction direction,
        FluidState fluidState,
        CallbackInfo ci
    ) {
        if (!ZoneBoundaryGuard.allowFluidFlow(level, pos.relative(direction.getOpposite()), pos)) {
            ci.cancel();
        }
    }

    @WrapWithCondition(
        method = "randomTick",
        at = @At(
            value = "INVOKE",
            target = "Lnet/minecraft/server/level/ServerLevel;setBlockAndUpdate(Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/block/state/BlockState;)Z"
        )
    )
    private boolean suitBlockLavaRandomTickFirePlacement(
        ServerLevel level,
        BlockPos firePos,
        BlockState fireState
    ) {
        return ZoneBoundaryGuard.allowFireAt(level, firePos);
    }

    @Inject(method = "isFlammable", at = @At("HEAD"), cancellable = true)
    private void suitBlockLavaZoneIgnition(
        LevelReader level,
        BlockPos pos,
        CallbackInfoReturnable<Boolean> cir
    ) {
        if (level instanceof Level world &&
            (!ZoneBoundaryGuard.allowFireAt(world, pos) || !ZoneBoundaryGuard.allowFireAt(world, pos.above()))
        ) {
            cir.setReturnValue(false);
        }
    }
}
