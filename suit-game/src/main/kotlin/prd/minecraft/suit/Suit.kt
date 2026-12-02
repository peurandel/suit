package prd.minecraft.suit

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import net.fabricmc.api.ModInitializer
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents
import org.slf4j.LoggerFactory
import prd.minecraft.suit.bazaar.StaleDeliveryMonitor
import prd.minecraft.suit.command.BalanceCommand
import prd.minecraft.suit.command.BazaarCommand
import prd.minecraft.suit.command.SuitCommand
import prd.minecraft.suit.command.ZoneCommand
import prd.minecraft.suit.config.DynamicParameterRegistry
import prd.minecraft.suit.database.DatabaseManager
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

object Suit : ModInitializer {
    const val MOD_ID: String = "suit"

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
     * while in-flight DB transactions drain cleanly (`H-9`).
     */
    @Volatile
    var isShuttingDown: Boolean = false
        private set

    override fun onInitialize() {
        logger.info("Initializing Suit server mod (modId={})", MOD_ID)

        // Phase 2: Register server-side Polymer items on mod init before registries freeze.
        SuitItems.register()

        // Audit A-05 / M-9: Validate environment profile eagerly on startup so misconfigured PROD halts immediately.
        val prodMode = prd.minecraft.suit.database.SuitEnvironmentMode.fromEnv() == prd.minecraft.suit.database.SuitEnvironmentMode.PROD
        if (prodMode) {
            prd.minecraft.suit.database.DatabaseConfig.fromEnv()
        }

        // INV-THR-001: initialize PostgreSQL connection, Flyway migrations, and dynamic registries on ioScope.
        // Preload registries BEFORE publishing the active DB handle so runtime commands never observe default rates (M-9).
        ioScope.launch {
            val opened = DatabaseManager.openHandleFromEnv(failFastOnProd = prodMode)
            if (opened != null) {
                val (handle, config) = opened
                runCatching { DynamicParameterRegistry.loadFromDatabase(handle) }
                    .onFailure { ex -> logger.error("Failed to load DynamicParameterRegistry from PostgreSQL; using defaults", ex) }
                runCatching { SuitBlueprintRegistry.loadFromDatabase(handle) }
                    .onFailure { ex -> logger.error("Failed to load SuitBlueprintRegistry from PostgreSQL; using defaults", ex) }
                SuitPartRegistry.loadFromDatabaseOrFallback(handle)
                val socialLoaded = runCatching { SocialRuntime.preloadFromDatabase(handle) }
                    .onFailure { ex -> logger.error("Failed to preload SocialRuntime snapshot from PostgreSQL", ex) }
                    .isSuccess
                if (!socialLoaded && prodMode) {
                    logger.error("Aborting DB handle publication in PROD mode because SocialRuntime preload failed (fail-closed IFF)")
                    handle.close()
                    return@launch
                }
                val zonesLoaded = runCatching { ZoneRuntime.preloadFromDatabase(handle) }
                    .onFailure { ex -> logger.error("Failed to preload ZoneRuntime snapshot from PostgreSQL", ex) }
                    .isSuccess
                if (!zonesLoaded && prodMode) {
                    logger.error("Aborting DB handle publication in PROD mode because ZoneRuntime preload failed (fail-closed zones)")
                    handle.close()
                    return@launch
                }
                DatabaseManager.publishHandle(handle, config)
            }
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

        ServerLifecycleEvents.SERVER_STARTED.register {
            isShuttingDown = false
            if (ioScope.coroutineContext[Job]?.isCancelled == true) {
                ioScope = newIoScope()
            }
            ServerSessionGuard.bindServerThread(Thread.currentThread())
            StaleDeliveryMonitor.start()
        }

        ServerLifecycleEvents.SERVER_STOPPING.register {
            isShuttingDown = true
            logger.info("Server stopping: blocking new transactions, flushing open Armory GUIs, and draining in-flight Suit IO jobs")
            StaleDeliveryMonitor.stop()
            // C-5: Flush open Armory GUI escrows BEFORE playerList.saveAll() and BEFORE shutting down DB/ioScope.
            SuitArmoryGui.flushAllOpenGuisOnShutdown()
            // M-1: Iteratively drain active AND chained DB coroutines up to 5 seconds total so
            // in-flight commits, fallback settlements, and rollback escrows persist cleanly.
            runBlocking {
                val deadlineMs = System.currentTimeMillis() + 5_000L
                while (true) {
                    val activeChildren = ioScope.coroutineContext[Job]?.children?.filter { it.isActive }?.toList().orEmpty()
                    if (activeChildren.isEmpty()) break
                    val remainingMs = deadlineMs - System.currentTimeMillis()
                    if (remainingMs <= 0L) {
                        logger.warn("Timed out waiting 5s for {} in-flight Suit IO jobs during shutdown", activeChildren.size)
                        break
                    }
                    val finished = withTimeoutOrNull(remainingMs) {
                        activeChildren.joinAll()
                        true
                    }
                    if (finished == null) {
                        logger.warn("Timed out waiting 5s for {} in-flight Suit IO jobs during shutdown", activeChildren.size)
                        break
                    }
                }
            }
            ServerSessionGuard.clearServerThread()
            ioScope.cancel("Minecraft server stopping")
            ZoneEnforcementController.clearAllState()
            ZoneRuntime.resetForShutdown()
            SocialRuntime.resetForShutdown()
            DatabaseManager.shutdown()
        }
    }
}
