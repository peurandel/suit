package prd.minecraft.suit

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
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
import prd.minecraft.suit.exosuit.SuitFlightController
import prd.minecraft.suit.exosuit.SuitItems
import prd.minecraft.suit.exosuit.SuitPartRegistry
import prd.minecraft.suit.thread.ServerSessionGuard
import prd.minecraft.suit.world.MothershipSafezone

object Suit : ModInitializer {
    const val MOD_ID: String = "suit"

    val logger = LoggerFactory.getLogger(MOD_ID)

    /**
     * Application-level I/O coroutine scope for PostgreSQL and blocking I/O (INV-THR-001).
     */
    val ioScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onInitialize() {
        logger.info("Initializing Suit server mod (modId={})", MOD_ID)

        // Phase 2: Register server-side Polymer items on mod init before registries freeze.
        SuitItems.register()

        // INV-THR-001: initialize PostgreSQL connection, Flyway migrations, and dynamic registries on ioScope.
        ioScope.launch {
            if (DatabaseManager.connectFromEnv()) {
                DatabaseManager.handleOrNull()?.let { handle ->
                    runCatching {
                        DynamicParameterRegistry.loadFromDatabase(handle)
                        SuitBlueprintRegistry.loadFromDatabase(handle)
                        SuitPartRegistry.loadFromDatabase(handle)
                    }.onFailure { ex ->
                        logger.error("Failed to load initial Phase 2.5 registries from PostgreSQL", ex)
                    }
                }
            }
        }

        PlayerJoinListener.register()
        SuitDeathListener.register()
        SuitFlightController.register()
        MothershipSafezone.register()

        CommandRegistrationCallback.EVENT.register { dispatcher, _, _ ->
            BalanceCommand.register(dispatcher)
            BazaarCommand.register(dispatcher)
            SuitCommand.register(dispatcher)
        }

        ServerLifecycleEvents.SERVER_STARTED.register {
            ServerSessionGuard.bindServerThread(Thread.currentThread())
            StaleDeliveryMonitor.start()
        }

        ServerLifecycleEvents.SERVER_STOPPING.register {
            logger.info("Server stopping: cancelling Suit IO scope and closing database pool")
            StaleDeliveryMonitor.stop()
            ServerSessionGuard.clearServerThread()
            ioScope.cancel("Minecraft server stopping")
            DatabaseManager.shutdown()
        }
    }
}
