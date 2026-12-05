package prd.minecraft.suit.combat.mixin;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.LivingEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import prd.minecraft.suit.combat.CombatDamageContext;

/**
 * Projectile-only damage cooldown (i-frame) bypass for `:suit-combat` ballistic damage (`INV-CMB-002`).
 *
 * Minecraft 26.3 uses `LivingEntity.damageCooldownTime` + `lastHurt` inside `hurtServer` for the 10-tick i-frame.
 * Strictly active ONLY inside `CombatDamageContext.withBallisticDamage`:
 * - Temporarily clears `damageCooldownTime` before `LivingEntity.hurtServer` so rapid-fire SF projectiles
 *   register every shot.
 * - Restores the prior `damageCooldownTime` and `lastHurt` on return so vanilla melee/lava/fall i-frames
 *   are 100% preserved without interference.
 */
@Mixin(LivingEntity.class)
public abstract class CombatBallisticIframeMixin {

    @Shadow
    public int damageCooldownTime;

    @Shadow
    protected float lastHurt;

    @Unique
    private int suitSavedDamageCooldownTime = -1;

    @Unique
    private float suitSavedLastHurt = 0.0f;

    @Inject(method = "hurtServer", at = @At("HEAD"))
    private void suitCombatBypassIframeOnBallisticHead(
        ServerLevel level,
        DamageSource damageSource,
        float amount,
        CallbackInfoReturnable<Boolean> cir
    ) {
        if (!CombatDamageContext.isBallisticDamageActive()) {
            return;
        }
        this.suitSavedDamageCooldownTime = this.damageCooldownTime;
        this.suitSavedLastHurt = this.lastHurt;
        this.damageCooldownTime = 0;
    }

    @Inject(method = "hurtServer", at = @At("RETURN"))
    private void suitCombatRestoreIframeOnBallisticReturn(
        ServerLevel level,
        DamageSource damageSource,
        float amount,
        CallbackInfoReturnable<Boolean> cir
    ) {
        if (this.suitSavedDamageCooldownTime >= 0) {
            this.damageCooldownTime = this.suitSavedDamageCooldownTime;
            this.lastHurt = this.suitSavedLastHurt;
            this.suitSavedDamageCooldownTime = -1;
        }
    }
}
