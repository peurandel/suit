package prd.minecraft.suit.ops

import com.mojang.brigadier.CommandDispatcher
import net.minecraft.commands.CommandSourceStack
import net.minecraft.server.MinecraftServer
import prd.minecraft.suit.core.CoreModuleBootstrap
import prd.minecraft.suit.core.SuitCoreRuntime
import prd.minecraft.suit.core.authz.SuitAuthzEngine
import prd.minecraft.suit.core.event.PlayerDisconnectedEvent
import prd.minecraft.suit.core.module.ModuleMigrationSpec
import prd.minecraft.suit.core.module.ModuleTier
import prd.minecraft.suit.core.module.SuitModuleBootstrap
import prd.minecraft.suit.core.module.SuitModuleContext
import prd.minecraft.suit.core.module.registerCapability
import prd.minecraft.suit.core.persistence.OpsCircuitBreakerGate
import prd.minecraft.suit.core.persistence.OpsControlPlanePort
import prd.minecraft.suit.core.persistence.StaleDeliveryEntry
import prd.minecraft.suit.core.persistence.StaleResolutionAction
import prd.minecraft.suit.core.persistence.StaleResolutionOutcome
import prd.minecraft.suit.core.persistence.SuitMetricsRegistry
import prd.minecraft.suit.core.persistence.SuitMetricsSink
import prd.minecraft.suit.database.DatabaseHandle
import prd.minecraft.suit.database.DatabaseManager
import java.time.Duration
import java.util.UUID

object OpsModule {
    const val MODULE_ID: String = "suit-ops"

    val requiredModules: List<String> = listOf(CoreModuleBootstrap.MODULE_ID)

    val MIGRATION_SPEC = ModuleMigrationSpec(
        moduleId = MODULE_ID,
        historyTable = "flyway_history_ops",
        location = "classpath:db/migration/ops",
        legacyBaselineVersion = null,
        requiredLegacyTables = emptyList()
    )

    fun registerZanzibarNamespaces() {
        SuitAuthzEngine.registerSchema {
            namespace("mothership") {
                relation("exiled") { set(thisUserset()) }
            }
        }
    }
}

object OpsRuntime {
    val circuitBreakers: OpsCircuitBreakerRegistry = OpsCircuitBreakerRegistry()
    val staleRecovery: OpsStaleRecoveryService = OpsStaleRecoveryService()
    val prometheusExporter: PrometheusMetricsExporter = PrometheusMetricsExporter(circuitBreakers)

    fun sanctionServiceOrNull(): OpsSanctionService? =
        DatabaseManager.handleOrNull()?.let { OpsSanctionService(it) }

    val controlPlane: OpsControlPlanePort = object : OpsControlPlanePort {
        override suspend fun getHealthSummary(): Map<String, String> {
            val snap = SuitMetricsRegistry.sample()
            val tripped = circuitBreakers.snapshot().values.filter { it.isTripped }.map { it.gateKey }
            return linkedMapOf(
                "zookie" to SuitAuthzEngine.currentZookie().seq.toString(),
                "ioActiveJobs" to snap.ioScopeActiveJobs.toString(),
                "dbPoolActive" to (snap.dbPool?.activeConnections?.toString() ?: "n/a"),
                "trippedGates" to if (tripped.isEmpty()) "none" else tripped.joinToString(",")
            )
        }

        override fun listCircuitBreakers(): Map<String, Pair<Boolean, String>> =
            circuitBreakers.snapshot().mapValues { (_, v) -> v.isTripped to v.reason }

        override suspend fun setCircuitBreaker(
            actorUuid: UUID,
            gateKey: String,
            tripped: Boolean,
            reason: String
        ): Pair<Boolean, String> {
            val handle = DatabaseManager.handleOrNull() ?: return false to "DB가 초기화되지 않았습니다."
            val res = circuitBreakers.setGate(handle, actorUuid, gateKey, tripped, reason)
            return res.success to res.message
        }

        override suspend fun issueSanction(
            actorUuid: UUID,
            targetUuid: UUID,
            sanctionType: String,
            duration: Duration?,
            reason: String,
            evidenceRef: String?
        ): Pair<Boolean, String> {
            val type = SanctionType.fromNameOrNull(sanctionType)
                ?: return false to "알 수 없는 제재 유형: $sanctionType"
            val svc = sanctionServiceOrNull() ?: return false to "DB가 초기화되지 않았습니다."
            val res = svc.issueSanction(actorUuid, targetUuid, type, duration, reason, evidenceRef)
            return res.success to res.message
        }

        override suspend fun revokeSanction(
            actorUuid: UUID,
            sanctionId: UUID,
            reason: String
        ): Pair<Boolean, String> {
            val svc = sanctionServiceOrNull() ?: return false to "DB가 초기화되지 않았습니다."
            val res = svc.revokeSanction(actorUuid, sanctionId, reason)
            return res.success to res.message
        }

        override suspend fun listStaleDeliveries(thresholdMinutes: Long): List<StaleDeliveryEntry> {
            val handle = DatabaseManager.handleOrNull() ?: return emptyList()
            return staleRecovery.listAllStaleDeliveries(handle, thresholdMinutes)
        }

        override suspend fun resolveStaleDelivery(
            actorUuid: UUID,
            domain: String,
            recordId: String,
            action: StaleResolutionAction,
            reason: String,
            minAgeMinutes: Long
        ): StaleResolutionOutcome {
            val handle = DatabaseManager.handleOrNull()
                ?: return StaleResolutionOutcome(false, "DB가 초기화되지 않았습니다.")
            return staleRecovery.resolveStaleDelivery(handle, actorUuid, domain, recordId, action, reason, minAgeMinutes)
        }
    }

    suspend fun preloadFromDatabase(handle: DatabaseHandle) {
        circuitBreakers.preloadFromDatabase(handle)
    }

    fun resetForShutdown() {
        prometheusExporter.stop()
        OpsStaffTools.clearAll()
        circuitBreakers.resetForTest()
    }
}

class OpsModuleBootstrap : SuitModuleBootstrap {
    override val moduleId: String = OpsModule.MODULE_ID
    override val tier: ModuleTier = ModuleTier.SERVICE
    override val requiredModules: List<String> = OpsModule.requiredModules
    override val migrationSpec: ModuleMigrationSpec = OpsModule.MIGRATION_SPEC
    override val failClosedInProdOnPreloadFailure: Boolean = true

    override fun onInitialize(context: SuitModuleContext) {
        OpsModule.registerZanzibarNamespaces()
        context.capabilities.registerCapability<OpsCircuitBreakerGate>(OpsRuntime.circuitBreakers)
        context.capabilities.registerCapability<OpsControlPlanePort>(OpsRuntime.controlPlane)
        context.capabilities.registerCapability<SuitMetricsSink>(OpsRuntime.prometheusExporter)
        context.events.subscribeSync<PlayerDisconnectedEvent> { ev ->
            OpsStaffTools.clearOnDisconnect(ev.playerUuid)
        }
    }

    override fun onRegisterCommands(
        dispatcher: CommandDispatcher<CommandSourceStack>,
        context: SuitModuleContext
    ) {
        OpsCommand.register(dispatcher)
    }

    override suspend fun onPreloadDatabase(handle: DatabaseHandle, prodMode: Boolean) {
        OpsRuntime.preloadFromDatabase(handle)
    }

    override fun onServerStarted(server: MinecraftServer, context: SuitModuleContext) {
        OpsRuntime.prometheusExporter.startIfConfigured()
    }

    override fun onServerStoppingBeforeDrain(server: MinecraftServer, context: SuitModuleContext) {
        OpsRuntime.prometheusExporter.stop()
    }

    override fun onServerStoppingAfterDrain(server: MinecraftServer, context: SuitModuleContext) {
        OpsRuntime.resetForShutdown()
    }
}
