package prd.minecraft.suit.exosuit.mixin

import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.damagesource.DamageSource
import org.spongepowered.asm.mixin.Mixin
import org.spongepowered.asm.mixin.injection.At
import org.spongepowered.asm.mixin.injection.Inject
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo
import prd.minecraft.suit.exosuit.SuitDeathListener

/**
 * Hooks [ServerPlayer.die] at `HEAD`, which executes strictly after cancellable
 * `ALLOW_DEATH` and totem checks and strictly before `dropAllDeathLoot`.
 */
@Mixin(ServerPlayer::class)
abstract class ServerPlayerDeathMixin {
    @Inject(method = ["die"], at = [At("HEAD")])
    private fun suitOnConfirmedDie(damageSource: DamageSource, ci: CallbackInfo) {
        @Suppress("CAST_NEVER_SUCCEEDS")
        SuitDeathListener.onConfirmedPlayerDeath(this as ServerPlayer, damageSource)
    }
}
