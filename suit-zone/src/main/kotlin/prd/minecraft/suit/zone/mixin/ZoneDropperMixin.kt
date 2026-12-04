package prd.minecraft.suit.zone.mixin

import net.minecraft.core.BlockPos
import net.minecraft.server.level.ServerLevel
import net.minecraft.world.level.block.DispenserBlock
import net.minecraft.world.level.block.DropperBlock
import net.minecraft.world.level.block.state.BlockState
import org.spongepowered.asm.mixin.Mixin
import org.spongepowered.asm.mixin.injection.At
import org.spongepowered.asm.mixin.injection.Inject
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo
import prd.minecraft.suit.zone.world.ZoneBoundaryGuard

/**
 * Blocks droppers placed outside a protected zone or `EVICTION_GRACE` subzone from pushing items
 * across zone boundaries (`H-13`, `INV-ZONE-001`, `INV-ZONE-005`).
 */
@Mixin(DropperBlock::class)
abstract class ZoneDropperMixin {
    @Inject(method = ["dispenseFrom"], at = [At("HEAD")], cancellable = true)
    private fun suitBlockCrossBoundaryDropper(
        level: ServerLevel,
        state: BlockState,
        pos: BlockPos,
        ci: CallbackInfo
    ) {
        if (!state.hasProperty(DispenserBlock.FACING)) return
        val facing = state.getValue(DispenserBlock.FACING)
        val targetPos = pos.relative(facing)
        if (!ZoneBoundaryGuard.allowDispenser(level, pos, targetPos)) {
            ci.cancel()
        }
    }
}
