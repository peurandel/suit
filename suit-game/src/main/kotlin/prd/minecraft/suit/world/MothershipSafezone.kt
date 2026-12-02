package prd.minecraft.suit.world

import net.fabricmc.fabric.api.entity.event.v1.ServerLivingEntityEvents
import net.fabricmc.fabric.api.event.player.PlayerBlockBreakEvents
import net.minecraft.ChatFormatting
import net.minecraft.network.chat.Component
import net.minecraft.server.level.ServerPlayer
import net.minecraft.server.permissions.Permissions
import prd.minecraft.suit.config.DynamicParameterRegistry

data class MothershipSafezoneConfig(
    val dimensionId: String = "minecraft:overworld",
    val centerX: Double = 0.0,
    val centerZ: Double = 0.0,
    val radius: Double = 64.0,
    val enabled: Boolean = true
) {
    val radiusSquared: Double = radius * radius

    init {
        require(dimensionId.isNotBlank()) { "dimensionId must not be blank" }
        require(centerX.isFinite()) { "centerX must be finite" }
        require(centerZ.isFinite()) { "centerZ must be finite" }
        require(radius >= 0.0 && radius.isFinite()) { "radius must be finite and non-negative" }
        require(radiusSquared.isFinite()) { "radiusSquared must be finite" }
    }
}

/**
 * Logical coordinate-based Mothership Safezone protection (Phase 2.5 data-driven).
 * Reads live configuration lock-free from [DynamicParameterRegistry.snapshot] and uses
 * squared-distance (`d^2`) evaluation without sqrt for 20 TPS efficiency.
 */
object MothershipSafezone {
    fun currentConfig(): MothershipSafezoneConfig = DynamicParameterRegistry.snapshot().safezone

    fun isInside(
        dimensionId: String,
        x: Double,
        z: Double,
        cfg: MothershipSafezoneConfig = currentConfig()
    ): Boolean {
        if (!cfg.enabled) return false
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

            // Protect players inside Mothership safezone from PvP and hostile entity attacks (allow self-damage).
            val attacker = damageSource.entity
            if (attacker != null && attacker !== entity) {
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

        // Optional dynamic safezone block-break protection (mothership.safezone.protect_blocks, default false)
        PlayerBlockBreakEvents.BEFORE.register { level, player, pos, _, _ ->
            if (player !is ServerPlayer) return@register true
            val snapshot = DynamicParameterRegistry.snapshot()
            if (!snapshot.safezoneProtectBlocks) return@register true
            val perms = player.createCommandSourceStack().permissions()
            if (perms.hasPermission(Permissions.COMMANDS_GAMEMASTER) || perms.hasPermission(Permissions.COMMANDS_ADMIN)) {
                return@register true
            }
            val dimId = level.dimension().identifier().toString()
            if (isInside(dimId, pos.x + 0.5, pos.z + 0.5, snapshot.safezone)) {
                player.sendOverlayMessage(
                    Component.literal("[Mothership] 모선 안전구역 내에서는 블록을 파괴할 수 없습니다.")
                        .withStyle(ChatFormatting.YELLOW)
                )
                return@register false
            }
            true
        }
    }
}
