package prd.minecraft.suit.mixin

import net.minecraft.core.BlockPos
import net.minecraft.core.Direction
import net.minecraft.world.level.Level
import net.minecraft.world.level.LevelAccessor
import net.minecraft.world.level.LevelReader
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.level.material.FluidState
import net.minecraft.world.level.material.LavaFluid
import org.spongepowered.asm.mixin.Mixin
import org.spongepowered.asm.mixin.injection.At
import org.spongepowered.asm.mixin.injection.Inject
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable
import prd.minecraft.suit.world.ZoneBoundaryGuard

/**
 * Blocks vertical lava-to-stone casting (`LavaFluid.spreadTo` executes BEFORE `super.spreadTo`)
 * and lava random-tick fire ignition across protected zone boundaries (`C-2`, `INV-ZONE-001`).
 */
@Mixin(LavaFluid::class)
abstract class ZoneLavaMixin {
    @Inject(method = ["spreadTo"], at = [At("HEAD")], cancellable = true)
    private fun suitBlockLavaRoofCast(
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

    @Inject(method = ["isFlammable"], at = [At("HEAD")], cancellable = true)
    private fun suitBlockLavaZoneIgnition(
        level: LevelReader,
        pos: BlockPos,
        cir: CallbackInfoReturnable<Boolean>
    ) {
        if (level is Level && !ZoneBoundaryGuard.allowFireAt(level, pos)) {
            cir.setReturnValue(false)
        }
    }
}
