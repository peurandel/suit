package prd.minecraft.suit.mothership

import prd.minecraft.suit.config.DynamicParameterRegistry
import prd.minecraft.suit.config.MothershipSafezoneConfig
import prd.minecraft.suit.config.SystemParameterSnapshot
import prd.minecraft.suit.core.CoreModuleBootstrap
import prd.minecraft.suit.core.module.ModuleTier
import prd.minecraft.suit.core.module.SuitModuleBootstrap
import prd.minecraft.suit.core.module.SuitModuleContext
import prd.minecraft.suit.core.module.registerCapability
import prd.minecraft.suit.core.persistence.MothershipTreasuryPort
import prd.minecraft.suit.vessel.VesselCoreModule
import prd.minecraft.suit.zone.VirtualMothershipFallback
import prd.minecraft.suit.zone.ZoneProtectionModule

/**
 * Logical coordinate-based Mothership Safezone protection (`ADR-010`, `ADR-016`, `ADR-018`).
 * Reads live configuration lock-free from [DynamicParameterRegistry.snapshot] and uses
 * squared-distance (`d^2`) evaluation without sqrt for 20 TPS efficiency.
 */
object MothershipSafezone {
    @Volatile
    private var cachedEntry: Pair<SystemParameterSnapshot, VirtualMothershipFallback>? = null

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
        VesselCoreModule.bindVirtualSafezoneFallback {
            val params = DynamicParameterRegistry.snapshot()
            val entry = cachedEntry
            if (entry != null && entry.first === params) {
                return@bindVirtualSafezoneFallback entry.second
            }
            val cfg = params.safezone
            val built = VirtualMothershipFallback(
                enabled = cfg.enabled,
                dimensionId = cfg.dimensionId,
                centerX = cfg.centerX,
                centerZ = cfg.centerZ,
                radius = cfg.radius,
                protectBlocks = params.safezoneProtectBlocks
            )
            cachedEntry = params to built
            built
        }
    }
}

object MothershipModule {
    const val MODULE_ID: String = "suit-mothership"

    val requiredModules: List<String> = listOf(
        CoreModuleBootstrap.MODULE_ID,
        ZoneProtectionModule.MODULE_ID,
        VesselCoreModule.MODULE_ID
    )

    val MIGRATION_SPEC = prd.minecraft.suit.core.module.ModuleMigrationSpec(
        moduleId = MODULE_ID,
        historyTable = "flyway_history_mothership",
        location = "classpath:db/migration/mothership"
    )
}

/**
 * Fabric `suit:module` entrypoint for `:suit-mothership` (`ADR-017`, `ADR-018`).
 */
class MothershipModuleBootstrap : SuitModuleBootstrap {
    override val moduleId: String = MothershipModule.MODULE_ID
    override val tier: ModuleTier = ModuleTier.SERVICE
    override val requiredModules: List<String> = MothershipModule.requiredModules
    override val migrationSpec = MothershipModule.MIGRATION_SPEC

    override fun onInitialize(context: SuitModuleContext) {
        MothershipSafezone.register()
        val hub = InMemoryMothershipHubService().apply {
            mountService(MothershipHubMount(MothershipHubServiceKind.COUNCIL, MothershipModule.MODULE_ID, "모선 의회", "/hub council"))
            mountService(MothershipHubMount(MothershipHubServiceKind.SHIPYARD, MothershipModule.MODULE_ID, "모선 조선소", "/hub shipyard"))
        }
        context.capabilities.registerCapability<MothershipHubService>(hub)
        context.capabilities.registerCapability<MothershipTreasuryPort>(LazyMothershipTreasuryPort)
        context.capabilities.registerCapability<prd.minecraft.suit.core.persistence.CouncilOpsReviewPort>(LazyCouncilOpsReviewPort)
    }

    override fun onRegisterCommands(
        dispatcher: com.mojang.brigadier.CommandDispatcher<net.minecraft.commands.CommandSourceStack>,
        context: SuitModuleContext
    ) {
        MothershipCommand.register(context)
    }
}
