package prd.minecraft.suit.zone.mixin

import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.entity.LivingEntity
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.consume_effects.TeleportRandomlyConsumeEffect
import net.minecraft.world.level.Level
import org.spongepowered.asm.mixin.Mixin
import org.spongepowered.asm.mixin.injection.At
import org.spongepowered.asm.mixin.injection.Inject
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable
import prd.minecraft.suit.zone.world.ZoneBoundaryGuard

/**
 * Blocks chorus fruit random teleportation when inside or adjacent to restricted/no-teleport zones (`C-2`, `INV-ZONE-001`).
 */
@Mixin(TeleportRandomlyConsumeEffect::class)
abstract class ZoneChorusMixin {
    @Inject(method = ["apply"], at = [At("HEAD")], cancellable = true)
    private fun suitBlockZoneChorusTeleport(
        level: Level,
        stack: ItemStack,
        entity: LivingEntity,
        cir: CallbackInfoReturnable<Boolean>
    ) {
        if (level.isClientSide) return
        val player = entity as? ServerPlayer ?: return
        val self = this as Any as TeleportRandomlyConsumeEffect
        if (!ZoneBoundaryGuard.allowChorusTeleport(player, self.diameter())) {
            cir.setReturnValue(false)
        }
    }
}
