package prd.minecraft.suit.mixin

import net.minecraft.core.BlockPos
import net.minecraft.core.Direction
import net.minecraft.world.level.LevelAccessor
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.level.material.FlowingFluid
import net.minecraft.world.level.material.FluidState
import org.spongepowered.asm.mixin.Mixin
import org.spongepowered.asm.mixin.injection.At
import org.spongepowered.asm.mixin.injection.Inject
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo
import prd.minecraft.suit.world.ZoneBoundaryGuard

/**
 * Blocks lava/water fluid flow across protected zone boundaries (`C-2`, `INV-ZONE-001`).
 */
@Mixin(FlowingFluid::class)
abstract class ZoneFluidMixin {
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
