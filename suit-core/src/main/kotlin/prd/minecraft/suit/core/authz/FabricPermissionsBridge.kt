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

    val PRIVILEGED_ROOTS: Set<String> = setOf(
        "suit.ops",
        "suit.owner",
        "suit.dev",
        "spark",
        "ledger",
        "chunky",
        "chunkyborder",
        "servercore",
        "bluemap",
        "grim",
        "styledchat",
        "styledplayerlist",
        "voicechat.admin"
    )

    internal fun isPrivilegedPermission(permission: String): Boolean {
        val perm = permission.trim().lowercase()
        return PRIVILEGED_ROOTS.any { root -> perm == root || perm.startsWith("$root.") }
    }

    internal fun evaluatePlayerPermission(uuid: UUID, permission: String): TriState {
        val perm = permission.trim().lowercase()
        return when (SuitAuthzEngine.evaluateCommand(uuid, perm)) {
            CommandAuthzDecision.ALLOW -> TriState.TRUE
            CommandAuthzDecision.DENY -> TriState.FALSE
            CommandAuthzDecision.UNSET -> if (isPrivilegedPermission(perm)) TriState.FALSE else TriState.DEFAULT
        }
    }

    fun register() {
        if (!registered.compareAndSet(false, true)) return

        PermissionCheckEvent.EVENT.register { source, permission ->
            evaluateSource(source, permission)
        }

        OfflinePermissionCheckEvent.EVENT.register { uuid, permission ->
            CompletableFuture.completedFuture(evaluatePlayerPermission(uuid, permission))
        }
    }

    internal fun evaluateSource(source: Any?, permission: String): TriState {
        val player = when (source) {
            is ServerPlayer -> source
            is CommandSourceStack -> source.player
            else -> null
        } ?: return TriState.DEFAULT
        return evaluatePlayerPermission(player.uuid, permission)
    }
}
