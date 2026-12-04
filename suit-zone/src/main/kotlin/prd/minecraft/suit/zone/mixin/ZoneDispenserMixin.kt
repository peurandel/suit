package prd.minecraft.suit.zone.mixin

import net.minecraft.core.BlockPos
import net.minecraft.server.level.ServerLevel
import net.minecraft.world.level.block.DispenserBlock
import net.minecraft.world.level.block.state.BlockState
import org.spongepowered.asm.mixin.Mixin
import org.spongepowered.asm.mixin.injection.At
import org.spongepowered.asm.mixin.injection.Inject
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo
import prd.minecraft.suit.zone.world.ZoneBoundaryGuard

/**
 * Blocks dispensers placed outside a protected zone from dispensing lava, water, fire, TNT, shulker boxes,
 * wither skulls, or entities into the protected zone (`C-2`, `INV-ZONE-001`).
 */
@Mixin(DispenserBlock::class)
abstract class ZoneDispenserMixin {
    @Inject(method = ["dispenseFrom"], at = [At("HEAD")], cancellable = true)
    private fun suitBlockCrossBoundaryDispenser(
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
