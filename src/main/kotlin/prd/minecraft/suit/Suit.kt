package prd.minecraft.suit

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import net.fabricmc.api.ModInitializer
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents
import org.slf4j.LoggerFactory
import prd.minecraft.suit.database.DatabaseManager
import prd.minecraft.suit.event.PlayerJoinListener

object Suit : ModInitializer {
    const val MOD_ID: String = "suit"

    val logger = LoggerFactory.getLogger(MOD_ID)

    /**
     * Application-level I/O coroutine scope for PostgreSQL and blocking I/O (INV-THR-001).
     */
    val ioScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onInitialize() {
        logger.info("Initializing Suit server mod (modId={})", MOD_ID)

        // INV-THR-001: initialize PostgreSQL connection and Flyway migrations asynchronously on ioScope.
        ioScope.launch {
            DatabaseManager.connectFromEnv()
        }

        PlayerJoinListener.register()

        ServerLifecycleEvents.SERVER_STOPPING.register {
            logger.info("Server stopping: cancelling Suit IO scope and closing database pool")
            ioScope.cancel("Minecraft server stopping")
            DatabaseManager.shutdown()
        }
    }
}
