package prd.minecraft.suit.zone.mixin

import net.minecraft.core.BlockPos
import net.minecraft.world.level.Level
import net.minecraft.world.level.block.SpongeBlock
import org.spongepowered.asm.mixin.Mixin
import org.spongepowered.asm.mixin.injection.At
import org.spongepowered.asm.mixin.injection.Inject
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo
import prd.minecraft.suit.zone.world.ZoneBoundaryGuard

/**
 * Prevents sponges placed outside a protected zone from draining water across zone boundaries (`M-15`).
 */
@Mixin(SpongeBlock::class)
abstract class ZoneSpongeMixin {
    @Inject(method = ["tryAbsorbWater"], at = [At("HEAD")], cancellable = true)
    private fun suitBlockCrossBoundarySponge(
        level: Level,
        pos: BlockPos,
        ci: CallbackInfo
    ) {
        if (!ZoneBoundaryGuard.allowSpongeAbsorb(level, pos)) {
            ci.cancel()
        }
    }
}
