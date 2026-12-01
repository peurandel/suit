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
import org.slf4j.LoggerFactory
import prd.minecraft.suit.bazaar.StaleDeliveryMonitor
import prd.minecraft.suit.command.BalanceCommand
import prd.minecraft.suit.command.BazaarCommand
import prd.minecraft.suit.command.SuitCommand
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
import prd.minecraft.suit.thread.ServerSessionGuard
import prd.minecraft.suit.world.MothershipSafezone

object Suit : ModInitializer {
    const val MOD_ID: String = "suit"

    val logger = LoggerFactory.getLogger(MOD_ID)

    /**
     * Application-level I/O coroutine scope for PostgreSQL and blocking I/O (INV-THR-001).
     */
    val ioScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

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

        // INV-THR-001: initialize PostgreSQL connection, Flyway migrations, and dynamic registries on ioScope.
        // Each registry loads in its own fault-isolated guard so one failure never blocks the others (REQ-HARD-06).
        ioScope.launch {
            if (DatabaseManager.connectFromEnv()) {
                DatabaseManager.handleOrNull()?.let { handle ->
                    runCatching { DynamicParameterRegistry.loadFromDatabase(handle) }
                        .onFailure { ex -> logger.error("Failed to load DynamicParameterRegistry from PostgreSQL; using defaults", ex) }
                    runCatching { SuitBlueprintRegistry.loadFromDatabase(handle) }
                        .onFailure { ex -> logger.error("Failed to load SuitBlueprintRegistry from PostgreSQL; using defaults", ex) }
                    SuitPartRegistry.loadFromDatabaseOrFallback(handle)
                }
            }
        }

        PlayerJoinListener.register()
        SuitDeathListener.register()
        SuitArmoryGui.register()
        MothershipSafezone.register()
        SuitDefenseMitigation.register()
        SuitFlightController.register()

        CommandRegistrationCallback.EVENT.register { dispatcher, _, _ ->
            BalanceCommand.register(dispatcher)
            BazaarCommand.register(dispatcher)
            SuitCommand.register(dispatcher)
        }

        ServerLifecycleEvents.SERVER_STARTED.register {
            isShuttingDown = false
            ServerSessionGuard.bindServerThread(Thread.currentThread())
            StaleDeliveryMonitor.start()
        }

        ServerLifecycleEvents.SERVER_STOPPING.register {
            isShuttingDown = true
            logger.info("Server stopping: blocking new transactions, flushing open Armory GUIs, and draining in-flight Suit IO jobs")
            StaleDeliveryMonitor.stop()
            // C-5: Flush open Armory GUI escrows BEFORE playerList.saveAll() and BEFORE shutting down DB/ioScope.
            SuitArmoryGui.flushAllOpenGuisOnShutdown()
            // Drain active DB coroutines up to 5 seconds so in-flight commits/escrow writes persist cleanly.
            runBlocking {
                val activeChildren = ioScope.coroutineContext[Job]?.children?.toList().orEmpty()
                if (activeChildren.isNotEmpty()) {
                    val finished = withTimeoutOrNull(5_000L) {
                        activeChildren.joinAll()
                        true
                    }
                    if (finished == null) {
                        logger.warn("Timed out waiting 5s for {} in-flight Suit IO jobs during shutdown", activeChildren.size)
                    }
                }
            }
            ServerSessionGuard.clearServerThread()
            ioScope.cancel("Minecraft server stopping")
            DatabaseManager.shutdown()
        }
    }
}
