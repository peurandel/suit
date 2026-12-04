package prd.minecraft.suit.zone.mixin

import net.minecraft.core.BlockPos
import net.minecraft.core.Direction
import net.minecraft.world.level.Level
import net.minecraft.world.level.block.piston.PistonStructureResolver
import org.spongepowered.asm.mixin.Final
import org.spongepowered.asm.mixin.Mixin
import org.spongepowered.asm.mixin.Shadow
import org.spongepowered.asm.mixin.injection.At
import org.spongepowered.asm.mixin.injection.Inject
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable
import prd.minecraft.suit.zone.world.ZoneBoundaryGuard

/**
 * Blocks piston pushing/pulling across protected zone boundaries while shadowing `pistonDirection`
 * so retracting sticky pistons flush inside a zone border never falsely check the cell behind the piston (`C-2`, `INV-ZONE-001`).
 */
@Mixin(PistonStructureResolver::class)
abstract class ZonePistonMixin {
    @Shadow
    @Final
    private lateinit var level: Level

    @Shadow
    @Final
    private lateinit var pistonPos: BlockPos

    @Shadow
    @Final
    private lateinit var pistonDirection: Direction

    @Shadow
    @Final
    private lateinit var pushDirection: Direction

    @Shadow
    @Final
    private lateinit var toPush: MutableList<BlockPos>

    @Shadow
    @Final
    private lateinit var toDestroy: MutableList<BlockPos>

    @Inject(method = ["resolve"], at = [At("RETURN")], cancellable = true)
    private fun suitBlockCrossBoundaryPiston(cir: CallbackInfoReturnable<Boolean>) {
        if (!cir.returnValue) return
        if (!ZoneBoundaryGuard.allowPistonMove(level, pistonPos, pistonDirection, pushDirection, toPush, toDestroy)) {
            toPush.clear()
            toDestroy.clear()
            cir.setReturnValue(false)
        }
    }
}
