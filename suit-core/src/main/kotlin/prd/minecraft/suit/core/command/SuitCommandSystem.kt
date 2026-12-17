package prd.minecraft.suit.core.command

import com.mojang.brigadier.CommandDispatcher
import com.mojang.brigadier.arguments.StringArgumentType
import com.mojang.brigadier.builder.LiteralArgumentBuilder
import net.minecraft.ChatFormatting
import net.minecraft.commands.CommandSourceStack
import net.minecraft.commands.Commands
import net.minecraft.network.chat.ClickEvent
import net.minecraft.network.chat.Component
import net.minecraft.network.chat.HoverEvent
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.item.Item
import net.minecraft.world.item.Items
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import prd.minecraft.suit.core.SuitCoreRuntime
import prd.minecraft.suit.core.economy.SuitEconomyApi
import prd.minecraft.suit.core.gui.SuitUiSounds
import prd.minecraft.suit.database.DatabaseHandle
import prd.minecraft.suit.database.DatabaseManager
import prd.minecraft.suit.database.jdbcConnection
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong

data class PlayerUiSettings(
    val recoilKick: Boolean = true
)

/**
 * Thread-safe per-player preference store backing `/settings` (`/opt`), persisted in `player_ui_settings` (`core V3`, `ADR-028`).
 * Keeps existing synchronous in-memory accessors for 20 TPS reads (`INV-THR-001`) and unit tests, while serializing
 * per-player async writes and guarding join-loads against fast disconnects or concurrent local toggles (`M-03`).
 */
object PlayerSettingsStore {
    private const val LOCK_STRIPES = 64

    private data class PlayerEntry(
        val online: Boolean = false,
        val epoch: Long = 0L,
        val version: Long = 0L,
        val joinBaselineVersion: Long = 0L,
        val lastPersistedVersion: Long = -1L,
        val pendingOps: Int = 0,
        val settings: PlayerUiSettings? = null
    )

    internal data class CapturedSave(
        val epoch: Long,
        val version: Long,
        val settings: PlayerUiSettings
    )

    private data class WritePlan(
        val skip: Boolean,
        val writtenEpoch: Long = 0L,
        val writtenVersion: Long = 0L,
        val settingsToWrite: PlayerUiSettings = PlayerUiSettings()
    )

    private val entries = ConcurrentHashMap<UUID, PlayerEntry>()
    private val epochSequence = AtomicLong(0L)
    private val versionSequence = AtomicLong(0L)
    private val saveStripes = Array(LOCK_STRIPES) { Mutex() }

    private fun lockFor(playerUuid: UUID): Mutex =
        saveStripes[(playerUuid.hashCode() and 0x7FFFFFFF) % LOCK_STRIPES]

    private fun acquirePendingOp(playerUuid: UUID) {
        entries.compute(playerUuid) { _, cur ->
            val base = cur ?: PlayerEntry(version = versionSequence.incrementAndGet())
            base.copy(pendingOps = base.pendingOps + 1)
        }
    }

    private fun releasePendingOp(playerUuid: UUID) {
        entries.compute(playerUuid) { _, cur ->
            if (cur == null) return@compute null
            val nextPending = (cur.pendingOps - 1).coerceAtLeast(0)
            if (!cur.online && nextPending == 0) null else cur.copy(pendingOps = nextPending)
        }
    }

    internal fun trackedEntryCountForTest(): Int = entries.size

    fun onPlayerJoin(playerUuid: UUID): Long {
        var epoch = 0L
        entries.compute(playerUuid) { _, cur ->
            val base = cur ?: PlayerEntry(version = versionSequence.incrementAndGet())
            epoch = epochSequence.incrementAndGet()
            base.copy(
                online = true,
                epoch = epoch,
                joinBaselineVersion = base.version
            )
        }
        return epoch
    }

    fun onPlayerQuit(playerUuid: UUID) {
        entries.compute(playerUuid) { _, cur ->
            if (cur == null) return@compute null
            if (cur.pendingOps <= 0) {
                null
            } else {
                cur.copy(
                    online = false,
                    epoch = epochSequence.incrementAndGet(),
                    version = versionSequence.incrementAndGet(),
                    settings = null
                )
            }
        }
    }

    fun get(playerUuid: UUID): PlayerUiSettings = entries[playerUuid]?.settings ?: PlayerUiSettings()

    fun update(playerUuid: UUID, transform: (PlayerUiSettings) -> PlayerUiSettings): PlayerUiSettings {
        var nextSettings = PlayerUiSettings()
        entries.compute(playerUuid) { _, cur ->
            val base = cur ?: PlayerEntry()
            nextSettings = transform(base.settings ?: PlayerUiSettings())
            base.copy(
                version = versionSequence.incrementAndGet(),
                settings = nextSettings
            )
        }
        return nextSettings
    }

    fun isRecoilKickEnabled(playerUuid: UUID): Boolean = get(playerUuid).recoilKick

    fun remove(playerUuid: UUID) {
        onPlayerQuit(playerUuid)
    }

    fun clear() {
        entries.clear()
        epochSequence.set(0L)
        versionSequence.set(0L)
    }

    suspend fun loadFromDatabase(
        handle: DatabaseHandle,
        playerUuid: UUID,
        expectedEpoch: Long? = null,
        expectedVersion: Long? = null
    ): PlayerUiSettings {
        val snap = entries[playerUuid]
        val epochBefore = expectedEpoch ?: snap?.epoch ?: -1L
        val versionBefore = expectedVersion
            ?: snap?.takeIf { it.epoch == epochBefore }?.joinBaselineVersion
            ?: snap?.version
            ?: 0L
        acquirePendingOp(playerUuid)
        try {
            return lockFor(playerUuid).withLock {
                val loaded = handle.readOnlyJdbc { conn ->
                    conn.prepareStatement("SELECT recoil_kick FROM player_ui_settings WHERE player_uuid = ?").use { st ->
                        st.setObject(1, playerUuid)
                        st.executeQuery().use { rs ->
                            if (rs.next()) PlayerUiSettings(recoilKick = rs.getBoolean("recoil_kick"))
                            else PlayerUiSettings()
                        }
                    }
                }
                var result = loaded
                entries.compute(playerUuid) { _, cur ->
                    if (cur != null && cur.online && cur.epoch == epochBefore && cur.version == versionBefore) {
                        result = loaded
                        cur.copy(settings = loaded)
                    } else {
                        result = cur?.settings ?: loaded
                        cur
                    }
                }
                result
            }
        } finally {
            releasePendingOp(playerUuid)
        }
    }

    suspend fun saveToDatabase(handle: DatabaseHandle, playerUuid: UUID, settings: PlayerUiSettings) {
        val capturedVersion = entries[playerUuid]?.version ?: versionSequence.incrementAndGet()
        acquirePendingOp(playerUuid)
        try {
            lockFor(playerUuid).withLock {
                handle.dbQuery {
                    val conn = jdbcConnection()
                    SuitEconomyApi.ensureUserRow(conn, playerUuid)
                    conn.prepareStatement(
                        """
                        INSERT INTO player_ui_settings (player_uuid, recoil_kick, updated_at)
                        VALUES (?, ?, NOW())
                        ON CONFLICT (player_uuid) DO UPDATE
                            SET recoil_kick = EXCLUDED.recoil_kick,
                                updated_at = NOW()
                        """.trimIndent()
                    ).use { st ->
                        st.setObject(1, playerUuid)
                        st.setBoolean(2, settings.recoilKick)
                        st.executeUpdate()
                    }
                }
                entries.compute(playerUuid) { _, cur ->
                    cur?.copy(lastPersistedVersion = maxOf(cur.lastPersistedVersion, capturedVersion))
                }
            }
        } finally {
            releasePendingOp(playerUuid)
        }
    }

    internal fun captureAsyncSave(playerUuid: UUID, settings: PlayerUiSettings): CapturedSave {
        val entry = entries.compute(playerUuid) { _, cur ->
            val base = cur ?: PlayerEntry(version = versionSequence.incrementAndGet())
            base.copy(pendingOps = base.pendingOps + 1)
        }!!
        return CapturedSave(
            epoch = entry.epoch,
            version = entry.version,
            settings = settings
        )
    }

    internal suspend fun persistCapturedAsync(
        handle: DatabaseHandle,
        playerUuid: UUID,
        captured: CapturedSave
    ) {
        try {
            lockFor(playerUuid).withLock {
                var plan = WritePlan(
                    skip = false,
                    writtenEpoch = captured.epoch,
                    writtenVersion = captured.version,
                    settingsToWrite = captured.settings
                )
                entries.compute(playerUuid) { _, cur ->
                    plan = when {
                        cur != null &&
                            cur.lastPersistedVersion >= captured.version &&
                            (cur.epoch != captured.epoch || cur.version <= cur.lastPersistedVersion) ->
                            WritePlan(skip = true)
                        cur != null && cur.online && cur.epoch == captured.epoch && cur.settings != null ->
                            WritePlan(
                                skip = false,
                                writtenEpoch = cur.epoch,
                                writtenVersion = cur.version,
                                settingsToWrite = cur.settings
                            )
                        else ->
                            WritePlan(
                                skip = false,
                                writtenEpoch = captured.epoch,
                                writtenVersion = captured.version,
                                settingsToWrite = captured.settings
                            )
                    }
                    cur
                }
                if (plan.skip) return@withLock

                handle.dbQuery {
                    val conn = jdbcConnection()
                    SuitEconomyApi.ensureUserRow(conn, playerUuid)
                    conn.prepareStatement(
                        """
                        INSERT INTO player_ui_settings (player_uuid, recoil_kick, updated_at)
                        VALUES (?, ?, NOW())
                        ON CONFLICT (player_uuid) DO UPDATE
                            SET recoil_kick = EXCLUDED.recoil_kick,
                                updated_at = NOW()
                        """.trimIndent()
                    ).use { st ->
                        st.setObject(1, playerUuid)
                        st.setBoolean(2, plan.settingsToWrite.recoilKick)
                        st.executeUpdate()
                    }
                }

                entries.compute(playerUuid) { _, cur ->
                    cur?.let {
                        val nextPersisted = maxOf(it.lastPersistedVersion, plan.writtenVersion)
                        val syncRejoinedSettings = it.online &&
                            it.epoch > plan.writtenEpoch &&
                            it.version == it.joinBaselineVersion &&
                            it.lastPersistedVersion <= plan.writtenVersion
                        it.copy(
                            lastPersistedVersion = nextPersisted,
                            settings = if (syncRejoinedSettings) plan.settingsToWrite else it.settings
                        )
                    }
                }
            }
        } finally {
            releasePendingOp(playerUuid)
        }
    }

    fun saveToDatabaseAsync(playerUuid: UUID, settings: PlayerUiSettings) {
        if (SuitCoreRuntime.isShuttingDown) return
        val handle = DatabaseManager.handleOrNull() ?: return
        val captured = captureAsyncSave(playerUuid, settings)
        SuitCoreRuntime.ioScope.launch {
            try {
                persistCapturedAsync(handle, playerUuid, captured)
            } catch (ce: CancellationException) {
                throw ce
            } catch (ex: Exception) {
                SuitCoreRuntime.logger.warn("Failed to persist player_ui_settings for {}", playerUuid, ex)
            }
        }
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
    val tier: HelpTier = HelpTier.PLAYER,
    val visible: (CommandSourceStack) -> Boolean = { true }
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
 * Acyclic 3-tier command compositor shared across all 15 independent Fabric JAR modules (`INV-MOD-001`, `ADR-023`).
 *
 * Modules contribute branches during `onRegisterCommands(...)`; [flushRoots] materializes `/menu` (`/m`),
 * `/settings` (`/opt`), `/help [topic]`, `/ops` (`/admin`), `/suitdev`, `/hub` (`/warp`), and `/ship`
 * strictly after all modules have registered, ensuring arbitrary optional JAR subsets boot cleanly.
 */
object SuitCommandRegistry {
    private val opsBranches = CopyOnWriteArrayList<() -> LiteralArgumentBuilder<CommandSourceStack>>()
    private val devBranches = CopyOnWriteArrayList<() -> LiteralArgumentBuilder<CommandSourceStack>>()
    private val hubBranches = CopyOnWriteArrayList<() -> LiteralArgumentBuilder<CommandSourceStack>>()
    private val shipBranches = CopyOnWriteArrayList<() -> LiteralArgumentBuilder<CommandSourceStack>>()
    private val helpTopics = ConcurrentHashMap<String, HelpTopic>()
    private val menuEntries = ConcurrentHashMap<String, MenuEntry>()

    @Volatile
    private var opsRootExecutor: ((CommandSourceStack) -> Int)? = null

    @Volatile
    private var hubRootExecutor: ((CommandSourceStack) -> Int)? = null

    @Volatile
    private var shipRootExecutor: ((CommandSourceStack) -> Int)? = null

    fun beginRegistration() {
        opsBranches.clear()
        devBranches.clear()
        hubBranches.clear()
        shipBranches.clear()
        helpTopics.clear()
        menuEntries.clear()
        opsRootExecutor = null
        hubRootExecutor = null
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

    fun registerShipBranch(factory: () -> LiteralArgumentBuilder<CommandSourceStack>) {
        shipBranches.add(factory)
    }

    fun setOpsRootExecutor(executor: (CommandSourceStack) -> Int) {
        opsRootExecutor = executor
    }

    fun setHubRootExecutor(executor: (CommandSourceStack) -> Int) {
        hubRootExecutor = executor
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
            .filter { canSeeHelpTier(source, it.tier, prodMode, devEnvValue) && it.visible(source) }
            .sortedWith(compareBy<HelpTopic> { it.tier.ordinal }.thenBy { it.topic })

    private fun canSeeHelpTier(
        source: CommandSourceStack,
        tier: HelpTier,
        prodMode: Boolean,
        devEnvValue: String? = System.getenv(SuitCommandAuthz.DEV_ENV_VAR)
    ): Boolean = when (tier) {
        HelpTier.PLAYER -> true
        HelpTier.COUNCIL -> SuitCommandAuthz.canAccessOpsRoot(source)
        HelpTier.MODERATOR -> SuitCommandAuthz.isModerator(source)
        HelpTier.ADMIN -> SuitCommandAuthz.isAdmin(source)
        HelpTier.DEV -> SuitCommandAuthz.canUseDev(source, prodMode, devEnvValue)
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
        }

        // 3. /help [topic] — vanilla HelpCommand registration is suppressed by HelpCommandMixin (`M-04`, no Brigadier reflection).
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
                        .executes { ctx -> showHelpTopic(ctx.source, StringArgumentType.getString(ctx, "topic"), prodMode, devEnvValue) }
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
                    showHelpTopic(ctx.source, "ops", prodMode, devEnvValue)
                }
            }
            then(
                Commands.literal("confirm")
                    .then(
                        Commands.argument("token", StringArgumentType.word())
                            .executes { ctx ->
                                val token = StringArgumentType.getString(ctx, "token")
                                when (val res = OpsConfirmRegistry.confirmLive(ctx.source, token)) {
                                    is OpsConfirmRegistry.ConfirmResult.Executed -> {
                                        if (res.commandResult > 0) {
                                            ctx.source.sendSuccess(
                                                { Component.literal("[Ops] 확인 승인 — 실행 요청됨: ${res.summary} (사유: ${res.reason})").withStyle(ChatFormatting.GREEN) },
                                                true
                                            )
                                        }
                                        res.commandResult
                                    }
                                    is OpsConfirmRegistry.ConfirmResult.Rejected -> {
                                        ctx.source.sendFailure(Component.literal("[Ops] ${res.message}"))
                                        0
                                    }
                                }
                            }
                    )
            )
            then(
                Commands.literal("cancel")
                    .then(
                        Commands.argument("token", StringArgumentType.word())
                            .executes { ctx ->
                                val actor = SuitCommandAuthz.actorUuidOrNull(ctx.source) ?: run {
                                    ctx.source.sendFailure(Component.literal("[Ops] 취소할 수 있는 본인 토큰이 없습니다."))
                                    return@executes 0
                                }
                                val ok = OpsConfirmRegistry.cancel(actor, StringArgumentType.getString(ctx, "token"))
                                if (ok) {
                                    ctx.source.sendSuccess({ Component.literal("[Ops] 대기 중인 확인 요청을 취소했습니다.").withStyle(ChatFormatting.GRAY) }, false)
                                    1
                                } else {
                                    ctx.source.sendFailure(Component.literal("[Ops] 취소할 수 있는 본인 토큰이 없습니다."))
                                    0
                                }
                            }
                    )
            )
            attachBranchesSafely("ops", opsBranches)
        }

        // 5. Tier-3 PROD-locked /suitdev (never registered in PROD unless SUIT_DEV_COMMANDS=true)
        if (devBranches.isNotEmpty() && SuitCommandAuthz.isDevCommandsEnabled(prodMode, devEnvValue)) {
            dispatcher.register(
                Commands.literal("suitdev")
                    .requires { src -> SuitCommandAuthz.canUseDev(src, prodMode, devEnvValue) }
                    .executes { ctx -> showHelpTopic(ctx.source, "suitdev", prodMode, devEnvValue) }
                    .apply { attachBranchesSafely("suitdev", devBranches) }
            )
        }

        // 6. Optional shared /hub (/warp) composed from mothership + research + ops/event branches
        if (hubRootExecutor != null || hubBranches.isNotEmpty()) {
            registerWithAliases(dispatcher, "hub", listOf("warp")) {
                executes { ctx ->
                    hubRootExecutor?.invoke(ctx.source) ?: showHelpTopic(ctx.source, "hub", prodMode, devEnvValue)
                }
                attachBranchesSafely("hub", hubBranches)
            }
        }

        // 7. Optional shared /ship composed from vessel-core + guild-ships branches
        if (shipRootExecutor != null || shipBranches.isNotEmpty()) {
            dispatcher.register(
                Commands.literal("ship")
                    .executes { ctx ->
                        shipRootExecutor?.invoke(ctx.source) ?: showHelpTopic(ctx.source, "ship", prodMode, devEnvValue)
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
                description = "카메라 반동 킥 설정",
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
                    "/settings" to "개인 반동 설정 열기 (별칭: /opt)",
                    "/balance" to "내 코인 잔고 조회 (별칭: /bal)"
                ),
                tier = HelpTier.PLAYER
            )
        )
        registerHelpTopic(
            HelpTopic(
                topic = "ops",
                title = "운영 통합 명령 (/ops, /admin)",
                summary = "Zanzibar 권한 기반 운영/의회/감사 명령 및 대시보드입니다. 위험 작업은 15초 2단계 확인 + 사유가 필수입니다.",
                examples = listOf(
                    "/ops" to "운영 대시보드 GUI 열기 (모더레이터 이상)",
                    "/ops config list" to "동적 파라미터 조회 (의회/관리자)",
                    "/ops perm check " to "Zanzibar 권한 진단",
                    "/ops stale" to "장기 DELIVERING 정산/지급 조회"
                ),
                tier = HelpTier.COUNCIL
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
        val updated = PlayerSettingsStore.update(player.uuid) { it.copy(recoilKick = enabled) }
        PlayerSettingsStore.saveToDatabaseAsync(player.uuid, updated)
        SuitUiSounds.playToggle(player, enabled)
        player.sendSystemMessage(
            Component.literal("[설정] 카메라 반동 킥: ${if (enabled) "켜짐" else "꺼짐"} (서버 집탄은 동일 유지)")
                .withStyle(ChatFormatting.AQUA)
        )
        return 1
    }

    private fun helpGroupForTopic(topic: HelpTopic): String = when {
        topic.tier != HelpTier.PLAYER -> "운영 · 관리"
        topic.topic in setOf("menu", "hub", "discord") -> "기본 · 허브"
        topic.topic in setOf("bazaar", "auction", "claim", "cargo") -> "경제 · 보관"
        topic.topic in setOf("suit", "combat", "quest", "research", "ship") -> "슈트 · 탐험"
        else -> "소셜 · 구역"
    }

    private fun showHelpOverview(source: CommandSourceStack, prodMode: Boolean, devEnvValue: String?): Int {
        val visible = snapshotHelpTopics(source, prodMode, devEnvValue)
        source.sendSuccess(
            { Component.literal("━━ Suit 도움말 (항목 클릭 시 상세 보기) ━━").withStyle(ChatFormatting.GOLD, ChatFormatting.BOLD) },
            false
        )
        val groupOrder = listOf("기본 · 허브", "경제 · 거래 · 보관", "슈트 · 탐험", "소셜 · 구역", "운영 · 관리")
        val grouped = visible.groupBy { topic ->
            val raw = helpGroupForTopic(topic)
            if (raw == "경제 · 보관") "경제 · 거래 · 보관" else raw
        }
        for (groupName in groupOrder) {
            val topics = grouped[groupName] ?: continue
            val line = Component.literal("  [$groupName] ").withStyle(ChatFormatting.YELLOW)
            topics.forEachIndexed { idx, t ->
                val badgeColor = when (t.tier) {
                    HelpTier.PLAYER -> ChatFormatting.AQUA
                    HelpTier.COUNCIL -> ChatFormatting.LIGHT_PURPLE
                    HelpTier.MODERATOR -> ChatFormatting.YELLOW
                    HelpTier.ADMIN -> ChatFormatting.RED
                    HelpTier.DEV -> ChatFormatting.DARK_RED
                }
                if (idx > 0) line.append(Component.literal(" ").withStyle(ChatFormatting.DARK_GRAY))
                line.append(
                    Component.literal("[/${t.topic}]").withStyle { s ->
                        s.withColor(badgeColor)
                            .withClickEvent(ClickEvent.RunCommand("/help ${t.topic}"))
                            .withHoverEvent(HoverEvent.ShowText(Component.literal("${t.title}\n${t.summary}")))
                    }
                )
            }
            source.sendSuccess({ line }, false)
        }
        return 1
    }

    fun showHelpTopic(
        source: CommandSourceStack,
        rawTopic: String,
        prodMode: Boolean = SuitCoreRuntime.isProdMode,
        devEnvValue: String? = System.getenv(SuitCommandAuthz.DEV_ENV_VAR)
    ): Int {
        val key = rawTopic.trim().lowercase()
        val topic = helpTopics[key]
        if (topic == null || !canSeeHelpTier(source, topic.tier, prodMode, devEnvValue) || !topic.visible(source)) {
            source.sendFailure(Component.literal("[도움말] 알 수 없거나 권한이 없는 도움말 주제입니다: $rawTopic"))
            return 0
        }
        source.sendSuccess(
            { Component.literal("━━ ${topic.title} (/help ${topic.topic}) ━━").withStyle(ChatFormatting.AQUA, ChatFormatting.BOLD) },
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
}
