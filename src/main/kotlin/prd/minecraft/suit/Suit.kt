package prd.minecraft.suit

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import net.fabricmc.api.ModInitializer
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents
import org.slf4j.LoggerFactory

object Suit : ModInitializer {
    const val MOD_ID: String = "suit"

    val logger = LoggerFactory.getLogger(MOD_ID)

    /**
     * Application-level I/O coroutine scope for PostgreSQL and blocking I/O (INV-THR-001).
     */
    val ioScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onInitialize() {
        logger.info("Initializing Suit server mod (modId={})", MOD_ID)

        ServerLifecycleEvents.SERVER_STOPPING.register {
            logger.info("Server stopping: cancelling Suit IO scope")
            ioScope.cancel("Minecraft server stopping")
        }
    }
}

