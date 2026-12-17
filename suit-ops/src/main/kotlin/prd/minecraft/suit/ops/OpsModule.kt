package prd.minecraft.suit.ops

import com.mojang.brigadier.CommandDispatcher
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents
import net.fabricmc.fabric.api.event.player.AttackEntityCallback
import net.fabricmc.fabric.api.event.player.PlayerBlockBreakEvents
import net.fabricmc.fabric.api.event.player.UseBlockCallback
import net.fabricmc.fabric.api.event.player.UseEntityCallback
import net.minecraft.commands.CommandSourceStack
import net.minecraft.server.MinecraftServer
import net.minecraft.world.InteractionResult
import org.slf4j.LoggerFactory
import prd.minecraft.suit.core.CoreModuleBootstrap
import prd.minecraft.suit.core.SuitCoreRuntime
import prd.minecraft.suit.core.authz.SuitAuthzEngine
import prd.minecraft.suit.core.event.PlayerDisconnectedEvent
import prd.minecraft.suit.core.module.ModuleMigrationSpec
import prd.minecraft.suit.core.module.ModuleTier
import prd.minecraft.suit.core.module.SuitModuleBootstrap
import prd.minecraft.suit.core.module.SuitModuleContext
import prd.minecraft.suit.core.module.getCapability
import prd.minecraft.suit.core.module.registerCapability
import prd.minecraft.suit.core.persistence.EventEscrowBudgetPort
import prd.minecraft.suit.core.persistence.EventQuestCampaignPort
import prd.minecraft.suit.core.persistence.MothershipTreasuryPort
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
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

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
    private val logger = LoggerFactory.getLogger(OpsRuntime::class.java)
    private val eventPollerJob = AtomicReference<Job?>(null)
    @Volatile
    var activeServer: MinecraftServer? = null
    val circuitBreakers: OpsCircuitBreakerRegistry = OpsCircuitBreakerRegistry()
    val staleRecovery: OpsStaleRecoveryService = OpsStaleRecoveryService()
    val prometheusExporter: PrometheusMetricsExporter = PrometheusMetricsExporter(circuitBreakers)
    val anomalyMonitor: OpsEconomyAnomalyMonitor = OpsEconomyAnomalyMonitor()

    fun sanctionServiceOrNull(): OpsSanctionService? =
        DatabaseManager.handleOrNull()?.let { OpsSanctionService(it) }

    fun eventSchedulerOrNull(): OpsEventSchedulerService? =
        DatabaseManager.handleOrNull()?.let { handle ->
            OpsEventSchedulerService(
                db = handle,
                treasuryPort = SuitCoreRuntime.capabilities.getCapability<MothershipTreasuryPort>(),
                campaignPort = SuitCoreRuntime.capabilities.getCapability<EventQuestCampaignPort>(),
                circuitBreakers = circuitBreakers
            )
        }

    fun startEventSchedulerPoller(intervalMs: Long = 10_000L): Boolean {
        val scheduler = eventSchedulerOrNull() ?: return false
        val job = SuitCoreRuntime.ioScope.launch {
            while (isActive && !SuitCoreRuntime.isShuttingDown) {
                try {
                    scheduler.advanceLifecycle()
                } catch (ce: CancellationException) {
                    throw ce
                } catch (ex: Exception) {
                    logger.warn("Ops event scheduler lifecycle sweep error", ex)
                }
                delay(intervalMs.coerceAtLeast(1_000L))
            }
        }
        eventPollerJob.getAndSet(job)?.cancel()
        return true
    }

    fun stopEventSchedulerPoller() {
        eventPollerJob.getAndSet(null)?.cancel()
    }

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
        stopEventSchedulerPoller()
        anomalyMonitor.stop()
        anomalyMonitor.clearDedupCache()
        prometheusExporter.stop()
        OpsStaffTools.clearAll()
        circuitBreakers.reset()
    }
}

class OpsModuleBootstrap : SuitModuleBootstrap {
    private val logger = LoggerFactory.getLogger(OpsModuleBootstrap::class.java)
    private val circuitBreakerReconcileInFlight = AtomicBoolean(false)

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
        context.capabilities.registerCapability<EventEscrowBudgetPort>(object : EventEscrowBudgetPort {
            override suspend fun escrowedBudgetForEvent(eventId: UUID): Long? =
                OpsRuntime.eventSchedulerOrNull()?.escrowedBudgetForEvent(eventId)

            override fun isEventActiveForCampaignInConnection(conn: java.sql.Connection, eventId: UUID): Boolean =
                OpsEventSchedulerService.isEventActiveForCampaignInTx(conn, eventId)
        })
        context.events.subscribeSync<PlayerDisconnectedEvent> { ev ->
            OpsStaffTools.clearOnDisconnect(ev.playerUuid)
        }
        context.events.subscribeAsync<prd.minecraft.suit.core.event.CouncilProposalAwaitingOpsReviewEvent> { ev ->
            val srv = activeServerRef.get() ?: return@subscribeAsync
            srv.execute {
                val msg = net.minecraft.network.chat.Component.literal(
                    "[Ops 알림] 모선 의회 보안 법률 개정 가결 — 검토 대기: ${ev.title} (${ev.proposalId}) | /ops council pending"
                ).withStyle(net.minecraft.ChatFormatting.GOLD)
                for (p in srv.playerList.players) {
                    if (prd.minecraft.suit.core.command.SuitCommandAuthz.isAdmin(p)) {
                        p.sendSystemMessage(msg)
                    }
                }
            }
        }
        context.events.subscribeAsync<prd.minecraft.suit.core.event.CataclysmEligibilityReachedEvent> { ev ->
            val srv = activeServerRef.get() ?: return@subscribeAsync
            srv.execute {
                val msg = net.minecraft.network.chat.Component.literal(
                    "[Ops 알림] 대격변 발동 조건 충족(ELIGIBLE): ${ev.seasonKey} — ${ev.satisfiedCriteriaSummary}"
                ).withStyle(net.minecraft.ChatFormatting.LIGHT_PURPLE)
                for (p in srv.playerList.players) {
                    if (prd.minecraft.suit.core.command.SuitCommandAuthz.isAdmin(p)) {
                        p.sendSystemMessage(msg)
                    }
                }
            }
        }
        context.events.subscribeAsync<prd.minecraft.suit.core.event.OrbitalExecutionEvasionDetectedEvent> { ev ->
            val srv = activeServerRef.get() ?: return@subscribeAsync
            srv.execute {
                val msg = net.minecraft.network.chat.Component.literal(
                    "[Ops 알림] 궤도 처형 회피 감지(임시 처형 영장 발부 · 자동 밴 없음): 대상=${ev.targetUuid}, 차원=${ev.lastDimensionId}, 사유=${ev.reason} | 반복 시 /ops sanction 검토"
                ).withStyle(net.minecraft.ChatFormatting.RED)
                for (p in srv.playerList.players) {
                    if (prd.minecraft.suit.core.command.SuitCommandAuthz.isAdmin(p)) {
                        p.sendSystemMessage(msg)
                    }
                }
            }
        }
        // Block PvP/world mutations while a staff member is vanished (REQ-OPS-003).
        AttackEntityCallback.EVENT.register { player, _, _, _, _ ->
            if (OpsStaffTools.shouldBlockCombatOrInteraction(player.uuid)) InteractionResult.FAIL else InteractionResult.PASS
        }
        UseBlockCallback.EVENT.register { player, _, _, _ ->
            if (OpsStaffTools.shouldBlockCombatOrInteraction(player.uuid)) InteractionResult.FAIL else InteractionResult.PASS
        }
        UseEntityCallback.EVENT.register { player, _, _, _, _ ->
            if (OpsStaffTools.shouldBlockCombatOrInteraction(player.uuid)) InteractionResult.FAIL else InteractionResult.PASS
        }
        PlayerBlockBreakEvents.BEFORE.register { _, player, _, _, _ ->
            !OpsStaffTools.shouldBlockCombatOrInteraction(player.uuid)
        }
        var tickCounter = 0
        ServerTickEvents.END_SERVER_TICK.register {
            tickCounter++
            if (tickCounter >= 20) {
                tickCounter = 0
                reconcileCircuitBreakersIfDirty()
            }
        }
    }

    private fun reconcileCircuitBreakersIfDirty() {
        if (SuitCoreRuntime.isShuttingDown) return
        if (!OpsRuntime.circuitBreakers.isDirty()) return
        val handle = DatabaseManager.handleOrNull() ?: return
        if (!circuitBreakerReconcileInFlight.compareAndSet(false, true)) return
        SuitCoreRuntime.ioScope.launch {
            try {
                OpsRuntime.circuitBreakers.reconcileIfDirty(handle)
            } catch (ce: CancellationException) {
                throw ce
            } catch (ex: Exception) {
                logger.warn("OpsCircuitBreakerRegistry periodic reconcile error", ex)
            } finally {
                circuitBreakerReconcileInFlight.set(false)
            }
        }
    }

    private val activeServerRef = AtomicReference<MinecraftServer?>(null)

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
        activeServerRef.set(server)
        OpsRuntime.activeServer = server
        OpsRuntime.prometheusExporter.startIfConfigured()
        OpsRuntime.startEventSchedulerPoller()
        OpsRuntime.anomalyMonitor.start()
    }

    override fun onServerStoppingBeforeDrain(server: MinecraftServer, context: SuitModuleContext) {
        activeServerRef.set(null)
        OpsRuntime.activeServer = null
        OpsRuntime.stopEventSchedulerPoller()
        OpsRuntime.anomalyMonitor.stop()
        OpsRuntime.prometheusExporter.stop()
    }

    override fun onServerStoppingAfterDrain(server: MinecraftServer, context: SuitModuleContext) {
        OpsRuntime.resetForShutdown()
    }
}
