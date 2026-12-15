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
import net.minecraft.core.registries.Registries
import net.minecraft.network.chat.ClickEvent
import net.minecraft.network.chat.Component
import net.minecraft.resources.Identifier
import net.minecraft.resources.ResourceKey
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.inventory.MenuType
import net.minecraft.world.item.Items
import net.minecraft.world.level.levelgen.Heightmap
import org.slf4j.LoggerFactory
import prd.minecraft.suit.config.DynamicParameterRegistry
import prd.minecraft.suit.config.GovernanceMode
import prd.minecraft.suit.config.MothershipGovernanceRegistry
import prd.minecraft.suit.config.MothershipGovernanceService
import prd.minecraft.suit.config.ParameterAccessTier
import prd.minecraft.suit.core.SuitCoreRuntime
import prd.minecraft.suit.core.authz.AuthzSubject
import prd.minecraft.suit.core.authz.SuitAuthzEngine
import prd.minecraft.suit.core.combat.CombatTagTracker
import prd.minecraft.suit.core.command.CommandCooldownThrottle
import prd.minecraft.suit.core.command.HelpTopic
import prd.minecraft.suit.core.command.MenuEntry
import prd.minecraft.suit.core.command.OpsConfirmRegistry
import prd.minecraft.suit.core.command.SuitCommandAuthz
import prd.minecraft.suit.core.command.SuitCommandRegistry
import prd.minecraft.suit.core.gui.SuitGuiApi
import prd.minecraft.suit.core.gui.SuitGuiLayout
import prd.minecraft.suit.core.gui.SuitUiSounds
import prd.minecraft.suit.core.module.SuitModuleContext
import prd.minecraft.suit.core.persistence.PlanetarySecurityPolicyPort
import prd.minecraft.suit.database.DatabaseManager
import prd.minecraft.suit.thread.ServerSessionGuard
import java.time.Duration
import java.time.Instant
import java.util.UUID
import kotlin.math.roundToInt

/**
 * `/hub` (`/warp`) shared Mothership Hub command & Council governance CLI (`ADR-023`, `ADR-024`, `ADR-028`, `INV-MSH-001 ~ 002`).
 */
object MothershipCommand {
    private val logger = LoggerFactory.getLogger(MothershipCommand::class.java)
    private val mapper = ObjectMapper()
    internal val cooldown = CommandCooldownThrottle(cooldownMs = 1_000L)

    private fun tryAcquirePlayerCooldown(source: CommandSourceStack): Boolean {
        val player = source.player ?: return true
        val wait = cooldown.tryAcquire(player.uuid)
        if (wait > 0L) {
            source.sendFailure(Component.literal("[모선 허브] 잠시 후 다시 시도하세요."))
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
                val cfg = DynamicParameterRegistry.snapshot().mothershipSafezone
                src.sendSuccess(
                    { Component.literal("[모선 허브] 안전구역: ${cfg.dimensionId} (${cfg.centerX}, ${cfg.centerZ}) 반경 ${cfg.radius}m").withStyle(ChatFormatting.AQUA) },
                    false
                )
            }
            1
        }
        SuitCommandRegistry.registerHubBranch {
            Commands.literal("help").executes { ctx ->
                SuitCommandRegistry.showHelpTopic(ctx.source, "hub")
                1
            }
        }
        SuitCommandRegistry.registerHubBranch {
            Commands.literal("council")
                .executes { ctx -> listProposalsCmd(ctx.source, null) }
                .then(
                    Commands.literal("list")
                        .executes { ctx -> listProposalsCmd(ctx.source, null) }
                        .then(
                            Commands.argument("status", StringArgumentType.word())
                                .suggests { _, builder ->
                                    SuitCommandAuthz.suggestMatches(builder, CouncilProposalStatus.entries.map { it.name.lowercase() })
                                }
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
                            Commands.literal("general")
                                .then(
                                    Commands.argument("hours", IntegerArgumentType.integer(1, 168))
                                        .then(
                                            Commands.argument("title", StringArgumentType.greedyString())
                                                .executes { ctx ->
                                                    val hours = IntegerArgumentType.getInteger(ctx, "hours")
                                                    val title = StringArgumentType.getString(ctx, "title")
                                                    proposeCmd(ctx.source, CouncilProposalType.GENERAL, "{}", hours, title)
                                                }
                                        )
                                )
                        )
                        .then(
                            Commands.literal("treasury")
                                .then(
                                    Commands.argument("hours", IntegerArgumentType.integer(1, 168))
                                        .then(
                                            Commands.argument("title", StringArgumentType.greedyString())
                                                .executes { ctx ->
                                                    val hours = IntegerArgumentType.getInteger(ctx, "hours")
                                                    val title = StringArgumentType.getString(ctx, "title")
                                                    proposeCmd(ctx.source, CouncilProposalType.TREASURY_EVENT, "{}", hours, title)
                                                }
                                        )
                                )
                        )
                        .then(
                            Commands.literal("policy")
                                .then(
                                    Commands.argument("paramKey", StringArgumentType.string())
                                        .suggests { _, builder ->
                                            val keys = DynamicParameterRegistry.listCachedParameters()
                                                .filter {
                                                    it.accessTier == ParameterAccessTier.COUNCIL &&
                                                        MothershipGovernanceRegistry.serviceForParameterKey(it.paramKey) != null
                                                }
                                                .map { it.paramKey }
                                            SuitCommandAuthz.suggestMatches(builder, keys)
                                        }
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
                                                                    val payload = mapper.writeValueAsString(mapOf("parameters" to mapOf(key to value)))
                                                                    proposeCmd(ctx.source, CouncilProposalType.AMEND_SECURITY_LAW, payload, hours, title)
                                                                }
                                                        )
                                                )
                                        )
                                )
                        )
                        .then(
                            Commands.literal("appoint")
                                .then(
                                    Commands.argument("target", StringArgumentType.word())
                                        .then(
                                            Commands.argument("role", StringArgumentType.word())
                                                .suggests { _, builder ->
                                                    SuitCommandAuthz.suggestMatches(builder, listOf("council_member", "judiciary", "key_figure"))
                                                }
                                                .then(
                                                    Commands.argument("days", IntegerArgumentType.integer(1, 365))
                                                        .then(
                                                            Commands.argument("hours", IntegerArgumentType.integer(1, 168))
                                                                .then(
                                                                    Commands.argument("title", StringArgumentType.greedyString())
                                                                        .executes { ctx ->
                                                                            val rawTarget = StringArgumentType.getString(ctx, "target")
                                                                            val resolved = SuitCommandAuthz.resolvePlayerUuid(ctx.source, rawTarget)
                                                                            if (resolved == null) {
                                                                                ctx.source.sendFailure(Component.literal("[Hub 의회] 대상 플레이어를 찾을 수 없습니다: $rawTarget"))
                                                                                return@executes 0
                                                                            }
                                                                            val role = StringArgumentType.getString(ctx, "role")
                                                                            val days = IntegerArgumentType.getInteger(ctx, "days")
                                                                            val hours = IntegerArgumentType.getInteger(ctx, "hours")
                                                                            val title = StringArgumentType.getString(ctx, "title")
                                                                            proposeCmd(
                                                                                ctx.source,
                                                                                CouncilProposalType.APPOINT_ROLE,
                                                                                "{}",
                                                                                hours,
                                                                                title,
                                                                                targetUserUuid = resolved,
                                                                                targetRole = role,
                                                                                roleTtlSeconds = days.toLong() * 86_400L
                                                                            )
                                                                        }
                                                                )
                                                        )
                                                )
                                        )
                                )
                        )
                        .then(
                            Commands.literal("move")
                                .then(
                                    Commands.argument("planetKey", StringArgumentType.word())
                                        .then(
                                            Commands.argument("hours", IntegerArgumentType.integer(1, 168))
                                                .then(
                                                    Commands.argument("title", StringArgumentType.greedyString())
                                                        .executes { ctx ->
                                                            val planetKey = StringArgumentType.getString(ctx, "planetKey").trim().lowercase()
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
                                                                                    Component.literal("[Hub 의회] 배상금(coins)과 보호관찰(probationHours)이 모두 0일 수 없습니다.")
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
                                        .suggests { _, builder -> SuitCommandAuthz.suggestMatches(builder, listOf("yes", "no")) }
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
                        .requires { src -> SuitCommandAuthz.isCouncil(src) || SuitCommandAuthz.isAdmin(src) }
                        .then(
                            Commands.argument("proposalId", StringArgumentType.word())
                                .executes { ctx -> finalizeCmd(ctx.source, StringArgumentType.getString(ctx, "proposalId")) }
                        )
                )
                .then(
                    Commands.literal("execute")
                        .requires { src -> SuitCommandAuthz.isCouncil(src) || SuitCommandAuthz.isAdmin(src) }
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
                        { Component.literal("[Hub 조선소] 모선 조선소 건조 서비스가 가동 중입니다. 함선 목록은 /ship에서 확인하세요.").withStyle(ChatFormatting.GOLD) },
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
            Commands.literal("mothership")
                .requires { SuitCommandAuthz.isAdmin(it) }
                .executes { ctx -> mothershipStatusOpsCmd(ctx.source) }
                .then(Commands.literal("status").executes { ctx -> mothershipStatusOpsCmd(ctx.source) })
                .then(Commands.literal("treasury").executes { ctx -> mothershipTreasuryOpsCmd(ctx.source) })
                .then(
                    Commands.literal("bind-vessel")
                        .then(
                            Commands.argument("vesselUuid", StringArgumentType.word())
                                .then(
                                    Commands.argument("reason", StringArgumentType.greedyString())
                                        .executes { ctx ->
                                            val vid = StringArgumentType.getString(ctx, "vesselUuid")
                                            val reason = StringArgumentType.getString(ctx, "reason")
                                            OpsConfirmRegistry.promptConfirmation(
                                                source = ctx.source,
                                                summary = "모선 함선 바인딩: $vid",
                                                reason = reason,
                                                authorize = { SuitCommandAuthz.isAdmin(it) }
                                            ) { liveSrc ->
                                                bindVesselOpsCmd(liveSrc, vid)
                                            }
                                        }
                                )
                        )
                )
                .then(
                    Commands.literal("move")
                        .then(
                            Commands.argument("planetKey", StringArgumentType.word())
                                .then(
                                    Commands.argument("reason", StringArgumentType.greedyString())
                                        .executes { ctx ->
                                            val key = StringArgumentType.getString(ctx, "planetKey")
                                            val reason = StringArgumentType.getString(ctx, "reason")
                                            OpsConfirmRegistry.promptConfirmation(
                                                source = ctx.source,
                                                summary = "운영 직할 모선 이동: $key",
                                                reason = reason,
                                                authorize = { SuitCommandAuthz.isAdmin(it) }
                                            ) { liveSrc ->
                                                operatorMoveOpsCmd(liveSrc, key, reason.trim())
                                            }
                                        }
                                )
                        )
                )
        }
        SuitCommandRegistry.registerOpsBranch {
            Commands.literal("showroom")
                .requires {
                    SuitCommandAuthz.isAdmin(it) ||
                        (SuitCommandAuthz.isCouncil(it) &&
                            MothershipGovernanceRegistry.effectiveMode(MothershipGovernanceService.SHOWROOM) == GovernanceMode.COUNCIL)
                }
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
        SuitCommandRegistry.registerHubBranch {
            Commands.literal("supply")
                .executes { ctx ->
                    MothershipStarterSupplyGui.open(ctx.source.playerOrException)
                    1
                }
        }
        SuitCommandRegistry.registerMenuEntry(
            MenuEntry(
                id = "hub",
                label = "모선 허브 (/hub)",
                description = "안전구역 이동 · 의회 · 조선소 · 전시장",
                icon = { Items.BEACON },
                order = 14,
                onClick = { p -> openHubGui(p, context) }
            )
        )
        SuitCommandRegistry.registerMenuEntry(
            MenuEntry(
                id = "starter_supply",
                label = "초기 보급소 (/hub supply)",
                description = "초반 슈트 파츠 · 탄약 · 조립대 보급",
                icon = { Items.CHEST },
                order = 16,
                visible = { MothershipStarterSupplyGui.isEnabled() },
                onClick = { p -> MothershipStarterSupplyGui.open(p) }
            )
        )
        SuitCommandRegistry.registerHelpTopic(
            HelpTopic(
                topic = "hub",
                title = "모선 허브 (/hub, /warp)",
                summary = "모선 안전구역 빠른 귀환, 의회 안건 발의·투표·집행, 조선소·전시장·보급 서비스를 엽니다.",
                examples = listOf(
                    "/hub" to "모선 허브 통합 창 열기 (별칭: /warp)",
                    "/hub help" to "모선 허브 도움말 보기",
                    "/hub supply" to "초기 모험가 보급품 받기",
                    "/hub council list [open|awaiting_ops_review|enacted]" to "모선 의회 안건 목록 보기",
                    "/hub council propose move <행성> <시간> <제목>" to "모선 이동 안건 발의",
                    "/hub council propose security <행성> <등급> <시간> <제목>" to "행성 보안 등급 조정 안건 발의",
                    "/hub council vote <안건ID> <yes|no>" to "1인 1표 안건 투표",
                    "/hub council finalize <안건ID>" to "마감 안건 집계 및 집행"
                )
            )
        )
    }

    private fun proposalStatusLabel(status: CouncilProposalStatus): String = when (status) {
        CouncilProposalStatus.OPEN -> "투표 진행 중"
        CouncilProposalStatus.PASSED -> "가결됨"
        CouncilProposalStatus.AWAITING_OPS_REVIEW -> "운영자 검토 대기"
        CouncilProposalStatus.ENACTED -> "집행 완료"
        CouncilProposalStatus.REJECTED -> "부결됨"
        CouncilProposalStatus.EXPIRED -> "기간 만료"
        CouncilProposalStatus.VETOED -> "거부됨"
    }

    private fun proposalTypeLabel(type: CouncilProposalType): String = when (type) {
        CouncilProposalType.GENERAL -> "일반"
        CouncilProposalType.APPOINT_ROLE -> "직책 임명"
        CouncilProposalType.TREASURY_EVENT -> "국고 집행"
        CouncilProposalType.MOVE_MOTHERSHIP -> "모선 이동"
        CouncilProposalType.SET_PLANET_SECURITY -> "행성 보안 변경"
        CouncilProposalType.AMNESTY_DEAL -> "특별 사면"
        CouncilProposalType.AMEND_SECURITY_LAW -> "법률 개정"
    }

    private fun executionModeLabel(mode: CouncilExecutionMode): String = when (mode) {
        CouncilExecutionMode.DECLARATIVE -> "선언 안건"
        CouncilExecutionMode.AUTO_ENACT -> "가결 시 자동 집행"
        CouncilExecutionMode.OPS_MANUAL_REVIEW -> "운영자 승인 후 집행"
    }

    internal fun summarizeProposalPayload(record: CouncilProposalRecord): String {
        val node = runCatching { mapper.readTree(record.payloadJson) }.getOrNull()
        val obj = if (node != null && node.isObject) node else null
        if (record.proposalType == CouncilProposalType.APPOINT_ROLE) {
            val role = record.targetRole?.takeIf { it.isNotBlank() }
                ?: obj?.path("role")?.asText("")?.takeIf { it.isNotBlank() }
                ?: obj?.path("targetRole")?.asText("").orEmpty()
            val targetShort = record.targetUserUuid?.toString()?.take(8)
                ?: obj?.path("targetUserUuid")?.asText("")?.take(8).orEmpty()
            return buildString {
                append(if (role.isNotBlank()) "임명 직책: $role" else "의회 직책 임명")
                if (targetShort.isNotBlank()) append(" (대상 $targetShort)")
                record.roleTtlSeconds?.let { ttl ->
                    val days = ttl / 86_400L
                    append(if (days > 0L) " | 임기 ${days}일" else " | 임기 ${ttl}초")
                }
            }
        }
        if (record.proposalType == CouncilProposalType.GENERAL) {
            return "일반 선언 안건"
        }
        if (obj == null || obj.size() == 0) return "세부 내역 없음"
        return when (record.proposalType) {
            CouncilProposalType.MOVE_MOTHERSHIP -> {
                val planet = obj.path("planetKey").asText("").ifBlank { obj.path("destinationPlanetKey").asText("") }
                if (planet.isNotBlank()) "목적지 행성: $planet" else "모선 이동"
            }
            CouncilProposalType.SET_PLANET_SECURITY -> {
                val planet = obj.path("planetKey").asText("?")
                val rating = when {
                    obj.has("baseSecurityMilli") -> String.format("%.3f", obj.path("baseSecurityMilli").asInt() / 1000.0)
                    obj.has("securityMilli") -> String.format("%.3f", obj.path("securityMilli").asInt() / 1000.0)
                    else -> obj.path("rating").asText("?")
                }
                "대상 행성: $planet | 목표 보안 등급: $rating"
            }
            CouncilProposalType.TREASURY_EVENT -> {
                val amount = obj.path("amount").asLong(0L)
                val target = obj.path("recipientUuid").asText("").take(8)
                val desc = if (amount > 0L) "${String.format("%,d", amount)} 코인" else "국고 이벤트"
                if (target.isNotBlank()) "$desc (대상 ${target})" else desc
            }
            CouncilProposalType.AMNESTY_DEAL -> {
                val coins = obj.path("indemnityCoins").asLong(0L)
                val hours = obj.path("probationHours").asInt(0)
                "배상금 ${String.format("%,d", coins)} 코인 | 유예 ${hours}시간"
            }
            CouncilProposalType.AMEND_SECURITY_LAW -> {
                val params = obj.path("parameters")
                if (params.isObject && params.size() > 0) {
                    val items = mutableListOf<String>()
                    val fields = params.properties().iterator()
                    while (fields.hasNext() && items.size < 3) {
                        val (k, v) = fields.next()
                        items += "${k}=${v.asText()}"
                    }
                    "개정 항목: ${items.joinToString(", ")}"
                } else {
                    "보안 법률 개정안"
                }
            }
            CouncilProposalType.APPOINT_ROLE,
            CouncilProposalType.GENERAL -> "세부 내역 없음"
        }
    }

    private fun listProposalsCmd(source: CommandSourceStack, rawStatus: String?): Int {
        if (!tryAcquirePlayerCooldown(source)) return 0
        val handle = DatabaseManager.handleOrNull() ?: run {
            source.sendFailure(Component.literal("[모선 의회] 시스템이 아직 초기화되지 않았습니다."))
            return 0
        }
        val status = rawStatus?.trim()?.takeIf { it.isNotEmpty() }?.let { raw ->
            CouncilProposalStatus.entries.firstOrNull { it.name.equals(raw, ignoreCase = true) }
                ?: run {
                    source.sendFailure(Component.literal("[모선 의회] 알 수 없는 상태입니다: $raw"))
                    return 0
                }
        }
        val player = source.player
        val server = source.server
        SuitCoreRuntime.ioScope.launch {
            try {
                val list = MothershipService(handle).listProposals(status, limit = 15)
                if (player != null) {
                    ServerSessionGuard.runOnValidatedPlayer(server, player.uuid, player) { live ->
                        if (list.isEmpty()) {
                            live.sendSystemMessage(
                                Component.literal("[모선 의회] 현재 등록된 안건이 없습니다.").withStyle(ChatFormatting.GRAY)
                            )
                        } else {
                            live.sendSystemMessage(
                                Component.literal("=== 모선 의회 안건 목록 (${list.size}건) ===").withStyle(ChatFormatting.LIGHT_PURPLE)
                            )
                            for (p in list) {
                                val line = Component.literal(
                                    " - [${proposalStatusLabel(p.status)} · ${proposalTypeLabel(p.proposalType)}] ${p.title} (찬성 ${p.yesVotes} / 반대 ${p.noVotes}) "
                                ).withStyle(ChatFormatting.WHITE)
                                    .append(
                                        Component.literal("[상세]").withStyle { s ->
                                            s.withColor(ChatFormatting.AQUA)
                                                .withBold(true)
                                                .withClickEvent(ClickEvent.RunCommand("/hub council view ${p.proposalId}"))
                                        }
                                    )
                                if (p.status == CouncilProposalStatus.OPEN) {
                                    line.append(Component.literal(" "))
                                        .append(
                                            Component.literal("[찬성]").withStyle { s ->
                                                s.withColor(ChatFormatting.GREEN)
                                                    .withBold(true)
                                                    .withClickEvent(ClickEvent.RunCommand("/hub council vote ${p.proposalId} yes"))
                                            }
                                        )
                                        .append(Component.literal(" "))
                                        .append(
                                            Component.literal("[반대]").withStyle { s ->
                                                s.withColor(ChatFormatting.RED)
                                                    .withBold(true)
                                                    .withClickEvent(ClickEvent.RunCommand("/hub council vote ${p.proposalId} no"))
                                            }
                                        )
                                }
                                live.sendSystemMessage(line)
                            }
                        }
                    }
                } else {
                    val msg = buildString {
                        append("[모선 의회] 안건 목록 (${list.size}건)")
                        if (list.isEmpty()) append(" — 없음")
                        for (p in list) {
                            append("\n - ${p.proposalId} | [${proposalStatusLabel(p.status)}/${proposalTypeLabel(p.proposalType)}] ${p.title} (찬 ${p.yesVotes} / 반 ${p.noVotes})")
                        }
                    }
                    sendAsyncFeedback(server, source, null, msg, ChatFormatting.LIGHT_PURPLE)
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (ex: Exception) {
                logger.error("Failed to list council proposals", ex)
                sendAsyncFeedback(server, source, player, "[모선 의회] 안건 목록을 불러오는 중 오류가 발생했습니다.", ChatFormatting.RED)
            }
        }
        return 1
    }

    private fun viewProposalCmd(source: CommandSourceStack, rawId: String): Int {
        if (!tryAcquirePlayerCooldown(source)) return 0
        val id = runCatching { UUID.fromString(rawId) }.getOrNull() ?: run {
            source.sendFailure(Component.literal("[모선 의회] 올바른 안건 ID가 아닙니다: $rawId"))
            return 0
        }
        val handle = DatabaseManager.handleOrNull() ?: return 0
        val player = source.player
        val server = source.server
        SuitCoreRuntime.ioScope.launch {
            try {
                val p = MothershipService(handle).findProposal(id)
                if (p == null) {
                    sendAsyncFeedback(server, source, player, "[모선 의회] 해당 안건을 찾을 수 없습니다.", ChatFormatting.RED)
                    return@launch
                }
                val summary = summarizeProposalPayload(p)
                if (player != null) {
                    ServerSessionGuard.runOnValidatedPlayer(server, player.uuid, player) { live ->
                        live.sendSystemMessage(Component.literal("=== [모선 의회] ${p.title} ===").withStyle(ChatFormatting.AQUA))
                        live.sendSystemMessage(
                            Component.literal(
                                " - 유형: ${proposalTypeLabel(p.proposalType)} (${executionModeLabel(p.executionMode)}) | 상태: ${proposalStatusLabel(p.status)}"
                            ).withStyle(ChatFormatting.WHITE)
                        )
                        live.sendSystemMessage(
                            Component.literal(
                                " - 득표: 찬성 ${p.yesVotes} / 반대 ${p.noVotes} (최소 정족수 ${p.quorumVotes}표)"
                            ).withStyle(ChatFormatting.YELLOW)
                        )
                        live.sendSystemMessage(Component.literal(" - 내용: $summary").withStyle(ChatFormatting.GRAY))
                        live.sendSystemMessage(
                            Component.literal(" - 처리 결과: ${p.executionResult.ifBlank { "대기 중" }}").withStyle(ChatFormatting.GRAY)
                        )
                        if (p.status == CouncilProposalStatus.OPEN) {
                            val actions = Component.literal(" - 투표하기: ").withStyle(ChatFormatting.WHITE)
                                .append(
                                    Component.literal("[찬성]").withStyle { s ->
                                        s.withColor(ChatFormatting.GREEN)
                                            .withBold(true)
                                            .withClickEvent(ClickEvent.RunCommand("/hub council vote ${p.proposalId} yes"))
                                    }
                                )
                                .append(Component.literal(" "))
                                .append(
                                    Component.literal("[반대]").withStyle { s ->
                                        s.withColor(ChatFormatting.RED)
                                            .withBold(true)
                                            .withClickEvent(ClickEvent.RunCommand("/hub council vote ${p.proposalId} no"))
                                    }
                                )
                            live.sendSystemMessage(actions)
                        }
                    }
                } else {
                    val msg = "[모선 의회] ${p.title}\n" +
                        " - ID: ${p.proposalId} | 유형: ${proposalTypeLabel(p.proposalType)} (${executionModeLabel(p.executionMode)}) | 상태: ${proposalStatusLabel(p.status)}\n" +
                        " - 득표: 찬성 ${p.yesVotes} / 반대 ${p.noVotes} (정족수 ${p.quorumVotes})\n" +
                        " - 내용: $summary\n" +
                        " - 결과: ${p.executionResult.ifBlank { "대기 중" }}"
                    sendAsyncFeedback(server, source, null, msg, ChatFormatting.AQUA)
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (ex: Exception) {
                logger.error("Failed to view council proposal {}", id, ex)
                sendAsyncFeedback(server, source, player, "[모선 의회] 안건 조회 중 오류가 발생했습니다.", ChatFormatting.RED)
            }
        }
        return 1
    }

    internal fun requiresOrbitalSecurityEnabled(type: CouncilProposalType): Boolean =
        type == CouncilProposalType.SET_PLANET_SECURITY ||
            type == CouncilProposalType.AMNESTY_DEAL ||
            type == CouncilProposalType.AMEND_SECURITY_LAW

    private fun touchesOrbitalSecurityPayload(type: CouncilProposalType, payloadJson: String): Boolean {
        if (type == CouncilProposalType.SET_PLANET_SECURITY || type == CouncilProposalType.AMNESTY_DEAL) {
            return true
        }
        if (type != CouncilProposalType.AMEND_SECURITY_LAW) return false
        val node = runCatching { mapper.readTree(payloadJson) }.getOrNull() ?: return false
        val tiers = node.path("indemnityTiers")
        if (tiers.isArray && tiers.size() > 0) return true
        val params = node.path("parameters")
        if (params.isObject) {
            val fields = params.properties().iterator()
            while (fields.hasNext()) {
                val (k, _) = fields.next()
                if (k.startsWith("planets.law.")) return true
            }
        }
        return false
    }

    private fun proposeCmd(
        source: CommandSourceStack,
        type: CouncilProposalType,
        payloadJson: String,
        hours: Int,
        title: String,
        targetUserUuid: UUID? = null,
        targetRole: String? = null,
        roleTtlSeconds: Long? = null
    ): Int {
        if (!tryAcquirePlayerCooldown(source)) return 0
        val actorUuid = SuitCommandAuthz.actorUuidOrNull(source) ?: run {
            source.sendFailure(Component.literal("[Hub 의회] 인증된 발의자만 안건을 등록할 수 있습니다."))
            return 0
        }
        val isOperatorActor = SuitCommandAuthz.isAdmin(source)
        if (!isOperatorActor && SuitAuthzEngine.check(AuthzSubject.user(actorUuid), "mothership", "main", "exiled")) {
            source.sendFailure(Component.literal("[Hub 의회] 추방 상태에서는 안건을 발의할 수 없습니다."))
            return 0
        }
        if (touchesOrbitalSecurityPayload(type, payloadJson) &&
            !isOperatorActor &&
            !DynamicParameterRegistry.snapshot().booleanOr("planets.orbital_security_enabled", false)
        ) {
            source.sendFailure(Component.literal("[Hub 의회] 궤도 보안 체계가 비활성(CBT/시즌1) 상태에서는 보안/사면/법률 안건을 발의할 수 없습니다."))
            return 0
        }
        val handle = DatabaseManager.handleOrNull() ?: return 0
        val player = source.player
        val server = source.server
        val closesAt = Instant.now().plus(Duration.ofHours(hours.toLong()))
        val paramSnap = DynamicParameterRegistry.snapshot()
        val quorumVotes = if (isOperatorActor) {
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
                    payloadJson = payloadJson,
                    targetUserUuid = targetUserUuid,
                    targetRole = targetRole,
                    roleTtlSeconds = roleTtlSeconds,
                    isOperatorActor = isOperatorActor
                )
                val msg = if (res.success && res.data != null) {
                    val p = res.data
                    val suffix = when (p.executionMode) {
                        CouncilExecutionMode.OPS_MANUAL_REVIEW -> " (가결 시 운영자 검토 큐로 전달)"
                        CouncilExecutionMode.AUTO_ENACT -> " (가결 시 자동 집행)"
                        CouncilExecutionMode.DECLARATIVE -> " (선언 안건)"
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

    private fun mothershipStatusOpsCmd(source: CommandSourceStack): Int {
        val handle = DatabaseManager.handleOrNull() ?: return 0
        val player = source.player
        val server = source.server
        val master = MothershipGovernanceRegistry.masterMode()
        SuitCoreRuntime.ioScope.launch {
            try {
                val state = MothershipService(handle).getMothershipState()
                val bal = MothershipTreasuryService(handle).balance()
                val msg = "[Ops 모선] 정박=${state.orbitedPlanetKey ?: "미배치"} (${state.orbitedDimensionId ?: "-"}) | " +
                    "함선=${state.mothershipVesselUuid ?: "미바인딩"} | 국고=${String.format("%,d", bal)} 코인 | 마스터=${master.name}"
                sendAsyncFeedback(server, source, player, msg, ChatFormatting.AQUA)
            } catch (ce: CancellationException) {
                throw ce
            } catch (ex: Exception) {
                logger.error("Failed to read mothership status", ex)
                sendAsyncFeedback(server, source, player, "[Ops 모선] 조회 오류: ${ex.message}", ChatFormatting.RED)
            }
        }
        return 1
    }

    private fun mothershipTreasuryOpsCmd(source: CommandSourceStack): Int {
        val handle = DatabaseManager.handleOrNull() ?: return 0
        val player = source.player
        val server = source.server
        SuitCoreRuntime.ioScope.launch {
            try {
                val svc = MothershipTreasuryService(handle)
                val bal = svc.balance()
                val recent = svc.listRecentLedger(10)
                val msg = buildString {
                    append("[Ops 국고] 모선 공공 국고 잔고: ${String.format("%,d", bal)} 코인")
                    if (recent.isEmpty()) {
                        append("\n - 최근 원장 이력 없음")
                    } else {
                        for (entry in recent) {
                            val sign = if (entry.delta >= 0L) "+" else ""
                            append("\n - #${entry.id} [${entry.sourceTag}] $sign${String.format("%,d", entry.delta)} (잔고 ${String.format("%,d", entry.balanceAfter)}) | ${entry.reason}")
                        }
                    }
                }
                sendAsyncFeedback(server, source, player, msg, ChatFormatting.GOLD)
            } catch (ce: CancellationException) {
                throw ce
            } catch (ex: Exception) {
                logger.error("Failed to query mothership treasury", ex)
                sendAsyncFeedback(server, source, player, "[Ops 국고] 조회 오류: ${ex.message}", ChatFormatting.RED)
            }
        }
        return 1
    }

    private fun bindVesselOpsCmd(source: CommandSourceStack, rawVesselUuid: String): Int {
        val vid = runCatching { UUID.fromString(rawVesselUuid.trim()) }.getOrNull() ?: run {
            source.sendFailure(Component.literal("[Ops 모선] 올바른 함선 UUID가 아닙니다: $rawVesselUuid"))
            return 0
        }
        val handle = DatabaseManager.handleOrNull() ?: return 0
        val player = source.player
        val server = source.server
        SuitCoreRuntime.ioScope.launch {
            try {
                val res = MothershipService(handle).bindMothershipVessel(vid)
                val msg = if (res.success && res.data != null) {
                    "[Ops 모선] 모선 함선 바인딩 완료: ${res.data.mothershipVesselUuid}"
                } else {
                    "[Ops 모선] 바인딩 실패: ${res.message}"
                }
                sendAsyncFeedback(server, source, player, msg, if (res.success) ChatFormatting.GREEN else ChatFormatting.RED)
            } catch (ce: CancellationException) {
                throw ce
            } catch (ex: Exception) {
                logger.error("Failed to bind mothership vessel {}", vid, ex)
                sendAsyncFeedback(server, source, player, "[Ops 모선] 바인딩 오류: ${ex.message}", ChatFormatting.RED)
            }
        }
        return 1
    }

    private fun operatorMoveOpsCmd(source: CommandSourceStack, planetKey: String, reason: String): Int {
        val actorUuid = SuitCommandAuthz.actorUuidOrNull(source) ?: return 0
        val handle = DatabaseManager.handleOrNull() ?: return 0
        val player = source.player
        val server = source.server
        SuitCoreRuntime.ioScope.launch {
            try {
                val res = MothershipService(handle).operatorMoveMothership(actorUuid, planetKey, reason)
                val msg = if (res.success) "[Ops 모선] ${res.message}" else "[Ops 모선] 이동 실패: ${res.message}"
                sendAsyncFeedback(server, source, player, msg, if (res.success) ChatFormatting.GREEN else ChatFormatting.RED)
            } catch (ce: CancellationException) {
                throw ce
            } catch (ex: Exception) {
                logger.error("Failed to execute operator mothership move to {}", planetKey, ex)
                sendAsyncFeedback(server, source, player, "[Ops 모선] 이동 오류: ${ex.message}", ChatFormatting.RED)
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

    private fun ensureCouncilActorAuthorized(source: CommandSourceStack): UUID? {
        if (!SuitCommandAuthz.isCouncil(source) && !SuitCommandAuthz.isAdmin(source)) {
            source.sendFailure(Component.literal("[Hub 의회] 의회 의원 또는 운영진만 안건을 집계·집행할 수 있습니다."))
            return null
        }
        val actorUuid = SuitCommandAuthz.actorUuidOrNull(source) ?: run {
            source.sendFailure(Component.literal("[Hub 의회] 인증된 실행자만 안건을 집계·집행할 수 있습니다."))
            return null
        }
        if (source.player != null && !SuitCommandAuthz.isAdmin(source)) {
            val subj = AuthzSubject.user(actorUuid)
            if (SuitAuthzEngine.check(subj, "server", "global", "banned") ||
                SuitAuthzEngine.check(subj, "mothership", "main", "exiled")
            ) {
                source.sendFailure(Component.literal("[Hub 의회] 제재(banned/exiled) 상태에서는 안건을 집계·집행할 수 없습니다."))
                return null
            }
        }
        return actorUuid
    }

    private fun finalizeCmd(source: CommandSourceStack, rawId: String): Int {
        if (!tryAcquirePlayerCooldown(source)) return 0
        val actorUuid = ensureCouncilActorAuthorized(source) ?: return 0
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
        val actorUuid = ensureCouncilActorAuthorized(source) ?: return 0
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

    private fun governanceServiceForMount(kind: MothershipHubServiceKind): MothershipGovernanceService? = when (kind) {
        MothershipHubServiceKind.BAZAAR -> MothershipGovernanceService.BAZAAR
        MothershipHubServiceKind.COUNCIL -> MothershipGovernanceService.COUNCIL_APPOINTMENTS
        MothershipHubServiceKind.SHOWROOM -> MothershipGovernanceService.SHOWROOM
        MothershipHubServiceKind.SECURITY_OFFICE -> MothershipGovernanceService.NAVIGATION_SECURITY
        MothershipHubServiceKind.BANK,
        MothershipHubServiceKind.SHIPYARD,
        MothershipHubServiceKind.CARGO_HUB,
        MothershipHubServiceKind.RESEARCH_LAB,
        MothershipHubServiceKind.QUEST_BOARD -> null
    }

    private fun mountIcon(kind: MothershipHubServiceKind) = when (kind) {
        MothershipHubServiceKind.BANK -> Items.GOLD_INGOT
        MothershipHubServiceKind.BAZAAR -> Items.EMERALD
        MothershipHubServiceKind.COUNCIL -> Items.LECTERN
        MothershipHubServiceKind.SHIPYARD -> Items.ANVIL
        MothershipHubServiceKind.CARGO_HUB -> Items.CHEST
        MothershipHubServiceKind.RESEARCH_LAB -> Items.BREWING_STAND
        MothershipHubServiceKind.QUEST_BOARD -> Items.WRITABLE_BOOK
        MothershipHubServiceKind.SECURITY_OFFICE -> Items.SHIELD
        MothershipHubServiceKind.SHOWROOM -> Items.NETHERITE_CHESTPLATE
    }

    private fun openHubGui(player: ServerPlayer, context: SuitModuleContext) {
        SuitGuiApi.prepareGuiOpen(player, "suit_mothership_hub")
        val snap = DynamicParameterRegistry.snapshot()
        val cfg = snap.mothershipSafezone
        val secActive = SuitCoreRuntime.capabilities
            .getOrNull(PlanetarySecurityPolicyPort::class.java)
            ?.isOrbitalSecurityActive() == true
        val mounts = context.capabilities.getAll(MothershipHubService::class.java)
            .flatMap { it.mountedServices().values }
            .filter { it.serviceKind != MothershipHubServiceKind.SECURITY_OFFICE || secActive }
            .distinctBy { it.serviceKind }
        val mountCmdSet = mounts.map { it.commandHint.removePrefix("/").trim().lowercase() }.toSet()
        val extraMenus = SuitCommandRegistry.snapshotMenuEntries(player)
            .filter { entry ->
                if (entry.id == "hub") return@filter false
                val hinted = Regex("\\(/([^)]+)\\)").find(entry.label)?.groupValues?.getOrNull(1)?.lowercase()
                hinted == null || mountCmdSet.none { cmd -> cmd == hinted || cmd.startsWith("$hinted ") }
            }

        val gui = object : SimpleGui(MenuType.GENERIC_9x6, player, false) {
            init {
                setLockPlayerInventory(true)
                title = Component.literal("모선 허브 (/hub)")
                val tpBuilder = GuiElementBuilder(Items.BEACON)
                    .setName(Component.literal("모선 안전구역 빠른 귀환").withStyle(ChatFormatting.AQUA))
                    .addLoreLine(Component.literal("중심: (${cfg.centerX.toInt()}, ${cfg.centerZ.toInt()}) · 보호 반경 ${cfg.radius.toInt()}m").withStyle(ChatFormatting.GRAY))
                if (cfg.enabled) {
                    tpBuilder
                        .addLoreLine(Component.literal("클릭 시 모선 안전구역으로 이동합니다.").withStyle(ChatFormatting.YELLOW))
                        .setCallback(Runnable {
                            SuitUiSounds.playClick(player)
                            close()
                            if (SuitCoreRuntime.isShuttingDown || !ServerSessionGuard.isLivePlayer(player)) {
                                return@Runnable
                            }
                            val subj = AuthzSubject.user(player.uuid)
                            if (SuitAuthzEngine.check(subj, "server", "global", "banned") ||
                                SuitAuthzEngine.check(subj, "mothership", "main", "exiled")
                            ) {
                                SuitUiSounds.playError(player)
                                player.sendSystemMessage(
                                    Component.literal("[모선 허브] 제재(banned/exiled) 상태에서는 모선 안전구역으로 즉시 귀환할 수 없습니다.")
                                        .withStyle(ChatFormatting.RED)
                                )
                                return@Runnable
                            }
                            if (CombatTagTracker.isPvpCombatTagged(player.uuid)) {
                                SuitUiSounds.playError(player)
                                player.sendSystemMessage(
                                    Component.literal("[모선 허브] 전투 중에는 모선 안전구역으로 즉시 귀환할 수 없습니다.")
                                        .withStyle(ChatFormatting.RED)
                                )
                                return@Runnable
                            }
                            val dimId = Identifier.tryParse(cfg.dimensionId)
                            val targetLevel = dimId?.let { id ->
                                player.level().server.getLevel(ResourceKey.create(Registries.DIMENSION, id))
                            }
                            if (targetLevel == null) {
                                SuitUiSounds.playError(player)
                                player.sendSystemMessage(
                                    Component.literal("[모선 허브] 안전구역 차원을 찾을 수 없습니다.")
                                        .withStyle(ChatFormatting.RED)
                                )
                                return@Runnable
                            }
                            val cx = cfg.centerX.toInt()
                            val cz = cfg.centerZ.toInt()
                            targetLevel.getChunk(cx shr 4, cz shr 4)
                            val safeY = targetLevel.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, cx, cz)
                                .toDouble()
                                .coerceAtLeast((targetLevel.minY + 2).toDouble())
                            if (player.isPassenger) player.stopRiding()
                            player.teleportTo(targetLevel, cx + 0.5, safeY, cz + 0.5, emptySet(), player.yRot, player.xRot, false)
                            SuitUiSounds.playSuccess(player)
                            player.sendSystemMessage(
                                Component.literal("[모선 허브] 모선 안전구역으로 귀환했습니다.").withStyle(ChatFormatting.GREEN)
                            )
                        })
                } else {
                    tpBuilder.addLoreLine(Component.literal("현재 안전구역 귀환이 비활성화되어 있습니다.").withStyle(ChatFormatting.DARK_GRAY))
                }
                setSlot(4, tpBuilder.build())

                val mountSlots = listOf(10, 11, 12, 13, 14, 15, 16, 19, 20, 21, 22, 23, 24, 25)
                for ((idx, m) in mounts.take(mountSlots.size).withIndex()) {
                    val govSvc = governanceServiceForMount(m.serviceKind)
                    val item = GuiElementBuilder(mountIcon(m.serviceKind))
                        .setName(Component.literal(m.displayName).withStyle(ChatFormatting.GOLD))
                        .addLoreLine(Component.literal("명령: ${m.commandHint}").withStyle(ChatFormatting.YELLOW))
                    if (govSvc != null) {
                        val effMode = MothershipGovernanceRegistry.effectiveMode(govSvc, snap)
                        item.addLoreLine(Component.literal("운용 체계: ${effMode.koreanLabel}").withStyle(ChatFormatting.AQUA))
                    }
                    item.setCallback(Runnable {
                        SuitUiSounds.playClick(player)
                        close()
                        val cmd = m.commandHint.removePrefix("/").trim()
                        if (cmd.isNotEmpty()) {
                            SuitCoreRuntime.logger.debug("Hub GUI invoking /{} for {}", cmd, player.uuid)
                            player.level().server.commands.performPrefixedCommand(player.createCommandSourceStack(), cmd)
                        }
                    })
                    setSlot(mountSlots[idx], item.build())
                }

                val extraSlots = listOf(28, 29, 30, 31, 32, 33, 34, 37, 38, 39, 40, 41, 42, 43)
                for ((idx, entry) in extraMenus.take(extraSlots.size).withIndex()) {
                    setSlot(
                        extraSlots[idx],
                        GuiElementBuilder(entry.icon())
                            .setName(Component.literal(entry.label).withStyle(ChatFormatting.GREEN))
                            .addLoreLine(Component.literal(entry.description).withStyle(ChatFormatting.GRAY))
                            .setCallback(Runnable {
                                SuitUiSounds.playClick(player)
                                close()
                                entry.onClick(player)
                            })
                            .build()
                    )
                }

                SuitGuiLayout.renderBottomBar(
                    gui = this,
                    onClose = {
                        SuitUiSounds.playClick(player)
                        close()
                    }
                )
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
