package prd.minecraft.suit.zone.mixin

import com.llamalad7.mixinextras.injector.wrapoperation.Operation
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation
import net.minecraft.core.BlockPos
import net.minecraft.core.Direction
import net.minecraft.server.level.ServerLevel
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
import prd.minecraft.suit.zone.world.ZoneBoundaryGuard

/**
 * Blocks vertical lava-to-stone casting (`LavaFluid.spreadTo` executes BEFORE `super.spreadTo`)
 * and ALL lava random-tick fire ignition paths (`hasFlammableNeighbours` and `isFlammable` -> `pos.above()`)
 * across protected zone boundaries (`C-2`, `H-16`, `INV-ZONE-001`).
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

    @WrapOperation(
        method = ["randomTick"],
        at = [At(
            value = "INVOKE",
            target = "Lnet/minecraft/server/level/ServerLevel;setBlockAndUpdate(Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/block/state/BlockState;)Z"
        )],
        require = 2
    )
    private fun suitBlockLavaRandomTickFirePlacement(
        level: ServerLevel,
        firePos: BlockPos,
        fireState: BlockState,
        original: Operation<Boolean>
    ): Boolean {
        if (!ZoneBoundaryGuard.allowFireAt(level, firePos)) {
            return false
        }
        return original.call(level, firePos, fireState)
    }

    @Inject(method = ["isFlammable"], at = [At("HEAD")], cancellable = true)
    private fun suitBlockLavaZoneIgnition(
        level: LevelReader,
        pos: BlockPos,
        cir: CallbackInfoReturnable<Boolean>
    ) {
        if (level is Level &&
            (!ZoneBoundaryGuard.allowFireAt(level, pos) || !ZoneBoundaryGuard.allowFireAt(level, pos.above()))
        ) {
            cir.setReturnValue(false)
        }
    }
}
