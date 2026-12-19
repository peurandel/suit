package prd.minecraft.suit.exosuit

import net.minecraft.server.level.ServerPlayer
import net.minecraft.tags.DamageTypeTags
import net.minecraft.world.damagesource.DamageSource
import net.minecraft.world.entity.EquipmentSlot
import prd.minecraft.suit.core.SuitCoreRuntime
import java.util.UUID

/**
 * Runtime enforcement for `ADR-011` armor module mitigations (`ballisticMitigation`, `explosionMitigation`)
 * and frame `recoilReduction`.
 *
 * - Pure deterministic calculation helpers operate without a live Minecraft server for unit testing.
 * - [mitigateIncomingDamage] is invoked directly from `LivingEntityHurtMixin` (`@ModifyVariable` on
 *   `LivingEntity.hurtServer` `amount`), avoiding `ALLOW_DAMAGE` cancellation+recursion so vanilla
 *   projectile hit handling (arrow stick-in, Flame, Punch, Tipped Arrows, Piercing, Channeling) stays intact (`H-3`).
 */
object SuitDefenseMitigation {
    /**
     * Computes post-mitigation ballistic/projectile damage (`0.0` .. `rawDamage`).
     * `ACOUSTIC_PULSE` explicitly bypasses spaced/ballistic armor mitigation per v1.1 design.
     */
    fun applyBallisticMitigation(
        rawDamage: Float,
        loadout: SuitPartLoadout?,
        bypassArmor: Boolean = false
    ): Float {
        if (!rawDamage.isFinite() || rawDamage <= 0.0f || bypassArmor || loadout == null) {
            return if (rawDamage.isFinite()) rawDamage.coerceAtLeast(0.0f) else rawDamage
        }
        val mitigation = loadout.ballisticMitigation.coerceIn(0.0, SuitAssemblyPolicy.MAX_BALLISTIC_MITIGATION)
        return (rawDamage * (1.0 - mitigation)).toFloat().coerceAtLeast(0.0f)
    }

    /**
     * Computes post-mitigation explosion damage (`0.0` .. `rawDamage`).
     */
    fun applyExplosionMitigation(
        rawDamage: Float,
        loadout: SuitPartLoadout?
    ): Float {
        if (!rawDamage.isFinite() || rawDamage <= 0.0f || loadout == null) {
            return if (rawDamage.isFinite()) rawDamage.coerceAtLeast(0.0f) else rawDamage
        }
        val mitigation = loadout.explosionMitigation.coerceIn(0.0, SuitAssemblyPolicy.MAX_EXPLOSION_MITIGATION)
        return (rawDamage * (1.0 - mitigation)).toFloat().coerceAtLeast(0.0f)
    }

    /**
     * Computes remaining backward recoil velocity impulse after applying frame + software `recoilReduction`.
     */
    fun computeRecoilVelocityScale(
        baseRecoilImpulse: Double,
        loadout: SuitPartLoadout?
    ): Double {
        if (!baseRecoilImpulse.isFinite() || baseRecoilImpulse <= 0.0) return 0.0
        val reduction = loadout?.recoilReduction?.coerceIn(0.0, SuitAssemblyPolicy.MAX_RECOIL_REDUCTION) ?: 0.0
        return (baseRecoilImpulse * (1.0 - reduction)).coerceAtLeast(0.0)
    }

    /**
     * Pure deterministic gate determining whether a worn carrier is allowed to grant armor mitigation
     * (`INV-CORE-ONCE` + `INV-CIPHER-KEY` + `M-5` equip warmup).
     * Returns null if missing, unauthorized/duplicate, cipher-locked, or still warming up.
     */
    fun resolveMitigationLoadout(
        carrier: SuitCarrierData?,
        isAuthorizedWearer: Boolean,
        heldKeyUuids: Set<UUID>,
        warmupRemainingMs: Long = 0L
    ): SuitPartLoadout? {
        if (carrier == null || carrier.destroyed || !isAuthorizedWearer) return null
        if (warmupRemainingMs > 0L) return null
        val loadout = carrier.loadout ?: return null
        if (!CipherKeyAuthorization.canOperateSuit(carrier.cipher, heldKeyUuids)) return null
        return loadout
    }

    /**
     * Resolves an active, duplicate-free, cipher-unlocked, warmed-up exosuit loadout for [player], or null otherwise.
     * Shared across `LivingEntityHurtMixin` mitigation and [SuitWeaponController] raycast hit mitigation.
     */
    fun resolveAuthorizedLoadout(player: ServerPlayer): SuitPartLoadout? {
        val chest = player.getItemBySlot(EquipmentSlot.CHEST)
        val carrier = SuitFlightController.getCachedWornCarrier(player, chest) ?: return null
        val isAuthorized = SuitFlightController.isActiveAuthorizedWearer(player, carrier.identity.suitUuid)
        if (!isAuthorized) return null
        val warmupRemaining = SuitFlightController.getRemainingEquipWarmupMs(player)
        if (warmupRemaining > 0L) return null
        val loadout = carrier.loadout ?: return null
        val requiredKey = carrier.cipher.encryptionUuid
        if (requiredKey != null && !SuitFlightController.hasCachedMatchingKey(player, requiredKey)) {
            return null
        }
        return loadout
    }

    /**
     * Direct in-place damage modifier invoked from `LivingEntityHurtMixin` (`H-3`).
     */
    fun mitigateIncomingDamage(
        player: ServerPlayer,
        damageSource: DamageSource,
        amount: Float
    ): Float {
        if (!amount.isFinite() || amount <= 0.0f) return amount
        val isExplosion = damageSource.`is`(DamageTypeTags.IS_EXPLOSION)
        val isProjectile = damageSource.`is`(DamageTypeTags.IS_PROJECTILE)
        if (!isExplosion && !isProjectile) return amount

        val loadout = resolveAuthorizedLoadout(player) ?: return amount
        return if (isExplosion) {
            applyExplosionMitigation(amount, loadout)
        } else {
            applyBallisticMitigation(amount, loadout)
        }
    }

    fun register() {
        SuitCoreRuntime.logger.info("SuitDefenseMitigation active via ExosuitDamageMitigationMixin (H-3 in-place damage mitigation)")
    }
}
