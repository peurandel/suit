package prd.minecraft.suit.world

import net.fabricmc.fabric.api.entity.event.v1.ServerLivingEntityEvents
import net.minecraft.ChatFormatting
import net.minecraft.network.chat.Component
import net.minecraft.server.level.ServerPlayer

data class MothershipSafezoneConfig(
    val dimensionId: String = "minecraft:overworld",
    val centerX: Double = 0.0,
    val centerZ: Double = 0.0,
    val radius: Double = 64.0
) {
    val radiusSquared: Double = radius * radius

    init {
        require(dimensionId.isNotBlank()) { "dimensionId must not be blank" }
        require(radius >= 0.0 && radius.isFinite()) { "radius must be finite and non-negative" }
    }
}

/**
 * Logical coordinate-based Mothership Safezone protection (Phase 2 MVP).
 * Uses squared-distance (`d^2`) evaluation without sqrt for 20 TPS efficiency.
 */
object MothershipSafezone {
    @Volatile
    var config: MothershipSafezoneConfig = MothershipSafezoneConfig()

    fun isInside(
        dimensionId: String,
        x: Double,
        z: Double,
        cfg: MothershipSafezoneConfig = config
    ): Boolean {
        if (dimensionId != cfg.dimensionId) return false
        val dx = x - cfg.centerX
        val dz = z - cfg.centerZ
        return (dx * dx + dz * dz) <= cfg.radiusSquared
    }

    fun register() {
        ServerLivingEntityEvents.ALLOW_DAMAGE.register { entity, damageSource, _ ->
            if (entity !is ServerPlayer) return@register true

            val dimId = entity.level().dimension().identifier().toString()
            if (!isInside(dimId, entity.x, entity.z)) {
                return@register true
            }

            // Protect players inside Mothership safezone from PvP and hostile entity attacks.
            val attacker = damageSource.entity
            if (attacker != null) {
                if (attacker is ServerPlayer) {
                    attacker.sendOverlayMessage(
                        Component.literal("[Mothership] 모선 안전구역 내에서는 공격할 수 없습니다.")
                            .withStyle(ChatFormatting.YELLOW)
                    )
                }
                return@register false
            }

            true
        }
    }
}
