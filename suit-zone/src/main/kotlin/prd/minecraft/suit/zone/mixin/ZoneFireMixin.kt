package prd.minecraft.suit.zone.mixin

import net.minecraft.core.BlockPos
import net.minecraft.server.level.ServerLevel
import net.minecraft.util.RandomSource
import net.minecraft.world.level.Level
import net.minecraft.world.level.LevelReader
import net.minecraft.world.level.block.FireBlock
import net.minecraft.world.level.block.state.BlockState
import org.spongepowered.asm.mixin.Mixin
import org.spongepowered.asm.mixin.injection.At
import org.spongepowered.asm.mixin.injection.Inject
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable
import prd.minecraft.suit.zone.world.ZoneBoundaryGuard

/**
 * Blocks fire spread (including fire placed outside a zone attempting to ignite blocks inside via 3x6x3 spread)
 * and block burnout inside protected zones (`C-2`, `INV-ZONE-001`).
 */
@Mixin(FireBlock::class)
abstract class ZoneFireMixin {
    @Inject(method = ["tick"], at = [At("HEAD")], cancellable = true)
    private fun suitBlockFireSpreadTick(
        state: BlockState,
        level: ServerLevel,
        pos: BlockPos,
        random: RandomSource,
        ci: CallbackInfo
    ) {
        if (!ZoneBoundaryGuard.allowFireAt(level, pos)) {
            ci.cancel()
        }
    }

    @Inject(method = ["checkBurnOut"], at = [At("HEAD")], cancellable = true)
    private fun suitBlockFireBurnOut(
        level: Level,
        pos: BlockPos,
        chance: Int,
        random: RandomSource,
        age: Int,
        ci: CallbackInfo
    ) {
        if (!ZoneBoundaryGuard.allowFireAt(level, pos)) {
            ci.cancel()
        }
    }

    @Inject(
        method = ["getIgniteOdds(Lnet/minecraft/world/level/LevelReader;Lnet/minecraft/core/BlockPos;)I"],
        at = [At("HEAD")],
        cancellable = true
    )
    private fun suitBlockCrossBoundaryFireIgniteOdds(
        level: LevelReader,
        pos: BlockPos,
        cir: CallbackInfoReturnable<Int>
    ) {
        if (level is Level && !ZoneBoundaryGuard.allowFireAt(level, pos)) {
            cir.setReturnValue(0)
        }
    }
}
