package prd.minecraft.suit.core.authz

import me.lucko.fabric.api.permissions.v0.OfflinePermissionCheckEvent
import me.lucko.fabric.api.permissions.v0.PermissionCheckEvent
import net.fabricmc.fabric.api.util.TriState
import net.minecraft.commands.CommandSourceStack
import net.minecraft.server.level.ServerPlayer
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Bridges `fabric-permissions-api-v0` (`PermissionCheckEvent` / `OfflinePermissionCheckEvent`) directly to
 * `:suit-core` Zanzibar single-ledger lock-free evaluation without requiring LuckPerms (`REQ-AUTHZ-004`).
 */
object FabricPermissionsBridge {
    private val registered = AtomicBoolean(false)

    internal fun checkPermission(uuid: UUID, permission: String): Boolean {
        return if (permission.equals("suit.owner", ignoreCase = true) ||
            permission.startsWith("suit.owner.", ignoreCase = true)
        ) {
            SuitAuthzEngine.check(AuthzSubject.user(uuid), "server", "global", "staff_owner")
        } else {
            SuitAuthzEngine.checkCommand(uuid, permission)
        }
    }

    fun register() {
        if (!registered.compareAndSet(false, true)) return

        PermissionCheckEvent.EVENT.register { source, permission ->
            evaluateSource(source, permission)
        }

        OfflinePermissionCheckEvent.EVENT.register { uuid, permission ->
            CompletableFuture.completedFuture(if (checkPermission(uuid, permission)) TriState.TRUE else TriState.DEFAULT)
        }
    }

    internal fun evaluateSource(source: Any?, permission: String): TriState {
        val player = when (source) {
            is ServerPlayer -> source
            is CommandSourceStack -> source.player
            else -> null
        } ?: return TriState.DEFAULT
        return if (checkPermission(player.uuid, permission)) {
            TriState.TRUE
        } else {
            TriState.DEFAULT
        }
    }
}
