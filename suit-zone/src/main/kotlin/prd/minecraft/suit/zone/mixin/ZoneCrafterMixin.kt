package prd.minecraft.suit.zone.mixin

import net.minecraft.core.BlockPos
import net.minecraft.server.level.ServerLevel
import net.minecraft.world.level.block.CrafterBlock
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.level.block.state.properties.BlockStateProperties
import org.spongepowered.asm.mixin.Mixin
import org.spongepowered.asm.mixin.injection.At
import org.spongepowered.asm.mixin.injection.Inject
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo
import prd.minecraft.suit.zone.world.ZoneBoundaryGuard

/**
 * Blocks Crafter blocks placed outside a protected zone or `EVICTION_GRACE` subzone from ejecting/injecting
 * crafted items across zone boundaries (`H-13`, `INV-ZONE-001`, `INV-ZONE-005`).
 */
@Mixin(CrafterBlock::class)
abstract class ZoneCrafterMixin {
    @Inject(method = ["dispenseFrom"], at = [At("HEAD")], cancellable = true)
    private fun suitBlockCrossBoundaryCrafter(
        state: BlockState,
        level: ServerLevel,
        pos: BlockPos,
        ci: CallbackInfo
    ) {
        if (!state.hasProperty(BlockStateProperties.ORIENTATION)) return
        val facing = state.getValue(BlockStateProperties.ORIENTATION).front()
        val targetPos = pos.relative(facing)
        if (!ZoneBoundaryGuard.allowDispenser(level, pos, targetPos)) {
            ci.cancel()
        }
    }
}
