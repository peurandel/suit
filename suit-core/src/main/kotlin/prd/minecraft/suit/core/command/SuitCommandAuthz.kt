package prd.minecraft.suit.core.command

import me.lucko.fabric.api.permissions.v0.Permissions as FabricPermissions
import net.fabricmc.fabric.api.util.TriState
import net.minecraft.commands.CommandSourceStack
import net.minecraft.server.level.ServerPlayer
import net.minecraft.server.permissions.Permissions as McPermissions
import prd.minecraft.suit.core.SuitCoreRuntime
import prd.minecraft.suit.core.authz.AuthzSubject
import prd.minecraft.suit.core.authz.SuitAuthzEngine
import java.util.UUID

/**
 * Unified Zanzibar + `fabric-permissions-api` command authorization (`ADR-023`, `INV-AUTHZ-001 ~ 002`).
 *
 * Eliminates hardcoded vanilla OP checks for players (`COMMANDS_GAMEMASTER` / `COMMANDS_ADMIN`).
 * Only the dedicated server **console** (`entity == null && COMMANDS_OWNER && textName == "Server"`)
 * retains an emergency bootstrap fallback so `/execute as <entity>` cannot bypass Zanzibar.
 */
object SuitCommandAuthz {
    const val DEV_ENV_VAR: String = "SUIT_DEV_COMMANDS"

    fun isConsoleBootstrap(source: CommandSourceStack): Boolean =
        source.entity == null &&
            source.permissions().hasPermission(McPermissions.COMMANDS_OWNER) &&
            source.textName == "Server"

    private inline fun checkFabricOrZanzibar(
        source: CommandSourceStack,
        node: String,
        zanzibarCheck: () -> Boolean
    ): Boolean = when (FabricPermissions.getPermissionValue(source, node)) {
        TriState.TRUE -> true
        TriState.FALSE -> false
        TriState.DEFAULT -> zanzibarCheck()
    }

    private inline fun checkFabricOrZanzibar(
        player: ServerPlayer,
        node: String,
        zanzibarCheck: () -> Boolean
    ): Boolean = when (FabricPermissions.getPermissionValue(player, node)) {
        TriState.TRUE -> true
        TriState.FALSE -> false
        TriState.DEFAULT -> zanzibarCheck()
    }

    fun isOwner(source: CommandSourceStack): Boolean {
        if (isConsoleBootstrap(source)) return true
        val uuid = source.player?.uuid ?: return false
        return SuitAuthzEngine.check(AuthzSubject.user(uuid), "server", "global", "staff_owner")
    }

    fun isOwner(player: ServerPlayer): Boolean =
        SuitAuthzEngine.check(AuthzSubject.user(player.uuid), "server", "global", "staff_owner")

    fun isAdmin(source: CommandSourceStack): Boolean {
        if (isConsoleBootstrap(source)) return true
        if (isOwner(source)) return true
        val uuid = source.player?.uuid ?: return false
        return checkFabricOrZanzibar(source, "suit.ops.admin") {
            SuitAuthzEngine.check(AuthzSubject.user(uuid), "server", "global", "staff_admin")
        }
    }

    /** Zero-allocation player admin check for hot-path tick/event guards (`ZoneEnforcementController`). */
    fun isAdmin(player: ServerPlayer): Boolean {
        if (isOwner(player)) return true
        return checkFabricOrZanzibar(player, "suit.ops.admin") {
            SuitAuthzEngine.check(AuthzSubject.user(player.uuid), "server", "global", "staff_admin")
        }
    }

    fun isModerator(source: CommandSourceStack): Boolean {
        if (isConsoleBootstrap(source)) return true
        if (isAdmin(source)) return true
        val uuid = source.player?.uuid ?: return false
        return checkFabricOrZanzibar(source, "suit.ops") {
            SuitAuthzEngine.check(AuthzSubject.user(uuid), "server", "global", "staff_moderator")
        }
    }

    fun isModerator(player: ServerPlayer): Boolean {
        if (isAdmin(player)) return true
        return checkFabricOrZanzibar(player, "suit.ops") {
            SuitAuthzEngine.check(AuthzSubject.user(player.uuid), "server", "global", "staff_moderator")
        }
    }

    fun isCouncil(source: CommandSourceStack): Boolean {
        if (isConsoleBootstrap(source)) return true
        val uuid = source.player?.uuid ?: return false
        return SuitAuthzEngine.check(AuthzSubject.user(uuid), "mothership", "main", "council_member")
    }

    fun isJudiciary(source: CommandSourceStack): Boolean {
        if (isConsoleBootstrap(source)) return true
        val uuid = source.player?.uuid ?: return false
        return SuitAuthzEngine.check(AuthzSubject.user(uuid), "mothership", "main", "judiciary")
    }

    fun canExecuteNode(source: CommandSourceStack, permissionNode: String): Boolean {
        if (isConsoleBootstrap(source)) return true
        val uuid = source.player?.uuid ?: return false
        return checkFabricOrZanzibar(source, permissionNode) {
            SuitAuthzEngine.checkCommand(uuid, permissionNode)
        }
    }

    fun canAccessOpsRoot(source: CommandSourceStack): Boolean =
        isModerator(source) ||
            isCouncil(source) ||
            (isJudiciary(source) &&
                prd.minecraft.suit.config.MothershipGovernanceRegistry.effectiveMode(
                    prd.minecraft.suit.config.MothershipGovernanceService.CIVIC_SANCTIONS
                ) != prd.minecraft.suit.config.GovernanceMode.OPERATOR) ||
            canExecuteNode(source, "suit.ops.config") ||
            canExecuteNode(source, "suit.ops.config.admin") ||
            canExecuteNode(source, "suit.ops.perm")

    fun suggestMatches(
        builder: com.mojang.brigadier.suggestion.SuggestionsBuilder,
        candidates: Iterable<String>
    ): java.util.concurrent.CompletableFuture<com.mojang.brigadier.suggestion.Suggestions> {
        val prefix = builder.remaining.lowercase()
        for (candidate in candidates) {
            if (prefix.isEmpty() || candidate.lowercase().startsWith(prefix)) {
                builder.suggest(candidate)
            }
        }
        return builder.buildFuture()
    }

    fun isDevCommandsEnabled(
        prodMode: Boolean = SuitCoreRuntime.isProdMode,
        envValue: String? = System.getenv(DEV_ENV_VAR)
    ): Boolean = !prodMode || envValue?.equals("true", ignoreCase = true) == true

    fun canUseDev(
        source: CommandSourceStack,
        prodMode: Boolean = SuitCoreRuntime.isProdMode,
        envValue: String? = System.getenv(DEV_ENV_VAR)
    ): Boolean = isDevCommandsEnabled(prodMode, envValue) && isOwner(source)

    fun actorUuidOrNull(source: CommandSourceStack): UUID? =
        source.player?.uuid ?: if (isConsoleBootstrap(source)) OpsConfirmRegistry.CONSOLE_ACTOR_UUID else null

    /** Resolves an online player name first and falls back to UUID literal parsing (`ADR-023`). */
    fun resolvePlayerUuid(source: CommandSourceStack, rawTarget: String): UUID? =
        resolvePlayerUuid(rawTarget) { name -> source.server.playerList.getPlayerByName(name)?.uuid }

    internal fun resolvePlayerUuid(rawTarget: String, lookupByName: (String) -> UUID?): UUID? {
        val trimmed = rawTarget.trim()
        if (trimmed.isEmpty()) return null
        return lookupByName(trimmed) ?: runCatching { UUID.fromString(trimmed) }.getOrNull()
    }

    /**
     * Pure deterministic tier evaluation helper for unit tests verifying TAB visibility
     * across `user` / `council` / `mod` / `admin` / `owner` roles.
     */
    data class TierVisibility(
        val canSeePlayer: Boolean,
        val canSeeCouncil: Boolean,
        val canSeeOpsMod: Boolean,
        val canSeeOpsAdmin: Boolean,
        val canSeeDev: Boolean
    )

    fun evaluateTierVisibility(
        playerUuid: UUID?,
        isConsole: Boolean = false,
        prodMode: Boolean = false,
        devEnvValue: String? = null
    ): TierVisibility {
        if (isConsole) {
            return TierVisibility(
                canSeePlayer = true,
                canSeeCouncil = true,
                canSeeOpsMod = true,
                canSeeOpsAdmin = true,
                canSeeDev = isDevCommandsEnabled(prodMode, devEnvValue)
            )
        }
        if (playerUuid == null) {
            return TierVisibility(true, false, false, false, false)
        }
        val subj = AuthzSubject.user(playerUuid)
        val owner = SuitAuthzEngine.check(subj, "server", "global", "staff_owner")
        val admin = owner || SuitAuthzEngine.check(subj, "server", "global", "staff_admin")
        val mod = admin || SuitAuthzEngine.check(subj, "server", "global", "staff_moderator")
        val council = SuitAuthzEngine.check(subj, "mothership", "main", "council_member")
        return TierVisibility(
            canSeePlayer = true,
            canSeeCouncil = council || admin,
            canSeeOpsMod = mod,
            canSeeOpsAdmin = admin,
            canSeeDev = owner && isDevCommandsEnabled(prodMode, devEnvValue)
        )
    }
}
