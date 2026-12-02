package prd.minecraft.suit.mixin

import net.minecraft.core.BlockPos
import net.minecraft.world.level.Level
import net.minecraft.world.level.block.HopperBlock
import net.minecraft.world.level.block.entity.Hopper
import net.minecraft.world.level.block.entity.HopperBlockEntity
import org.spongepowered.asm.mixin.Mixin
import org.spongepowered.asm.mixin.injection.At
import org.spongepowered.asm.mixin.injection.Inject
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable
import prd.minecraft.suit.world.ZoneBoundaryGuard

/**
 * Blocks cross-boundary hopper siphoning/injection and ALL hopper interaction with containers
 * inside `EVICTION_GRACE` (`WITHDRAW_ONLY`) subzones (`C-2`, `INV-ZONE-001`, `INV-ZONE-005`).
 */
@Mixin(HopperBlockEntity::class)
abstract class ZoneHopperMixin {
    companion object {
        @JvmStatic
        @Inject(method = ["ejectItems"], at = [At("HEAD")], cancellable = true)
        private fun suitBlockZoneHopperEject(
            level: Level,
            pos: BlockPos,
            hopper: HopperBlockEntity,
            cir: CallbackInfoReturnable<Boolean>
        ) {
            val state = hopper.blockState
            val facing = if (state.hasProperty(HopperBlock.FACING)) state.getValue(HopperBlock.FACING) else return
            val targetPos = pos.relative(facing)
            if (!ZoneBoundaryGuard.allowHopperTransfer(level, pos, targetPos)) {
                cir.setReturnValue(false)
            }
        }

        @JvmStatic
        @Inject(method = ["suckInItems"], at = [At("HEAD")], cancellable = true)
        private fun suitBlockZoneHopperSuck(
            level: Level,
            hopper: Hopper,
            cir: CallbackInfoReturnable<Boolean>
        ) {
            val hopperPos = BlockPos.containing(hopper.levelX, hopper.levelY, hopper.levelZ)
            val sourcePos = hopperPos.above()
            if (!ZoneBoundaryGuard.allowHopperTransfer(level, sourcePos, hopperPos)) {
                cir.setReturnValue(false)
            }
        }
    }
}
