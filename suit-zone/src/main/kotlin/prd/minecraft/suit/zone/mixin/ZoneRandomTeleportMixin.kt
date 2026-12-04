package prd.minecraft.suit.zone.mixin

import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.entity.LivingEntity
import net.minecraft.world.level.Level
import net.minecraft.world.level.block.state.BlockState
import org.spongepowered.asm.mixin.Mixin
import org.spongepowered.asm.mixin.injection.At
import org.spongepowered.asm.mixin.injection.Inject
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable
import prd.minecraft.suit.zone.world.ZoneBoundaryGuard
import java.util.function.Predicate

/**
 * Validates the exact post-vertical-descent 3D landing coordinates `(x, y, z)` of `LivingEntity.randomTeleport`
 * (`H-12`, `INV-ZONE-001`) so Chorus Fruit or other random teleports cannot land inside protected/restricted/combat-locked zones.
 */
@Mixin(LivingEntity::class)
abstract class ZoneRandomTeleportMixin {
    @Inject(method = ["checkPositionAndTeleport"], at = [At("HEAD")], cancellable = true)
    private fun suitValidateExactRandomTeleportLanding(
        x: Double,
        y: Double,
        z: Double,
        broadcastTeleportedStatus: Boolean,
        blockPredicate: Predicate<BlockState>,
        belowState: BlockState,
        level: Level,
        cir: CallbackInfoReturnable<Boolean>
    ) {
        if (level.isClientSide) return
        val player = (this as Any) as? ServerPlayer ?: return
        if (!ZoneBoundaryGuard.allowExactRandomTeleport(player, x, y, z)) {
            cir.setReturnValue(false)
        }
    }
}
