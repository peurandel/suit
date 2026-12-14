package prd.minecraft.suit.mothership

import prd.minecraft.suit.config.DynamicParameterRegistry
import prd.minecraft.suit.config.SystemParameterSnapshot
import prd.minecraft.suit.core.CoreModuleBootstrap
import prd.minecraft.suit.core.module.ModuleTier
import prd.minecraft.suit.core.module.SuitModuleBootstrap
import prd.minecraft.suit.core.module.SuitModuleContext
import prd.minecraft.suit.core.module.getCapability
import prd.minecraft.suit.core.module.registerCapability
import prd.minecraft.suit.core.persistence.MothershipTreasuryPort
import prd.minecraft.suit.vessel.VesselCoreModule
import prd.minecraft.suit.zone.VirtualMothershipFallback
import prd.minecraft.suit.zone.ZoneProtectionModule

/**
 * Virtual Mothership Safezone fallback coordinates (read lock-free from [SystemParameterSnapshot]).
 */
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

    companion object {
        fun from(snapshot: SystemParameterSnapshot): MothershipSafezoneConfig = MothershipSafezoneConfig(
            enabled = snapshot.booleanOr("mothership.safezone.enabled", true),
            dimensionId = snapshot.stringOr("mothership.safezone.dimension_id", "minecraft:overworld"),
            centerX = snapshot.doubleOr("mothership.safezone.center_x", 0.0),
            centerZ = snapshot.doubleOr("mothership.safezone.center_z", 0.0),
            radius = snapshot.doubleOr("mothership.safezone.radius", 64.0)
        )
    }
}

val SystemParameterSnapshot.mothershipSafezone: MothershipSafezoneConfig
    get() = MothershipSafezoneConfig.from(this)

val SystemParameterSnapshot.safezoneProtectBlocks: Boolean
    get() = booleanOr("mothership.safezone.protect_blocks", false)

/**
 * Logical coordinate-based Mothership Safezone protection (`ADR-010`, `ADR-016`, `ADR-018`).
 * Reads live configuration lock-free from [DynamicParameterRegistry.snapshot] and uses
 * squared-distance (`d^2`) evaluation without sqrt for 20 TPS efficiency.
 */
object MothershipSafezone {
    @Volatile
    private var cachedEntry: Pair<SystemParameterSnapshot, VirtualMothershipFallback>? = null

    fun currentConfig(): MothershipSafezoneConfig = DynamicParameterRegistry.snapshot().mothershipSafezone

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
            val cfg = params.mothershipSafezone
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
        MothershipSuitShowroomRuntime.register()
        val hub = InMemoryMothershipHubService().apply {
            mountService(MothershipHubMount(MothershipHubServiceKind.COUNCIL, MothershipModule.MODULE_ID, "모선 의회", "/hub council"))
            mountService(MothershipHubMount(MothershipHubServiceKind.SHIPYARD, MothershipModule.MODULE_ID, "모선 조선소", "/hub shipyard"))
            mountService(MothershipHubMount(MothershipHubServiceKind.SHOWROOM, MothershipModule.MODULE_ID, "모선 럭셔리 전시장", "/hub showroom"))
        }
        context.capabilities.registerCapability<MothershipHubService>(hub)
        context.capabilities.registerCapability<MothershipTreasuryPort>(LazyMothershipTreasuryPort)
        context.capabilities.registerCapability<prd.minecraft.suit.core.persistence.CouncilOpsReviewPort>(LazyCouncilOpsReviewPort)
        context.capabilities.registerCapability<prd.minecraft.suit.core.persistence.StaleDeliveryAuditor>(
            object : prd.minecraft.suit.core.persistence.StaleDeliveryAuditor {
                override val domainName: String = "mothership-starter-supply"

                override suspend fun findStaleDeliveries(
                    handle: prd.minecraft.suit.database.DatabaseHandle,
                    staleThresholdMinutes: Long
                ): List<prd.minecraft.suit.core.persistence.StaleDeliveryEntry> =
                    MothershipStarterSupplyGui.findStaleDeliveries(handle, staleThresholdMinutes)

                override suspend fun resolveStale(
                    handle: prd.minecraft.suit.database.DatabaseHandle,
                    recordId: String,
                    action: prd.minecraft.suit.core.persistence.StaleResolutionAction,
                    actorUuid: java.util.UUID?,
                    reason: String,
                    minAgeMinutes: Long
                ): prd.minecraft.suit.core.persistence.StaleResolutionOutcome {
                    val id = runCatching { java.util.UUID.fromString(recordId.trim()) }.getOrNull()
                        ?: return prd.minecraft.suit.core.persistence.StaleResolutionOutcome(false, "잘못된 보급 지급 UUID입니다: $recordId")
                    val treasuryPort = context.capabilities.getCapability<MothershipTreasuryPort>() ?: LazyMothershipTreasuryPort
                    return MothershipStarterSupplyGui.resolveStaleDelivery(
                        handle = handle,
                        treasuryPort = treasuryPort,
                        deliveryId = id,
                        action = action,
                        actorUuid = actorUuid,
                        reason = reason,
                        minAgeMinutes = minAgeMinutes
                    )
                }
            }
        )
    }

    override fun onRegisterCommands(
        dispatcher: com.mojang.brigadier.CommandDispatcher<net.minecraft.commands.CommandSourceStack>,
        context: SuitModuleContext
    ) {
        MothershipCommand.register(context)
    }

    override fun onServerStarted(server: net.minecraft.server.MinecraftServer, context: SuitModuleContext) {
        MothershipSuitShowroomRuntime.onServerStarted(server)
    }

    override fun onServerStoppingBeforeDrain(server: net.minecraft.server.MinecraftServer, context: SuitModuleContext) {
        MothershipSuitShowroomRuntime.onServerStopping(server)
    }

    override fun onServerStoppingAfterDrain(server: net.minecraft.server.MinecraftServer, context: SuitModuleContext) {
        MothershipStarterSupplyGui.clearInFlightForShutdown()
    }
}
