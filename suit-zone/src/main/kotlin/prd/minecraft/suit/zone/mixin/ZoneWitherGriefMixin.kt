package prd.minecraft.suit.zone.mixin

import net.minecraft.core.BlockPos
import net.minecraft.server.level.ServerLevel
import net.minecraft.world.entity.Entity
import net.minecraft.world.entity.boss.wither.WitherBoss
import org.spongepowered.asm.mixin.Mixin
import org.spongepowered.asm.mixin.injection.At
import org.spongepowered.asm.mixin.injection.Redirect
import prd.minecraft.suit.zone.world.ZoneBoundaryGuard

/**
 * Prevents Wither bosses from destroying blocks inside protected zones or active/grace exclusive leases (`M-15`).
 */
@Mixin(WitherBoss::class)
abstract class ZoneWitherGriefMixin {
    @Redirect(
        method = ["customServerAiStep"],
        at = [At(
            value = "INVOKE",
            target = "Lnet/minecraft/server/level/ServerLevel;destroyBlock(Lnet/minecraft/core/BlockPos;ZLnet/minecraft/world/entity/Entity;)Z"
        )]
    )
    private fun suitBlockWitherZoneGrief(
        level: ServerLevel,
        pos: BlockPos,
        dropBlock: Boolean,
        breakingEntity: Entity?
    ): Boolean {
        if (!ZoneBoundaryGuard.allowMobGriefBlock(level, pos)) {
            return false
        }
        return level.destroyBlock(pos, dropBlock, breakingEntity)
    }
}
