package prd.minecraft.suit.zone.mixin

import com.llamalad7.mixinextras.injector.wrapoperation.Operation
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation
import net.minecraft.core.BlockPos
import net.minecraft.server.level.ServerLevel
import net.minecraft.world.entity.Entity
import net.minecraft.world.level.ServerExplosion
import net.minecraft.world.phys.AABB
import org.spongepowered.asm.mixin.Mixin
import org.spongepowered.asm.mixin.Unique
import org.spongepowered.asm.mixin.injection.At
import org.spongepowered.asm.mixin.injection.Inject
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo
import prd.minecraft.suit.zone.world.ZoneBoundaryGuard
import java.util.UUID

/**
 * Filters explosion entity damage/knockback, block destruction, and explosion fire ignition against protected zones
 * (`C-2`, `H-10`, `INV-ZONE-001`) and feeds absorbed blasts into active Protoss Plasma Shields (`SHIELD_ENGAGED`)
 * once per root dome per explosion instance.
 */
@Mixin(ServerExplosion::class)
abstract class ZoneExplosionMixin {
    @Unique
    private val suitShieldedZonesHit: MutableSet<UUID> = HashSet()

    @WrapOperation(
        method = ["hurtEntities"],
        at = [At(
            value = "INVOKE",
            target = "Lnet/minecraft/server/level/ServerLevel;getEntities(Lnet/minecraft/world/entity/Entity;Lnet/minecraft/world/phys/AABB;)Ljava/util/List;"
        )]
    )
    private fun suitFilterExplodedEntities(
        level: ServerLevel,
        source: Entity?,
        aabb: AABB,
        original: Operation<List<Entity>>
    ): List<Entity> {
        val self = this as Any as ServerExplosion
        val center = self.center()
        val radius = self.radius().toDouble().coerceAtLeast(1.0)
        val maxDistSq = (radius * 2.0) * (radius * 2.0)
        val causer = self.indirectSourceEntity as? net.minecraft.server.level.ServerPlayer
        val raw = original.call(level, source, aabb)
        if (raw.isEmpty()) return raw
        val filtered = ArrayList<Entity>(raw.size)
        for (entity in raw) {
            val inBlastRange = !entity.ignoreExplosion(self) && entity.distanceToSqr(center) <= maxDistSq
            if (ZoneBoundaryGuard.allowExplosionEntity(level, center, entity, radius, suitShieldedZonesHit, inBlastRange, causer)) {
                filtered.add(entity)
            }
        }
        return filtered
    }

    @Inject(method = ["interactWithBlocks"], at = [At("HEAD")])
    private fun suitFilterExplodedBlocks(blocks: MutableList<BlockPos>, ci: CallbackInfo) {
        val self = this as Any as ServerExplosion
        val level = self.level()
        val center = self.center()
        val radius = self.radius().toDouble().coerceAtLeast(1.0)
        val causer = self.indirectSourceEntity as? net.minecraft.server.level.ServerPlayer
        blocks.removeIf { pos ->
            !ZoneBoundaryGuard.allowExplosionBlock(level, center, pos, radius, suitShieldedZonesHit, causer)
        }
    }

    @Inject(method = ["createFire"], at = [At("HEAD")])
    private fun suitFilterExplosionFire(blocks: MutableList<BlockPos>, ci: CallbackInfo) {
        val self = this as Any as ServerExplosion
        blocks.removeIf { pos -> !ZoneBoundaryGuard.allowFireAt(self.level(), pos) }
    }
}
