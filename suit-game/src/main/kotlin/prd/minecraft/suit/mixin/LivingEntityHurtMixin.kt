package prd.minecraft.suit.mixin

import net.minecraft.server.level.ServerLevel
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.damagesource.DamageSource
import net.minecraft.world.entity.LivingEntity
import org.spongepowered.asm.mixin.Mixin
import org.spongepowered.asm.mixin.injection.At
import org.spongepowered.asm.mixin.injection.Inject
import org.spongepowered.asm.mixin.injection.ModifyVariable
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable
import prd.minecraft.suit.exosuit.SuitDefenseMitigation
import prd.minecraft.suit.exosuit.SuitFlightController

/**
 * Applies ADR-011 exosuit ballistic/explosion mitigation directly to `LivingEntity.hurtServer`'s
 * `amount` parameter (`H-3`) instead of cancelling `ALLOW_DAMAGE` and recursing (which previously
 * caused `hurtOrSimulate() == false` on arrows/tridents, deflecting arrows and granting immunity to
 * Flame/Punch/Potion/Piercing/Channeling).
 *
 * Also records H-2 combat/damage activity when `hurtServer` actually lands damage (`returnValue == true`).
 */
@Mixin(LivingEntity::class)
abstract class LivingEntityHurtMixin {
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

    @Inject(method = ["hurtServer"], at = [At("RETURN")])
    private fun suitRecordCombatTagOnHurt(
        level: ServerLevel,
        damageSource: DamageSource,
        amount: Float,
        cir: CallbackInfoReturnable<Boolean>
    ) {
        if (!cir.returnValue) return
        val nowMs = System.currentTimeMillis()
        val self = this as Any
        if (self is ServerPlayer) {
            SuitFlightController.recordCombatActivity(self.uuid, nowMs)
        }
        val attacker = (damageSource.entity as? ServerPlayer)
            ?: ((damageSource.entity as? net.minecraft.world.entity.OwnableEntity)?.owner as? ServerPlayer)
        if (attacker != null) {
            SuitFlightController.recordCombatActivity(attacker.uuid, nowMs)
            // PvP-only combat tag for safezone flee prevention (never triggered by fall/hunger/drowning/PvE!)
            if (self is ServerPlayer && self !== attacker) {
                SuitFlightController.recordPvpCombatActivity(self.uuid, nowMs)
                SuitFlightController.recordPvpCombatActivity(attacker.uuid, nowMs)
            }
        }
    }
}
