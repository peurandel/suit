package prd.minecraft.suit

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import net.fabricmc.api.ModInitializer
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents
import org.slf4j.LoggerFactory
import prd.minecraft.suit.bazaar.BazaarCoordinator
import prd.minecraft.suit.bazaar.StaleDeliveryMonitor
import prd.minecraft.suit.command.BalanceCommand
import prd.minecraft.suit.command.BazaarCommand
import prd.minecraft.suit.command.SuitCommand
import prd.minecraft.suit.command.ZoneCommand
import prd.minecraft.suit.config.DynamicParameterRegistry
import prd.minecraft.suit.database.DatabaseConfig
import prd.minecraft.suit.database.DatabaseHandle
import prd.minecraft.suit.database.DatabaseManager
import prd.minecraft.suit.database.SuitEnvironmentMode
import prd.minecraft.suit.event.PlayerJoinListener
import prd.minecraft.suit.exosuit.SuitBlueprintRegistry
import prd.minecraft.suit.exosuit.SuitDeathListener
import prd.minecraft.suit.exosuit.SuitDefenseMitigation
import prd.minecraft.suit.exosuit.SuitFlightController
import prd.minecraft.suit.exosuit.SuitItems
import prd.minecraft.suit.exosuit.SuitPartRegistry
import prd.minecraft.suit.gui.SuitArmoryGui
import prd.minecraft.suit.social.SocialRuntime
import prd.minecraft.suit.thread.ServerSessionGuard
import prd.minecraft.suit.world.MothershipSafezone
import prd.minecraft.suit.world.ZoneEnforcementController
import prd.minecraft.suit.zone.ZoneRuntime

internal sealed interface SuitBootstrapOutcome {
    data object Ready : SuitBootstrapOutcome
    data object DisabledInDev : SuitBootstrapOutcome
    data class Failed(val reason: String, val cause: Throwable? = null) : SuitBootstrapOutcome
}

object Suit : ModInitializer {
    const val MOD_ID: String = "suit"
    private const val BOOTSTRAP_TIMEOUT_MS: Long = 30_000L
    private const val SHUTDOWN_DRAIN_TIMEOUT_MS: Long = 5_000L
    private const val SHUTDOWN_DRAIN_SLICE_MS: Long = 25L

    val logger = LoggerFactory.getLogger(MOD_ID)

    /**
     * Application-level I/O coroutine scope for PostgreSQL and blocking I/O (INV-THR-001).
     * Re-initialized cleanly if a Minecraft server restarts within the same JVM (M-1).
     */
    @Volatile
    var ioScope: CoroutineScope = newIoScope()
        private set

    private fun newIoScope(): CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * Set to `true` at the start of `SERVER_STOPPING` to reject new financial/armory mutations
     * while in-flight DB transactions drain cleanly (`H-9`, `C-01`).
     */
    @Volatile
    var isShuttingDown: Boolean = false
        private set

    /**
     * True when running with `SUIT_ENV=prod` (`C-02` fail-closed startup and join enforcement).
     */
    @Volatile
    var isProdMode: Boolean = false
        private set

    @Volatile
    private var bootstrapDeferred: Deferred<SuitBootstrapOutcome>? = null

    internal fun setShuttingDownForTest(shuttingDown: Boolean) {
        isShuttingDown = shuttingDown
    }

    internal fun setProdModeForTest(prod: Boolean) {
        isProdMode = prod
    }

    /**
     * Executes PostgreSQL connection, Flyway migrations, and fail-closed snapshot preloads on IO (`C-02`, `INV-THR-001`).
     * Never relies on `SupervisorJob` uncaught exception propagation; returns an explicit [SuitBootstrapOutcome].
     */
    internal suspend fun executeDatabaseBootstrap(
        prodMode: Boolean,
        openHandle: () -> Pair<DatabaseHandle, DatabaseConfig>? = { DatabaseManager.openHandleFromEnv(failFastOnProd = prodMode) },
        preloadParameters: suspend (DatabaseHandle) -> Unit = { DynamicParameterRegistry.loadFromDatabase(it) },
        preloadBlueprints: suspend (DatabaseHandle) -> Unit = { SuitBlueprintRegistry.loadFromDatabase(it) },
        preloadParts: suspend (DatabaseHandle) -> Unit = { SuitPartRegistry.loadFromDatabaseOrFallback(it) },
        preloadSocial: suspend (DatabaseHandle) -> Unit = { SocialRuntime.preloadFromDatabase(it) },
        preloadZones: suspend (DatabaseHandle) -> Unit = { ZoneRuntime.preloadFromDatabase(it) },
        publishHandle: (DatabaseHandle, DatabaseConfig) -> Unit = { h, cfg -> DatabaseManager.publishHandle(h, cfg) }
    ): SuitBootstrapOutcome {
        val opened = try {
            openHandle()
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
            runCatching { preloadParameters(handle) }
                .onFailure { ex -> logger.error("Failed to load DynamicParameterRegistry from PostgreSQL; using defaults", ex) }
            runCatching { preloadBlueprints(handle) }
                .onFailure { ex -> logger.error("Failed to load SuitBlueprintRegistry from PostgreSQL; using defaults", ex) }
            runCatching { preloadParts(handle) }
                .onFailure { ex -> logger.error("Failed to load SuitPartRegistry from PostgreSQL; using defaults", ex) }

            val socialResult = runCatching { preloadSocial(handle) }
            if (socialResult.isFailure) {
                val ex = socialResult.exceptionOrNull()
                logger.error("Failed to preload SocialRuntime snapshot from PostgreSQL", ex)
                if (prodMode) {
                    logger.error("Aborting DB handle publication in PROD mode because SocialRuntime preload failed (fail-closed IFF)")
                    handle.close()
                    return SuitBootstrapOutcome.Failed("SocialRuntime preload failed in PROD mode", ex)
                }
            }

            val zonesResult = runCatching { preloadZones(handle) }
            if (zonesResult.isFailure) {
                val ex = zonesResult.exceptionOrNull()
                logger.error("Failed to preload ZoneRuntime snapshot from PostgreSQL", ex)
                if (prodMode) {
                    logger.error("Aborting DB handle publication in PROD mode because ZoneRuntime preload failed (fail-closed zones)")
                    handle.close()
                    return SuitBootstrapOutcome.Failed("ZoneRuntime preload failed in PROD mode", ex)
                }
            }

            publishHandle(handle, config)
            return SuitBootstrapOutcome.Ready
        } catch (ex: Throwable) {
            logger.error("Unexpected error during Suit database bootstrap", ex)
            runCatching { handle.close() }
            return SuitBootstrapOutcome.Failed("Unexpected bootstrap error: ${ex.message}", ex)
        }
    }

    /**
     * Awaits the async IO bootstrap before the server opens player logins (`C-02`).
     * In `PROD` mode, any failure or timeout invokes [onProdFailure] and throws [IllegalStateException]
     * so DB-backed guild zones and IFF can NEVER fail-open.
     */
    internal fun awaitBootstrapBeforeStart(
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
            } ?: SuitBootstrapOutcome.Failed("Database bootstrap timed out after ${timeoutMs}ms")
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
     * Interleaves pumping queued Minecraft server-thread tasks (`server.pollTask()`) with bounded IO job waits
     * so chained `ioScope -> server.execute -> ioScope` completions (`DELIVERING` releases, fallback settlements,
     * salvage drops) drain cleanly before `ioScope.cancel()` and `DatabaseManager.shutdown()` (`C-01`).
     */
    internal fun drainIoAndServerTasksForShutdown(
        scope: CoroutineScope,
        pollServerTask: () -> Boolean,
        timeoutMs: Long = SHUTDOWN_DRAIN_TIMEOUT_MS,
        sliceMs: Long = SHUTDOWN_DRAIN_SLICE_MS
    ): Boolean = runBlocking {
        val deadlineMs = System.currentTimeMillis() + timeoutMs
        while (true) {
            while (pollServerTask()) {
                if (System.currentTimeMillis() >= deadlineMs) {
                    logger.warn("Timed out pumping queued server tasks after {}ms during shutdown", timeoutMs)
                    return@runBlocking false
                }
            }
            val activeChildren = scope.coroutineContext[Job]?.children?.filter { it.isActive }?.toList().orEmpty()
            if (activeChildren.isEmpty()) {
                // Re-check once in case a finishing IO job queued a server task right before we inspected children.
                if (!pollServerTask()) {
                    return@runBlocking true
                }
                continue
            }
            val remainingMs = deadlineMs - System.currentTimeMillis()
            if (remainingMs <= 0L) {
                logger.warn("Timed out waiting {}ms for {} in-flight Suit IO jobs during shutdown", timeoutMs, activeChildren.size)
                return@runBlocking false
            }
            val waitSlice = minOf(sliceMs.coerceAtLeast(1L), remainingMs)
            withTimeoutOrNull(waitSlice) {
                activeChildren.joinAll()
            }
        }
        @Suppress("UNREACHABLE_CODE")
        true
    }

    override fun onInitialize() {
        logger.info("Initializing Suit server mod (modId={})", MOD_ID)

        // Phase 2: Register server-side Polymer items on mod init before registries freeze.
        SuitItems.register()

        // Audit A-05 / M-9 / C-02: Validate environment profile eagerly on startup so misconfigured PROD halts immediately.
        val prodMode = SuitEnvironmentMode.fromEnv() == SuitEnvironmentMode.PROD
        isProdMode = prodMode
        if (prodMode) {
            DatabaseConfig.fromEnv()
        }

        // INV-THR-001 / C-02: Start PostgreSQL connection, Flyway migrations, and snapshot preloads on ioScope;
        // SERVER_STARTING awaits completion before opening player logins so DB zones/IFF never fail-open.
        bootstrapDeferred = ioScope.async {
            executeDatabaseBootstrap(prodMode)
        }

        PlayerJoinListener.register()
        SuitDeathListener.register()
        SuitArmoryGui.register()
        MothershipSafezone.register()
        ZoneEnforcementController.register()
        SuitDefenseMitigation.register()
        SuitFlightController.register()

        var partyPruneTickCounter = 0
        ServerTickEvents.END_SERVER_TICK.register {
            partyPruneTickCounter++
            if (partyPruneTickCounter >= 20) {
                partyPruneTickCounter = 0
                SocialRuntime.partyManager.pruneExpiredDisconnects()
            }
        }

        CommandRegistrationCallback.EVENT.register { dispatcher, _, _ ->
            BalanceCommand.register(dispatcher)
            BazaarCommand.register(dispatcher)
            SuitCommand.register(dispatcher)
            ZoneCommand.register(dispatcher)
        }

        ServerLifecycleEvents.SERVER_STARTING.register { server ->
            isShuttingDown = false
            if (ioScope.coroutineContext[Job]?.isCancelled == true) {
                ioScope = newIoScope()
                bootstrapDeferred = ioScope.async { executeDatabaseBootstrap(prodMode) }
            }
            // C-02: Guarantee DB handle + Social/Zone snapshots are ready before accepting player connections,
            // and halt fail-closed in PROD if DB/Flyway/preload failed.
            awaitBootstrapBeforeStart(
                deferred = bootstrapDeferred,
                prodMode = prodMode,
                onProdFailure = { server.halt(false) }
            )
        }

        ServerLifecycleEvents.SERVER_STARTED.register {
            isShuttingDown = false
            if (ioScope.coroutineContext[Job]?.isCancelled == true) {
                ioScope = newIoScope()
            }
            ServerSessionGuard.bindServerThread(Thread.currentThread())
            StaleDeliveryMonitor.start()
        }

        ServerLifecycleEvents.SERVER_STOPPING.register { server ->
            isShuttingDown = true
            logger.info("Server stopping: blocking new transactions, flushing open Armory GUIs, and draining in-flight Suit IO jobs")
            StaleDeliveryMonitor.stop()
            // C-5: Flush open Armory GUI escrows BEFORE playerList.saveAll() and BEFORE shutting down DB/ioScope.
            SuitArmoryGui.flushAllOpenGuisOnShutdown()
            // C-01 / M-1: Interleave pumping queued server tasks via public BlockableEventLoop.managedBlock()
            // with bounded IO waits so chained server.execute -> ioScope completions (DELIVERING releases,
            // fallback settlements, salvage drops) persist cleanly before DB shutdown.
            drainIoAndServerTasksForShutdown(
                scope = ioScope,
                pollServerTask = {
                    if (server.pendingTasksCount <= 0) {
                        false
                    } else {
                        var polled = false
                        server.managedBlock {
                            if (polled || server.pendingTasksCount <= 0) {
                                true
                            } else {
                                polled = true
                                false
                            }
                        }
                        polled
                    }
                }
            )
            ServerSessionGuard.clearServerThread()
            ioScope.cancel("Minecraft server stopping")
            BazaarCoordinator.clearInFlightForShutdown()
            SuitCommand.clearInFlightForShutdown()
            SuitArmoryGui.clearCommittingSessionsForShutdown()
            ZoneEnforcementController.clearAllState()
            ZoneRuntime.resetForShutdown()
            SocialRuntime.resetForShutdown()
            DatabaseManager.shutdown()
        }
    }
}
