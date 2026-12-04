package prd.minecraft.suit.zone.mixin

import net.minecraft.core.BlockPos
import net.minecraft.core.Direction
import net.minecraft.world.level.BlockGetter
import net.minecraft.world.level.LevelAccessor
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.level.material.FlowingFluid
import net.minecraft.world.level.material.FluidState
import org.spongepowered.asm.mixin.Mixin
import org.spongepowered.asm.mixin.injection.At
import org.spongepowered.asm.mixin.injection.Inject
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable
import prd.minecraft.suit.zone.world.ZoneBoundaryGuard

/**
 * Blocks lava/water fluid flow across protected zone boundaries before either `canMaybePassThrough` or `spreadTo`
 * mutates destination blocks (`C-2`, `INV-ZONE-001`).
 */
@Mixin(FlowingFluid::class)
abstract class ZoneFluidMixin {
    @Inject(method = ["canMaybePassThrough"], at = [At("HEAD")], cancellable = true)
    private fun suitBlockCrossBoundaryFluidPass(
        level: BlockGetter,
        fromPos: BlockPos,
        fromBlockState: BlockState,
        direction: Direction,
        toPos: BlockPos,
        toBlockState: BlockState,
        toFluidState: FluidState,
        cir: CallbackInfoReturnable<Boolean>
    ) {
        if (level is LevelAccessor && !ZoneBoundaryGuard.allowFluidFlow(level, fromPos, toPos)) {
            cir.setReturnValue(false)
        }
    }

    @Inject(method = ["spreadTo"], at = [At("HEAD")], cancellable = true)
    private fun suitBlockCrossBoundaryFluid(
        level: LevelAccessor,
        pos: BlockPos,
        blockState: BlockState,
        direction: Direction,
        fluidState: FluidState,
        ci: CallbackInfo
    ) {
        val fromPos = pos.relative(direction.opposite)
        if (!ZoneBoundaryGuard.allowFluidFlow(level, fromPos, pos)) {
            ci.cancel()
        }
    }
}
