package prd.minecraft.suit.exosuit

import net.fabricmc.fabric.api.entity.event.v1.ServerLivingEntityEvents
import net.minecraft.server.level.ServerPlayer
import net.minecraft.tags.DamageTypeTags
import net.minecraft.world.entity.EquipmentSlot
import prd.minecraft.suit.Suit
import java.util.UUID

/**
 * Runtime enforcement for `ADR-011` armor module mitigations (`ballisticMitigation`, `explosionMitigation`)
 * and frame `recoilReduction`.
 *
 * - Pure deterministic calculation helpers operate without a live Minecraft server for unit testing.
 * - Server-side `ALLOW_DAMAGE` hook applies projectile and explosion mitigation to players wearing
 *   an active, authorized, cipher-unlocked exosuit using a thread-local reentrancy guard.
 */
object SuitDefenseMitigation {
    private val reenteringMitigation = ThreadLocal.withInitial { false }

    /**
     * Computes post-mitigation ballistic/projectile damage (`0.0` .. `rawDamage`).
     * `ACOUSTIC_PULSE` explicitly bypasses spaced/ballistic armor mitigation per v1.1 design.
     */
    fun applyBallisticMitigation(
        rawDamage: Float,
        loadout: SuitPartLoadout?,
        bypassArmor: Boolean = false
    ): Float {
        if (rawDamage <= 0.0f || bypassArmor || loadout == null) return rawDamage.coerceAtLeast(0.0f)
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
        if (rawDamage <= 0.0f || loadout == null) return rawDamage.coerceAtLeast(0.0f)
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
        if (baseRecoilImpulse <= 0.0) return 0.0
        val reduction = loadout?.recoilReduction?.coerceIn(0.0, SuitAssemblyPolicy.MAX_RECOIL_REDUCTION) ?: 0.0
        return (baseRecoilImpulse * (1.0 - reduction)).coerceAtLeast(0.0)
    }

    /**
     * Pure deterministic gate determining whether a worn carrier is allowed to grant armor mitigation
     * (`INV-CORE-ONCE` + `INV-CIPHER-KEY`). Returns null if missing, unauthorized/duplicate, or cipher-locked.
     */
    fun resolveMitigationLoadout(
        carrier: SuitCarrierData?,
        isAuthorizedWearer: Boolean,
        heldKeyUuids: Set<UUID>
    ): SuitPartLoadout? {
        if (carrier == null || carrier.destroyed || !isAuthorizedWearer) return null
        val loadout = carrier.loadout ?: return null
        if (!CipherKeyAuthorization.canOperateSuit(carrier.cipher, heldKeyUuids)) return null
        return loadout
    }

    /**
     * Resolves an active, duplicate-free, cipher-unlocked exosuit loadout for [player], or null otherwise.
     * Shared across vanilla `ALLOW_DAMAGE` mitigation and [SuitWeaponController] raycast hit mitigation.
     */
    fun resolveAuthorizedLoadout(player: ServerPlayer): SuitPartLoadout? {
        val chest = player.getItemBySlot(EquipmentSlot.CHEST)
        val carrier = SuitCarrierCodec.readActiveFromStack(chest) ?: return null
        val isAuthorized = SuitFlightController.isActiveAuthorizedWearer(player, carrier.identity.suitUuid)
        val heldKeys = if (carrier.cipher.isEncrypted) CipherKeyAuthorization.collectHeldKeyUuids(player) else emptySet()
        return resolveMitigationLoadout(carrier, isAuthorized, heldKeys)
    }

    fun register() {
        ServerLivingEntityEvents.ALLOW_DAMAGE.register { entity, damageSource, amount ->
            if (reenteringMitigation.get()) return@register true
            if (entity !is ServerPlayer || amount <= 0.0f) return@register true

            val isExplosion = damageSource.`is`(DamageTypeTags.IS_EXPLOSION)
            val isProjectile = damageSource.`is`(DamageTypeTags.IS_PROJECTILE)
            if (!isExplosion && !isProjectile) return@register true

            val loadout = resolveAuthorizedLoadout(entity) ?: return@register true

            val mitigated = if (isExplosion) {
                applyExplosionMitigation(amount, loadout)
            } else {
                applyBallisticMitigation(amount, loadout)
            }
            if (mitigated >= amount - 0.01f) return@register true

            reenteringMitigation.set(true)
            try {
                if (mitigated > 0.0f) {
                    entity.hurtServer(entity.level(), damageSource, mitigated)
                }
            } finally {
                reenteringMitigation.set(false)
            }
            false
        }
        Suit.logger.info("Registered SuitDefenseMitigation listener for ballistic & explosion armor modules")
    }
}
