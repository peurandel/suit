package prd.minecraft.suit.zone.mixin

import net.minecraft.core.BlockPos
import net.minecraft.world.entity.item.FallingBlockEntity
import net.minecraft.world.level.Level
import net.minecraft.world.level.block.state.BlockState
import org.spongepowered.asm.mixin.Mixin
import org.spongepowered.asm.mixin.injection.At
import org.spongepowered.asm.mixin.injection.Redirect
import prd.minecraft.suit.zone.world.ZoneBoundaryGuard

/**
 * Prevents sand/gravel/concrete/anvil `FallingBlockEntity` landing from placing blocks inside protected zones
 * or active/grace exclusive leases (`M-15`). Denied blocks fall through to vanilla's item-drop branch cleanly.
 */
@Mixin(FallingBlockEntity::class)
abstract class ZoneFallingBlockMixin {
    @Redirect(
        method = ["tick"],
        at = [At(
            value = "INVOKE",
            target = "Lnet/minecraft/world/level/Level;setBlockAndUpdate(Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/block/state/BlockState;)Z"
        )]
    )
    private fun suitBlockProtectedFallingBlockLanding(
        level: Level,
        pos: BlockPos,
        state: BlockState
    ): Boolean {
        val self = this as Any as FallingBlockEntity
        if (state == self.blockState && !ZoneBoundaryGuard.allowMobGriefBlock(level, pos)) {
            return false
        }
        return level.setBlockAndUpdate(pos, state)
    }
}
