package prd.minecraft.suit.mixin

import net.minecraft.core.BlockPos
import net.minecraft.world.level.ServerExplosion
import org.spongepowered.asm.mixin.Mixin
import org.spongepowered.asm.mixin.injection.At
import org.spongepowered.asm.mixin.injection.Inject
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo
import prd.minecraft.suit.world.ZoneBoundaryGuard

/**
 * Filters explosion block destruction and explosion fire ignition against protected zones (`C-2`, `INV-ZONE-001`)
 * and feeds absorbed blasts into active Protoss Plasma Shields (`SHIELD_ENGAGED`).
 */
@Mixin(ServerExplosion::class)
abstract class ZoneExplosionMixin {
    @Inject(method = ["interactWithBlocks"], at = [At("HEAD")])
    private fun suitFilterExplodedBlocks(blocks: MutableList<BlockPos>, ci: CallbackInfo) {
        val self = this as Any as ServerExplosion
        val level = self.level()
        val center = self.center()
        val radius = self.radius().toDouble().coerceAtLeast(1.0)
        val shieldedZonesHit = HashSet<java.util.UUID>()
        blocks.removeIf { pos ->
            !ZoneBoundaryGuard.allowExplosionBlock(level, center, pos, radius, shieldedZonesHit)
        }
    }

    @Inject(method = ["createFire"], at = [At("HEAD")])
    private fun suitFilterExplosionFire(blocks: MutableList<BlockPos>, ci: CallbackInfo) {
        val self = this as Any as ServerExplosion
        blocks.removeIf { pos -> !ZoneBoundaryGuard.allowFireAt(self.level(), pos) }
    }
}
