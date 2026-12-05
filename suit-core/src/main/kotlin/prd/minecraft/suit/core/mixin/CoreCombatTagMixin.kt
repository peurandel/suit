package prd.minecraft.suit.core.mixin

import net.minecraft.server.level.ServerLevel
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.damagesource.DamageSource
import net.minecraft.world.entity.LivingEntity
import net.minecraft.world.entity.OwnableEntity
import org.spongepowered.asm.mixin.Mixin
import org.spongepowered.asm.mixin.injection.At
import org.spongepowered.asm.mixin.injection.Inject
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable
import prd.minecraft.suit.core.SuitCoreRuntime
import prd.minecraft.suit.core.combat.CombatTagTracker
import prd.minecraft.suit.core.event.CombatActivityEvent

/**
 * Records general and PvP-only combat activity in [CombatTagTracker] whenever `LivingEntity.hurtServer`
 * actually lands damage (`returnValue == true`, `H-2`, `ADR-016`, `ADR-017`).
 *
 * Lives in `suit-core` so `suit-zone` safezone flee prevention works even when `suit-exosuit` is absent (`INV-MOD-001`).
 */
@Mixin(LivingEntity::class)
abstract class CoreCombatTagMixin {
    @Inject(method = ["hurtServer"], at = [At("RETURN")])
    private fun suitCoreRecordCombatTagOnHurt(
        level: ServerLevel,
        damageSource: DamageSource,
        amount: Float,
        cir: CallbackInfoReturnable<Boolean>
    ) {
        if (!cir.returnValue) return
        val nowMs = CombatTagTracker.monotonicMillis()
        val self = this as Any
        val victim = self as? ServerPlayer
        if (victim != null) {
            CombatTagTracker.recordCombatActivity(victim.uuid, nowMs)
        }
        val attacker = (damageSource.entity as? ServerPlayer)
            ?: ((damageSource.entity as? OwnableEntity)?.owner as? ServerPlayer)
        val isPvp = victim != null && attacker != null && victim !== attacker
        if (attacker != null) {
            CombatTagTracker.recordCombatActivity(attacker.uuid, nowMs)
            // PvP-only combat tag for safezone flee prevention (never triggered by fall/hunger/drowning/PvE!)
            if (isPvp) {
                CombatTagTracker.recordPvpCombatActivity(victim.uuid, nowMs)
                CombatTagTracker.recordPvpCombatActivity(attacker.uuid, nowMs)
            }
        }
        if (victim != null || attacker != null) {
            SuitCoreRuntime.events.postSync(
                CombatActivityEvent(
                    victimUuid = victim?.uuid,
                    attackerUuid = attacker?.uuid,
                    isPvp = isPvp,
                    timestampMs = nowMs
                )
            )
        }
    }
}
