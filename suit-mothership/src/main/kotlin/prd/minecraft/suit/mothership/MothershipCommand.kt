package prd.minecraft.suit.mothership

import com.fasterxml.jackson.databind.ObjectMapper
import com.mojang.brigadier.arguments.DoubleArgumentType
import com.mojang.brigadier.arguments.IntegerArgumentType
import com.mojang.brigadier.arguments.LongArgumentType
import com.mojang.brigadier.arguments.StringArgumentType
import eu.pb4.sgui.api.elements.GuiElementBuilder
import eu.pb4.sgui.api.gui.SimpleGui
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import net.minecraft.ChatFormatting
import net.minecraft.commands.CommandSourceStack
import net.minecraft.commands.Commands
import net.minecraft.network.chat.Component
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.inventory.MenuType
import net.minecraft.world.item.Items
import org.slf4j.LoggerFactory
import prd.minecraft.suit.core.SuitCoreRuntime
import prd.minecraft.suit.core.command.CommandCooldownThrottle
import prd.minecraft.suit.core.command.HelpTopic
import prd.minecraft.suit.core.command.MenuEntry
import prd.minecraft.suit.core.command.SuitCommandAuthz
import prd.minecraft.suit.core.command.SuitCommandRegistry
import prd.minecraft.suit.core.gui.SuitGuiApi
import prd.minecraft.suit.core.module.SuitModuleContext
import prd.minecraft.suit.database.DatabaseManager
import prd.minecraft.suit.thread.ServerSessionGuard
import java.time.Duration
import java.time.Instant
import java.util.UUID
import kotlin.math.roundToInt

/**
 * `/hub` (`/warp`) shared Mothership Hub command & Council governance CLI (`ADR-023`, `ADR-024`, `INV-MSH-001 ~ 002`).
 */
object MothershipCommand {
    private val logger = LoggerFactory.getLogger(MothershipCommand::class.java)
    private val mapper = ObjectMapper()
    internal val cooldown = CommandCooldownThrottle(cooldownMs = 1_000L)

    private fun tryAcquirePlayerCooldown(source: CommandSourceStack): Boolean {
        val player = source.player ?: return true
        val wait = cooldown.tryAcquire(player.uuid)
        if (wait > 0L) {
            source.sendFailure(Component.literal("[Hub 의회] 잠시 후 다시 시도하세요."))
            return false
        }
        return true
    }

    fun register(context: SuitModuleContext) {
        SuitCommandRegistry.setHubRootExecutor { src ->
            val player = src.player
            if (player != null) {
                openHubGui(player, context)
            } else {
                val cfg = prd.minecraft.suit.config.DynamicParameterRegistry.snapshot().mothershipSafezone
                src.sendSuccess(
                    { Component.literal("[Hub] 모선 안전구역: ${cfg.dimensionId} (${cfg.centerX}, ${cfg.centerZ}) r=${cfg.radius}").withStyle(ChatFormatting.AQUA) },
                    false
                )
            }
            1
        }
        SuitCommandRegistry.registerHubBranch {
            Commands.literal("council")
                .executes { ctx -> listProposalsCmd(ctx.source, null) }
                .then(
                    Commands.literal("list")
                        .executes { ctx -> listProposalsCmd(ctx.source, null) }
                        .then(
                            Commands.argument("status", StringArgumentType.word())
                                .executes { ctx -> listProposalsCmd(ctx.source, StringArgumentType.getString(ctx, "status")) }
                        )
                )
                .then(
                    Commands.literal("view")
                        .then(
                            Commands.argument("proposalId", StringArgumentType.word())
                                .executes { ctx -> viewProposalCmd(ctx.source, StringArgumentType.getString(ctx, "proposalId")) }
                        )
                )
                .then(
                    Commands.literal("propose")
                        .requires { src -> SuitCommandAuthz.isCouncil(src) || SuitCommandAuthz.isAdmin(src) }
                        .then(
                            Commands.literal("move")
                                .then(
                                    Commands.argument("planetKey", StringArgumentType.word())
                                        .then(
                                            Commands.argument("hours", IntegerArgumentType.integer(1, 168))
                                                .then(
                                                    Commands.argument("title", StringArgumentType.greedyString())
                                                        .executes { ctx ->
                                                            val planetKey = StringArgumentType.getString(ctx, "planetKey")
                                                            val hours = IntegerArgumentType.getInteger(ctx, "hours")
                                                            val title = StringArgumentType.getString(ctx, "title")
                                                            val payload = mapper.writeValueAsString(mapOf("planetKey" to planetKey))
                                                            proposeCmd(ctx.source, CouncilProposalType.MOVE_MOTHERSHIP, payload, hours, title)
                                                        }
                                                )
                                        )
                                )
                        )
                        .then(
                            Commands.literal("security")
                                .then(
                                    Commands.argument("planetKey", StringArgumentType.word())
                                        .then(
                                            Commands.argument("rating", DoubleArgumentType.doubleArg(-1.0, 1.0))
                                                .then(
                                                    Commands.argument("hours", IntegerArgumentType.integer(1, 168))
                                                        .then(
                                                            Commands.argument("title", StringArgumentType.greedyString())
                                                                .executes { ctx ->
                                                                    val planetKey = StringArgumentType.getString(ctx, "planetKey")
                                                                    val ratingMilli = (DoubleArgumentType.getDouble(ctx, "rating") * 1000.0).roundToInt()
                                                                    val hours = IntegerArgumentType.getInteger(ctx, "hours")
                                                                    val title = StringArgumentType.getString(ctx, "title")
                                                                    val payload = mapper.writeValueAsString(
                                                                        mapOf("planetKey" to planetKey, "baseSecurityMilli" to ratingMilli)
                                                                    )
                                                                    proposeCmd(ctx.source, CouncilProposalType.SET_PLANET_SECURITY, payload, hours, title)
                                                                }
                                                        )
                                                )
                                        )
                                )
                        )
                        .then(
                            Commands.literal("law")
                                .then(
                                    Commands.argument("paramKey", StringArgumentType.string())
                                        .then(
                                            Commands.argument("value", StringArgumentType.string())
                                                .then(
                                                    Commands.argument("hours", IntegerArgumentType.integer(1, 168))
                                                        .then(
                                                            Commands.argument("title", StringArgumentType.greedyString())
                                                                .executes { ctx ->
                                                                    val key = StringArgumentType.getString(ctx, "paramKey")
                                                                    val value = StringArgumentType.getString(ctx, "value")
                                                                    val hours = IntegerArgumentType.getInteger(ctx, "hours")
                                                                    val title = StringArgumentType.getString(ctx, "title")
                                                                    val payload = mapper.writeValueAsString(
                                                                        mapOf("parameters" to mapOf(key to value))
                                                                    )
                                                                    proposeCmd(ctx.source, CouncilProposalType.AMEND_SECURITY_LAW, payload, hours, title)
                                                                }
                                                        )
                                                )
                                        )
                                )
                        )
                        .then(
                            Commands.literal("amnesty")
                                .then(
                                    Commands.argument("target", StringArgumentType.word())
                                        .then(
                                            Commands.argument("coins", LongArgumentType.longArg(0L))
                                                .then(
                                                    Commands.argument("probationHours", IntegerArgumentType.integer(0, 720))
                                                        .then(
                                                            Commands.argument("hours", IntegerArgumentType.integer(1, 168))
                                                                .then(
                                                                    Commands.argument("title", StringArgumentType.greedyString())
                                                                        .executes { ctx ->
                                                                            val rawTarget = StringArgumentType.getString(ctx, "target")
                                                                            val resolved = SuitCommandAuthz.resolvePlayerUuid(ctx.source, rawTarget)
                                                                            if (resolved == null) {
                                                                                ctx.source.sendFailure(
                                                                                    Component.literal("[Hub 의회] 대상 플레이어를 찾을 수 없거나 올바른 UUID가 아닙니다: $rawTarget")
                                                                                )
                                                                                return@executes 0
                                                                            }
                                                                            val coins = LongArgumentType.getLong(ctx, "coins")
                                                                            val probH = IntegerArgumentType.getInteger(ctx, "probationHours")
                                                                            if (coins == 0L && probH == 0) {
                                                                                ctx.source.sendFailure(
                                                                                    Component.literal("[Hub 의회] indemnityCoins와 probationHours가 모두 0일 수 없습니다.")
                                                                                )
                                                                                return@executes 0
                                                                            }
                                                                            val hours = IntegerArgumentType.getInteger(ctx, "hours")
                                                                            val title = StringArgumentType.getString(ctx, "title")
                                                                            val payload = mapper.writeValueAsString(
                                                                                mapOf(
                                                                                    "targetUserUuid" to resolved.toString(),
                                                                                    "indemnityCoins" to coins,
                                                                                    "probationHours" to probH
                                                                                )
                                                                            )
                                                                            proposeCmd(ctx.source, CouncilProposalType.AMNESTY_DEAL, payload, hours, title)
                                                                        }
                                                                )
                                                        )
                                                )
                                        )
                                )
                        )
                )
                .then(
                    Commands.literal("vote")
                        .then(
                            Commands.argument("proposalId", StringArgumentType.word())
                                .then(
                                    Commands.argument("choice", StringArgumentType.word())
                                        .executes { ctx ->
                                            voteCmd(
                                                ctx.source,
                                                StringArgumentType.getString(ctx, "proposalId"),
                                                StringArgumentType.getString(ctx, "choice")
                                            )
                                        }
                                )
                        )
                )
                .then(
                    Commands.literal("finalize")
                        .then(
                            Commands.argument("proposalId", StringArgumentType.word())
                                .executes { ctx -> finalizeCmd(ctx.source, StringArgumentType.getString(ctx, "proposalId")) }
                        )
                )
                .then(
                    Commands.literal("execute")
                        .then(
                            Commands.argument("proposalId", StringArgumentType.word())
                                .executes { ctx -> executeCmd(ctx.source, StringArgumentType.getString(ctx, "proposalId")) }
                        )
                )
        }
        SuitCommandRegistry.registerHubBranch {
            Commands.literal("shipyard")
                .executes { ctx ->
                    ctx.source.sendSuccess(
                        { Component.literal("[Hub 조선소] 모선 조선소 건조 서비스가 가동 중입니다. 함선 상태는 `/ship`에서 확인하세요.").withStyle(ChatFormatting.GOLD) },
                        false
                    )
                    1
                }
        }
        SuitCommandRegistry.registerHubBranch {
            Commands.literal("showroom")
                .executes { ctx -> openShowroomCommand(ctx.source, trendMode = false) }
                .then(
                    Commands.literal("trend")
                        .executes { ctx -> openShowroomCommand(ctx.source, trendMode = true) }
                )
        }
        SuitCommandRegistry.registerOpsBranch {
            Commands.literal("showroom")
                .requires { SuitCommandAuthz.isAdmin(it) || SuitCommandAuthz.isCouncil(it) }
                .then(
                    Commands.literal("slot")
                        .then(
                            Commands.literal("set")
                                .then(
                                    Commands.argument("slotIndex", IntegerArgumentType.integer(1, 32))
                                        .then(
                                            Commands.argument("zoneKind", StringArgumentType.word())
                                                .executes { ctx ->
                                                    upsertShowroomSlotCmd(
                                                        ctx.source,
                                                        IntegerArgumentType.getInteger(ctx, "slotIndex"),
                                                        StringArgumentType.getString(ctx, "zoneKind")
                                                    )
                                                }
                                        )
                                )
                        )
                        .then(
                            Commands.literal("remove")
                                .then(
                                    Commands.argument("slotIndex", IntegerArgumentType.integer(1, 32))
                                        .executes { ctx ->
                                            removeShowroomSlotCmd(
                                                ctx.source,
                                                IntegerArgumentType.getInteger(ctx, "slotIndex")
                                            )
                                        }
                                )
                        )
                        .then(
                            Commands.literal("list")
                                .executes { ctx -> listShowroomSlotsCmd(ctx.source) }
                        )
                )
                .then(
                    Commands.literal("curate")
                        .then(
                            Commands.literal("add")
                                .then(
                                    Commands.argument("title", StringArgumentType.string())
                                        .then(
                                            Commands.argument("loadoutCode", StringArgumentType.string())
                                                .executes { ctx ->
                                                    addShowroomCuratedCmd(
                                                        ctx.source,
                                                        StringArgumentType.getString(ctx, "title"),
                                                        StringArgumentType.getString(ctx, "loadoutCode"),
                                                        ""
                                                    )
                                                }
                                                .then(
                                                    Commands.argument("note", StringArgumentType.greedyString())
                                                        .executes { ctx ->
                                                            addShowroomCuratedCmd(
                                                                ctx.source,
                                                                StringArgumentType.getString(ctx, "title"),
                                                                StringArgumentType.getString(ctx, "loadoutCode"),
                                                                StringArgumentType.getString(ctx, "note")
                                                            )
                                                        }
                                                )
                                        )
                                )
                        )
                        .then(
                            Commands.literal("remove")
                                .then(
                                    Commands.argument("curatedId", LongArgumentType.longArg(1L))
                                        .executes { ctx ->
                                            removeShowroomCuratedCmd(
                                                ctx.source,
                                                LongArgumentType.getLong(ctx, "curatedId")
                                            )
                                        }
                                )
                        )
                )
                .then(
                    Commands.literal("refresh")
                        .executes { ctx ->
                            MothershipSuitShowroomRuntime.requestSync(ctx.source.server)
                            ctx.source.sendSuccess(
                                { Component.literal("[Ops 전시장] 전시장 부스 동기화 및 로테이션을 요청했습니다.").withStyle(ChatFormatting.GREEN) },
                                false
                            )
                            1
                        }
                )
        }
        SuitCommandRegistry.registerMenuEntry(
            MenuEntry(
                id = "hub",
                label = "모선 허브 (/hub)",
                description = "의회 · 조선소 · 보안 사무소 · 연구",
                icon = { Items.BEACON },
                order = 15,
                onClick = { p -> openHubGui(p, context) }
            )
        )
        SuitCommandRegistry.registerHelpTopic(
            HelpTopic(
                topic = "hub",
                title = "모선 허브 (/hub, /warp)",
                summary = "모선 안전구역 좌표, 의회 안건 발의/투표/집행, 조선소·연구 서비스를 엽니다.",
                examples = listOf(
                    "/hub" to "모선 허브 통합 GUI 열기 (별칭: /warp)",
                    "/hub council list [open|awaiting_ops_review|enacted]" to "모선 의회 안건 목록",
                    "/hub council propose move <planetKey> <hours> <title>" to "모선 이동 안건 발의",
                    "/hub council propose security <planetKey> <rating> <hours> <title>" to "행성 보안 등급 조정 안건 발의",
                    "/hub council propose law <paramKey> <value> <hours> <title>" to "보안 법률 개정 발의 (가결 시 운영자 검토 큐 등록)",
                    "/hub council vote <proposalId> <yes|no>" to "1인 1표 안건 투표",
                    "/hub council finalize <proposalId>" to "마감 안건 집계 및 집행"
                )
            )
        )
    }

    private fun listProposalsCmd(source: CommandSourceStack, rawStatus: String?): Int {
        if (!tryAcquirePlayerCooldown(source)) return 0
        val handle = DatabaseManager.handleOrNull() ?: run {
            source.sendFailure(Component.literal("[Hub 의회] DB가 초기화되지 않았습니다."))
            return 0
        }
        val status = rawStatus?.trim()?.takeIf { it.isNotEmpty() }?.let { raw ->
            CouncilProposalStatus.entries.firstOrNull { it.name.equals(raw, ignoreCase = true) }
                ?: run {
                    source.sendFailure(Component.literal("[Hub 의회] 알 수 없는 상태입니다: $raw"))
                    return 0
                }
        }
        val player = source.player
        val server = source.server
        SuitCoreRuntime.ioScope.launch {
            try {
                val list = MothershipService(handle).listProposals(status, limit = 15)
                val msg = buildString {
                    append("[Hub 의회] 안건 목록 (${list.size}건)")
                    if (list.isEmpty()) append(" — 없음")
                    for (p in list) {
                        append("\n - ${p.proposalId} | [${p.status}/${p.proposalType}] ${p.title} (찬 ${p.yesVotes} / 반 ${p.noVotes})")
                    }
                }
                sendAsyncFeedback(server, source, player, msg, ChatFormatting.LIGHT_PURPLE)
            } catch (ce: CancellationException) {
                throw ce
            } catch (ex: Exception) {
                logger.error("Failed to list council proposals", ex)
                sendAsyncFeedback(server, source, player, "[Hub 의회] 조회 중 오류가 발생했습니다.", ChatFormatting.RED)
            }
        }
        return 1
    }

    private fun viewProposalCmd(source: CommandSourceStack, rawId: String): Int {
        if (!tryAcquirePlayerCooldown(source)) return 0
        val id = runCatching { UUID.fromString(rawId) }.getOrNull() ?: run {
            source.sendFailure(Component.literal("[Hub 의회] 올바른 UUID가 아닙니다: $rawId"))
            return 0
        }
        val handle = DatabaseManager.handleOrNull() ?: return 0
        val player = source.player
        val server = source.server
        SuitCoreRuntime.ioScope.launch {
            try {
                val p = MothershipService(handle).findProposal(id)
                val msg = if (p == null) {
                    "[Hub 의회] 존재하지 않는 안건입니다: $id"
                } else {
                    "[Hub 의회] ${p.title}\n" +
                        " - ID: ${p.proposalId} | 유형: ${p.proposalType} (${p.executionMode}) | 상태: ${p.status}\n" +
                        " - 득표: 찬성 ${p.yesVotes} / 반대 ${p.noVotes} (정족수 ${p.quorumVotes})\n" +
                        " - 페이로드: ${p.payloadJson}\n" +
                        " - 결과: ${p.executionResult.ifBlank { "-" }}"
                }
                sendAsyncFeedback(server, source, player, msg, if (p != null) ChatFormatting.AQUA else ChatFormatting.RED)
            } catch (ce: CancellationException) {
                throw ce
            } catch (ex: Exception) {
                logger.error("Failed to view council proposal {}", id, ex)
                sendAsyncFeedback(server, source, player, "[Hub 의회] 안건 조회 중 오류가 발생했습니다.", ChatFormatting.RED)
            }
        }
        return 1
    }

    internal fun requiresOrbitalSecurityEnabled(type: CouncilProposalType): Boolean =
        type == CouncilProposalType.SET_PLANET_SECURITY ||
            type == CouncilProposalType.AMNESTY_DEAL ||
            type == CouncilProposalType.AMEND_SECURITY_LAW

    private fun proposeCmd(
        source: CommandSourceStack,
        type: CouncilProposalType,
        payloadJson: String,
        hours: Int,
        title: String
    ): Int {
        if (!tryAcquirePlayerCooldown(source)) return 0
        val actorUuid = SuitCommandAuthz.actorUuidOrNull(source) ?: run {
            source.sendFailure(Component.literal("[Hub 의회] 인증된 발의자만 안건을 등록할 수 있습니다."))
            return 0
        }
        if (requiresOrbitalSecurityEnabled(type) &&
            !SuitCommandAuthz.isAdmin(source) &&
            !prd.minecraft.suit.config.DynamicParameterRegistry.snapshot().booleanOr("planets.orbital_security_enabled", false)
        ) {
            source.sendFailure(Component.literal("[Hub 의회] 궤도 보안 체계가 비활성(CBT/시즌1) 상태에서는 보안/사면/법률 안건을 발의할 수 없습니다."))
            return 0
        }
        val handle = DatabaseManager.handleOrNull() ?: return 0
        val player = source.player
        val server = source.server
        val closesAt = Instant.now().plus(Duration.ofHours(hours.toLong()))
        val paramSnap = prd.minecraft.suit.config.DynamicParameterRegistry.snapshot()
        val quorumVotes = if (!paramSnap.booleanOr("planets.orbital_security_enabled", false) || SuitCommandAuthz.isAdmin(source)) {
            1
        } else {
            paramSnap.intOr("mothership.council.default_quorum", 3).coerceAtLeast(1)
        }
        SuitCoreRuntime.ioScope.launch {
            try {
                val res = MothershipService(handle).createTypedProposal(
                    proposerUuid = actorUuid,
                    proposalType = type,
                    title = title,
                    description = title,
                    quorumVotes = quorumVotes,
                    closesAt = closesAt,
                    payloadJson = payloadJson
                )
                val msg = if (res.success && res.data != null) {
                    val p = res.data
                    val suffix = if (p.executionMode == CouncilExecutionMode.OPS_MANUAL_REVIEW) {
                        " (가결 시 운영자 검토 큐로 전달)"
                    } else {
                        " (가결 시 자동 집행)"
                    }
                    "[Hub 의회] 안건 등록 완료: ${p.proposalId} [${p.proposalType}]$suffix"
                } else {
                    "[Hub 의회] 발의 실패: ${res.message}"
                }
                sendAsyncFeedback(server, source, player, msg, if (res.success) ChatFormatting.GREEN else ChatFormatting.RED)
            } catch (ce: CancellationException) {
                throw ce
            } catch (ex: Exception) {
                logger.error("Failed to create typed proposal", ex)
                sendAsyncFeedback(server, source, player, "[Hub 의회] 안건 발의 중 오류가 발생했습니다.", ChatFormatting.RED)
            }
        }
        return 1
    }

    private fun voteCmd(source: CommandSourceStack, rawId: String, rawChoice: String): Int {
        if (!tryAcquirePlayerCooldown(source)) return 0
        val player = source.player ?: run {
            source.sendFailure(Component.literal("[Hub 의회] 투표는 인증된 플레이어만 참여할 수 있습니다."))
            return 0
        }
        val id = runCatching { UUID.fromString(rawId) }.getOrNull() ?: run {
            source.sendFailure(Component.literal("[Hub 의회] 올바른 UUID가 아닙니다: $rawId"))
            return 0
        }
        val choice = when (rawChoice.lowercase()) {
            "yes", "y", "찬성" -> CouncilVoteChoice.YES
            "no", "n", "반대" -> CouncilVoteChoice.NO
            else -> {
                source.sendFailure(Component.literal("[Hub 의회] 선택지는 yes 또는 no여야 합니다."))
                return 0
            }
        }
        val handle = DatabaseManager.handleOrNull() ?: return 0
        val server = source.server
        val voterUuid = player.uuid
        SuitCoreRuntime.ioScope.launch {
            try {
                val res = MothershipService(handle).castVote(id, voterUuid, choice)
                val msg = if (res.success && res.data != null) {
                    "[Hub 의회] 투표 완료 (${choice.name}) — 현재 찬성 ${res.data.yesVotes} / 반대 ${res.data.noVotes}"
                } else {
                    "[Hub 의회] 투표 실패: ${res.message}"
                }
                ServerSessionGuard.runOnValidatedPlayer(server, voterUuid, player) { live ->
                    live.sendSystemMessage(Component.literal(msg).withStyle(if (res.success) ChatFormatting.GREEN else ChatFormatting.RED))
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (ex: Exception) {
                logger.error("Failed to cast vote on {}", id, ex)
                ServerSessionGuard.runOnValidatedPlayer(server, voterUuid, player) { live ->
                    live.sendSystemMessage(Component.literal("[Hub 의회] 투표 처리 중 오류가 발생했습니다.").withStyle(ChatFormatting.RED))
                }
            }
        }
        return 1
    }

    private fun finalizeCmd(source: CommandSourceStack, rawId: String): Int {
        if (!tryAcquirePlayerCooldown(source)) return 0
        val actorUuid = SuitCommandAuthz.actorUuidOrNull(source) ?: return 0
        val id = runCatching { UUID.fromString(rawId) }.getOrNull() ?: run {
            source.sendFailure(Component.literal("[Hub 의회] 올바른 UUID가 아닙니다: $rawId"))
            return 0
        }
        val handle = DatabaseManager.handleOrNull() ?: return 0
        val player = source.player
        val server = source.server
        SuitCoreRuntime.ioScope.launch {
            try {
                val res = MothershipService(handle).finalizeProposal(id, executorUuid = actorUuid)
                val msg = if (res.success && res.data != null) {
                    "[Hub 의회] 집계 완료 [${res.data.status}]: ${res.message.ifBlank { res.data.executionResult.ifBlank { res.data.title } }}"
                } else {
                    "[Hub 의회] 집계 실패: ${res.message}"
                }
                sendAsyncFeedback(server, source, player, msg, if (res.success) ChatFormatting.GOLD else ChatFormatting.RED)
            } catch (ce: CancellationException) {
                throw ce
            } catch (ex: Exception) {
                logger.error("Failed to finalize proposal {}", id, ex)
                sendAsyncFeedback(server, source, player, "[Hub 의회] 집계 처리 중 오류가 발생했습니다.", ChatFormatting.RED)
            }
        }
        return 1
    }

    private fun executeCmd(source: CommandSourceStack, rawId: String): Int {
        if (!tryAcquirePlayerCooldown(source)) return 0
        val actorUuid = SuitCommandAuthz.actorUuidOrNull(source) ?: return 0
        val id = runCatching { UUID.fromString(rawId) }.getOrNull() ?: run {
            source.sendFailure(Component.literal("[Hub 의회] 올바른 UUID가 아닙니다: $rawId"))
            return 0
        }
        val handle = DatabaseManager.handleOrNull() ?: return 0
        val player = source.player
        val server = source.server
        SuitCoreRuntime.ioScope.launch {
            try {
                val res = MothershipService(handle).enactPassedProposal(id, actorUuid)
                val msg = if (res.success && res.data != null) {
                    "[Hub 의회] 집행 결과 [${res.data.status}]: ${res.message.ifBlank { res.data.executionResult }}"
                } else {
                    "[Hub 의회] 집행 실패: ${res.message}"
                }
                sendAsyncFeedback(server, source, player, msg, if (res.success) ChatFormatting.GOLD else ChatFormatting.RED)
            } catch (ce: CancellationException) {
                throw ce
            } catch (ex: Exception) {
                logger.error("Failed to execute proposal {}", id, ex)
                sendAsyncFeedback(server, source, player, "[Hub 의회] 집행 중 오류가 발생했습니다.", ChatFormatting.RED)
            }
        }
        return 1
    }

    private fun sendAsyncFeedback(
        server: net.minecraft.server.MinecraftServer,
        source: CommandSourceStack,
        player: ServerPlayer?,
        message: String,
        color: ChatFormatting
    ) {
        if (player != null) {
            ServerSessionGuard.runOnValidatedPlayer(server, player.uuid, player) { live ->
                live.sendSystemMessage(Component.literal(message).withStyle(color))
            }
        } else {
            server.execute {
                source.sendSuccess({ Component.literal(message).withStyle(color) }, false)
            }
        }
    }

    private fun openHubGui(player: ServerPlayer, context: SuitModuleContext) {
        SuitGuiApi.prepareGuiOpen(player, "suit_mothership_hub")
        val cfg = prd.minecraft.suit.config.DynamicParameterRegistry.snapshot().mothershipSafezone
        val mounts = context.capabilities.getAll(MothershipHubService::class.java)
            .flatMap { it.mountedServices().values }
        val gui = object : SimpleGui(MenuType.GENERIC_9x3, player, false) {
            init {
                title = Component.literal("모선 허브 (/hub)")
                setSlot(
                    4,
                    GuiElementBuilder(Items.BEACON)
                        .setName(Component.literal("모선 안전구역").withStyle(ChatFormatting.AQUA))
                        .addLoreLine(Component.literal("차원: ${cfg.dimensionId}").withStyle(ChatFormatting.GRAY))
                        .addLoreLine(Component.literal("중심: (${cfg.centerX.toInt()}, ${cfg.centerZ.toInt()}) 반경 ${cfg.radius.toInt()}m").withStyle(ChatFormatting.GRAY))
                        .build()
                )
                for ((idx, m) in mounts.take(18).withIndex()) {
                    setSlot(
                        9 + idx,
                        GuiElementBuilder(Items.LODESTONE)
                            .setName(Component.literal(m.displayName).withStyle(ChatFormatting.GOLD))
                            .addLoreLine(Component.literal("명령: ${m.commandHint}").withStyle(ChatFormatting.YELLOW))
                            .setCallback(Runnable {
                                close()
                                val cmd = m.commandHint.removePrefix("/").trim()
                                if (cmd.isNotEmpty()) {
                                    SuitCoreRuntime.logger.debug("Hub GUI invoking /{} for {}", cmd, player.uuid)
                                    player.level().server.commands.performPrefixedCommand(player.createCommandSourceStack(), cmd)
                                }
                            })
                            .build()
                    )
                }
            }
        }
        gui.open()
    }

    private fun openShowroomCommand(source: CommandSourceStack, trendMode: Boolean): Int {
        if (!tryAcquirePlayerCooldown(source)) return 0
        val player = source.player
        if (player != null) {
            if (trendMode) {
                MothershipSuitShowroomRuntime.openCuratedBrowserGui(player)
                return 1
            }
            val showcasePort = SuitCoreRuntime.capabilities
                .getOrNull(prd.minecraft.suit.core.persistence.AuctionShowcaseProviderPort::class.java)
            if (showcasePort != null) {
                showcasePort.openShowroomBrowserGui(player)
                return 1
            }
            MothershipSuitShowroomRuntime.openCuratedBrowserGui(player)
            return 1
        }
        val handle = DatabaseManager.handleOrNull() ?: return 0
        val server = source.server
        SuitCoreRuntime.ioScope.launch {
            try {
                val svc = MothershipShowroomService(handle)
                val slots = svc.listEnabledSlots()
                val curated = svc.listActiveCurated()
                val msg = "[Hub 전시장] 활성 부스=${slots.size}개 | 큐레이션/명예 슈트=${curated.size}종"
                sendAsyncFeedback(server, source, null, msg, ChatFormatting.GOLD)
            } catch (ce: CancellationException) {
                throw ce
            } catch (ex: Exception) {
                logger.error("Failed to summarize showroom from console", ex)
            }
        }
        return 1
    }

    private fun upsertShowroomSlotCmd(source: CommandSourceStack, slotIndex: Int, rawZoneKind: String): Int {
        val player = source.playerOrException
        val zoneKind = ShowroomZoneKind.entries.firstOrNull { it.name.equals(rawZoneKind.trim(), ignoreCase = true) }
            ?: run {
                source.sendFailure(Component.literal("[Ops 전시장] 구역 유형은 LUXURY 또는 CURATED 여야 합니다: $rawZoneKind"))
                return 0
            }
        val handle = DatabaseManager.handleOrNull() ?: return 0
        val dimId = player.level().dimension().identifier().toString()
        val x = player.x
        val y = player.y
        val z = player.z
        val yaw = player.yRot
        val actorUuid = player.uuid
        val server = source.server
        SuitCoreRuntime.ioScope.launch {
            try {
                val saved = MothershipShowroomService(handle).upsertSlot(
                    slotIndex = slotIndex,
                    dimensionId = dimId,
                    posX = x,
                    posY = y,
                    posZ = z,
                    yaw = yaw,
                    zoneKind = zoneKind,
                    actorUuid = actorUuid,
                    enabled = true
                )
                MothershipSuitShowroomRuntime.requestSync(server)
                sendAsyncFeedback(
                    server, source, player,
                    "[Ops 전시장] 부스 #${saved.slotIndex} (${saved.zoneKind}) 등록 완료: $dimId (${x.toInt()}, ${y.toInt()}, ${z.toInt()})",
                    ChatFormatting.GREEN
                )
            } catch (ce: CancellationException) {
                throw ce
            } catch (ex: Exception) {
                logger.error("Failed to upsert showroom slot #{}", slotIndex, ex)
                sendAsyncFeedback(server, source, player, "[Ops 전시장] 부스 등록 실패: ${ex.message}", ChatFormatting.RED)
            }
        }
        return 1
    }

    private fun removeShowroomSlotCmd(source: CommandSourceStack, slotIndex: Int): Int {
        val handle = DatabaseManager.handleOrNull() ?: return 0
        val player = source.player
        val server = source.server
        SuitCoreRuntime.ioScope.launch {
            try {
                val removed = MothershipShowroomService(handle).removeSlot(slotIndex)
                if (removed) MothershipSuitShowroomRuntime.requestSync(server)
                val msg = if (removed) "[Ops 전시장] 부스 #$slotIndex 제거 완료." else "[Ops 전시장] 부스 #$slotIndex 를 찾을 수 없습니다."
                sendAsyncFeedback(server, source, player, msg, if (removed) ChatFormatting.YELLOW else ChatFormatting.RED)
            } catch (ce: CancellationException) {
                throw ce
            } catch (ex: Exception) {
                logger.error("Failed to remove showroom slot #{}", slotIndex, ex)
                sendAsyncFeedback(server, source, player, "[Ops 전시장] 부스 제거 실패: ${ex.message}", ChatFormatting.RED)
            }
        }
        return 1
    }

    private fun listShowroomSlotsCmd(source: CommandSourceStack): Int {
        val handle = DatabaseManager.handleOrNull() ?: return 0
        val player = source.player
        val server = source.server
        SuitCoreRuntime.ioScope.launch {
            try {
                val slots = MothershipShowroomService(handle).listAllSlots()
                val msg = buildString {
                    append("[Ops 전시장] 부스 목록 (${slots.size}개)")
                    for (s in slots) {
                        append("\n - #${s.slotIndex} [${s.zoneKind}] enabled=${s.enabled} @ ${s.dimensionId} (${s.posX.toInt()}, ${s.posY.toInt()}, ${s.posZ.toInt()})")
                    }
                }
                sendAsyncFeedback(server, source, player, msg, ChatFormatting.AQUA)
            } catch (ce: CancellationException) {
                throw ce
            } catch (ex: Exception) {
                logger.error("Failed to list showroom slots", ex)
            }
        }
        return 1
    }

    private fun addShowroomCuratedCmd(
        source: CommandSourceStack,
        title: String,
        loadoutCode: String,
        note: String
    ): Int {
        val handle = DatabaseManager.handleOrNull() ?: return 0
        val actorUuid = SuitCommandAuthz.actorUuidOrNull(source)
        val player = source.player
        val server = source.server
        SuitCoreRuntime.ioScope.launch {
            try {
                val saved = MothershipShowroomService(handle).addCurated(
                    title = title,
                    curatorNote = note,
                    suitLoadoutCode = loadoutCode,
                    cosmeticHintJson = "{}",
                    displayOrder = 100,
                    actorUuid = actorUuid
                )
                MothershipSuitShowroomRuntime.requestSync(server)
                sendAsyncFeedback(
                    server, source, player,
                    "[Ops 전시장] 큐레이션 슈트 #${saved.curatedId} '${saved.title}' 등록 완료.",
                    ChatFormatting.GREEN
                )
            } catch (ce: CancellationException) {
                throw ce
            } catch (ex: Exception) {
                logger.error("Failed to add showroom curated entry", ex)
                sendAsyncFeedback(server, source, player, "[Ops 전시장] 큐레이션 등록 실패: ${ex.message}", ChatFormatting.RED)
            }
        }
        return 1
    }

    private fun removeShowroomCuratedCmd(source: CommandSourceStack, curatedId: Long): Int {
        val handle = DatabaseManager.handleOrNull() ?: return 0
        val player = source.player
        val server = source.server
        SuitCoreRuntime.ioScope.launch {
            try {
                val removed = MothershipShowroomService(handle).deactivateCurated(curatedId)
                if (removed) MothershipSuitShowroomRuntime.requestSync(server)
                val msg = if (removed) "[Ops 전시장] 큐레이션 #$curatedId 비활성화 완료." else "[Ops 전시장] 활성 큐레이션 #$curatedId 가 없습니다."
                sendAsyncFeedback(server, source, player, msg, if (removed) ChatFormatting.YELLOW else ChatFormatting.RED)
            } catch (ce: CancellationException) {
                throw ce
            } catch (ex: Exception) {
                logger.error("Failed to remove showroom curated #{}", curatedId, ex)
                sendAsyncFeedback(server, source, player, "[Ops 전시장] 큐레이션 제거 실패: ${ex.message}", ChatFormatting.RED)
            }
        }
        return 1
    }
}
