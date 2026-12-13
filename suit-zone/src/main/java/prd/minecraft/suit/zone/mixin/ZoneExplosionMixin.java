package prd.minecraft.suit.zone.mixin;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.ServerExplosion;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import prd.minecraft.suit.zone.world.ZoneBoundaryGuard;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * Filters explosion entity damage/knockback, block destruction, and explosion fire ignition against protected zones
 * (`C-2`, `H-10`, `INV-ZONE-001`) and feeds absorbed blasts into active Protoss Plasma Shields (`SHIELD_ENGAGED`)
 * once per root dome per explosion instance.
 */
@Mixin(ServerExplosion.class)
public abstract class ZoneExplosionMixin {
    @Unique
    private final Set<UUID> suitShieldedZonesHit = new HashSet<>();

    @ModifyExpressionValue(
        method = "hurtEntities",
        at = @At(
            value = "INVOKE",
            target = "Lnet/minecraft/server/level/ServerLevel;getEntities(Lnet/minecraft/world/entity/Entity;Lnet/minecraft/world/phys/AABB;)Ljava/util/List;"
        )
    )
    private List<Entity> suitFilterExplodedEntities(List<Entity> original) {
        return ZoneBoundaryGuard.filterExplosionEntities(
            (ServerExplosion) (Object) this,
            original,
            this.suitShieldedZonesHit
        );
    }

    @Inject(method = "interactWithBlocks", at = @At("HEAD"))
    private void suitFilterExplodedBlocks(List<BlockPos> blocks, CallbackInfo ci) {
        ZoneBoundaryGuard.filterExplosionBlocks((ServerExplosion) (Object) this, blocks, this.suitShieldedZonesHit);
    }

    @Inject(method = "createFire", at = @At("HEAD"))
    private void suitFilterExplosionFire(List<BlockPos> blocks, CallbackInfo ci) {
        ZoneBoundaryGuard.filterExplosionFire((ServerExplosion) (Object) this, blocks);
    }
}
