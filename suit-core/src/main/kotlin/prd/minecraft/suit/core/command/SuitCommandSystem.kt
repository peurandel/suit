package prd.minecraft.suit.core.command

import com.mojang.brigadier.CommandDispatcher
import com.mojang.brigadier.arguments.StringArgumentType
import com.mojang.brigadier.builder.LiteralArgumentBuilder
import com.mojang.brigadier.tree.CommandNode
import eu.pb4.sgui.api.elements.GuiElementBuilder
import eu.pb4.sgui.api.gui.SimpleGui
import me.lucko.fabric.api.permissions.v0.Permissions as FabricPermissions
import net.fabricmc.fabric.api.util.TriState
import net.minecraft.ChatFormatting
import net.minecraft.commands.CommandSourceStack
import net.minecraft.commands.Commands
import net.minecraft.network.chat.ClickEvent
import net.minecraft.network.chat.Component
import net.minecraft.network.chat.HoverEvent
import net.minecraft.server.level.ServerPlayer
import net.minecraft.server.permissions.Permissions as McPermissions
import net.minecraft.world.inventory.MenuType
import net.minecraft.world.item.Item
import net.minecraft.world.item.Items
import prd.minecraft.suit.core.SuitCoreRuntime
import prd.minecraft.suit.core.authz.AuthzSubject
import prd.minecraft.suit.core.authz.SuitAuthzEngine
import prd.minecraft.suit.core.combat.CombatTagTracker
import prd.minecraft.suit.core.gui.SuitGuiApi
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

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
        return SuitAuthzEngine.check(AuthzSubject.user(uuid), "server", "global", "staff_admin")
    }

    /** Zero-allocation player admin check for hot-path tick/event guards (`ZoneEnforcementController`). */
    fun isAdmin(player: ServerPlayer): Boolean {
        if (isOwner(player)) return true
        return SuitAuthzEngine.check(AuthzSubject.user(player.uuid), "server", "global", "staff_admin")
    }

    fun isModerator(source: CommandSourceStack): Boolean {
        if (isConsoleBootstrap(source)) return true
        if (isAdmin(source)) return true
        val uuid = source.player?.uuid ?: return false
        return SuitAuthzEngine.check(AuthzSubject.user(uuid), "server", "global", "staff_moderator")
    }

    fun isModerator(player: ServerPlayer): Boolean {
        if (isAdmin(player)) return true
        return SuitAuthzEngine.check(AuthzSubject.user(player.uuid), "server", "global", "staff_moderator")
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
            canExecuteNode(source, "suit.ops.config") ||
            canExecuteNode(source, "suit.ops.config.admin") ||
            canExecuteNode(source, "suit.ops.perm")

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
        val council = SuitAuthzEngine.check(subj, "mothership", "main", "council_member") ||
            SuitAuthzEngine.check(subj, "mothership", "main", "judiciary")
        return TierVisibility(
            canSeePlayer = true,
            canSeeCouncil = council || admin,
            canSeeOpsMod = mod,
            canSeeOpsAdmin = admin,
            canSeeDev = owner && isDevCommandsEnabled(prodMode, devEnvValue)
        )
    }
}

/**
 * 15-second actor-UUID-bound 2-step confirmation registry for destructive `/ops` commands (`ADR-023`).
 * Re-authorizes against the LIVE `CommandSourceStack` at confirm time, enforces per-actor/global caps,
 * uses 64-bit random tokens with `putIfAbsent`, and clears tokens on player disconnect.
 */
object OpsConfirmRegistry {
    const val CONFIRM_TTL_MS: Long = 15_000L
    const val MAX_PENDING_PER_ACTOR: Int = 5
    const val MAX_PENDING_GLOBAL: Int = 256
    val CONSOLE_ACTOR_UUID: UUID = UUID(0L, 0L)
    private val rng = SecureRandom()

    data class PendingConfirm(
        val token: String,
        val actorUuid: UUID,
        val summary: String,
        val reason: String,
        val expiresAtMs: Long,
        val authorize: (CommandSourceStack) -> Boolean,
        val liveAction: (CommandSourceStack?) -> Int
    )

    sealed class RequestResult {
        data class Created(val token: String, val expiresAtMs: Long) : RequestResult()
        data class Rejected(val message: String) : RequestResult()
    }

    sealed class ConfirmResult {
        data class Executed(val summary: String, val reason: String, val commandResult: Int) : ConfirmResult()
        data class Rejected(val message: String) : ConfirmResult()
    }

    private val pending = ConcurrentHashMap<String, PendingConfirm>()

    /** Pure deterministic request API for unit tests (no live `CommandSourceStack` needed). */
    fun request(
        actorUuid: UUID,
        summary: String,
        reason: String,
        nowMs: Long = CombatTagTracker.monotonicMillis(),
        action: () -> Unit
    ): RequestResult = requestInternal(
        actorUuid = actorUuid,
        summary = summary,
        reason = reason,
        nowMs = nowMs,
        authorize = { true },
        action = {
            action()
            1
        }
    )

    fun requestLive(
        actorUuid: UUID,
        summary: String,
        reason: String,
        nowMs: Long = CombatTagTracker.monotonicMillis(),
        authorize: (CommandSourceStack) -> Boolean,
        action: (CommandSourceStack) -> Int
    ): RequestResult = requestInternal(
        actorUuid = actorUuid,
        summary = summary,
        reason = reason,
        nowMs = nowMs,
        authorize = authorize,
        action = { src -> action(requireNotNull(src) { "Live CommandSourceStack required" }) }
    )

    private fun requestInternal(
        actorUuid: UUID,
        summary: String,
        reason: String,
        nowMs: Long,
        authorize: (CommandSourceStack) -> Boolean,
        action: (CommandSourceStack?) -> Int
    ): RequestResult {
        val cleanReason = reason.trim()
        if (cleanReason.isEmpty()) {
            return RequestResult.Rejected("감사 사유(reason)는 필수이며 비워둘 수 없습니다.")
        }
        if (cleanReason.length > 256) {
            return RequestResult.Rejected("감사 사유는 256자를 초과할 수 없습니다.")
        }
        pruneExpired(nowMs)
        if (pending.size >= MAX_PENDING_GLOBAL) {
            return RequestResult.Rejected("대기 중인 운영 확인 요청이 너무 많습니다. 잠시 후 다시 시도하세요.")
        }
        val actorCount = pending.values.count { it.actorUuid == actorUuid }
        if (actorCount >= MAX_PENDING_PER_ACTOR) {
            return RequestResult.Rejected("동시에 대기할 수 있는 확인 토큰은 최대 ${MAX_PENDING_PER_ACTOR}개입니다. 기존 요청을 확인 또는 취소하세요.")
        }
        val expiresAt = nowMs + CONFIRM_TTL_MS
        repeat(8) {
            val token = generateToken()
            val entry = PendingConfirm(token, actorUuid, summary, cleanReason, expiresAt, authorize, action)
            if (pending.putIfAbsent(token, entry) == null) {
                return RequestResult.Created(token, expiresAt)
            }
        }
        return RequestResult.Rejected("확인 토큰 생성에 실패했습니다. 다시 시도하세요.")
    }

    /**
     * Convenience wrapper that sends a clickable `[실행 확인]` + `[취소]` prompt to [source].
     * Re-authorizes [authorize] and passes the LIVE `CommandSourceStack` to [action] on `<confirmPrefix> confirm`.
     */
    fun promptConfirmation(
        source: CommandSourceStack,
        summary: String,
        reason: String,
        authorize: (CommandSourceStack) -> Boolean = SuitCommandAuthz::isAdmin,
        confirmPrefix: String = "/ops",
        action: (CommandSourceStack) -> Int
    ): Int {
        val cleanPrefix = confirmPrefix.trim().trimEnd('/').ifEmpty { "/ops" }
        val tag = if (cleanPrefix.startsWith("/hub")) "Hub 의회" else "Ops"
        val actorUuid = SuitCommandAuthz.actorUuidOrNull(source) ?: run {
            source.sendFailure(Component.literal("[$tag] 플레이어 또는 서버 콘솔에서만 확인 토큰을 요청할 수 있습니다."))
            return 0
        }
        return when (val res = requestLive(actorUuid, summary, reason, authorize = authorize, action = action)) {
            is RequestResult.Rejected -> {
                source.sendFailure(Component.literal("[$tag] ${res.message}"))
                0
            }
            is RequestResult.Created -> {
                val confirmCmd = "$cleanPrefix confirm ${res.token}"
                val cancelCmd = "$cleanPrefix cancel ${res.token}"
                val confirmBtn = Component.literal("[실행 확인]")
                    .withStyle { style ->
                        style.withColor(ChatFormatting.RED)
                            .withBold(true)
                            .withClickEvent(ClickEvent.RunCommand(confirmCmd))
                            .withHoverEvent(HoverEvent.ShowText(Component.literal("$confirmCmd 실행 (15초 제한)")))
                    }
                val cancelBtn = Component.literal("[취소]")
                    .withStyle { style ->
                        style.withColor(ChatFormatting.GRAY)
                            .withClickEvent(ClickEvent.RunCommand(cancelCmd))
                            .withHoverEvent(HoverEvent.ShowText(Component.literal("대기 중인 확인 토큰을 취소합니다.")))
                    }
                source.sendSuccess(
                    {
                        Component.literal("[$tag 확인 필요] $summary | 사유: ${reason.trim()} (15초 내 확인)\n  ")
                            .withStyle(ChatFormatting.GOLD)
                            .append(confirmBtn)
                            .append(Component.literal("  "))
                            .append(cancelBtn)
                            .append(Component.literal("  ($confirmCmd)").withStyle(ChatFormatting.DARK_GRAY))
                    },
                    false
                )
                1
            }
        }
    }

    /** Unit-test confirm overload (invokes pure action without a live `CommandSourceStack`). */
    fun confirm(
        actorUuid: UUID,
        rawToken: String,
        nowMs: Long = CombatTagTracker.monotonicMillis()
    ): ConfirmResult {
        val token = rawToken.trim().lowercase()
        val entry = pending[token]
            ?: return ConfirmResult.Rejected("유효하지 않거나 이미 만료된 확인 토큰입니다: $rawToken")
        if (nowMs > entry.expiresAtMs) {
            pending.remove(token, entry)
            return ConfirmResult.Rejected("확인 토큰이 만료되었습니다 (15초 제한 초과). 명령을 다시 요청하세요.")
        }
        if (entry.actorUuid != actorUuid) {
            return ConfirmResult.Rejected("본인이 요청한 확인 토큰만 승인할 수 있습니다.")
        }
        if (!pending.remove(token, entry)) {
            return ConfirmResult.Rejected("이미 처리된 확인 토큰입니다.")
        }
        val rc = entry.liveAction.invoke(null)
        return ConfirmResult.Executed(entry.summary, entry.reason, rc)
    }

    /** Live-server confirm that re-verifies [PendingConfirm.authorize] and passes the live [source]. */
    fun confirmLive(
        source: CommandSourceStack,
        rawToken: String,
        nowMs: Long = CombatTagTracker.monotonicMillis()
    ): ConfirmResult {
        val actorUuid = SuitCommandAuthz.actorUuidOrNull(source)
            ?: return ConfirmResult.Rejected("플레이어 또는 서버 콘솔에서만 확인 토큰을 승인할 수 있습니다.")
        val token = rawToken.trim().lowercase()
        val entry = pending[token]
            ?: return ConfirmResult.Rejected("유효하지 않거나 이미 만료된 확인 토큰입니다: $rawToken")
        if (nowMs > entry.expiresAtMs) {
            pending.remove(token, entry)
            return ConfirmResult.Rejected("확인 토큰이 만료되었습니다 (15초 제한 초과). 명령을 다시 요청하세요.")
        }
        if (entry.actorUuid != actorUuid) {
            return ConfirmResult.Rejected("본인이 요청한 확인 토큰만 승인할 수 있습니다.")
        }
        if (!entry.authorize(source)) {
            pending.remove(token, entry)
            return ConfirmResult.Rejected("권한이 변경되어 이 작업을 승인할 수 없습니다.")
        }
        if (!pending.remove(token, entry)) {
            return ConfirmResult.Rejected("이미 처리된 확인 토큰입니다.")
        }
        val rc = entry.liveAction.invoke(source)
        return ConfirmResult.Executed(entry.summary, entry.reason, rc)
    }

    fun cancel(actorUuid: UUID, rawToken: String): Boolean {
        val token = rawToken.trim().lowercase()
        val entry = pending[token] ?: return false
        if (entry.actorUuid != actorUuid) return false
        return pending.remove(token, entry)
    }

    fun clearActor(actorUuid: UUID) {
        pending.entries.removeIf { (_, v) -> v.actorUuid == actorUuid }
    }

    fun pruneExpired(nowMs: Long = CombatTagTracker.monotonicMillis()) {
        pending.entries.removeIf { (_, v) -> nowMs > v.expiresAtMs }
    }

    fun clear() {
        pending.clear()
    }

    private fun generateToken(): String {
        val bytes = ByteArray(8)
        rng.nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }
}

enum class ShaderStrength(val displayName: String) {
    FULL("전체"),
    LOW("약하게"),
    OFF("끄기");

    fun next(): ShaderStrength = entries[(ordinal + 1) % entries.size]
}

data class PlayerUiSettings(
    val recoilKick: Boolean = true,
    val shaderStrength: ShaderStrength = ShaderStrength.FULL,
    val miniSidebar: Boolean = false
)

/**
 * Lightweight thread-safe per-player preference store backing `/settings` (`/opt`).
 * Evicted on player disconnect and cleared on server shutdown.
 */
object PlayerSettingsStore {
    private val DEFAULT = PlayerUiSettings()
    private val byPlayer = ConcurrentHashMap<UUID, PlayerUiSettings>()

    fun get(playerUuid: UUID): PlayerUiSettings = byPlayer[playerUuid] ?: DEFAULT

    fun update(playerUuid: UUID, transform: (PlayerUiSettings) -> PlayerUiSettings): PlayerUiSettings =
        byPlayer.compute(playerUuid) { _, cur -> transform(cur ?: DEFAULT) }!!

    fun isRecoilKickEnabled(playerUuid: UUID): Boolean = get(playerUuid).recoilKick

    fun remove(playerUuid: UUID) {
        byPlayer.remove(playerUuid)
    }

    fun clear() {
        byPlayer.clear()
    }
}

enum class HelpTier {
    PLAYER,
    COUNCIL,
    MODERATOR,
    ADMIN,
    DEV
}

data class HelpTopic(
    val topic: String,
    val title: String,
    val summary: String,
    val examples: List<Pair<String, String>>,
    val tier: HelpTier = HelpTier.PLAYER
)

data class MenuEntry(
    val id: String,
    val label: String,
    val description: String,
    val icon: () -> Item,
    val order: Int = 50,
    val visible: (ServerPlayer) -> Boolean = { true },
    val onClick: (ServerPlayer) -> Unit
)

/**
 * Acyclic 3-tier command compositor shared across all 14 independent Fabric JAR modules (`INV-MOD-001`, `ADR-023`).
 *
 * Modules contribute branches during `onRegisterCommands(...)`; [flushRoots] materializes `/menu` (`/m`),
 * `/settings` (`/opt`), `/help [topic]`, `/ops` (`/admin`), `/suitdev`, `/hub` (`/warp`), and `/ship`
 * strictly after all modules have registered, ensuring arbitrary optional JAR subsets boot cleanly.
 */
object SuitCommandRegistry {
    private val opsBranches = CopyOnWriteArrayList<() -> LiteralArgumentBuilder<CommandSourceStack>>()
    private val devBranches = CopyOnWriteArrayList<() -> LiteralArgumentBuilder<CommandSourceStack>>()
    private val hubBranches = CopyOnWriteArrayList<() -> LiteralArgumentBuilder<CommandSourceStack>>()
    private val hubCouncilBranches = CopyOnWriteArrayList<() -> LiteralArgumentBuilder<CommandSourceStack>>()
    private val shipBranches = CopyOnWriteArrayList<() -> LiteralArgumentBuilder<CommandSourceStack>>()
    private val helpTopics = ConcurrentHashMap<String, HelpTopic>()
    private val menuEntries = ConcurrentHashMap<String, MenuEntry>()

    @Volatile
    private var opsRootExecutor: ((CommandSourceStack) -> Int)? = null

    @Volatile
    private var hubRootExecutor: ((CommandSourceStack) -> Int)? = null

    @Volatile
    private var hubCouncilRootExecutor: ((CommandSourceStack) -> Int)? = null

    @Volatile
    private var shipRootExecutor: ((CommandSourceStack) -> Int)? = null

    fun beginRegistration() {
        opsBranches.clear()
        devBranches.clear()
        hubBranches.clear()
        hubCouncilBranches.clear()
        shipBranches.clear()
        helpTopics.clear()
        menuEntries.clear()
        opsRootExecutor = null
        hubRootExecutor = null
        hubCouncilRootExecutor = null
        shipRootExecutor = null
    }

    fun registerOpsBranch(factory: () -> LiteralArgumentBuilder<CommandSourceStack>) {
        opsBranches.add(factory)
    }

    fun registerDevBranch(factory: () -> LiteralArgumentBuilder<CommandSourceStack>) {
        devBranches.add(factory)
    }

    fun registerHubBranch(factory: () -> LiteralArgumentBuilder<CommandSourceStack>) {
        hubBranches.add(factory)
    }

    fun registerHubCouncilBranch(factory: () -> LiteralArgumentBuilder<CommandSourceStack>) {
        hubCouncilBranches.add(factory)
    }

    fun registerShipBranch(factory: () -> LiteralArgumentBuilder<CommandSourceStack>) {
        shipBranches.add(factory)
    }

    fun setOpsRootExecutor(executor: (CommandSourceStack) -> Int) {
        opsRootExecutor = executor
    }

    fun setHubRootExecutor(executor: (CommandSourceStack) -> Int) {
        hubRootExecutor = executor
    }

    fun setHubCouncilRootExecutor(executor: (CommandSourceStack) -> Int) {
        hubCouncilRootExecutor = executor
    }

    fun setShipRootExecutor(executor: (CommandSourceStack) -> Int) {
        shipRootExecutor = executor
    }

    fun registerHelpTopic(topic: HelpTopic) {
        helpTopics[topic.topic.lowercase()] = topic
    }

    fun registerMenuEntry(entry: MenuEntry) {
        menuEntries[entry.id] = entry
    }

    fun snapshotMenuEntries(player: ServerPlayer): List<MenuEntry> =
        menuEntries.values.filter { it.visible(player) }.sortedWith(compareBy<MenuEntry> { it.order }.thenBy { it.id })

    fun snapshotHelpTopics(
        source: CommandSourceStack,
        prodMode: Boolean = SuitCoreRuntime.isProdMode,
        devEnvValue: String? = System.getenv(SuitCommandAuthz.DEV_ENV_VAR)
    ): List<HelpTopic> =
        helpTopics.values
            .filter { canSeeHelpTopic(source, it, prodMode, devEnvValue) }
            .sortedWith(compareBy<HelpTopic> { it.tier.ordinal }.thenBy { it.topic })

    private fun canSeeHelpTopic(
        source: CommandSourceStack,
        topic: HelpTopic,
        prodMode: Boolean,
        devEnvValue: String? = System.getenv(SuitCommandAuthz.DEV_ENV_VAR)
    ): Boolean {
        if (topic.topic == "ops" && SuitCommandAuthz.canAccessOpsRoot(source)) {
            return true
        }
        return canSeeHelpTier(source, topic.tier, prodMode, devEnvValue)
    }

    private fun canSeeHelpTier(
        source: CommandSourceStack,
        tier: HelpTier,
        prodMode: Boolean,
        devEnvValue: String? = System.getenv(SuitCommandAuthz.DEV_ENV_VAR)
    ): Boolean = when (tier) {
        HelpTier.PLAYER -> true
        HelpTier.COUNCIL -> SuitCommandAuthz.isCouncil(source) || SuitCommandAuthz.isJudiciary(source) || SuitCommandAuthz.isAdmin(source)
        HelpTier.MODERATOR -> SuitCommandAuthz.isModerator(source)
        HelpTier.ADMIN -> SuitCommandAuthz.isAdmin(source)
        HelpTier.DEV -> SuitCommandAuthz.canUseDev(source, prodMode, devEnvValue)
    }

    private fun canConfirmHubCouncil(source: CommandSourceStack): Boolean =
        SuitCommandAuthz.isCouncil(source) || SuitCommandAuthz.isJudiciary(source) || SuitCommandAuthz.isAdmin(source)

    /**
     * Removes an existing vanilla root literal (e.g., `HelpCommand`'s `help -> <command:greedyString>`)
     * so Suit's `/help [topic]` is not shadowed by Brigadier's argument insertion order (`30-C2`).
     */
    private fun removeRootLiteral(dispatcher: CommandDispatcher<CommandSourceStack>, name: String) {
        runCatching {
            val root = dispatcher.root
            for (fieldName in arrayOf("children", "literals", "arguments")) {
                val field = CommandNode::class.java.getDeclaredField(fieldName)
                field.isAccessible = true
                @Suppress("UNCHECKED_CAST")
                val map = field.get(root) as? MutableMap<String, *>
                map?.remove(name)
            }
        }.onFailure { ex ->
            SuitCoreRuntime.logger.warn("Could not remove existing root literal /{}: {}", name, ex.message)
        }
    }

    private fun LiteralArgumentBuilder<CommandSourceStack>.attachBranchesSafely(
        rootName: String,
        factories: List<() -> LiteralArgumentBuilder<CommandSourceStack>>
    ) {
        for (factory in factories) {
            try {
                then(factory.invoke())
            } catch (ex: Exception) {
                SuitCoreRuntime.logger.error("Failed to attach branch to /{}", rootName, ex)
            }
        }
    }

    private fun buildConfirmSubcommand(
        tag: String,
        requiresCheck: ((CommandSourceStack) -> Boolean)? = null
    ): LiteralArgumentBuilder<CommandSourceStack> {
        val builder = Commands.literal("confirm")
        if (requiresCheck != null) builder.requires(requiresCheck)
        return builder.then(
            Commands.argument("token", StringArgumentType.word())
                .executes { ctx ->
                    val token = StringArgumentType.getString(ctx, "token")
                    when (val res = OpsConfirmRegistry.confirmLive(ctx.source, token)) {
                        is OpsConfirmRegistry.ConfirmResult.Executed -> {
                            if (res.commandResult > 0) {
                                ctx.source.sendSuccess(
                                    { Component.literal("[$tag] 확인 승인 — 실행 요청됨: ${res.summary} (사유: ${res.reason})").withStyle(ChatFormatting.GREEN) },
                                    true
                                )
                            }
                            res.commandResult
                        }
                        is OpsConfirmRegistry.ConfirmResult.Rejected -> {
                            ctx.source.sendFailure(Component.literal("[$tag] ${res.message}"))
                            0
                        }
                    }
                }
        )
    }

    private fun buildCancelSubcommand(
        tag: String,
        requiresCheck: ((CommandSourceStack) -> Boolean)? = null
    ): LiteralArgumentBuilder<CommandSourceStack> {
        val builder = Commands.literal("cancel")
        if (requiresCheck != null) builder.requires(requiresCheck)
        return builder.then(
            Commands.argument("token", StringArgumentType.word())
                .executes { ctx ->
                    val actor = SuitCommandAuthz.actorUuidOrNull(ctx.source) ?: run {
                        ctx.source.sendFailure(Component.literal("[$tag] 취소할 수 있는 본인 토큰이 없습니다."))
                        return@executes 0
                    }
                    val ok = OpsConfirmRegistry.cancel(actor, StringArgumentType.getString(ctx, "token"))
                    if (ok) {
                        ctx.source.sendSuccess({ Component.literal("[$tag] 대기 중인 확인 요청을 취소했습니다.").withStyle(ChatFormatting.GRAY) }, false)
                        1
                    } else {
                        ctx.source.sendFailure(Component.literal("[$tag] 취소할 수 있는 본인 토큰이 없습니다."))
                        0
                    }
                }
        )
    }

    /**
     * Registers [primary] and every alias in [aliases] with identical fresh Brigadier subtrees so both
     * bare root execution and TAB completion behave identically (avoids Brigadier `.redirect` root omission).
     */
    fun registerWithAliases(
        dispatcher: CommandDispatcher<CommandSourceStack>,
        primary: String,
        aliases: List<String>,
        configure: LiteralArgumentBuilder<CommandSourceStack>.() -> Unit
    ) {
        dispatcher.register(Commands.literal(primary).apply(configure))
        for (alias in aliases) {
            dispatcher.register(Commands.literal(alias).apply(configure))
        }
    }

    fun flushRoots(
        dispatcher: CommandDispatcher<CommandSourceStack>,
        prodMode: Boolean = SuitCoreRuntime.isProdMode,
        devEnvValue: String? = System.getenv(SuitCommandAuthz.DEV_ENV_VAR)
    ) {
        registerCoreHelpAndMenu()

        // 1. /menu (/m)
        registerWithAliases(dispatcher, "menu", listOf("m")) {
            executes { ctx ->
                val player = ctx.source.playerOrException
                SuitMainMenuGui.open(player)
                1
            }
        }

        // 2. /settings (/opt)
        registerWithAliases(dispatcher, "settings", listOf("opt")) {
            executes { ctx ->
                val player = ctx.source.playerOrException
                SuitSettingsGui.open(player)
                1
            }
            then(
                Commands.literal("recoil")
                    .then(Commands.literal("on").executes { ctx -> setRecoil(ctx.source.playerOrException, true) })
                    .then(Commands.literal("off").executes { ctx -> setRecoil(ctx.source.playerOrException, false) })
            )
            then(
                Commands.literal("shader")
                    .then(Commands.literal("full").executes { ctx -> setShader(ctx.source.playerOrException, ShaderStrength.FULL) })
                    .then(Commands.literal("low").executes { ctx -> setShader(ctx.source.playerOrException, ShaderStrength.LOW) })
                    .then(Commands.literal("off").executes { ctx -> setShader(ctx.source.playerOrException, ShaderStrength.OFF) })
            )
            then(
                Commands.literal("sidebar")
                    .then(Commands.literal("on").executes { ctx -> setSidebar(ctx.source.playerOrException, true) })
                    .then(Commands.literal("off").executes { ctx -> setSidebar(ctx.source.playerOrException, false) })
            )
        }

        // 3. /help [topic] — replace vanilla HelpCommand so clickable topic cards route cleanly
        removeRootLiteral(dispatcher, "help")
        dispatcher.register(
            Commands.literal("help")
                .executes { ctx -> showHelpOverview(ctx.source, prodMode, devEnvValue) }
                .then(
                    Commands.argument("topic", StringArgumentType.word())
                        .suggests { ctx, builder ->
                            for (t in snapshotHelpTopics(ctx.source, prodMode, devEnvValue)) {
                                builder.suggest(t.topic)
                            }
                            builder.buildFuture()
                        }
                        .executes { ctx -> showHelpTopic(dispatcher, ctx.source, StringArgumentType.getString(ctx, "topic"), prodMode, devEnvValue) }
                )
        )

        // 4. Unified Tier-2 /ops (alias /admin)
        registerWithAliases(dispatcher, "ops", listOf("admin")) {
            requires { src -> SuitCommandAuthz.canAccessOpsRoot(src) }
            executes { ctx ->
                val custom = opsRootExecutor
                if (custom != null && SuitCommandAuthz.isModerator(ctx.source)) {
                    custom.invoke(ctx.source)
                } else {
                    showHelpTopic(dispatcher, ctx.source, "ops", prodMode, devEnvValue)
                }
            }
            then(buildConfirmSubcommand("Ops"))
            then(buildCancelSubcommand("Ops"))
            attachBranchesSafely("ops", opsBranches)
        }

        // 5. Tier-3 PROD-locked /suitdev (never registered in PROD unless SUIT_DEV_COMMANDS=true)
        if (devBranches.isNotEmpty() && SuitCommandAuthz.isDevCommandsEnabled(prodMode, devEnvValue)) {
            dispatcher.register(
                Commands.literal("suitdev")
                    .requires { src -> SuitCommandAuthz.canUseDev(src, prodMode, devEnvValue) }
                    .executes { ctx -> showHelpTopic(dispatcher, ctx.source, "suitdev", prodMode, devEnvValue) }
                    .apply { attachBranchesSafely("suitdev", devBranches) }
            )
        }

        // 6. Optional shared /hub (/warp) composed from mothership + research + council branches
        if (hubRootExecutor != null || hubBranches.isNotEmpty() || hubCouncilRootExecutor != null || hubCouncilBranches.isNotEmpty()) {
            registerWithAliases(dispatcher, "hub", listOf("warp")) {
                executes { ctx ->
                    hubRootExecutor?.invoke(ctx.source) ?: showHelpTopic(dispatcher, ctx.source, "hub", prodMode, devEnvValue)
                }
                attachBranchesSafely("hub", hubBranches)
                if (hubCouncilRootExecutor != null || hubCouncilBranches.isNotEmpty()) {
                    then(
                        Commands.literal("council")
                            .executes { ctx ->
                                val councilExec = hubCouncilRootExecutor
                                if (councilExec != null) {
                                    councilExec.invoke(ctx.source)
                                } else {
                                    val councilNode = dispatcher.root.getChild("hub")?.getChild("council")
                                    if (councilNode != null) {
                                        sendSmartUsage(dispatcher, councilNode, "/hub council", ctx.source)
                                    } else {
                                        showHelpTopic(dispatcher, ctx.source, "council", prodMode, devEnvValue)
                                    }
                                }
                            }
                            .then(buildConfirmSubcommand("Hub 의회", ::canConfirmHubCouncil))
                            .then(buildCancelSubcommand("Hub 의회", ::canConfirmHubCouncil))
                            .apply { attachBranchesSafely("hub council", hubCouncilBranches) }
                    )
                }
            }
        }

        // 7. Optional shared /ship composed from vessel-core + guild-ships branches
        if (shipRootExecutor != null || shipBranches.isNotEmpty()) {
            dispatcher.register(
                Commands.literal("ship")
                    .executes { ctx ->
                        shipRootExecutor?.invoke(ctx.source) ?: showHelpTopic(dispatcher, ctx.source, "ship", prodMode, devEnvValue)
                    }
                    .apply { attachBranchesSafely("ship", shipBranches) }
            )
        }
    }

    private fun registerCoreHelpAndMenu() {
        registerMenuEntry(
            MenuEntry(
                id = "settings",
                label = "개인 설정 (/settings)",
                description = "카메라 반동 킥 · 셰이더/사이드바 (준비 중)",
                icon = { Items.COMPARATOR },
                order = 90,
                onClick = { player -> SuitSettingsGui.open(player) }
            )
        )
        registerHelpTopic(
            HelpTopic(
                topic = "menu",
                title = "메인 메뉴 & 설정",
                summary = "장착된 모든 모듈을 GUI로 빠르게 여는 통합 허브입니다.",
                examples = listOf(
                    "/menu" to "통합 메인 메뉴 열기 (별칭: /m)",
                    "/settings" to "개인 화면/반동 설정 열기 (별칭: /opt)",
                    "/balance" to "내 코인 잔고 조회 (별칭: /bal)"
                ),
                tier = HelpTier.PLAYER
            )
        )
        registerHelpTopic(
            HelpTopic(
                topic = "council",
                title = "모선 의회 거버넌스 (/hub council)",
                summary = "의회·사법부·관리자 전용 거버넌스 명령입니다. 변경/제재는 15초 2단계 확인 + 사유가 필수입니다.",
                examples = listOf(
                    "/hub council config" to "COUNCIL 등급 동적 파라미터 조회/변경 (`council_member`)",
                    "/hub council sanction" to "CIVIC 트랙 제재 발급 (`judiciary`, `:suit-ops` 로드 시)",
                    "/hub council confirm" to "대기 중인 의회 확인 토큰 실행 승인",
                    "/hub council cancel" to "대기 중인 의회 확인 토큰 취소"
                ),
                tier = HelpTier.COUNCIL
            )
        )
        registerHelpTopic(
            HelpTopic(
                topic = "ops",
                title = "운영 통합 명령 (/ops, /admin)",
                summary = "Zanzibar 권한 기반 운영/감사 명령 및 대시보드입니다. 위험 작업은 15초 2단계 확인 + 사유가 필수입니다.",
                examples = listOf(
                    "/ops" to "운영 대시보드 GUI 열기 (모더레이터 이상)",
                    "/ops config list" to "동적 파라미터 조회 (관리자)",
                    "/ops perm check " to "Zanzibar 권한 진단",
                    "/ops stale" to "장기 DELIVERING 정산/지급 조회"
                ),
                tier = HelpTier.MODERATOR
            )
        )
        registerHelpTopic(
            HelpTopic(
                topic = "suitdev",
                title = "개발자 디버그 (/suitdev)",
                summary = "PROD 환경에서 기본 잠금(`SUIT_DEV_COMMANDS=true` + `staff_owner` 필요).",
                examples = listOf(
                    "/suitdev suit impulse" to "임펄스 점프 수동 트리거",
                    "/suitdev combat info" to "탄도 엔진 활성 상태 확인"
                ),
                tier = HelpTier.DEV
            )
        )
    }

    private fun setRecoil(player: ServerPlayer, enabled: Boolean): Int {
        PlayerSettingsStore.update(player.uuid) { it.copy(recoilKick = enabled) }
        player.sendSystemMessage(
            Component.literal("[Settings] 카메라 반동 킥: ${if (enabled) "켜짐" else "꺼짐"} (서버 집탄/스프레이는 동일 유지)")
                .withStyle(ChatFormatting.AQUA)
        )
        return 1
    }

    private fun setShader(player: ServerPlayer, strength: ShaderStrength): Int {
        PlayerSettingsStore.update(player.uuid) { it.copy(shaderStrength = strength) }
        player.sendSystemMessage(
            Component.literal("[Settings] 셰이더 강도: ${strength.displayName} (후속 연출 어댑터 연동 예정)").withStyle(ChatFormatting.AQUA)
        )
        return 1
    }

    private fun setSidebar(player: ServerPlayer, enabled: Boolean): Int {
        PlayerSettingsStore.update(player.uuid) { it.copy(miniSidebar = enabled) }
        player.sendSystemMessage(
            Component.literal("[Settings] 미니 사이드바: ${if (enabled) "켜짐" else "꺼짐"} (후속 HUD 연동 예정)").withStyle(ChatFormatting.AQUA)
        )
        return 1
    }

    private fun showHelpOverview(source: CommandSourceStack, prodMode: Boolean, devEnvValue: String?): Int {
        val visible = snapshotHelpTopics(source, prodMode, devEnvValue)
        source.sendSuccess(
            { Component.literal("━━━ Suit 도움말 (항목 클릭 시 명령 자동 입력) ━━━").withStyle(ChatFormatting.GOLD, ChatFormatting.BOLD) },
            false
        )
        for (t in visible) {
            val badge = when (t.tier) {
                HelpTier.PLAYER -> ChatFormatting.AQUA
                HelpTier.COUNCIL -> ChatFormatting.LIGHT_PURPLE
                HelpTier.MODERATOR -> ChatFormatting.YELLOW
                HelpTier.ADMIN -> ChatFormatting.RED
                HelpTier.DEV -> ChatFormatting.DARK_RED
            }
            val line = Component.literal("  [${t.topic}] ")
                .withStyle { s ->
                    s.withColor(badge)
                        .withBold(true)
                        .withClickEvent(ClickEvent.RunCommand("/help ${t.topic}"))
                        .withHoverEvent(HoverEvent.ShowText(Component.literal("클릭하여 ${t.title} 상세 보기")))
                }
                .append(Component.literal("${t.title} — ${t.summary}").withStyle(ChatFormatting.GRAY))
            source.sendSuccess({ line }, false)
        }
        return 1
    }

    private fun sendSmartUsage(
        dispatcher: CommandDispatcher<CommandSourceStack>,
        node: CommandNode<CommandSourceStack>,
        displayPrefix: String,
        source: CommandSourceStack
    ): Int {
        val usage = dispatcher.getSmartUsage(node, source)
        source.sendSuccess(
            { Component.literal("━━━ $displayPrefix 사용법 ━━━").withStyle(ChatFormatting.AQUA, ChatFormatting.BOLD) },
            false
        )
        if (usage.isEmpty()) {
            source.sendSuccess({ Component.literal("  $displayPrefix").withStyle(ChatFormatting.YELLOW) }, false)
        } else {
            for (entry in usage.values) {
                source.sendSuccess({ Component.literal("  $displayPrefix $entry").withStyle(ChatFormatting.YELLOW) }, false)
            }
        }
        return 1
    }

    private fun showHelpTopic(
        dispatcher: CommandDispatcher<CommandSourceStack>,
        source: CommandSourceStack,
        rawTopic: String,
        prodMode: Boolean,
        devEnvValue: String?
    ): Int {
        val trimmed = rawTopic.trim()
        val key = trimmed.lowercase()
        val topic = helpTopics[key]
        if (topic != null) {
            if (!canSeeHelpTopic(source, topic, prodMode, devEnvValue)) {
                source.sendFailure(Component.literal("[Help] 알 수 없거나 권한이 없는 도움말 주제입니다: $rawTopic"))
                return 0
            }
            source.sendSuccess(
                { Component.literal("━━━ ${topic.title} (/help ${topic.topic}) ━━━").withStyle(ChatFormatting.AQUA, ChatFormatting.BOLD) },
                false
            )
            source.sendSuccess({ Component.literal(topic.summary).withStyle(ChatFormatting.GRAY) }, false)
            for ((cmd, desc) in topic.examples) {
                val clickable = Component.literal("  $cmd")
                    .withStyle { s ->
                        s.withColor(ChatFormatting.YELLOW)
                            .withClickEvent(ClickEvent.SuggestCommand(cmd))
                            .withHoverEvent(HoverEvent.ShowText(Component.literal("클릭하여 채팅창에 입력")))
                    }
                    .append(Component.literal(" — $desc").withStyle(ChatFormatting.WHITE))
                source.sendSuccess({ clickable }, false)
            }
            return 1
        }
        val child = dispatcher.root.getChild(key) ?: dispatcher.root.getChild(trimmed)
        if (child != null && child.canUse(source)) {
            var target: CommandNode<CommandSourceStack> = child
            val visited = HashSet<CommandNode<CommandSourceStack>>(4)
            while (target.redirect != null && visited.add(target)) {
                val next = target.redirect!!
                if (!next.canUse(source)) {
                    source.sendFailure(Component.literal("[Help] 알 수 없거나 권한이 없는 도움말 주제입니다: $rawTopic"))
                    return 0
                }
                target = next
            }
            return sendSmartUsage(dispatcher, target, "/${child.name}", source)
        }
        source.sendFailure(Component.literal("[Help] 알 수 없거나 권한이 없는 도움말 주제입니다: $rawTopic"))
        return 0
    }
}

/**
 * `/menu` (`/m`) 9×3 server-side GUI listing every currently mounted Suit module entry.
 */
class SuitMainMenuGui private constructor(
    private val viewer: ServerPlayer
) : SimpleGui(MenuType.GENERIC_9x3, viewer, false) {
    init {
        title = Component.literal("Suit 통합 메뉴")
        val entries = SuitCommandRegistry.snapshotMenuEntries(viewer).take(27)
        for ((idx, entry) in entries.withIndex()) {
            setSlot(
                idx,
                GuiElementBuilder(entry.icon())
                    .setName(Component.literal(entry.label).withStyle(ChatFormatting.AQUA))
                    .addLoreLine(Component.literal(entry.description).withStyle(ChatFormatting.GRAY))
                    .setCallback(Runnable {
                        close()
                        if (!entry.visible(viewer)) {
                            viewer.sendSystemMessage(Component.literal("[Menu] 권한이 변경되어 항목을 열 수 없습니다.").withStyle(ChatFormatting.RED))
                            return@Runnable
                        }
                        entry.onClick(viewer)
                    })
                    .build()
            )
        }
    }

    companion object {
        fun open(player: ServerPlayer) {
            SuitGuiApi.prepareGuiOpen(player, "suit_main_menu")
            SuitMainMenuGui(player).open()
        }
    }
}

/**
 * `/settings` (`/opt`) 9×3 personal preference GUI.
 */
class SuitSettingsGui private constructor(
    private val viewer: ServerPlayer
) : SimpleGui(MenuType.GENERIC_9x3, viewer, false) {
    init {
        title = Component.literal("Suit 개인 설정")
        render()
    }

    private fun render() {
        val s = PlayerSettingsStore.get(viewer.uuid)
        setSlot(
            11,
            GuiElementBuilder(if (s.recoilKick) Items.EMERALD else Items.COAL)
                .setName(Component.literal("카메라 반동 킥: ${if (s.recoilKick) "ON" else "OFF"}").withStyle(ChatFormatting.AQUA))
                .addLoreLine(Component.literal("멀미 완화용 화면 흔들림 토글 (서버 집탄은 동일)").withStyle(ChatFormatting.GRAY))
                .setCallback(Runnable {
                    PlayerSettingsStore.update(viewer.uuid) { it.copy(recoilKick = !it.recoilKick) }
                    render()
                })
                .build()
        )
        setSlot(
            13,
            GuiElementBuilder(Items.SPYGLASS)
                .setName(Component.literal("셰이더 강도 (준비 중): ${s.shaderStrength.displayName}").withStyle(ChatFormatting.GOLD))
                .addLoreLine(Component.literal("클릭하여 FULL → LOW → OFF 순환 (후속 연동 예정)").withStyle(ChatFormatting.GRAY))
                .setCallback(Runnable {
                    PlayerSettingsStore.update(viewer.uuid) { it.copy(shaderStrength = it.shaderStrength.next()) }
                    render()
                })
                .build()
        )
        setSlot(
            15,
            GuiElementBuilder(if (s.miniSidebar) Items.MAP else Items.PAPER)
                .setName(Component.literal("미니 사이드바 (준비 중): ${if (s.miniSidebar) "ON" else "OFF"}").withStyle(ChatFormatting.GREEN))
                .addLoreLine(Component.literal("우측 요약 정보 표시 토글 (후속 연동 예정)").withStyle(ChatFormatting.GRAY))
                .setCallback(Runnable {
                    PlayerSettingsStore.update(viewer.uuid) { it.copy(miniSidebar = !it.miniSidebar) }
                    render()
                })
                .build()
        )
        setSlot(
            26,
            GuiElementBuilder(Items.ARROW)
                .setName(Component.literal("메인 메뉴로 돌아가기").withStyle(ChatFormatting.YELLOW))
                .setCallback(Runnable { SuitMainMenuGui.open(viewer) })
                .build()
        )
    }

    companion object {
        fun open(player: ServerPlayer) {
            SuitGuiApi.prepareGuiOpen(player, "suit_settings")
            SuitSettingsGui(player).open()
        }
    }
}
