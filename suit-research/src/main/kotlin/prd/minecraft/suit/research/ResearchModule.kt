package prd.minecraft.suit.research

import net.minecraft.server.MinecraftServer
import prd.minecraft.suit.core.CoreModuleBootstrap
import prd.minecraft.suit.core.module.ModuleMigrationSpec
import prd.minecraft.suit.core.module.ModuleTier
import prd.minecraft.suit.core.module.ResearchGate
import prd.minecraft.suit.core.module.SuitModuleBootstrap
import prd.minecraft.suit.core.module.SuitModuleContext
import prd.minecraft.suit.core.module.registerCapability
import prd.minecraft.suit.database.DatabaseHandle
import prd.minecraft.suit.mothership.MothershipModule

/**
 * Runtime holder for `:suit-research` lock-free snapshot cache.
 */
object ResearchRuntime {
    val snapshotCache: ResearchSnapshotCache = ResearchSnapshotCache()
}

/**
 * Marker metadata for the `:suit-research` Service JAR module (`ADR-017`, `ADR-018`, `ADR-020` M3).
 */
object ResearchModule {
    const val MODULE_ID: String = "suit-research"

    val requiredModules: List<String> = listOf(
        CoreModuleBootstrap.MODULE_ID,
        MothershipModule.MODULE_ID
    )

    val MIGRATION_SPEC = ModuleMigrationSpec(
        moduleId = MODULE_ID,
        historyTable = "flyway_history_research",
        location = "classpath:db/migration/research",
        legacyBaselineVersion = null
    )
}

/**
 * Fabric `suit:module` entrypoint for `:suit-research` (`ADR-017`, `ADR-018`, `INV-RES-001`).
 */
class ResearchModuleBootstrap : SuitModuleBootstrap {
    override val moduleId: String = ResearchModule.MODULE_ID
    override val tier: ModuleTier = ModuleTier.SERVICE
    override val requiredModules: List<String> = ResearchModule.requiredModules
    override val migrationSpec: ModuleMigrationSpec = ResearchModule.MIGRATION_SPEC
    override val failClosedInProdOnPreloadFailure: Boolean = true

    override fun onInitialize(context: SuitModuleContext) {
        context.capabilities.registerCapability<ResearchGate>(ResearchRuntime.snapshotCache)
    }

    override suspend fun onPreloadDatabase(handle: DatabaseHandle, prodMode: Boolean) {
        ResearchRuntime.snapshotCache.refresh(handle)
    }

    override fun onServerStoppingAfterDrain(server: MinecraftServer, context: SuitModuleContext) {
        ResearchRuntime.snapshotCache.reset()
    }
}
