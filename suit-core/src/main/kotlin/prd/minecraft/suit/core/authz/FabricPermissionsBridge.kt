package prd.minecraft.suit.core.authz

import me.lucko.fabric.api.permissions.v0.OfflinePermissionCheckEvent
import me.lucko.fabric.api.permissions.v0.PermissionCheckEvent
import net.fabricmc.fabric.api.util.TriState
import net.minecraft.commands.CommandSourceStack
import net.minecraft.server.level.ServerPlayer
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Bridges `fabric-permissions-api-v0` (`PermissionCheckEvent` / `OfflinePermissionCheckEvent`) directly to
 * `:suit-core` Zanzibar single-ledger lock-free evaluation without requiring LuckPerms (`REQ-AUTHZ-004`).
 */
object FabricPermissionsBridge {
    private val registered = AtomicBoolean(false)

    fun register() {
        if (!registered.compareAndSet(false, true)) return

        PermissionCheckEvent.EVENT.register { source, permission ->
            evaluateSource(source, permission)
        }

        OfflinePermissionCheckEvent.EVENT.register { uuid, permission ->
            val allowed = SuitAuthzEngine.checkCommand(uuid, permission)
            CompletableFuture.completedFuture(if (allowed) TriState.TRUE else TriState.DEFAULT)
        }
    }

    internal fun evaluateSource(source: Any?, permission: String): TriState {
        val player = when (source) {
            is ServerPlayer -> source
            is CommandSourceStack -> source.player
            else -> null
        } ?: return TriState.DEFAULT
        return if (SuitAuthzEngine.checkCommand(player.uuid, permission)) {
            TriState.TRUE
        } else {
            TriState.DEFAULT
        }
    }
}
