package prd.minecraft.suit.zone.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.item.FallingBlockEntity;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import prd.minecraft.suit.zone.world.ZoneBoundaryGuard;

import java.util.Objects;

/**
 * Prevents sand/gravel/concrete/anvil `FallingBlockEntity` landing from placing blocks inside protected zones
 * or active/grace exclusive leases (`M-15`). Denied blocks fall through to vanilla's item-drop branch cleanly.
 */
@Mixin(FallingBlockEntity.class)
public abstract class ZoneFallingBlockMixin {
    @WrapOperation(
        method = "tick",
        at = @At(
            value = "INVOKE",
            target = "Lnet/minecraft/world/level/Level;setBlockAndUpdate(Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/block/state/BlockState;)Z"
        )
    )
    private boolean suitBlockProtectedFallingBlockLanding(
        Level level,
        BlockPos pos,
        BlockState state,
        Operation<Boolean> original
    ) {
        FallingBlockEntity self = (FallingBlockEntity) (Object) this;
        if (Objects.equals(state, self.getBlockState()) && !ZoneBoundaryGuard.allowMobGriefBlock(level, pos)) {
            return false;
        }
        return original.call(level, pos, state);
    }
}
