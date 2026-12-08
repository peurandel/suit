package prd.minecraft.suit.vessel

import prd.minecraft.suit.core.CoreModuleBootstrap
import prd.minecraft.suit.core.module.ModuleTier
import prd.minecraft.suit.core.module.SuitModuleBootstrap
import prd.minecraft.suit.social.SocialModule
import prd.minecraft.suit.zone.VirtualMothershipFallback
import prd.minecraft.suit.zone.ZoneProtectionModule
import prd.minecraft.suit.zone.ZoneRuntime

/**
 * Shared vessel foundation module (`ADR-017`, `ADR-018`).
 * Hosts vessel-level ports extended by both `suit-mothership` and future `suit-guild-ships`.
 */
object VesselCoreModule {
    const val MODULE_ID: String = "suit-vessel-core"

    val requiredModules: List<String> = listOf(
        CoreModuleBootstrap.MODULE_ID,
        SocialModule.MODULE_ID,
        ZoneProtectionModule.MODULE_ID
    )

    val MIGRATION_SPEC = prd.minecraft.suit.core.module.ModuleMigrationSpec(
        moduleId = MODULE_ID,
        historyTable = "flyway_history_vessel",
        location = "classpath:db/migration/vessel"
    )

    /**
     * Binds a virtual safezone fallback provider onto `suit-zone`'s lock-free snapshot cache.
     */
    fun bindVirtualSafezoneFallback(provider: () -> VirtualMothershipFallback?) {
        ZoneRuntime.snapshotCache.setVirtualMothershipProvider(provider)
    }
}

class VesselCoreBootstrap : SuitModuleBootstrap {
    override val moduleId: String = VesselCoreModule.MODULE_ID
    override val tier: ModuleTier = ModuleTier.SERVICE
    override val requiredModules: List<String> = VesselCoreModule.requiredModules
    override val migrationSpec = VesselCoreModule.MIGRATION_SPEC

    override fun onRegisterCommands(
        dispatcher: com.mojang.brigadier.CommandDispatcher<net.minecraft.commands.CommandSourceStack>,
        context: prd.minecraft.suit.core.module.SuitModuleContext
    ) {
        VesselCommand.register()
    }
}
