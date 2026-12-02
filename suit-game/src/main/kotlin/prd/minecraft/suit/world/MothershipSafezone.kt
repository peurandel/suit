package prd.minecraft.suit.world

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
        // Phase 3P Stage 2 (ADR-016): MothershipSafezone rules are now enforced uniformly by
        // ZoneEnforcementController + ZoneRuntime (including full C-2/H-10 boundary hardening),
        // with automatic virtual fallback to `mothership.safezone.*` when no DB MOTHERSHIP zone exists.
        ZoneEnforcementController.bindMothershipFallbackBridge()
    }
}
