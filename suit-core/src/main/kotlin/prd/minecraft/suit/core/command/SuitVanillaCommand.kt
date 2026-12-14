package prd.minecraft.suit.core.command

import com.mojang.brigadier.arguments.StringArgumentType
import com.mojang.brigadier.builder.LiteralArgumentBuilder
import eu.pb4.sgui.api.elements.GuiElementBuilder
import eu.pb4.sgui.api.gui.SimpleGui
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import net.minecraft.ChatFormatting
import net.minecraft.commands.CommandSourceStack
import net.minecraft.commands.Commands
import net.minecraft.network.chat.ClickEvent
import net.minecraft.network.chat.Component
import net.minecraft.network.chat.HoverEvent
import net.minecraft.server.MinecraftServer
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.inventory.MenuType
import net.minecraft.world.item.Items
import prd.minecraft.suit.config.DynamicParameterRegistry
import prd.minecraft.suit.core.SuitCoreRuntime
import prd.minecraft.suit.core.gui.SuitGuiApi
import prd.minecraft.suit.core.gui.SuitGuiLayout
import prd.minecraft.suit.core.gui.SuitUiSounds
import prd.minecraft.suit.database.DatabaseManager
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Runtime management space (`/ops vanilla`) for unloading unused vanilla commands from Brigadier
 * memory and hot-reloading them on demand without server restarts (`INV-VCM-001`).
 */
object SuitVanillaCommand {
    private val mutationMutex = Mutex()
    private const val ITEMS_PER_PAGE = 36

    private enum class StateFilter(val labelKo: String) {
        ALL("전체 상태"),
        UNLOADED_ONLY("언로드만 보기"),
        LOADED_ONLY("로드됨만 보기");

        fun next(): StateFilter = entries[(ordinal + 1) % entries.size]
    }

    fun buildSubcommand(): LiteralArgumentBuilder<CommandSourceStack> =
        Commands.literal("vanilla")
            .requires(SuitCommandAuthz::isAdmin)
            .executes { ctx -> openFromCommand(ctx.source) }
            .then(
                Commands.literal("gui")
                    .executes { ctx ->
                        val player = ctx.source.player
                        if (player == null) {
                            ctx.source.sendFailure(Component.literal("[Vanilla] 콘솔에서는 /ops vanilla list 를 사용하세요."))
                            return@executes 0
                        }
                        openGui(player)
                        1
                    }
            )
            .then(
                Commands.literal("list")
                    .executes { ctx -> listCommands(ctx.source, "all") }
                    .then(
                        Commands.argument("filter", StringArgumentType.word())
                            .suggests { _, builder ->
                                SuitCommandAuthz.suggestMatches(builder, listOf("all", "loaded", "unloaded"))
                            }
                            .executes { ctx ->
                                listCommands(ctx.source, StringArgumentType.getString(ctx, "filter"))
                            }
                    )
            )
            .then(
                Commands.literal("enable")
                    .then(
                        Commands.argument("command", StringArgumentType.word())
                            .suggests { _, builder ->
                                SuitCommandAuthz.suggestMatches(builder, disabledSuggestions())
                            }
                            .executes { ctx ->
                                setCommandEnabledCmd(
                                    source = ctx.source,
                                    rawName = StringArgumentType.getString(ctx, "command"),
                                    enable = true,
                                    rawReason = "/ops vanilla enable"
                                )
                            }
                            .then(
                                Commands.argument("reason", StringArgumentType.greedyString())
                                    .executes { ctx ->
                                        setCommandEnabledCmd(
                                            source = ctx.source,
                                            rawName = StringArgumentType.getString(ctx, "command"),
                                            enable = true,
                                            rawReason = StringArgumentType.getString(ctx, "reason")
                                        )
                                    }
                            )
                    )
            )
            .then(
                Commands.literal("disable")
                    .then(
                        Commands.argument("command", StringArgumentType.word())
                            .suggests { _, builder ->
                                SuitCommandAuthz.suggestMatches(builder, enabledSuggestions())
                            }
                            .executes { ctx ->
                                setCommandEnabledCmd(
                                    source = ctx.source,
                                    rawName = StringArgumentType.getString(ctx, "command"),
                                    enable = false,
                                    rawReason = "/ops vanilla disable"
                                )
                            }
                            .then(
                                Commands.argument("reason", StringArgumentType.greedyString())
                                    .executes { ctx ->
                                        setCommandEnabledCmd(
                                            source = ctx.source,
                                            rawName = StringArgumentType.getString(ctx, "command"),
                                            enable = false,
                                            rawReason = StringArgumentType.getString(ctx, "reason")
                                        )
                                    }
                            )
                    )
            )
            .then(
                Commands.literal("reset")
                    .executes { ctx -> requestResetConfirmation(ctx.source, "/ops vanilla reset") }
                    .then(
                        Commands.argument("reason", StringArgumentType.greedyString())
                            .executes { ctx ->
                                requestResetConfirmation(ctx.source, StringArgumentType.getString(ctx, "reason"))
                            }
                    )
            )

    private fun openFromCommand(source: CommandSourceStack): Int {
        val player = source.player
        return if (player != null) {
            openGui(player)
            1
        } else {
            listCommands(source, "all")
        }
    }

    private fun disabledSuggestions(): List<String> {
        val disabled = VanillaCommandManager.currentDisabledNames()
        return VanillaCommandManager.ALL_COMMANDS
            .filter { it.name in disabled }
            .flatMap { it.allLiterals }
            .sorted()
    }

    private fun enabledSuggestions(): List<String> {
        val disabled = VanillaCommandManager.currentDisabledNames()
        return VanillaCommandManager.ALL_COMMANDS
            .filter { it.name !in disabled }
            .flatMap { it.allLiterals }
            .sorted()
    }

    private fun listCommands(source: CommandSourceStack, rawFilter: String): Int {
        val filter = rawFilter.trim().lowercase()
        if (filter !in setOf("all", "loaded", "unloaded")) {
            source.sendFailure(Component.literal("[Vanilla] 필터는 all, loaded, unloaded 중 하나여야 합니다: $rawFilter"))
            return 0
        }
        val commands = source.server.commands
        val disabled = VanillaCommandManager.currentDisabledNames()
        val stats = VanillaCommandManager.lastStats()
        val matching = VanillaCommandManager.ALL_COMMANDS.filter { cmd ->
            val isLoaded = VanillaCommandManager.isLoadedInDispatcher(cmd.name, commands) && cmd.name !in disabled
            when (filter) {
                "loaded" -> isLoaded
                "unloaded" -> !isLoaded
                else -> true
            }
        }

        val disabledCount = disabled.size
        val loadedCount = VanillaCommandManager.ALL_COMMANDS.size - disabledCount
        val rootInfo = stats?.let { " | 루트 노드: ${it.afterRootNodes}" }.orEmpty()
        source.sendSuccess(
            {
                Component.literal(
                    "[Vanilla] 메모리 관리 커맨드 ${VanillaCommandManager.ALL_COMMANDS.size}종 " +
                        "(로드 $loadedCount / 언로드 $disabledCount$rootInfo, 보호 ${VanillaCommandManager.PROTECTED_CORE_COMMANDS.size}종)"
                ).withStyle(ChatFormatting.AQUA)
            },
            false
        )
        for (category in VanillaCommandCategory.entries) {
            val catItems = matching.filter { it.category == category }
            if (catItems.isEmpty()) continue
            source.sendSuccess(
                { Component.literal("  [${category.displayNameKo}] (${catItems.size}종)").withStyle(ChatFormatting.GOLD) },
                false
            )
            for (cmd in catItems) {
                val isLoaded = VanillaCommandManager.isLoadedInDispatcher(cmd.name, commands) && cmd.name !in disabled
                val statusLabel = if (isLoaded) "[로드됨]" else "[언로드됨]"
                val statusColor = if (isLoaded) ChatFormatting.GREEN else ChatFormatting.DARK_GRAY
                val actionCmd = if (isLoaded) "/ops vanilla disable ${cmd.name}" else "/ops vanilla enable ${cmd.name}"
                val actionLabel = if (isLoaded) "[언로드]" else "[핫로드]"
                val actionColor = if (isLoaded) ChatFormatting.YELLOW else ChatFormatting.AQUA
                val aliasSuffix = if (cmd.aliases.isNotEmpty()) " (${cmd.aliases.joinToString(", ") { "/$it" }})" else ""

                val btn = Component.literal(actionLabel)
                    .withStyle { s ->
                        s.withColor(actionColor)
                            .withClickEvent(ClickEvent.RunCommand(actionCmd))
                            .withHoverEvent(HoverEvent.ShowText(Component.literal("클릭하여 $actionCmd 실행")))
                    }
                source.sendSuccess(
                    {
                        Component.literal("    ")
                            .append(Component.literal(statusLabel).withStyle(statusColor))
                            .append(Component.literal(" /${cmd.name}$aliasSuffix ").withStyle(ChatFormatting.WHITE))
                            .append(btn)
                            .append(Component.literal(" - ${cmd.descriptionKo}").withStyle(ChatFormatting.GRAY))
                    },
                    false
                )
            }
        }
        return 1
    }

    private fun setCommandEnabledCmd(
        source: CommandSourceStack,
        rawName: String,
        enable: Boolean,
        rawReason: String
    ): Int {
        if (SuitCoreRuntime.isShuttingDown) {
            source.sendFailure(Component.literal("[Vanilla] 서버 종료 중에는 커맨드 로드 상태를 변경할 수 없습니다."))
            return 0
        }
        val cleanName = rawName.trim().lowercase()
        val cmd = VanillaCommandManager.resolveCommand(cleanName)
        if (cmd == null) {
            if (!enable && cleanName in VanillaCommandManager.PROTECTED_CORE_COMMANDS) {
                source.sendFailure(
                    Component.literal("[Vanilla] 코어/보안 바닐라 커맨드 '/$cleanName'은(는) 메모리 언로드에서 보호되어 비활성화할 수 없습니다.")
                )
            } else {
                source.sendFailure(
                    Component.literal("[Vanilla] 알 수 없거나 관리 대상이 아닌 바닐라 커맨드입니다: '$rawName' (/ops vanilla list 확인)")
                )
            }
            return 0
        }
        val server = source.server
        if (enable && !VanillaCommandManager.isCommandAvailable(cmd, server.commands)) {
            source.sendFailure(
                Component.literal("[Vanilla] 현재 서버 실행 환경에서는 /${cmd.name} 커맨드를 사용할 수 없습니다.")
            )
            return 0
        }
        val reason = rawReason.trim().ifBlank { if (enable) "/ops vanilla enable" else "/ops vanilla disable" }
        val handle = DatabaseManager.handleOrNull()
        val actorUuid = source.player?.uuid

        if (handle == null) {
            val currentDisabled = VanillaCommandManager.currentDisabledNames()
            val alreadyLoaded = VanillaCommandManager.isLoadedInDispatcher(cmd.name, server.commands)
            if (enable && cmd.name !in currentDisabled && alreadyLoaded) {
                source.sendSuccess(
                    { Component.literal("[Vanilla] /${cmd.name} 커맨드는 이미 메모리에 로드되어 있습니다.").withStyle(ChatFormatting.YELLOW) },
                    false
                )
                return 1
            }
            if (!enable && cmd.name in currentDisabled && !alreadyLoaded) {
                source.sendSuccess(
                    { Component.literal("[Vanilla] /${cmd.name} 커맨드는 이미 메모리에서 언로드되어 있습니다.").withStyle(ChatFormatting.YELLOW) },
                    false
                )
                return 1
            }
            val nextDisabled = if (enable) currentDisabled - cmd.name else currentDisabled + cmd.name
            val pruneRes = VanillaCommandManager.applyInMemoryChange(
                server = server,
                nextDisabled = nextDisabled,
                forceLoadNames = if (enable) setOf(cmd.name) else emptySet(),
                persistBacked = false,
                actionLabel = if (enable) "cli_enable_${cmd.name}" else "cli_disable_${cmd.name}"
            )
            val nodeSummary = pruneRes?.let { "루트 노드 ${it.beforeRootNodes} -> ${it.afterRootNodes}" } ?: "적용 완료"
            source.sendSuccess(
                {
                    Component.literal(
                        "[Vanilla] /${cmd.name} ${if (enable) "핫로드" else "언로드"} 완료 ($nodeSummary, DB 미연결: 메모리 즉시 적용)"
                    ).withStyle(if (enable) ChatFormatting.GREEN else ChatFormatting.GOLD)
                },
                true
            )
            return 1
        }

        SuitCoreRuntime.ioScope.launch {
            toggleCommandWithDb(
                server = server,
                cmd = cmd,
                enable = enable,
                actorUuid = actorUuid,
                reason = reason,
                onSuccess = { msg -> source.sendSuccess({ msg }, true) },
                onFailure = { msg -> source.sendFailure(msg) }
            )
        }
        return 1
    }

    private suspend fun toggleCommandWithDb(
        server: MinecraftServer,
        cmd: ManagedVanillaCommand,
        enable: Boolean,
        actorUuid: java.util.UUID?,
        reason: String,
        onSuccess: (Component) -> Unit,
        onFailure: (Component) -> Unit
    ) {
        val handle = DatabaseManager.handleOrNull()
        if (handle == null) {
            val done = CompletableDeferred<Unit>()
            server.execute {
                try {
                    onFailure(Component.literal("[Vanilla] 데이터베이스 연결을 사용할 수 없습니다."))
                } finally {
                    done.complete(Unit)
                }
            }
            withTimeoutOrNull(10_000L) { done.await() }
            return
        }
        try {
            mutationMutex.withLock {
                val baseDisabled = VanillaCommandManager.currentDisabledNames(DynamicParameterRegistry.snapshot())
                val nextDisabled = if (enable) baseDisabled - cmd.name else baseDisabled + cmd.name
                val encoded = VanillaCommandManager.encodeDisabledParam(nextDisabled)
                DynamicParameterRegistry.updateParameter(
                    db = handle,
                    paramKey = VanillaCommandManager.PARAM_KEY_DISABLED,
                    newValue = encoded,
                    actorUuid = actorUuid,
                    reason = reason,
                    allowedTiers = null
                )
                val serverApplied = CompletableDeferred<Unit>()
                server.execute {
                    try {
                        val pruneRes = VanillaCommandManager.applyInMemoryChange(
                            server = server,
                            nextDisabled = nextDisabled,
                            forceLoadNames = if (enable) setOf(cmd.name) else emptySet(),
                            persistBacked = true,
                            actionLabel = if (enable) "enable_${cmd.name}" else "disable_${cmd.name}"
                        )
                        val nodeSummary = pruneRes?.let { "루트 노드 ${it.beforeRootNodes} -> ${it.afterRootNodes}" } ?: "적용 완료"
                        onSuccess(
                            Component.literal(
                                "[Vanilla] /${cmd.name} ${if (enable) "메모리 핫로드" else "메모리 언로드"} 및 DB 영속화 완료 ($nodeSummary)"
                            ).withStyle(if (enable) ChatFormatting.GREEN else ChatFormatting.GOLD)
                        )
                    } finally {
                        serverApplied.complete(Unit)
                    }
                }
                withTimeoutOrNull(10_000L) { serverApplied.await() }
            }
        } catch (ex: CancellationException) {
            throw ex
        } catch (ex: Exception) {
            SuitCoreRuntime.logger.error("Failed to toggle vanilla command {} -> {}", cmd.name, enable, ex)
            val errDone = CompletableDeferred<Unit>()
            server.execute {
                try {
                    onFailure(Component.literal("[Vanilla] 명령어 상태 변경 실패: ${ex.message}"))
                } finally {
                    errDone.complete(Unit)
                }
            }
            withTimeoutOrNull(10_000L) { errDone.await() }
        }
    }

    private fun requestResetConfirmation(source: CommandSourceStack, rawReason: String): Int {
        if (SuitCoreRuntime.isShuttingDown) {
            source.sendFailure(Component.literal("[Vanilla] 서버 종료 중에는 커맨드 로드 상태를 변경할 수 없습니다."))
            return 0
        }
        val reason = rawReason.trim().ifBlank { "/ops vanilla reset" }
        return OpsConfirmRegistry.promptConfirmation(
            source = source,
            summary = "바닐라 커맨드 로드 정책을 기본값(언로드 ${VanillaCommandManager.DEFAULT_DISABLED_NAMES.size}종)으로 초기화",
            reason = reason,
            authorize = SuitCommandAuthz::isAdmin
        ) { liveSource ->
            executeResetDefaults(liveSource, reason)
        }
    }

    private fun executeResetDefaults(source: CommandSourceStack, reason: String): Int {
        if (SuitCoreRuntime.isShuttingDown) {
            source.sendFailure(Component.literal("[Vanilla] 서버 종료 중에는 커맨드 로드 상태를 변경할 수 없습니다."))
            return 0
        }
        val server = source.server
        val handle = DatabaseManager.handleOrNull()
        val actorUuid = source.player?.uuid
        if (handle == null) {
            val defaultEnabledToLoad = VanillaCommandManager.ALL_COMMANDS
                .filter {
                    !it.defaultDisabled &&
                        VanillaCommandManager.isCommandAvailable(it, server.commands) &&
                        !VanillaCommandManager.isLoadedInDispatcher(it.name, server.commands)
                }
                .mapTo(linkedSetOf()) { it.name }
            val pruneRes = VanillaCommandManager.applyInMemoryChange(
                server = server,
                nextDisabled = VanillaCommandManager.DEFAULT_DISABLED_NAMES,
                forceLoadNames = defaultEnabledToLoad,
                persistBacked = false,
                actionLabel = "reset_defaults"
            )
            val nodeSummary = pruneRes?.let { "루트 노드 ${it.beforeRootNodes} -> ${it.afterRootNodes}" } ?: "초기화 완료"
            source.sendSuccess(
                { Component.literal("[Vanilla] 기본 정책으로 초기화 완료 ($nodeSummary, DB 미연결: 메모리 적용)").withStyle(ChatFormatting.GREEN) },
                true
            )
            return 1
        }

        SuitCoreRuntime.ioScope.launch {
            try {
                mutationMutex.withLock {
                    DynamicParameterRegistry.updateParameter(
                        db = handle,
                        paramKey = VanillaCommandManager.PARAM_KEY_DISABLED,
                        newValue = VanillaCommandManager.DEFAULT_DISABLED_CSV,
                        actorUuid = actorUuid,
                        reason = reason,
                        allowedTiers = null
                    )
                    val serverApplied = CompletableDeferred<Unit>()
                    server.execute {
                        try {
                            val pruneRes = VanillaCommandManager.syncWithSnapshot(server, clearMemoryOverride = true)
                            val nodeSummary = pruneRes?.let { "루트 노드 ${it.beforeRootNodes} -> ${it.afterRootNodes}" } ?: "초기화 완료"
                            source.sendSuccess(
                                { Component.literal("[Vanilla] 기본 정책으로 DB 영속화 및 메모리 재구성 완료 ($nodeSummary)").withStyle(ChatFormatting.GREEN) },
                                true
                            )
                        } finally {
                            serverApplied.complete(Unit)
                        }
                    }
                    withTimeoutOrNull(10_000L) { serverApplied.await() }
                }
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: Exception) {
                SuitCoreRuntime.logger.error("Failed to reset vanilla command disabled policy", ex)
                server.execute {
                    source.sendFailure(Component.literal("[Vanilla] 기본 정책 초기화 실패: ${ex.message}"))
                }
            }
        }
        return 1
    }

    fun openGui(player: ServerPlayer, onBack: (() -> Unit)? = null) {
        if (!SuitCommandAuthz.isAdmin(player)) {
            SuitUiSounds.playError(player)
            player.sendSystemMessage(Component.literal("[Vanilla] 관리자(Admin) 권한이 필요합니다.").withStyle(ChatFormatting.RED))
            return
        }
        SuitGuiApi.prepareGuiOpen(player, "ops_vanilla")
        val gui = VanillaCommandManagerGui(player, onBack)
        gui.open()
    }

    private class VanillaCommandManagerGui(
        player: ServerPlayer,
        private val onBack: (() -> Unit)?
    ) : SimpleGui(MenuType.GENERIC_9x6, player, false) {
        private var selectedCategory: VanillaCommandCategory? = null
        private var stateFilter: StateFilter = StateFilter.ALL
        private var page: Int = 0
        private val toggleInFlight = AtomicBoolean(false)

        init {
            setLockPlayerInventory(true)
            title = Component.literal("바닐라 커맨드 메모리 관리 (/ops vanilla)")
            render()
        }

        private fun render() {
            val server = player.level().server
            val disabled = VanillaCommandManager.currentDisabledNames()
            val stats = VanillaCommandManager.lastStats()
            val filtered = VanillaCommandManager.ALL_COMMANDS.filter { cmd ->
                val catOk = selectedCategory == null || cmd.category == selectedCategory
                val loaded = VanillaCommandManager.isLoadedInDispatcher(cmd.name, server.commands) && cmd.name !in disabled
                val stateOk = when (stateFilter) {
                    StateFilter.ALL -> true
                    StateFilter.UNLOADED_ONLY -> !loaded
                    StateFilter.LOADED_ONLY -> loaded
                }
                catOk && stateOk
            }
            val totalPages = ((filtered.size + ITEMS_PER_PAGE - 1) / ITEMS_PER_PAGE).coerceAtLeast(1)
            page = page.coerceIn(0, totalPages - 1)

            for (slot in 0 until 45) {
                setSlot(slot, GuiElementBuilder(Items.GLASS_PANE).setName(Component.literal(" ")).build())
            }

            // Row 0: Category & state filters + summary
            val allTab = GuiElementBuilder(Items.BOOK)
                .setName(Component.literal("전체 카테고리 (${VanillaCommandManager.ALL_COMMANDS.size})").withStyle(ChatFormatting.WHITE))
                .addLoreLine(Component.literal("클릭 시 모든 바닐라 커맨드를 표시합니다.").withStyle(ChatFormatting.GRAY))
                .setCallback(Runnable {
                    SuitUiSounds.playClick(player)
                    selectedCategory = null
                    page = 0
                    render()
                })
            if (selectedCategory == null) allTab.glow()
            setSlot(0, allTab.build())

            VanillaCommandCategory.entries.forEachIndexed { idx, cat ->
                val count = VanillaCommandManager.ALL_COMMANDS.count { it.category == cat }
                val iconItem = when (cat) {
                    VanillaCommandCategory.SCRIPT_AND_DATAPACK -> Items.REPEATING_COMMAND_BLOCK
                    VanillaCommandCategory.GAMEPLAY_AND_WORLD -> Items.COMPASS
                    VanillaCommandCategory.CHAT_AND_SOCIAL -> Items.WRITABLE_BOOK
                    VanillaCommandCategory.PROFILING_AND_DEBUG -> Items.COMPARATOR
                    VanillaCommandCategory.SERVER_AND_PLAYER -> Items.IRON_DOOR
                }
                val tab = GuiElementBuilder(iconItem)
                    .setName(Component.literal("${cat.displayNameKo} ($count)").withStyle(ChatFormatting.GOLD))
                    .addLoreLine(Component.literal("클릭 시 해당 분류만 필터링합니다.").withStyle(ChatFormatting.GRAY))
                    .setCallback(Runnable {
                        SuitUiSounds.playClick(player)
                        selectedCategory = if (selectedCategory == cat) null else cat
                        page = 0
                        render()
                    })
                if (selectedCategory == cat) tab.glow()
                setSlot(1 + idx, tab.build())
            }

            val filterItem = when (stateFilter) {
                StateFilter.ALL -> Items.HOPPER
                StateFilter.UNLOADED_ONLY -> Items.GUNPOWDER
                StateFilter.LOADED_ONLY -> Items.EMERALD
            }
            setSlot(
                6,
                GuiElementBuilder(filterItem)
                    .setName(Component.literal("상태 필터: ${stateFilter.labelKo}").withStyle(ChatFormatting.AQUA))
                    .addLoreLine(Component.literal("클릭하여 전체 / 언로드만 / 로드됨만 전환").withStyle(ChatFormatting.GRAY))
                    .setCallback(Runnable {
                        SuitUiSounds.playClick(player)
                        stateFilter = stateFilter.next()
                        page = 0
                        render()
                    })
                    .build()
            )

            val unloadedCount = disabled.size
            val loadedCount = VanillaCommandManager.ALL_COMMANDS.size - unloadedCount
            val dbMode = if (DatabaseManager.isReady) "PostgreSQL 영속화 활성" else "메모리 전용 (DB 미연결)"
            setSlot(
                8,
                GuiElementBuilder(Items.BEACON)
                    .setName(Component.literal("메모리 / 브리가디어 요약").withStyle(ChatFormatting.GREEN))
                    .addLoreLine(Component.literal("로드됨: ${loadedCount}개 | 언로드됨: ${unloadedCount}개").withStyle(ChatFormatting.GRAY))
                    .addLoreLine(
                        Component.literal("루트 노드: ${stats?.afterRootNodes ?: server.commands.dispatcher.root.children.size}개")
                            .withStyle(ChatFormatting.GRAY)
                    )
                    .addLoreLine(Component.literal("보호 커맨드: ${VanillaCommandManager.PROTECTED_CORE_COMMANDS.size}종 (수정 불가)").withStyle(ChatFormatting.DARK_GRAY))
                    .addLoreLine(Component.literal(dbMode).withStyle(ChatFormatting.AQUA))
                    .build()
            )

            // Rows 1..4: Paginated command entries
            val start = page * ITEMS_PER_PAGE
            val pageItems = filtered.drop(start).take(ITEMS_PER_PAGE)
            pageItems.forEachIndexed { idx, cmd ->
                val isLoaded = VanillaCommandManager.isLoadedInDispatcher(cmd.name, server.commands) && cmd.name !in disabled
                val builder = GuiElementBuilder(if (isLoaded) Items.EMERALD else Items.GUNPOWDER)
                    .setName(
                        Component.literal("/${cmd.name} " + if (isLoaded) "[메모리 로드됨]" else "[메모리 언로드됨]")
                            .withStyle(if (isLoaded) ChatFormatting.GREEN else ChatFormatting.GRAY)
                    )
                if (cmd.aliases.isNotEmpty()) {
                    builder.addLoreLine(
                        Component.literal("별칭: ${cmd.aliases.joinToString(", ") { "/$it" }}")
                            .withStyle(ChatFormatting.YELLOW)
                    )
                }
                builder.addLoreLine(Component.literal("분류: ${cmd.category.displayNameKo}").withStyle(ChatFormatting.AQUA))
                builder.addLoreLine(Component.literal(cmd.descriptionKo).withStyle(ChatFormatting.WHITE))
                builder.addLoreLine(
                    Component.literal("기본 정책: ${if (cmd.defaultDisabled) "부팅 시 언로드" else "부팅 시 유지"}")
                        .withStyle(ChatFormatting.DARK_GRAY)
                )
                if (cmd.rebuildRequiredForPointers) {
                    builder.addLoreLine(
                        Component.literal("특수: 루트 리다이렉트 노드 자동 재구축 대상")
                            .withStyle(ChatFormatting.LIGHT_PURPLE)
                    )
                }
                builder.addLoreLine(
                    Component.literal(
                        if (isLoaded) "▶ 클릭 시 메모리에서 언로드" else "▶ 클릭 시 메모리에 즉시 핫로드"
                    ).withStyle(if (isLoaded) ChatFormatting.GOLD else ChatFormatting.GREEN)
                )
                if (isLoaded && cmd.defaultDisabled) {
                    builder.glow()
                }
                builder.setCallback(Runnable { handleToggleClick(cmd, enable = !isLoaded) })
                setSlot(9 + idx, builder.build())
            }

            // Row 5: Standardized Bottom Bar
            val resetBuilder = GuiElementBuilder(Items.TNT)
                .setName(Component.literal("기본 정책으로 초기화").withStyle(ChatFormatting.RED))
                .addLoreLine(
                    Component.literal("언로드 ${VanillaCommandManager.DEFAULT_DISABLED_NAMES.size}종 기본값으로 복원합니다.")
                        .withStyle(ChatFormatting.GRAY)
                )
                .addLoreLine(Component.literal("클릭 시 채팅창 2단계 확인(/ops confirm)으로 이동").withStyle(ChatFormatting.YELLOW))
                .setCallback(Runnable {
                    SuitUiSounds.playClick(player)
                    close()
                    requestResetConfirmation(player.createCommandSourceStack(), "/ops vanilla gui reset")
                })

            SuitGuiLayout.renderBottomBar(
                gui = this,
                page = page,
                totalPages = totalPages,
                backLabel = if (onBack != null) "운영 대시보드" else null,
                onBack = onBack?.let { backFn ->
                    {
                        SuitUiSounds.playClick(player)
                        backFn()
                    }
                },
                centerItem = GuiElementBuilder(Items.PAPER)
                    .setName(Component.literal("페이지 ${page + 1} / $totalPages (표시 ${filtered.size}종)").withStyle(ChatFormatting.WHITE)),
                onPrev = {
                    SuitUiSounds.playClick(player)
                    page = (page - 1).coerceAtLeast(0)
                    render()
                },
                onNext = {
                    SuitUiSounds.playClick(player)
                    page = (page + 1).coerceAtMost(totalPages - 1)
                    render()
                },
                extraRight = resetBuilder
            )
        }

        private fun handleToggleClick(cmd: ManagedVanillaCommand, enable: Boolean) {
            if (SuitCoreRuntime.isShuttingDown) {
                SuitUiSounds.playError(player)
                player.sendSystemMessage(Component.literal("[Vanilla] 서버 종료 중에는 커맨드 로드 상태를 변경할 수 없습니다.").withStyle(ChatFormatting.RED))
                close()
                return
            }
            if (!SuitCommandAuthz.isAdmin(player)) {
                SuitUiSounds.playError(player)
                player.sendSystemMessage(Component.literal("[Vanilla] 관리자 권한이 회수되었습니다.").withStyle(ChatFormatting.RED))
                close()
                return
            }
            val server = player.level().server
            if (enable && !VanillaCommandManager.isCommandAvailable(cmd, server.commands)) {
                SuitUiSounds.playError(player)
                player.sendSystemMessage(
                    Component.literal("[Vanilla] 현재 서버 실행 환경에서는 /${cmd.name} 커맨드를 사용할 수 없습니다.").withStyle(ChatFormatting.RED)
                )
                return
            }
            if (!toggleInFlight.compareAndSet(false, true)) {
                SuitUiSounds.playError(player)
                return
            }
            val handle = DatabaseManager.handleOrNull()
            if (handle == null) {
                try {
                    val currentDisabled = VanillaCommandManager.currentDisabledNames()
                    val nextDisabled = if (enable) currentDisabled - cmd.name else currentDisabled + cmd.name
                    VanillaCommandManager.applyInMemoryChange(
                        server = server,
                        nextDisabled = nextDisabled,
                        forceLoadNames = if (enable) setOf(cmd.name) else emptySet(),
                        persistBacked = false,
                        actionLabel = if (enable) "gui_enable_${cmd.name}" else "gui_disable_${cmd.name}"
                    )
                    SuitUiSounds.playToggle(player, enable)
                    render()
                } finally {
                    toggleInFlight.set(false)
                }
                return
            }

            SuitCoreRuntime.ioScope.launch {
                try {
                    toggleCommandWithDb(
                        server = server,
                        cmd = cmd,
                        enable = enable,
                        actorUuid = player.uuid,
                        reason = "GUI toggle: /ops vanilla",
                        onSuccess = { msg ->
                            if (!player.hasDisconnected()) {
                                player.sendSystemMessage(msg)
                                SuitUiSounds.playToggle(player, enable)
                                if (isOpen) render()
                            }
                        },
                        onFailure = { msg ->
                            if (!player.hasDisconnected()) {
                                SuitUiSounds.playError(player)
                                player.sendSystemMessage(msg)
                                if (isOpen) render()
                            }
                        }
                    )
                } finally {
                    toggleInFlight.set(false)
                }
            }
        }
    }
}
