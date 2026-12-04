package prd.minecraft.suit.exosuit.mixin

import net.minecraft.server.level.ServerLevel
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.damagesource.DamageSource
import net.minecraft.world.entity.LivingEntity
import org.spongepowered.asm.mixin.Mixin
import org.spongepowered.asm.mixin.injection.At
import org.spongepowered.asm.mixin.injection.ModifyVariable
import prd.minecraft.suit.exosuit.SuitDefenseMitigation

/**
 * Applies ADR-011 exosuit ballistic/explosion mitigation directly to `LivingEntity.hurtServer`'s
 * `amount` parameter right before `applyItemBlocking` (`H-3`, `H-18`).
 *
 * Combat/PvP activity tagging is handled independently by `suit-core` (`CoreCombatTagMixin`).
 */
@Mixin(LivingEntity::class)
abstract class ExosuitDamageMitigationMixin {
    @ModifyVariable(
        method = ["hurtServer"],
        at = [
            At(
                value = "INVOKE",
                target = "Lnet/minecraft/world/entity/LivingEntity;applyItemBlocking(Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/world/damagesource/DamageSource;F)F"
            )
        ],
        argsOnly = true,
        ordinal = 0
    )
    private fun suitMitigateIncomingDamage(
        amount: Float,
        level: ServerLevel,
        damageSource: DamageSource
    ): Float {
        val self = this as Any
        if (self !is ServerPlayer || amount <= 0.0f) return amount
        return SuitDefenseMitigation.mitigateIncomingDamage(self, damageSource, amount)
    }
}
