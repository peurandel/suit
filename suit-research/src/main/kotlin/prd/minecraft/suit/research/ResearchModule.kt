package prd.minecraft.suit.research

import kotlinx.coroutines.launch
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents
import net.minecraft.server.MinecraftServer
import prd.minecraft.suit.core.CoreModuleBootstrap
import prd.minecraft.suit.core.SuitCoreRuntime
import prd.minecraft.suit.core.module.ModuleMigrationSpec
import prd.minecraft.suit.core.module.ModuleTier
import prd.minecraft.suit.core.module.ResearchGate
import prd.minecraft.suit.core.module.SuitModuleBootstrap
import prd.minecraft.suit.core.module.SuitModuleContext
import prd.minecraft.suit.core.module.registerCapability
import prd.minecraft.suit.database.DatabaseHandle
import prd.minecraft.suit.database.DatabaseManager
import prd.minecraft.suit.mothership.MothershipModule
import java.util.concurrent.atomic.AtomicBoolean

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

    private val snapshotReconcileInFlight = AtomicBoolean(false)

    override fun onRegisterCommands(
        dispatcher: com.mojang.brigadier.CommandDispatcher<net.minecraft.commands.CommandSourceStack>,
        context: SuitModuleContext
    ) {
        ResearchCommand.register()
    }

    override fun onInitialize(context: SuitModuleContext) {
        context.capabilities.registerCapability<ResearchGate>(ResearchRuntime.snapshotCache)

        var tickCounter = 0
        ServerTickEvents.END_SERVER_TICK.register {
            tickCounter++
            if (tickCounter >= 20) {
                tickCounter = 0
                reconcileResearchSnapshotIfDirty()
            }
        }
    }

    private fun reconcileResearchSnapshotIfDirty() {
        if (SuitCoreRuntime.isShuttingDown) return
        if (!ResearchRuntime.snapshotCache.isDirty()) return
        val handle = DatabaseManager.handleOrNull() ?: return
        if (!snapshotReconcileInFlight.compareAndSet(false, true)) return
        SuitCoreRuntime.ioScope.launch {
            try {
                ResearchRuntime.snapshotCache.reconcileIfDirty(handle)
            } finally {
                snapshotReconcileInFlight.set(false)
            }
        }
    }

    override suspend fun onPreloadDatabase(handle: DatabaseHandle, prodMode: Boolean) {
        ResearchRuntime.snapshotCache.refresh(handle)
    }

    override fun onServerStoppingAfterDrain(server: MinecraftServer, context: SuitModuleContext) {
        ResearchRuntime.snapshotCache.reset()
    }
}
