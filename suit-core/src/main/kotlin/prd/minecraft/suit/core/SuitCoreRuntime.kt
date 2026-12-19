package prd.minecraft.suit.core

import com.mojang.brigadier.CommandDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import net.fabricmc.api.ModInitializer
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback
import net.fabricmc.fabric.api.entity.event.v1.ServerLivingEntityEvents
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents
import net.minecraft.commands.CommandSourceStack
import net.minecraft.server.MinecraftServer
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import prd.minecraft.suit.config.DynamicParameterRegistry
import prd.minecraft.suit.core.authz.FabricPermissionsBridge
import prd.minecraft.suit.core.authz.SuitAuthzEngine
import prd.minecraft.suit.core.combat.CombatTagTracker
import prd.minecraft.suit.core.command.BalanceCommand
import prd.minecraft.suit.core.command.SuitConfigCommand
import prd.minecraft.suit.core.event.CorePlayerJoinListener
import prd.minecraft.suit.core.event.SuitEventBus
import prd.minecraft.suit.core.module.CapabilityRegistry
import prd.minecraft.suit.core.module.ModuleLifecycleState
import prd.minecraft.suit.core.module.ModuleMigrationSpec
import prd.minecraft.suit.core.module.ModuleTier
import prd.minecraft.suit.core.module.SuitModuleBootstrap
import prd.minecraft.suit.core.module.SuitModuleContext
import prd.minecraft.suit.core.module.SuitModuleRegistry
import prd.minecraft.suit.core.persistence.StaleDeliveryMonitor
import prd.minecraft.suit.core.registry.SuitContentRegistry
import prd.minecraft.suit.database.DatabaseConfig
import prd.minecraft.suit.database.DatabaseHandle
import prd.minecraft.suit.database.DatabaseManager
import prd.minecraft.suit.database.SuitEnvironmentMode
import prd.minecraft.suit.thread.ServerSessionGuard
import java.util.concurrent.atomic.AtomicBoolean

sealed interface SuitBootstrapOutcome {
    data object Ready : SuitBootstrapOutcome
    data object DisabledInDev : SuitBootstrapOutcome
    data class Failed(val reason: String, val cause: Throwable? = null) : SuitBootstrapOutcome
}

/**
 * Core Module Bootstrap registered via both Fabric `suit:module` entrypoint and `ServiceLoader` (`ADR-017`).
 */
class CoreModuleBootstrap : SuitModuleBootstrap {
    override val moduleId: String = MODULE_ID
    override val tier: ModuleTier = ModuleTier.CORE
    override val requiredModules: List<String> = emptyList()
    override val migrationSpec: ModuleMigrationSpec = MIGRATION_SPEC
    override val failClosedInProdOnPreloadFailure: Boolean = true
    private val authzReconcileInFlight = AtomicBoolean(false)

    override fun onInitialize(context: SuitModuleContext) {
        SuitAuthzEngine.registerCoreNamespaces()
        FabricPermissionsBridge.register()
        CorePlayerJoinListener.register()
        prd.minecraft.suit.core.event.VanillaRuntimePolicyGuard.register()
        prd.minecraft.suit.core.gui.SuitTabListUpdater.register()
        if (combatTagEventsRegistered.compareAndSet(false, true)) {
            ServerLivingEntityEvents.AFTER_DAMAGE.register { entity, source, _, damageTaken, blocked ->
                CombatTagTracker.onLivingDamaged(entity, source, damageTaken, blocked)
            }
            ServerLivingEntityEvents.AFTER_DEATH.register { entity, source ->
                CombatTagTracker.onLivingKilled(entity, source)
            }
        }
        if (reloadListenerRegistered.compareAndSet(false, true)) {
            ServerLifecycleEvents.END_DATA_PACK_RELOAD.register { server, _, success ->
                if (success && !SuitCoreRuntime.isShuttingDown) {
                    prd.minecraft.suit.core.command.VanillaCommandManager.syncWithSnapshot(
                        server,
                        clearMemoryOverride = false
                    )
                }
            }
        }

        var authzTick = 0
        ServerTickEvents.END_SERVER_TICK.register {
            authzTick++
            if (authzTick >= 20) {
                authzTick = 0
                reconcileAuthzSnapshotIfDirty()
            }
        }
    }

    private fun reconcileAuthzSnapshotIfDirty() {
        if (SuitCoreRuntime.isShuttingDown) return
        if (!SuitAuthzEngine.snapshotCache.isDirty()) return
        val handle = DatabaseManager.handleOrNull() ?: return
        if (!authzReconcileInFlight.compareAndSet(false, true)) return
        SuitCoreRuntime.ioScope.launch {
            try {
                SuitAuthzEngine.snapshotCache.reconcileIfDirty(handle)
            } catch (ex: kotlinx.coroutines.CancellationException) {
                throw ex
            } catch (ex: Exception) {
                SuitCoreRuntime.logger.warn("Zanzibar snapshot dirty reconciliation failed; will retry", ex)
            } finally {
                authzReconcileInFlight.set(false)
            }
        }
    }

    override fun onRegisterCommands(
        dispatcher: CommandDispatcher<CommandSourceStack>,
        context: SuitModuleContext
    ) {
        BalanceCommand.register(dispatcher)
        SuitConfigCommand.register(dispatcher)
        prd.minecraft.suit.core.command.SuitClaimCommand.register(dispatcher)
    }

    override suspend fun onPreloadDatabase(handle: DatabaseHandle, prodMode: Boolean) {
        DynamicParameterRegistry.loadFromDatabase(handle)
        SuitAuthzEngine.preloadFromDatabase(handle)
    }

    override fun onServerStarted(server: MinecraftServer, context: SuitModuleContext) {
        prd.minecraft.suit.core.command.VanillaCommandManager.syncWithSnapshot(server, clearMemoryOverride = true)
        StaleDeliveryMonitor.start()
        prd.minecraft.suit.core.gui.SuitTabListUpdater.onServerStarted(server)
        prd.minecraft.suit.core.chat.ChatAuditRuntime.start(
            prd.minecraft.suit.core.chat.ChatAuditRuntime.resolveLogPath(server.serverDirectory)
        )
    }

    override fun onServerStoppingBeforeDrain(server: MinecraftServer, context: SuitModuleContext) {
        prd.minecraft.suit.core.gui.SuitTabListUpdater.onServerStopping(server)
        StaleDeliveryMonitor.stop()
    }

    override fun onServerStoppingAfterDrain(server: MinecraftServer, context: SuitModuleContext) {
        prd.minecraft.suit.core.command.VanillaCommandManager.resetForShutdown()
        prd.minecraft.suit.core.chat.ChatAuditRuntime.stop()
        CombatTagTracker.clearAll()
        prd.minecraft.suit.core.command.OpsConfirmRegistry.clear()
        prd.minecraft.suit.core.command.PlayerSettingsStore.clear()
        prd.minecraft.suit.core.gui.SuitTelemetryApi.clearAll()
        SuitAuthzEngine.snapshotCache.clear()
    }

    companion object {
        const val MODULE_ID: String = "suit-core"
        private val combatTagEventsRegistered = AtomicBoolean(false)
        private val reloadListenerRegistered = AtomicBoolean(false)

        val MIGRATION_SPEC = ModuleMigrationSpec(
            moduleId = MODULE_ID,
            historyTable = "flyway_history_core",
            location = "classpath:db/migration/core",
            legacyBaselineVersion = "1",
            requiredLegacyTables = listOf("users", "system_parameters", "parameter_audit_log")
        )
    }
}

/**
 * Application runtime coordinator for all Suit Core, Service, and Feature Fabric JAR modules (`ADR-017`).
 * Preserves fail-closed PROD startup (`C-02`), bounded shutdown `managedBlock` task pumping (`C-01`),
 * and strict server/IO thread separation (`INV-THR-001 ~ 003`, `INV-MOD-001 ~ 003`).
 */
object SuitCoreRuntime {
    const val MOD_ID: String = CoreModuleBootstrap.MODULE_ID
    private const val BOOTSTRAP_TIMEOUT_MS: Long = 30_000L
    private const val SHUTDOWN_DRAIN_TIMEOUT_MS: Long = 5_000L
    private const val SHUTDOWN_DRAIN_SLICE_MS: Long = 25L
    private const val SHUTDOWN_MAX_POLL_PER_SLICE: Int = 64

    val logger: Logger = LoggerFactory.getLogger(MOD_ID)

    @Volatile
    var ioScope: CoroutineScope = newIoScope()
        private set

    private fun newIoScope(): CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun activeIoJobCount(): Int = ioScope.coroutineContext[Job]?.children?.count { it.isActive } ?: 0

    @Volatile
    var isShuttingDown: Boolean = false
        private set

    @Volatile
    var isProdMode: Boolean = false
        private set

    val registry: SuitModuleRegistry = SuitModuleRegistry()
    val capabilities: CapabilityRegistry = CapabilityRegistry()
    val content: SuitContentRegistry = SuitContentRegistry()
    val events: SuitEventBus = SuitEventBus { ioScope }

    val context: SuitModuleContext = object : SuitModuleContext {
        override val registry: SuitModuleRegistry get() = SuitCoreRuntime.registry
        override val capabilities: CapabilityRegistry get() = SuitCoreRuntime.capabilities
        override val events: SuitEventBus get() = SuitCoreRuntime.events
        override val content: SuitContentRegistry get() = SuitCoreRuntime.content
    }

    @Volatile
    private var bootstrapDeferred: Deferred<SuitBootstrapOutcome>? = null

    fun setShuttingDownForTest(shuttingDown: Boolean) {
        isShuttingDown = shuttingDown
    }

    fun setProdModeForTest(prod: Boolean) {
        isProdMode = prod
    }

    fun resetIoScopeIfCancelled() {
        if (ioScope.coroutineContext[Job]?.isCancelled == true) {
            ioScope = newIoScope()
        }
    }

    /**
     * Executes PostgreSQL connection, per-module Flyway migrations, and topological snapshot preloads
     * on IO (`C-02`, `INV-THR-001`, `INV-MOD-002 ~ 003`).
     */
    suspend fun executeDatabaseBootstrap(
        prodMode: Boolean,
        modules: List<SuitModuleBootstrap> = registry.modulesInOrder(),
        openHandle: () -> Pair<DatabaseHandle, DatabaseConfig>? = {
            DatabaseManager.openHandleFromEnv(
                failFastOnProd = prodMode,
                migrationSpecs = modules.mapNotNull { it.migrationSpec }
            )
        },
        publishHandle: (DatabaseHandle, DatabaseConfig) -> Unit = { h, cfg -> DatabaseManager.publishHandle(h, cfg) }
    ): SuitBootstrapOutcome {
        val opened = try {
            openHandle()
        } catch (ex: kotlinx.coroutines.CancellationException) {
            throw ex
        } catch (ex: Throwable) {
            logger.error("Suit PostgreSQL connection/Flyway bootstrap failed (prodMode={})", prodMode, ex)
            return SuitBootstrapOutcome.Failed("PostgreSQL connection or Flyway migration failed: ${ex.message}", ex)
        }

        if (opened == null) {
            return if (prodMode) {
                SuitBootstrapOutcome.Failed("PostgreSQL handle was not opened in PROD mode (fail-closed)")
            } else {
                SuitBootstrapOutcome.DisabledInDev
            }
        }

        val (handle, config) = opened
        try {
            currentCoroutineContext().ensureActive()
            for (module in modules) {
                registry.setState(module.moduleId, ModuleLifecycleState.SCHEMA_READY)
                val preloadResult = runCatching { module.onPreloadDatabase(handle, prodMode) }
                if (preloadResult.isFailure) {
                    val ex = preloadResult.exceptionOrNull()
                    if (ex is kotlinx.coroutines.CancellationException) throw ex
                    logger.error("Failed to preload database state for module '{}'", module.moduleId, ex)
                    if (prodMode && module.failClosedInProdOnPreloadFailure) {
                        registry.setState(module.moduleId, ModuleLifecycleState.FAILED)
                        logger.error(
                            "Aborting DB handle publication in PROD mode because critical module '{}' preload failed (fail-closed)",
                            module.moduleId
                        )
                        handle.close()
                        return SuitBootstrapOutcome.Failed(
                            "Module '${module.moduleId}' preload failed in PROD mode",
                            ex
                        )
                    }
                }
            }

            currentCoroutineContext().ensureActive()
            if (isShuttingDown) {
                runCatching { handle.close() }
                return SuitBootstrapOutcome.Failed("Server shutting down before handle publication")
            }
            publishHandle(handle, config)
            for (module in modules) {
                registry.setState(module.moduleId, ModuleLifecycleState.ACTIVE)
            }
            return SuitBootstrapOutcome.Ready
        } catch (ex: kotlinx.coroutines.CancellationException) {
            runCatching { handle.close() }
            throw ex
        } catch (ex: Throwable) {
            logger.error("Unexpected error during Suit database bootstrap", ex)
            runCatching { handle.close() }
            return SuitBootstrapOutcome.Failed("Unexpected bootstrap error: ${ex.message}", ex)
        }
    }

    /**
     * Awaits async IO bootstrap before the server opens player logins (`C-02`).
     * In `PROD` mode, any failure or timeout invokes [onProdFailure] and throws [IllegalStateException].
     */
    fun awaitBootstrapBeforeStart(
        deferred: Deferred<SuitBootstrapOutcome>?,
        prodMode: Boolean,
        timeoutMs: Long = BOOTSTRAP_TIMEOUT_MS,
        onProdFailure: () -> Unit = {}
    ): SuitBootstrapOutcome {
        if (deferred == null) {
            val outcome = if (prodMode) {
                SuitBootstrapOutcome.Failed("Database bootstrap job was never started in PROD mode")
            } else {
                SuitBootstrapOutcome.DisabledInDev
            }
            if (prodMode) {
                onProdFailure()
                throw IllegalStateException("Suit PROD bootstrap failed (fail-closed): ${(outcome as SuitBootstrapOutcome.Failed).reason}")
            }
            return outcome
        }

        val outcome = runBlocking {
            withTimeoutOrNull(timeoutMs) {
                deferred.await()
            } ?: run {
                // Cancel timed-out bootstrap so a late DB connect cannot publish handles after failure/shutdown (BUG-03).
                deferred.cancel()
                SuitBootstrapOutcome.Failed("Database bootstrap timed out after ${timeoutMs}ms")
            }
        }

        if (prodMode && outcome !is SuitBootstrapOutcome.Ready) {
            val failed = outcome as? SuitBootstrapOutcome.Failed
            val reason = failed?.reason ?: "Unexpected non-Ready outcome ($outcome) in PROD mode"
            logger.error("Halting server startup in PROD mode due to fail-closed bootstrap failure: {}", reason, failed?.cause)
            runCatching { onProdFailure() }
            throw IllegalStateException("Suit PROD bootstrap failed (fail-closed): $reason", failed?.cause)
        }
        return outcome
    }

    /**
     * Interleaves pumping queued Minecraft server-thread tasks with bounded IO job waits
     * so chained `ioScope -> server.execute -> ioScope` completions drain cleanly (`C-01`, `BUG-03`).
     */
    fun drainIoAndServerTasksForShutdown(
        scope: CoroutineScope,
        pollServerTask: () -> Boolean,
        timeoutMs: Long = SHUTDOWN_DRAIN_TIMEOUT_MS,
        sliceMs: Long = SHUTDOWN_DRAIN_SLICE_MS
    ): Boolean = runBlocking {
        val deadlineNs = System.nanoTime() + timeoutMs.coerceAtLeast(0L) * 1_000_000L
        while (true) {
            var pumped = 0
            while (pumped < SHUTDOWN_MAX_POLL_PER_SLICE && pollServerTask()) {
                pumped++
                if (System.nanoTime() - deadlineNs >= 0L) {
                    logger.warn("Timed out pumping queued server tasks after {}ms during shutdown", timeoutMs)
                    return@runBlocking false
                }
            }
            val activeChildren = scope.coroutineContext[Job]?.children?.filter { it.isActive }?.toList().orEmpty()
            if (activeChildren.isEmpty()) {
                if (pumped < SHUTDOWN_MAX_POLL_PER_SLICE && !pollServerTask()) {
                    val stillEmpty = scope.coroutineContext[Job]?.children?.none { it.isActive } ?: true
                    if (stillEmpty) {
                        return@runBlocking true
                    }
                }
                if (System.nanoTime() - deadlineNs >= 0L) {
                    logger.warn("Timed out pumping queued server tasks after {}ms during shutdown", timeoutMs)
                    return@runBlocking false
                }
                continue
            }
            val remainingNs = deadlineNs - System.nanoTime()
            if (remainingNs <= 0L) {
                logger.warn("Timed out waiting {}ms for {} in-flight Suit IO jobs during shutdown", timeoutMs, activeChildren.size)
                return@runBlocking false
            }
            val remainingMs = ((remainingNs + 999_999L) / 1_000_000L).coerceAtLeast(1L)
            val waitSlice = minOf(sliceMs.coerceAtLeast(1L), remainingMs)
            withTimeoutOrNull(waitSlice) {
                activeChildren.joinAll()
            }
        }
        @Suppress("UNREACHABLE_CODE")
        true
    }

    internal fun bootstrapModLifecycle() {
        val discovered = SuitModuleRegistry.discoverFromEnvironment()
        val ordered = registry.registerAll(discovered)
        logger.info("Initializing Suit Core Runtime with {} module(s)", ordered.size)

        // Phase 1: Register Polymer content before Minecraft registries freeze.
        for (module in ordered) {
            module.onRegisterContent(context)
            registry.setState(module.moduleId, ModuleLifecycleState.CONTENT_REGISTERED)
        }

        // Audit A-05 / M-9 / C-02: Validate PROD environment profile eagerly.
        val prodMode = SuitEnvironmentMode.fromEnv() == SuitEnvironmentMode.PROD
        isProdMode = prodMode
        if (prodMode) {
            DatabaseConfig.fromEnv()
        }

        // Phase 2: Initialize listeners, EventBus subscribers, and Capabilities in topological order.
        for (module in ordered) {
            module.onInitialize(context)
            registry.setState(module.moduleId, ModuleLifecycleState.INITIALIZED)
        }

        // Phase 3: Kick off async PostgreSQL connection + per-module Flyway + snapshot preloads.
        bootstrapDeferred = ioScope.async {
            executeDatabaseBootstrap(prodMode, ordered)
        }

        CommandRegistrationCallback.EVENT.register { dispatcher, _, _ ->
            prd.minecraft.suit.core.command.SuitCommandRegistry.beginRegistration()
            for (module in registry.modulesInOrder()) {
                try {
                    module.onRegisterCommands(dispatcher, context)
                } catch (ex: Exception) {
                    logger.error("Failed to register commands for module '{}'", module.moduleId, ex)
                }
            }
            prd.minecraft.suit.core.command.SuitCommandRegistry.flushRoots(dispatcher, isProdMode)
        }

        ServerLifecycleEvents.SERVER_STARTING.register { server ->
            isShuttingDown = false
            ServerSessionGuard.bindServerThread(Thread.currentThread())
            if (ioScope.coroutineContext[Job]?.isCancelled == true) {
                ioScope = newIoScope()
                bootstrapDeferred = ioScope.async {
                    executeDatabaseBootstrap(prodMode, registry.modulesInOrder())
                }
            }
            awaitBootstrapBeforeStart(
                deferred = bootstrapDeferred,
                prodMode = prodMode,
                onProdFailure = { server.halt(false) }
            )
        }

        ServerLifecycleEvents.SERVER_STARTED.register { server ->
            isShuttingDown = false
            resetIoScopeIfCancelled()
            ServerSessionGuard.bindServerThread(Thread.currentThread())
            for (module in registry.modulesInOrder()) {
                module.onServerStarted(server, context)
            }
        }

        ServerLifecycleEvents.SERVER_STOPPING.register { server ->
            isShuttingDown = true
            val reverseModules = registry.modulesInOrder().asReversed()
            logger.info("Server stopping: draining {} Suit module(s) in reverse topological order", reverseModules.size)

            for (module in reverseModules) {
                registry.setState(module.moduleId, ModuleLifecycleState.DRAINING)
                runCatching { module.onServerStoppingBeforeDrain(server, context) }
                    .onFailure { ex -> logger.error("Error in onServerStoppingBeforeDrain for '{}'", module.moduleId, ex) }
            }

            drainIoAndServerTasksForShutdown(
                scope = ioScope,
                pollServerTask = {
                    val before = server.pendingTasksCount
                    if (before <= 0) {
                        false
                    } else {
                        var stepped = false
                        server.managedBlock {
                            if (stepped || server.pendingTasksCount <= 0) {
                                true
                            } else {
                                stepped = true
                                false
                            }
                        }
                        // Only report progress if pendingTasksCount actually decreased so delayed tasks cannot spin-starve IO drain (BUG-03).
                        server.pendingTasksCount < before
                    }
                }
            )

            ServerSessionGuard.clearServerThread()
            ioScope.cancel("Minecraft server stopping")

            for (module in reverseModules) {
                runCatching { module.onServerStoppingAfterDrain(server, context) }
                    .onFailure { ex -> logger.error("Error in onServerStoppingAfterDrain for '{}'", module.moduleId, ex) }
                registry.setState(module.moduleId, ModuleLifecycleState.STOPPED)
            }

            DatabaseManager.shutdown()
        }
    }
}

/**
 * Fabric `main` entrypoint for `suit-core.jar` (`ADR-017`).
 */
object SuitCoreMod : ModInitializer {
    override fun onInitialize() {
        SuitCoreRuntime.bootstrapModLifecycle()
    }
}
