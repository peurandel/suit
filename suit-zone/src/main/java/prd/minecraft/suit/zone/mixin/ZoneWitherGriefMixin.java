package prd.minecraft.suit.zone.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.boss.wither.WitherBoss;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import prd.minecraft.suit.zone.world.ZoneBoundaryGuard;

/**
 * Prevents Wither bosses from destroying blocks inside protected zones or active/grace exclusive leases (`M-15`).
 */
@Mixin(WitherBoss.class)
public abstract class ZoneWitherGriefMixin {
    @WrapOperation(
        method = "customServerAiStep",
        at = @At(
            value = "INVOKE",
            target = "Lnet/minecraft/server/level/ServerLevel;destroyBlock(Lnet/minecraft/core/BlockPos;ZLnet/minecraft/world/entity/Entity;)Z"
        )
    )
    private boolean suitBlockWitherZoneGrief(
        ServerLevel level,
        BlockPos pos,
        boolean dropBlock,
        Entity breakingEntity,
        Operation<Boolean> original
    ) {
        if (!ZoneBoundaryGuard.allowMobGriefBlock(level, pos)) {
            return false;
        }
        return original.call(level, pos, dropBlock, breakingEntity);
    }
}
