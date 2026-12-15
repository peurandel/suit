package prd.minecraft.suit.core.command

import com.mojang.brigadier.CommandDispatcher
import com.mojang.brigadier.tree.RootCommandNode
import net.minecraft.SharedConstants
import net.minecraft.commands.CommandBuildContext
import net.minecraft.commands.CommandSourceStack
import net.minecraft.commands.Commands
import net.minecraft.commands.ExecutionCommandSource
import net.minecraft.server.MinecraftServer
import net.minecraft.util.profiling.jfr.JvmProfiler
import net.minecraft.server.commands.AdvancementCommands
import net.minecraft.server.commands.AttributeCommand
import net.minecraft.server.commands.BossBarCommands
import net.minecraft.server.commands.ChaseCommand
import net.minecraft.server.commands.CloneCommands
import net.minecraft.server.commands.ComputeCommand
import net.minecraft.server.commands.DamageCommand
import net.minecraft.server.commands.DataPackCommand
import net.minecraft.server.commands.DebugCommand
import net.minecraft.server.commands.DialogCommand
import net.minecraft.server.commands.EmoteCommands
import net.minecraft.server.commands.EnchantCommand
import net.minecraft.server.commands.ExecuteCommand
import net.minecraft.server.commands.ExperienceCommand
import net.minecraft.server.commands.FetchProfileCommand
import net.minecraft.server.commands.FillBiomeCommand
import net.minecraft.server.commands.ForceLoadCommand
import net.minecraft.server.commands.FunctionCommand
import net.minecraft.server.commands.JfrCommand
import net.minecraft.server.commands.LocateCommand
import net.minecraft.server.commands.LootCommand
import net.minecraft.server.commands.PerfCommand
import net.minecraft.server.commands.PlaceCommand
import net.minecraft.server.commands.PostEffectCommand
import net.minecraft.server.commands.RandomCommand
import net.minecraft.server.commands.RecipeCommand
import net.minecraft.server.commands.ReturnCommand
import net.minecraft.server.commands.RideCommand
import net.minecraft.server.commands.RotateCommand
import net.minecraft.server.commands.ScheduleCommand
import net.minecraft.server.commands.ScoreboardCommand
import net.minecraft.server.commands.SeedCommand
import net.minecraft.server.commands.SetPlayerIdleTimeoutCommand
import net.minecraft.server.commands.SpreadPlayersCommand
import net.minecraft.server.commands.StopwatchCommand
import net.minecraft.server.commands.SwingCommand
import net.minecraft.server.commands.TagCommand
import net.minecraft.server.commands.TeamCommand
import net.minecraft.server.commands.TeamMsgCommand
import net.minecraft.server.commands.TickCommand
import net.minecraft.server.commands.TransferCommand
import net.minecraft.server.commands.TriggerCommand
import net.minecraft.server.commands.WaypointCommand
import net.minecraft.server.commands.data.DataCommands
import net.minecraft.server.commands.item.ItemCommands
import org.slf4j.LoggerFactory
import prd.minecraft.suit.config.DynamicParameterRegistry
import prd.minecraft.suit.config.SystemParameterSnapshot
import java.util.concurrent.atomic.AtomicReference

enum class VanillaCommandCategory(val displayNameKo: String) {
    SCRIPT_AND_DATAPACK("스크립트 / 데이터팩"),
    GAMEPLAY_AND_WORLD("게임플레이 / 월드"),
    CHAT_AND_SOCIAL("채팅 / 소셜"),
    PROFILING_AND_DEBUG("디버그 / 프로파일링"),
    SERVER_AND_PLAYER("서버 / 플레이어 관리")
}

data class ManagedVanillaCommand(
    val name: String,
    val aliases: List<String> = emptyList(),
    val category: VanillaCommandCategory,
    val defaultDisabled: Boolean,
    val descriptionKo: String,
    val rebuildRequiredForPointers: Boolean = false,
    internal val isAvailable: (Commands.CommandSelection?) -> Boolean = { true },
    internal val registrar: (CommandDispatcher<CommandSourceStack>, CommandBuildContext?, Commands.CommandSelection?) -> Unit
) {
    val allLiterals: List<String>
        get() = listOf(name) + aliases
}

data class VanillaCommandStats(
    val totalManaged: Int,
    val disabledCount: Int,
    val loadedCount: Int,
    val beforeRootNodes: Int,
    val afterRootNodes: Int,
    val lastAction: String
)

data class VanillaPruneResult(
    val dispatcher: CommandDispatcher<CommandSourceStack>,
    val removedLiterals: Int,
    val registeredCommands: Int,
    val beforeRootNodes: Int,
    val afterRootNodes: Int
)

/**
 * Unloads unused vanilla Brigadier command subtrees from server memory on startup
 * and supports on-demand hot-reload / unload via `/ops vanilla` backed by PostgreSQL
 * `system_parameters` (`core.vanilla_commands.disabled`, `INV-VCM-001`).
 */
object VanillaCommandManager {
    private val logger = LoggerFactory.getLogger(VanillaCommandManager::class.java)

    const val PARAM_KEY_DISABLED: String = "core.vanilla_commands.disabled"
    const val NONE_SENTINEL: String = "none"
    const val MAX_PARAM_VALUE_LENGTH: Int = 2048

    /** Core / security / audited vanilla commands that must never be unloaded via `/ops vanilla`. */
    val PROTECTED_CORE_COMMANDS: Set<String> = linkedSetOf(
        "stop", "save-all", "save-off", "save-on",
        "op", "deop", "kick", "ban", "ban-ip", "banlist", "pardon", "pardon-ip", "whitelist",
        "reload", "help", "msg", "tell", "w", "say",
        "gamemode", "defaultgamemode", "gamerule", "give", "clear", "effect",
        "teleport", "tp", "fill", "setblock", "summon", "kill", "list",
        "setworldspawn", "spawnpoint", "spectate", "time", "weather", "worldborder",
        "difficulty", "playsound", "stopsound", "particle", "tellraw", "title",
        "version", "publish", "unpublish", "serverpack"
    )

    private fun requireCtx(
        buildContext: CommandBuildContext?,
        cmdName: String
    ): CommandBuildContext = buildContext
        ?: throw IllegalStateException("CommandBuildContext is unavailable while loading vanilla command '/$cmdName'")

    val ALL_COMMANDS: List<ManagedVanillaCommand> = listOf(
        // ── 27 Default-Disabled Commands (unloaded from Brigadier memory at boot) ──
        ManagedVanillaCommand(
            name = "execute",
            category = VanillaCommandCategory.SCRIPT_AND_DATAPACK,
            defaultDisabled = true,
            descriptionKo = "조건·위치·개체 실행 체인 (루트 리다이렉트 재구축 대상)",
            rebuildRequiredForPointers = true,
            registrar = { d, ctx, _ -> ExecuteCommand.register(d, requireCtx(ctx, "execute")) }
        ),
        ManagedVanillaCommand(
            name = "return",
            category = VanillaCommandCategory.SCRIPT_AND_DATAPACK,
            defaultDisabled = true,
            descriptionKo = "함수·실행 체인 반환값 제어 (루트 리다이렉트 재구축 대상)",
            rebuildRequiredForPointers = true,
            registrar = { d, _, _ -> ReturnCommand.register(d) }
        ),
        ManagedVanillaCommand(
            name = "function",
            category = VanillaCommandCategory.SCRIPT_AND_DATAPACK,
            defaultDisabled = true,
            descriptionKo = "데이터팩 mcfunction 스크립트 실행",
            registrar = { d, _, _ -> FunctionCommand.register(d) }
        ),
        ManagedVanillaCommand(
            name = "schedule",
            category = VanillaCommandCategory.SCRIPT_AND_DATAPACK,
            defaultDisabled = true,
            descriptionKo = "지연 함수 스케줄링",
            registrar = { d, _, _ -> ScheduleCommand.register(d) }
        ),
        ManagedVanillaCommand(
            name = "scoreboard",
            category = VanillaCommandCategory.SCRIPT_AND_DATAPACK,
            defaultDisabled = true,
            descriptionKo = "바닐라 스코어보드 목표·점수 관리",
            registrar = { d, ctx, _ -> ScoreboardCommand.register(d, requireCtx(ctx, "scoreboard")) }
        ),
        ManagedVanillaCommand(
            name = "tag",
            category = VanillaCommandCategory.SCRIPT_AND_DATAPACK,
            defaultDisabled = true,
            descriptionKo = "엔티티 스코어보드 태그 부여·제거",
            registrar = { d, _, _ -> TagCommand.register(d) }
        ),
        ManagedVanillaCommand(
            name = "team",
            category = VanillaCommandCategory.SCRIPT_AND_DATAPACK,
            defaultDisabled = true,
            descriptionKo = "바닐라 팀 생성·멤버·옵션 관리",
            registrar = { d, ctx, _ -> TeamCommand.register(d, requireCtx(ctx, "team")) }
        ),
        ManagedVanillaCommand(
            name = "teammsg",
            aliases = listOf("tm"),
            category = VanillaCommandCategory.CHAT_AND_SOCIAL,
            defaultDisabled = true,
            descriptionKo = "바닐라 팀 채팅 메시지 (/teammsg, /tm)",
            registrar = { d, _, _ -> TeamMsgCommand.register(d) }
        ),
        ManagedVanillaCommand(
            name = "trigger",
            category = VanillaCommandCategory.SCRIPT_AND_DATAPACK,
            defaultDisabled = true,
            descriptionKo = "플레이어 자가 트리거 스코어보드 조작",
            registrar = { d, _, _ -> TriggerCommand.register(d) }
        ),
        ManagedVanillaCommand(
            name = "data",
            category = VanillaCommandCategory.SCRIPT_AND_DATAPACK,
            defaultDisabled = true,
            descriptionKo = "블록·엔티티·스토리지 NBT 직접 조회/수정",
            registrar = { d, ctx, _ -> DataCommands.register(d, requireCtx(ctx, "data")) }
        ),
        ManagedVanillaCommand(
            name = "datapack",
            category = VanillaCommandCategory.SCRIPT_AND_DATAPACK,
            defaultDisabled = true,
            descriptionKo = "런타임 데이터팩 활성화·비활성화",
            registrar = { d, ctx, _ -> DataPackCommand.register(d, requireCtx(ctx, "datapack")) }
        ),
        ManagedVanillaCommand(
            name = "advancement",
            category = VanillaCommandCategory.GAMEPLAY_AND_WORLD,
            defaultDisabled = true,
            descriptionKo = "발전 과제 강제 지급·초기화",
            registrar = { d, _, _ -> AdvancementCommands.register(d) }
        ),
        ManagedVanillaCommand(
            name = "recipe",
            category = VanillaCommandCategory.GAMEPLAY_AND_WORLD,
            defaultDisabled = true,
            descriptionKo = "제작법 해금·회수",
            registrar = { d, _, _ -> RecipeCommand.register(d) }
        ),
        ManagedVanillaCommand(
            name = "bossbar",
            category = VanillaCommandCategory.SCRIPT_AND_DATAPACK,
            defaultDisabled = true,
            descriptionKo = "바닐라 보스바 생성·수정·삭제",
            registrar = { d, ctx, _ -> BossBarCommands.register(d, requireCtx(ctx, "bossbar")) }
        ),
        ManagedVanillaCommand(
            name = "loot",
            category = VanillaCommandCategory.SCRIPT_AND_DATAPACK,
            defaultDisabled = true,
            descriptionKo = "루트 테이블 직접 드롭·지급",
            registrar = { d, ctx, _ -> LootCommand.register(d, requireCtx(ctx, "loot")) }
        ),
        ManagedVanillaCommand(
            name = "me",
            category = VanillaCommandCategory.CHAT_AND_SOCIAL,
            defaultDisabled = true,
            descriptionKo = "바닐라 감정표현 방송 (/me) — Suit 채팅·감사 로그 연동",
            registrar = { d, _, _ -> EmoteCommands.register(d) }
        ),
        ManagedVanillaCommand(
            name = "swing",
            category = VanillaCommandCategory.CHAT_AND_SOCIAL,
            defaultDisabled = true,
            descriptionKo = "엔티티 손 휘두르기 애니메이션 트리거",
            registrar = { d, _, _ -> SwingCommand.register(d) }
        ),
        ManagedVanillaCommand(
            name = "dialog",
            category = VanillaCommandCategory.GAMEPLAY_AND_WORLD,
            defaultDisabled = true,
            descriptionKo = "클라이언트 다이얼로그 표시·초기화",
            registrar = { d, ctx, _ -> DialogCommand.register(d, requireCtx(ctx, "dialog")) }
        ),
        ManagedVanillaCommand(
            name = "compute",
            category = VanillaCommandCategory.SCRIPT_AND_DATAPACK,
            defaultDisabled = true,
            descriptionKo = "바닐라 수식·스코어 연산 평가",
            registrar = { d, ctx, _ -> ComputeCommand.register(d, requireCtx(ctx, "compute")) }
        ),
        ManagedVanillaCommand(
            name = "stopwatch",
            category = VanillaCommandCategory.SCRIPT_AND_DATAPACK,
            defaultDisabled = true,
            descriptionKo = "게임 내 스톱워치 측정",
            registrar = { d, _, _ -> StopwatchCommand.register(d) }
        ),
        ManagedVanillaCommand(
            name = "waypoint",
            category = VanillaCommandCategory.GAMEPLAY_AND_WORLD,
            defaultDisabled = true,
            descriptionKo = "플레이어 로케이터 웨이포인트 제어",
            registrar = { d, ctx, _ -> WaypointCommand.register(d, requireCtx(ctx, "waypoint")) }
        ),
        ManagedVanillaCommand(
            name = "random",
            category = VanillaCommandCategory.SCRIPT_AND_DATAPACK,
            defaultDisabled = true,
            descriptionKo = "난수 추출 및 시드 시퀀스 관리",
            registrar = { d, _, _ -> RandomCommand.register(d) }
        ),
        ManagedVanillaCommand(
            name = "jfr",
            category = VanillaCommandCategory.PROFILING_AND_DEBUG,
            defaultDisabled = true,
            descriptionKo = "JVM Flight Recorder 프로파일링 시작·중지",
            isAvailable = { JvmProfiler.INSTANCE.isAvailable },
            registrar = { d, _, _ -> JfrCommand.register(d) }
        ),
        ManagedVanillaCommand(
            name = "perf",
            category = VanillaCommandCategory.PROFILING_AND_DEBUG,
            defaultDisabled = true,
            descriptionKo = "10초 성능 프로파일 스냅샷 캡처",
            registrar = { d, _, _ -> PerfCommand.register(d) }
        ),
        ManagedVanillaCommand(
            name = "debug",
            category = VanillaCommandCategory.PROFILING_AND_DEBUG,
            defaultDisabled = true,
            descriptionKo = "틱 프로파일러 시작·중지 및 함수 추적",
            registrar = { d, _, _ -> DebugCommand.register(d) }
        ),
        ManagedVanillaCommand(
            name = "tick",
            category = VanillaCommandCategory.PROFILING_AND_DEBUG,
            defaultDisabled = true,
            descriptionKo = "서버 틱 레이트 변경·동결·스텝 디버깅",
            registrar = { d, _, _ -> TickCommand.register(d) }
        ),
        ManagedVanillaCommand(
            name = "chase",
            category = VanillaCommandCategory.PROFILING_AND_DEBUG,
            defaultDisabled = true,
            descriptionKo = "개발/추적 서버 연동 (/chase)",
            isAvailable = { SharedConstants.DEBUG_CHASE_COMMAND },
            registrar = { d, _, _ -> ChaseCommand.register(d) }
        ),

        // ── 18 Default-Enabled Manageable Commands (kept in memory unless unloaded) ──
        ManagedVanillaCommand(
            name = "attribute",
            category = VanillaCommandCategory.GAMEPLAY_AND_WORLD,
            defaultDisabled = false,
            descriptionKo = "엔티티 속성값 조회·수정",
            registrar = { d, ctx, _ -> AttributeCommand.register(d, requireCtx(ctx, "attribute")) }
        ),
        ManagedVanillaCommand(
            name = "clone",
            category = VanillaCommandCategory.GAMEPLAY_AND_WORLD,
            defaultDisabled = false,
            descriptionKo = "영역 블록 복제",
            registrar = { d, ctx, _ -> CloneCommands.register(d, requireCtx(ctx, "clone")) }
        ),
        ManagedVanillaCommand(
            name = "damage",
            category = VanillaCommandCategory.GAMEPLAY_AND_WORLD,
            defaultDisabled = false,
            descriptionKo = "지정 피해 유형·수치 적용",
            registrar = { d, ctx, _ -> DamageCommand.register(d, requireCtx(ctx, "damage")) }
        ),
        ManagedVanillaCommand(
            name = "enchant",
            category = VanillaCommandCategory.GAMEPLAY_AND_WORLD,
            defaultDisabled = false,
            descriptionKo = "손에 든 아이템 인챈트 부여",
            registrar = { d, ctx, _ -> EnchantCommand.register(d, requireCtx(ctx, "enchant")) }
        ),
        ManagedVanillaCommand(
            name = "experience",
            aliases = listOf("xp"),
            category = VanillaCommandCategory.GAMEPLAY_AND_WORLD,
            defaultDisabled = false,
            descriptionKo = "경험치·레벨 지급 및 조회 (/experience, /xp)",
            registrar = { d, _, _ -> ExperienceCommand.register(d) }
        ),
        ManagedVanillaCommand(
            name = "fetchprofile",
            category = VanillaCommandCategory.SERVER_AND_PLAYER,
            defaultDisabled = false,
            descriptionKo = "Mojang 프로필·스킨 조회",
            registrar = { d, _, _ -> FetchProfileCommand.register(d) }
        ),
        ManagedVanillaCommand(
            name = "fillbiome",
            category = VanillaCommandCategory.GAMEPLAY_AND_WORLD,
            defaultDisabled = false,
            descriptionKo = "영역 바이옴 변경",
            registrar = { d, ctx, _ -> FillBiomeCommand.register(d, requireCtx(ctx, "fillbiome")) }
        ),
        ManagedVanillaCommand(
            name = "forceload",
            category = VanillaCommandCategory.GAMEPLAY_AND_WORLD,
            defaultDisabled = false,
            descriptionKo = "청크 강제 로드 등록·해제",
            registrar = { d, _, _ -> ForceLoadCommand.register(d) }
        ),
        ManagedVanillaCommand(
            name = "item",
            category = VanillaCommandCategory.GAMEPLAY_AND_WORLD,
            defaultDisabled = false,
            descriptionKo = "인벤토리·블록 슬롯 아이템 조작",
            registrar = { d, ctx, _ -> ItemCommands.register(d, requireCtx(ctx, "item")) }
        ),
        ManagedVanillaCommand(
            name = "locate",
            category = VanillaCommandCategory.GAMEPLAY_AND_WORLD,
            defaultDisabled = false,
            descriptionKo = "구조물·바이옴·POI 좌표 탐색",
            registrar = { d, ctx, _ -> LocateCommand.register(d, requireCtx(ctx, "locate")) }
        ),
        ManagedVanillaCommand(
            name = "place",
            category = VanillaCommandCategory.GAMEPLAY_AND_WORLD,
            defaultDisabled = false,
            descriptionKo = "구조물·템플릿·지형 피처 배치",
            registrar = { d, ctx, _ -> PlaceCommand.register(d, requireCtx(ctx, "place")) }
        ),
        ManagedVanillaCommand(
            name = "posteffect",
            category = VanillaCommandCategory.GAMEPLAY_AND_WORLD,
            defaultDisabled = false,
            descriptionKo = "플레이어 셰이더 포스트 이펙트 적용·해제",
            registrar = { d, _, _ -> PostEffectCommand.register(d) }
        ),
        ManagedVanillaCommand(
            name = "ride",
            category = VanillaCommandCategory.GAMEPLAY_AND_WORLD,
            defaultDisabled = false,
            descriptionKo = "엔티티 탑승·하차 제어",
            registrar = { d, _, _ -> RideCommand.register(d) }
        ),
        ManagedVanillaCommand(
            name = "rotate",
            category = VanillaCommandCategory.GAMEPLAY_AND_WORLD,
            defaultDisabled = false,
            descriptionKo = "엔티티 시야각 회전",
            registrar = { d, _, _ -> RotateCommand.register(d) }
        ),
        ManagedVanillaCommand(
            name = "seed",
            category = VanillaCommandCategory.GAMEPLAY_AND_WORLD,
            defaultDisabled = false,
            descriptionKo = "현재 월드 시드 확인",
            registrar = { d, _, sel ->
                SeedCommand.register(d, sel != Commands.CommandSelection.INTEGRATED)
            }
        ),
        ManagedVanillaCommand(
            name = "setidletimeout",
            category = VanillaCommandCategory.SERVER_AND_PLAYER,
            defaultDisabled = false,
            descriptionKo = "유휴 플레이어 자동 추방 시간 설정",
            isAvailable = { sel -> sel?.includeDedicated != false },
            registrar = { d, _, _ -> SetPlayerIdleTimeoutCommand.register(d) }
        ),
        ManagedVanillaCommand(
            name = "spreadplayers",
            category = VanillaCommandCategory.GAMEPLAY_AND_WORLD,
            defaultDisabled = false,
            descriptionKo = "영역 내 플레이어·엔티티 분산 배치",
            registrar = { d, _, _ -> SpreadPlayersCommand.register(d) }
        ),
        ManagedVanillaCommand(
            name = "transfer",
            category = VanillaCommandCategory.SERVER_AND_PLAYER,
            defaultDisabled = false,
            descriptionKo = "플레이어 외부 서버 전송 (/transfer)",
            isAvailable = { sel -> sel?.includeDedicated != false },
            registrar = { d, _, _ -> TransferCommand.register(d) }
        )
    ).sortedBy { it.name }

    private val byName: Map<String, ManagedVanillaCommand> = ALL_COMMANDS.associateBy { it.name }

    private val byNameOrAlias: Map<String, ManagedVanillaCommand> = buildMap {
        for (cmd in ALL_COMMANDS) {
            for (literal in cmd.allLiterals) {
                put(literal.lowercase(), cmd)
            }
        }
    }

    val DEFAULT_DISABLED_NAMES: Set<String> = ALL_COMMANDS
        .filter { it.defaultDisabled }
        .mapTo(linkedSetOf()) { it.name }

    val DEFAULT_DISABLED_CSV: String = encodeDisabledParam(DEFAULT_DISABLED_NAMES)

    private val activeCommandsRef = AtomicReference<Commands?>(null)
    private val activeServerRef = AtomicReference<MinecraftServer?>(null)
    private val memoryOverrideDisabled = AtomicReference<Set<String>?>(null)
    private val lastStatsRef = AtomicReference<VanillaCommandStats?>(null)

    fun resolveCommand(nameOrAlias: String): ManagedVanillaCommand? =
        byNameOrAlias[nameOrAlias.trim().lowercase()]

    fun managedNames(): List<String> = ALL_COMMANDS.map { it.name }

    fun managedLiteralsAndAliases(): List<String> = byNameOrAlias.keys.sorted()

    fun parseDisabledParam(raw: String?): Set<String> {
        if (raw == null) return DEFAULT_DISABLED_NAMES
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed.equals(NONE_SENTINEL, ignoreCase = true)) {
            return emptySet()
        }
        val result = linkedSetOf<String>()
        for (token in trimmed.split(',')) {
            val normalized = token.trim().lowercase()
            if (normalized.isEmpty()) {
                throw IllegalArgumentException("$PARAM_KEY_DISABLED contains an empty entry: '$raw'")
            }
            if (normalized in PROTECTED_CORE_COMMANDS) {
                throw IllegalArgumentException(
                    "코어/보안 바닐라 커맨드 '$normalized'은(는) 메모리 언로드 대상에서 보호되어 비활성화할 수 없습니다."
                )
            }
            val cmd = byNameOrAlias[normalized]
                ?: throw IllegalArgumentException("알 수 없거나 관리 대상이 아닌 바닐라 커맨드입니다: '$normalized'")
            result.add(cmd.name)
        }
        return result
    }

    fun encodeDisabledParam(disabledNames: Collection<String>): String {
        val canonical = disabledNames
            .map { raw ->
                val trimmed = raw.trim().lowercase()
                if (trimmed in PROTECTED_CORE_COMMANDS) {
                    throw IllegalArgumentException("코어/보안 바닐라 커맨드 '$trimmed'은(는) 언로드할 수 없습니다.")
                }
                byNameOrAlias[trimmed]?.name
                    ?: throw IllegalArgumentException("알 수 없거나 관리 대상이 아닌 바닐라 커맨드입니다: '$trimmed'")
            }
            .distinct()
            .sorted()
        return if (canonical.isEmpty()) NONE_SENTINEL else canonical.joinToString(",")
    }

    fun validateDisabledParamValue(paramKey: String, rawValue: String) {
        if (paramKey != PARAM_KEY_DISABLED) return
        val trimmed = rawValue.trim()
        require(trimmed.isNotEmpty() && trimmed.length <= MAX_PARAM_VALUE_LENGTH) {
            "$PARAM_KEY_DISABLED must be non-blank and <= $MAX_PARAM_VALUE_LENGTH characters"
        }
        parseDisabledParam(trimmed)
    }

    fun currentDisabledNames(snapshot: SystemParameterSnapshot? = null): Set<String> {
        if (snapshot == null) {
            val memOverride = memoryOverrideDisabled.get()
            if (memOverride != null) return memOverride
        }
        val resolved = snapshot ?: DynamicParameterRegistry.snapshot()
        val raw = resolved.rawValues[PARAM_KEY_DISABLED] ?: return DEFAULT_DISABLED_NAMES
        return runCatching { parseDisabledParam(raw) }.getOrElse { ex ->
            logger.warn("Invalid {} value '{}'; falling back to defaults: {}", PARAM_KEY_DISABLED, raw, ex.message)
            DEFAULT_DISABLED_NAMES
        }
    }

    fun isCommandDisabled(nameOrAlias: String): Boolean {
        val cmd = resolveCommand(nameOrAlias) ?: return false
        return cmd.name in currentDisabledNames()
    }

    fun isCommandAvailable(
        cmd: ManagedVanillaCommand,
        commands: Commands? = activeCommandsRef.get()
    ): Boolean {
        val selection = (commands as? SuitMutableCommandsDuck)?.suitGetSelection()
        return cmd.isAvailable(selection)
    }

    fun isLoadedInDispatcher(nameOrAlias: String, commands: Commands? = activeCommandsRef.get()): Boolean {
        val cmd = resolveCommand(nameOrAlias) ?: return false
        val dispatcher = (commands as? SuitMutableCommandsDuck)?.suitGetDispatcher() ?: commands?.dispatcher ?: return false
        return cmd.allLiterals.all { dispatcher.root.getChild(it) != null }
    }

    fun lastStats(): VanillaCommandStats? = lastStatsRef.get()

    internal fun computeForceLoadNames(
        disabledNames: Set<String>,
        commands: Commands,
        selection: Commands.CommandSelection?
    ): Set<String> = ALL_COMMANDS
        .filter { cmd ->
            cmd.name !in disabledNames &&
                cmd.isAvailable(selection) &&
                !isLoadedInDispatcher(cmd.name, commands)
        }
        .mapTo(linkedSetOf()) { cmd -> cmd.name }

    /**
     * Synchronizes the live server Brigadier dispatcher in-place against [DynamicParameterRegistry]
     * on the server thread (both on `SERVER_STARTED` and successful `/reload`).
     */
    fun syncWithSnapshot(server: MinecraftServer, clearMemoryOverride: Boolean = true): VanillaPruneResult? {
        activeServerRef.set(server)
        activeCommandsRef.set(server.commands)
        if (clearMemoryOverride) {
            memoryOverrideDisabled.set(null)
        }
        val disabled = currentDisabledNames()
        val selection = (server.commands as? SuitMutableCommandsDuck)?.suitGetSelection()
        val forceLoad = computeForceLoadNames(disabled, server.commands, selection)
        val result = applyToCommands(
            commands = server.commands,
            disabledNames = disabled,
            forceLoadNames = forceLoad,
            actionLabel = "snapshot_sync"
        )
        syncPlayerCommandTrees(server)
        return result
    }

    /**
     * Applies an immediate in-memory command set change (and optionally clears/sets memory override
     * for DB-less tests) on the live server thread and refreshes all online players' Brigadier trees.
     */
    fun applyInMemoryChange(
        server: MinecraftServer,
        nextDisabled: Set<String>,
        forceLoadNames: Set<String>,
        persistBacked: Boolean,
        actionLabel: String
    ): VanillaPruneResult? {
        activeServerRef.set(server)
        activeCommandsRef.set(server.commands)
        if (persistBacked) {
            memoryOverrideDisabled.set(null)
        } else {
            memoryOverrideDisabled.set(nextDisabled)
        }
        val result = applyToCommands(
            commands = server.commands,
            disabledNames = nextDisabled,
            forceLoadNames = forceLoadNames,
            actionLabel = actionLabel
        )
        syncPlayerCommandTrees(server)
        return result
    }

    /**
     * Pure deterministic in-place dispatcher pruning / hot-reload helper (`INV-VCM-001`, `H-05`).
     * Mutates `currentDispatcher.root` directly without ever replacing `currentDispatcher` identity,
     * keeping all external mod references and root `.redirect(root)` links intact.
     */
    fun pruneDispatcher(
        currentDispatcher: CommandDispatcher<CommandSourceStack>,
        buildContext: CommandBuildContext?,
        selection: Commands.CommandSelection?,
        disabledNames: Set<String>,
        forceLoadNames: Set<String> = emptySet(),
        bindResultConsumer: Boolean = true,
        childRemover: (RootCommandNode<CommandSourceStack>, String) -> Boolean = { root, name ->
            (root as? SuitMutableCommandNodeDuck)?.suitRemoveChild(name) ?: false
        }
    ): VanillaPruneResult {
        val canonicalDisabled = disabledNames
            .map { it.trim().lowercase() }
            .filter { it.isNotEmpty() }
            .mapTo(linkedSetOf()) { byNameOrAlias[it]?.name ?: it }
        val canonicalForceLoad = forceLoadNames
            .map { it.trim().lowercase() }
            .filter { it.isNotEmpty() }
            .mapTo(linkedSetOf()) { byNameOrAlias[it]?.name ?: it }

        val root = currentDispatcher.root
        val beforeCount = root.children.size

        val disabledLiterals = linkedSetOf<String>()
        for (cmd in ALL_COMMANDS) {
            if (cmd.name in canonicalDisabled) {
                cmd.allLiterals.mapTo(disabledLiterals) { it.lowercase() }
            }
        }

        val literalsToRemove = root.children
            .filter { it.name.lowercase() in disabledLiterals }
            .map { it.name }
        var removedCount = 0
        for (lit in literalsToRemove) {
            if (childRemover(root, lit)) {
                removedCount++
            }
        }

        var registeredCount = 0
        for (cmd in ALL_COMMANDS) {
            if (cmd.name in canonicalDisabled) continue
            if (cmd.name !in canonicalForceLoad) continue
            val missingAnyLiteral = cmd.allLiterals.any { lit -> root.getChild(lit) == null }
            if (!missingAnyLiteral) continue

            // Clean any partial/alias literal so fresh re-registration leaves no stale merge state.
            val existingLiterals = root.children
                .filter { child -> cmd.allLiterals.any { lit -> lit.equals(child.name, ignoreCase = true) } }
                .map { it.name }
            for (lit in existingLiterals) {
                childRemover(root, lit)
            }
            cmd.registrar(currentDispatcher, buildContext, selection)
            registeredCount++
        }

        if (bindResultConsumer && (removedCount > 0 || registeredCount > 0)) {
            currentDispatcher.setConsumer(ExecutionCommandSource.resultConsumer())
        }

        return VanillaPruneResult(
            dispatcher = currentDispatcher,
            removedLiterals = removedCount,
            registeredCommands = registeredCount,
            beforeRootNodes = beforeCount,
            afterRootNodes = root.children.size
        )
    }

    private fun applyToCommands(
        commands: Commands,
        disabledNames: Set<String>,
        forceLoadNames: Set<String>,
        actionLabel: String
    ): VanillaPruneResult? {
        val duck = commands as? SuitMutableCommandsDuck
        if (duck == null) {
            logger.warn("Commands instance does not implement SuitMutableCommandsDuck; skipping vanilla command prune")
            return null
        }
        val currentDispatcher = duck.suitGetDispatcher()
        val result = pruneDispatcher(
            currentDispatcher = currentDispatcher,
            buildContext = duck.suitGetBuildContext(),
            selection = duck.suitGetSelection(),
            disabledNames = disabledNames,
            forceLoadNames = forceLoadNames,
            bindResultConsumer = true
        )
        val disabledCount = disabledNames.count { it in byName }
        lastStatsRef.set(
            VanillaCommandStats(
                totalManaged = ALL_COMMANDS.size,
                disabledCount = disabledCount,
                loadedCount = ALL_COMMANDS.size - disabledCount,
                beforeRootNodes = result.beforeRootNodes,
                afterRootNodes = result.afterRootNodes,
                lastAction = actionLabel
            )
        )
        logger.info(
            "Vanilla command registry ({}): disabled={}/{}, rootNodes {} -> {}, removedLiterals={}, hotLoaded={}",
            actionLabel,
            disabledCount,
            ALL_COMMANDS.size,
            result.beforeRootNodes,
            result.afterRootNodes,
            result.removedLiterals,
            result.registeredCommands
        )
        return result
    }

    fun syncPlayerCommandTrees(server: MinecraftServer) {
        val players = runCatching { server.playerList.players }.getOrElse { return }
        for (player in players) {
            server.commands.sendCommands(player)
        }
    }

    fun resetForShutdown() {
        activeCommandsRef.set(null)
        activeServerRef.set(null)
        memoryOverrideDisabled.set(null)
        lastStatsRef.set(null)
    }
}
