package prd.minecraft.suit.ops

import com.mojang.brigadier.CommandDispatcher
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
import prd.minecraft.suit.core.SuitCoreRuntime
import prd.minecraft.suit.core.command.MenuEntry
import prd.minecraft.suit.core.command.OpsConfirmRegistry
import prd.minecraft.suit.core.command.SuitCommandAuthz
import prd.minecraft.suit.core.command.SuitCommandRegistry
import prd.minecraft.suit.core.gui.SuitGuiApi
import prd.minecraft.suit.core.module.getCapabilities
import prd.minecraft.suit.core.persistence.StaleDeliveryAuditor
import prd.minecraft.suit.core.persistence.StaleDeliveryMonitor
import prd.minecraft.suit.core.persistence.StaleResolutionAction
import prd.minecraft.suit.database.DatabaseManager
import prd.minecraft.suit.database.UserRepository
import prd.minecraft.suit.thread.ServerSessionGuard
import java.time.Duration
import java.util.UUID

/**
 * `/ops` live operations command tree (`REQ-OPS-001 ~ 004`, `ADR-023`).
 */
object OpsCommand {

    fun register(@Suppress("UNUSED_PARAMETER") dispatcher: CommandDispatcher<CommandSourceStack>) {
        SuitCommandRegistry.setOpsRootExecutor { source ->
            val player = source.player
            if (player != null) {
                openOpsDashboard(player)
            } else {
                listCircuitBreakers(source)
            }
            1
        }
        SuitCommandRegistry.registerMenuEntry(
            MenuEntry(
                id = "ops",
                label = "운영 대시보드 (/ops)",
                description = "서킷 브레이커 · 장기 정산 · Vanish",
                icon = { Items.COMMAND_BLOCK },
                order = 95,
                visible = { p -> SuitCommandAuthz.isModerator(p) },
                onClick = { p -> openOpsDashboard(p) }
            )
        )
        SuitCommandRegistry.registerOpsBranch {
            Commands.literal("circuit")
                .requires(::hasAnyOpsPermission)
                .then(
                    Commands.literal("list")
                        .executes { ctx -> listCircuitBreakers(ctx.source) }
                )
                .then(
                    Commands.literal("trip")
                        .requires(::hasAdminOpsPermission)
                        .then(
                            Commands.argument("gateKey", StringArgumentType.word())
                                .then(
                                    Commands.argument("reason", StringArgumentType.greedyString())
                                        .executes { ctx ->
                                            val gate = StringArgumentType.getString(ctx, "gateKey")
                                            val reason = StringArgumentType.getString(ctx, "reason")
                                            OpsConfirmRegistry.promptConfirmation(
                                                source = ctx.source,
                                                summary = "서킷 브레이커 차단: $gate",
                                                reason = reason,
                                                authorize = ::hasAdminOpsPermission
                                            ) { liveSrc ->
                                                setCircuit(liveSrc, gate, tripped = true, reason = reason.trim())
                                            }
                                        }
                                )
                        )
                )
                .then(
                    Commands.literal("reset")
                        .requires(::hasAdminOpsPermission)
                        .then(
                            Commands.argument("gateKey", StringArgumentType.word())
                                .then(
                                    Commands.argument("reason", StringArgumentType.greedyString())
                                        .executes { ctx ->
                                            val reason = StringArgumentType.getString(ctx, "reason").trim()
                                            if (reason.isEmpty()) {
                                                ctx.source.sendFailure(Component.literal("[Ops] 감사 사유(reason)는 필수입니다."))
                                                return@executes 0
                                            }
                                            setCircuit(ctx.source, StringArgumentType.getString(ctx, "gateKey"), tripped = false, reason = reason)
                                        }
                                )
                        )
                )
        }
        SuitCommandRegistry.registerOpsBranch {
            Commands.literal("sanction")
                .requires(::hasSanctionPermission)
                .then(
                    Commands.argument("type", StringArgumentType.word())
                        .suggests { _, builder ->
                            SuitCommandAuthz.suggestMatches(
                                builder,
                                SanctionType.entries.filter { it.isEnforced }.map { it.name }
                            )
                        }
                        .then(
                            Commands.argument("target", StringArgumentType.string())
                                .then(
                                    Commands.argument("durationMinutes", LongArgumentType.longArg(0L))
                                        .then(
                                            Commands.argument("reason", StringArgumentType.greedyString())
                                                .executes { ctx ->
                                                    val type = StringArgumentType.getString(ctx, "type")
                                                    val target = StringArgumentType.getString(ctx, "target")
                                                    val mins = LongArgumentType.getLong(ctx, "durationMinutes")
                                                    val reason = StringArgumentType.getString(ctx, "reason")
                                                    OpsConfirmRegistry.promptConfirmation(
                                                        source = ctx.source,
                                                        summary = "제재 발급: $type -> $target (${mins}분)",
                                                        reason = reason,
                                                        authorize = ::hasSanctionPermission
                                                    ) { liveSrc ->
                                                        issueSanction(liveSrc, type, target, mins, reason.trim())
                                                    }
                                                }
                                        )
                                )
                        )
                )
        }
        SuitCommandRegistry.registerOpsBranch {
            Commands.literal("stale")
                .requires(::hasAdminOpsPermission)
                .executes { ctx -> listStale(ctx.source) }
                .then(Commands.literal("list").executes { ctx -> listStale(ctx.source) })
                .then(
                    Commands.literal("resolve")
                        .then(
                            Commands.argument("domain", StringArgumentType.word())
                                .suggests { _, builder ->
                                    val domains = SuitCoreRuntime.capabilities
                                        .getCapabilities<StaleDeliveryAuditor>()
                                        .map { it.domainName }
                                    SuitCommandAuthz.suggestMatches(builder, domains)
                                }
                                .then(
                                    Commands.argument("recordId", StringArgumentType.string())
                                        .then(
                                            Commands.argument("action", StringArgumentType.word())
                                                .then(
                                                    Commands.argument("reason", StringArgumentType.greedyString())
                                                        .executes { ctx ->
                                                            val domain = StringArgumentType.getString(ctx, "domain")
                                                            val recId = StringArgumentType.getString(ctx, "recordId")
                                                            val action = StringArgumentType.getString(ctx, "action")
                                                            val reason = StringArgumentType.getString(ctx, "reason")
                                                            OpsConfirmRegistry.promptConfirmation(
                                                                source = ctx.source,
                                                                summary = "Stale 복구: $domain/$recId -> $action",
                                                                reason = reason,
                                                                authorize = ::hasAdminOpsPermission
                                                            ) { liveSrc ->
                                                                resolveStale(liveSrc, domain, recId, action, reason.trim())
                                                            }
                                                        }
                                                )
                                        )
                                )
                        )
                )
        }
        SuitCommandRegistry.registerOpsBranch {
            Commands.literal("vanish")
                .requires(::hasAnyOpsPermission)
                .executes { ctx -> toggleVanish(ctx.source) }
        }
        SuitCommandRegistry.registerOpsBranch {
            Commands.literal("inspect")
                .requires(::hasAnyOpsPermission)
                .then(
                    Commands.argument("playerName", StringArgumentType.word())
                        .executes { ctx ->
                            inspectPlayer(ctx.source, StringArgumentType.getString(ctx, "playerName"))
                        }
                )
        }
        SuitCommandRegistry.registerOpsBranch {
            Commands.literal("status")
                .requires(::hasAnyOpsPermission)
                .executes { ctx ->
                    val tripped = OpsRuntime.circuitBreakers.snapshot().values.count { it.isTripped }
                    val mods = SuitCoreRuntime.registry.modulesInOrder().size
                    val vanishedCount = ctx.source.server.playerList.players.count { OpsStaffTools.isVanished(it.uuid) }
                    ctx.source.sendSuccess(
                        {
                            Component.literal(
                                "[Ops Status] 로드 모듈: ${mods}개 | 차단 서킷: ${tripped}개 | Vanish: ${vanishedCount}명 | PROD=${SuitCoreRuntime.isProdMode}"
                            ).withStyle(ChatFormatting.AQUA)
                        },
                        false
                    )
                    1
                }
        }
        SuitCommandRegistry.registerOpsBranch {
            Commands.literal("council")
                .requires(::hasAdminOpsPermission)
                .then(Commands.literal("pending").executes { ctx -> listPendingCouncilCmd(ctx.source) })
                .then(
                    Commands.literal("approve")
                        .then(
                            Commands.argument("proposalId", StringArgumentType.word())
                                .then(
                                    Commands.argument("reason", StringArgumentType.greedyString())
                                        .executes { ctx ->
                                            val pid = StringArgumentType.getString(ctx, "proposalId")
                                            val reason = StringArgumentType.getString(ctx, "reason")
                                            OpsConfirmRegistry.promptConfirmation(
                                                source = ctx.source,
                                                summary = "의회 검토 안건 승인 반영: $pid",
                                                reason = reason,
                                                authorize = ::hasAdminOpsPermission
                                            ) { liveSrc ->
                                                approveCouncilCmd(liveSrc, pid, null, reason.trim())
                                            }
                                        }
                                )
                        )
                )
                .then(
                    Commands.literal("approve-edited")
                        .then(
                            Commands.argument("proposalId", StringArgumentType.word())
                                .then(
                                    Commands.argument("overrideJson", StringArgumentType.string())
                                        .then(
                                            Commands.argument("reason", StringArgumentType.greedyString())
                                                .executes { ctx ->
                                                    val pid = StringArgumentType.getString(ctx, "proposalId")
                                                    val overrideJson = StringArgumentType.getString(ctx, "overrideJson")
                                                    val reason = StringArgumentType.getString(ctx, "reason")
                                                    OpsConfirmRegistry.promptConfirmation(
                                                        source = ctx.source,
                                                        summary = "의회 검토 안건 수정 승인 반영: $pid",
                                                        reason = reason,
                                                        authorize = ::hasAdminOpsPermission
                                                    ) { liveSrc ->
                                                        approveCouncilCmd(liveSrc, pid, overrideJson, reason.trim())
                                                    }
                                                }
                                        )
                                )
                        )
                )
                .then(
                    Commands.literal("veto")
                        .then(
                            Commands.argument("proposalId", StringArgumentType.word())
                                .then(
                                    Commands.argument("reason", StringArgumentType.greedyString())
                                        .executes { ctx ->
                                            val pid = StringArgumentType.getString(ctx, "proposalId")
                                            val reason = StringArgumentType.getString(ctx, "reason")
                                            OpsConfirmRegistry.promptConfirmation(
                                                source = ctx.source,
                                                summary = "의회 안건 Layer-1 거부(VETO): $pid",
                                                reason = reason,
                                                authorize = ::hasAdminOpsPermission
                                            ) { liveSrc ->
                                                vetoCouncilCmd(liveSrc, pid, reason.trim())
                                            }
                                        }
                                )
                        )
                )
        }
        SuitCommandRegistry.registerOpsBranch {
            Commands.literal("security")
                .requires(::hasAdminOpsPermission)
                .then(
                    Commands.literal("enable")
                        .then(
                            Commands.argument("reason", StringArgumentType.greedyString())
                                .executes { ctx ->
                                    val reason = StringArgumentType.getString(ctx, "reason")
                                    OpsConfirmRegistry.promptConfirmation(
                                        source = ctx.source,
                                        summary = "궤도 보안 체계 활성화 (ON)",
                                        reason = reason,
                                        authorize = ::hasAdminOpsPermission
                                    ) { liveSrc ->
                                        toggleOrbitalSecurityCmd(liveSrc, true, reason.trim())
                                    }
                                }
                        )
                )
                .then(
                    Commands.literal("disable")
                        .then(
                            Commands.argument("reason", StringArgumentType.greedyString())
                                .executes { ctx ->
                                    val reason = StringArgumentType.getString(ctx, "reason")
                                    OpsConfirmRegistry.promptConfirmation(
                                        source = ctx.source,
                                        summary = "궤도 보안 체계 비활성화 (OFF)",
                                        reason = reason,
                                        authorize = ::hasAdminOpsPermission
                                    ) { liveSrc ->
                                        toggleOrbitalSecurityCmd(liveSrc, false, reason.trim())
                                    }
                                }
                        )
                )
                .then(
                    Commands.literal("standing")
                        .then(
                            Commands.literal("set")
                                .then(
                                    Commands.argument("target", StringArgumentType.word())
                                        .then(
                                            Commands.argument("standingMilli", com.mojang.brigadier.arguments.IntegerArgumentType.integer(-20_000, 5_000))
                                                .then(
                                                    Commands.argument("reason", StringArgumentType.greedyString())
                                                        .executes { ctx ->
                                                            val target = StringArgumentType.getString(ctx, "target")
                                                            val milli = com.mojang.brigadier.arguments.IntegerArgumentType.getInteger(ctx, "standingMilli")
                                                            val reason = StringArgumentType.getString(ctx, "reason")
                                                            OpsConfirmRegistry.promptConfirmation(
                                                                source = ctx.source,
                                                                summary = "개인 보안 등급 조정: $target -> $milli",
                                                                reason = reason,
                                                                authorize = ::hasAdminOpsPermission
                                                            ) { liveSrc ->
                                                                adjustStandingCmd(liveSrc, target, milli, reason.trim())
                                                            }
                                                        }
                                                )
                                        )
                                )
                        )
                )
        }
        SuitCommandRegistry.registerOpsBranch {
            Commands.literal("cataclysm")
                .requires(::hasAdminOpsPermission)
                .executes { ctx -> cataclysmStatusOpsCmd(ctx.source) }
                .then(Commands.literal("status").executes { ctx -> cataclysmStatusOpsCmd(ctx.source) })
                .then(
                    Commands.literal("declare")
                        .then(
                            Commands.argument("reason", StringArgumentType.greedyString())
                                .executes { ctx ->
                                    val reason = StringArgumentType.getString(ctx, "reason")
                                    OpsConfirmRegistry.promptConfirmation(
                                        source = ctx.source,
                                        summary = "대격변 사전 공작 페이즈 공식 선언 (ELIGIBLE -> CATACLYSM_PREP)",
                                        reason = reason,
                                        authorize = ::hasAdminOpsPermission
                                    ) { liveSrc ->
                                        cataclysmTransitionCmd(liveSrc, "declare", null, reason.trim())
                                    }
                                }
                        )
                )
                .then(
                    Commands.literal("route")
                        .then(
                            Commands.argument("routeKey", StringArgumentType.word())
                                .then(
                                    Commands.argument("reason", StringArgumentType.greedyString())
                                        .executes { ctx ->
                                            val routeKey = StringArgumentType.getString(ctx, "routeKey")
                                            val reason = StringArgumentType.getString(ctx, "reason")
                                            OpsConfirmRegistry.promptConfirmation(
                                                source = ctx.source,
                                                summary = "대격변 공격 루트 설정: $routeKey",
                                                reason = reason,
                                                authorize = ::hasAdminOpsPermission
                                            ) { liveSrc ->
                                                cataclysmTransitionCmd(liveSrc, "route", routeKey, reason.trim())
                                            }
                                        }
                                )
                        )
                )
                .then(
                    Commands.literal("activate")
                        .then(
                            Commands.argument("reason", StringArgumentType.greedyString())
                                .executes { ctx ->
                                    val reason = StringArgumentType.getString(ctx, "reason")
                                    OpsConfirmRegistry.promptConfirmation(
                                        source = ctx.source,
                                        summary = "대격변 본전 개시 (CATACLYSM_PREP -> CATACLYSM_ACTIVE)",
                                        reason = reason,
                                        authorize = ::hasAdminOpsPermission
                                    ) { liveSrc ->
                                        cataclysmTransitionCmd(liveSrc, "activate", null, reason.trim())
                                    }
                                }
                        )
                )
                .then(
                    Commands.literal("conclude")
                        .then(
                            Commands.argument("outcome", StringArgumentType.word())
                                .then(
                                    Commands.argument("reason", StringArgumentType.greedyString())
                                        .executes { ctx ->
                                            val outcome = StringArgumentType.getString(ctx, "outcome")
                                            val reason = StringArgumentType.getString(ctx, "reason")
                                            OpsConfirmRegistry.promptConfirmation(
                                                source = ctx.source,
                                                summary = "대격변 종결 ($outcome)",
                                                reason = reason,
                                                authorize = ::hasAdminOpsPermission
                                            ) { liveSrc ->
                                                cataclysmTransitionCmd(liveSrc, "conclude", outcome, reason.trim())
                                            }
                                        }
                                )
                        )
                )
                .then(
                    Commands.literal("abort")
                        .then(
                            Commands.argument("reason", StringArgumentType.greedyString())
                                .executes { ctx ->
                                    val reason = StringArgumentType.getString(ctx, "reason")
                                    OpsConfirmRegistry.promptConfirmation(
                                        source = ctx.source,
                                        summary = "대격변 긴급 중단 (ABORTED)",
                                        reason = reason,
                                        authorize = ::hasAdminOpsPermission
                                    ) { liveSrc ->
                                        cataclysmTransitionCmd(liveSrc, "abort", null, reason.trim())
                                    }
                                }
                        )
                )
        }
        SuitCommandRegistry.registerOpsBranch {
            Commands.literal("audit")
                .requires(::hasAnyOpsPermission)
                .then(
                    Commands.argument("player", StringArgumentType.word())
                        .executes { ctx ->
                            auditPlayerLedger(ctx.source, StringArgumentType.getString(ctx, "player"), OpsAuditService.DEFAULT_DAYS)
                        }
                        .then(
                            Commands.argument("days", com.mojang.brigadier.arguments.IntegerArgumentType.integer(1, OpsAuditService.MAX_DAYS))
                                .executes { ctx ->
                                    auditPlayerLedger(
                                        ctx.source,
                                        StringArgumentType.getString(ctx, "player"),
                                        com.mojang.brigadier.arguments.IntegerArgumentType.getInteger(ctx, "days")
                                    )
                                }
                        )
                )
        }
        SuitCommandRegistry.registerOpsBranch {
            Commands.literal("event")
                .requires(::hasAdminOpsPermission)
                .executes { ctx -> listEventsOpsCmd(ctx.source) }
                .then(Commands.literal("list").executes { ctx -> listEventsOpsCmd(ctx.source) })
                .then(
                    Commands.literal("create")
                        .then(
                            Commands.argument("funding", StringArgumentType.word())
                                .suggests { _, builder -> SuitCommandAuthz.suggestMatches(builder, listOf("system", "treasury")) }
                                .then(
                                    Commands.argument("escrowCoins", LongArgumentType.longArg(0L))
                                        .then(
                                            Commands.argument("durationHours", com.mojang.brigadier.arguments.IntegerArgumentType.integer(1, 720))
                                                .then(
                                                    Commands.argument("title", StringArgumentType.greedyString())
                                                        .executes { ctx ->
                                                            val funding = StringArgumentType.getString(ctx, "funding")
                                                            val coins = LongArgumentType.getLong(ctx, "escrowCoins")
                                                            val hours = com.mojang.brigadier.arguments.IntegerArgumentType.getInteger(ctx, "durationHours")
                                                            val title = StringArgumentType.getString(ctx, "title")
                                                            OpsConfirmRegistry.promptConfirmation(
                                                                source = ctx.source,
                                                                summary = "이벤트 생성 [$funding]: $title (예치=${coins}코인, ${hours}시간)",
                                                                reason = "ops event create",
                                                                authorize = ::hasAdminOpsPermission
                                                            ) { liveSrc ->
                                                                createEventOpsCmd(liveSrc, funding, coins, hours, title)
                                                            }
                                                        }
                                                )
                                        )
                                )
                        )
                )
                .then(
                    Commands.literal("cancel")
                        .then(
                            Commands.argument("eventId", StringArgumentType.word())
                                .then(
                                    Commands.argument("reason", StringArgumentType.greedyString())
                                        .executes { ctx ->
                                            val eid = StringArgumentType.getString(ctx, "eventId")
                                            val reason = StringArgumentType.getString(ctx, "reason")
                                            OpsConfirmRegistry.promptConfirmation(
                                                source = ctx.source,
                                                summary = "이벤트 취소: $eid",
                                                reason = reason,
                                                authorize = ::hasAdminOpsPermission
                                            ) { liveSrc ->
                                                cancelEventOpsCmd(liveSrc, eid, reason.trim())
                                            }
                                        }
                                )
                        )
                )
        }
        SuitCommandRegistry.registerOpsBranch {
            Commands.literal("planet")
                .requires(::hasAdminOpsPermission)
                .executes { ctx -> listPlanetsOpsCmd(ctx.source) }
                .then(Commands.literal("list").executes { ctx -> listPlanetsOpsCmd(ctx.source) })
                .then(
                    Commands.literal("register")
                        .then(
                            Commands.argument("planetKey", StringArgumentType.word())
                                .then(
                                    Commands.argument("dimensionId", StringArgumentType.string())
                                        .then(
                                            Commands.argument("resourceTier", StringArgumentType.word())
                                                .suggests { _, builder ->
                                                    SuitCommandAuthz.suggestMatches(builder, listOf("HUB", "LOW_TIER", "MID_TIER", "HIGH_TIER_CATALYST"))
                                                }
                                                .then(
                                                    Commands.argument("baseMilli", com.mojang.brigadier.arguments.IntegerArgumentType.integer(-1_000, 1_000))
                                                        .then(
                                                            Commands.argument("minMilli", com.mojang.brigadier.arguments.IntegerArgumentType.integer(-1_000, 1_000))
                                                                .then(
                                                                    Commands.argument("maxMilli", com.mojang.brigadier.arguments.IntegerArgumentType.integer(-1_000, 1_000))
                                                                        .then(
                                                                            Commands.argument("displayName", StringArgumentType.greedyString())
                                                                                .executes { ctx ->
                                                                                    val key = StringArgumentType.getString(ctx, "planetKey")
                                                                                    val dim = StringArgumentType.getString(ctx, "dimensionId")
                                                                                    val tier = StringArgumentType.getString(ctx, "resourceTier")
                                                                                    val baseM = com.mojang.brigadier.arguments.IntegerArgumentType.getInteger(ctx, "baseMilli")
                                                                                    val minM = com.mojang.brigadier.arguments.IntegerArgumentType.getInteger(ctx, "minMilli")
                                                                                    val maxM = com.mojang.brigadier.arguments.IntegerArgumentType.getInteger(ctx, "maxMilli")
                                                                                    val name = StringArgumentType.getString(ctx, "displayName")
                                                                                    OpsConfirmRegistry.promptConfirmation(
                                                                                        source = ctx.source,
                                                                                        summary = "행성 등록/갱신: $key ($dim, $tier, base=$baseM)",
                                                                                        reason = "ops planet register",
                                                                                        authorize = ::hasAdminOpsPermission
                                                                                    ) { liveSrc ->
                                                                                        registerPlanetOpsCmd(liveSrc, key, dim, tier, baseM, minM, maxM, name)
                                                                                    }
                                                                                }
                                                                        )
                                                                )
                                                        )
                                                )
                                        )
                                )
                        )
                )
                .then(
                    Commands.literal("set-security")
                        .then(
                            Commands.argument("planetKey", StringArgumentType.word())
                                .then(
                                    Commands.argument("baseMilli", com.mojang.brigadier.arguments.IntegerArgumentType.integer(-1_000, 1_000))
                                        .then(
                                            Commands.argument("reason", StringArgumentType.greedyString())
                                                .executes { ctx ->
                                                    val key = StringArgumentType.getString(ctx, "planetKey")
                                                    val baseM = com.mojang.brigadier.arguments.IntegerArgumentType.getInteger(ctx, "baseMilli")
                                                    val reason = StringArgumentType.getString(ctx, "reason")
                                                    OpsConfirmRegistry.promptConfirmation(
                                                        source = ctx.source,
                                                        summary = "행성 보안 직접 조정: $key -> $baseM",
                                                        reason = reason,
                                                        authorize = ::hasAdminOpsPermission
                                                    ) { liveSrc ->
                                                        setPlanetSecurityOpsCmd(liveSrc, key, baseM, reason.trim())
                                                    }
                                                }
                                        )
                                )
                        )
                )
        }
    }

    private fun openOpsDashboard(player: ServerPlayer) {
        if (!SuitCommandAuthz.isModerator(player)) {
            player.sendSystemMessage(Component.literal("[Ops] 운영 대시보드 권한이 없습니다.").withStyle(ChatFormatting.RED))
            return
        }
        SuitGuiApi.prepareGuiOpen(player, "suit_ops_dashboard")
        val gui = object : SimpleGui(MenuType.GENERIC_9x3, player, false) {
            init {
                setLockPlayerInventory(true)
                title = Component.literal("Suit 운영 대시보드 (/ops)")
                render()
            }

            private fun render() {
                val snap = OpsRuntime.circuitBreakers.snapshot().toSortedMap()
                val adminNow = SuitCommandAuthz.isAdmin(player)
                val circuitSlots = listOf(1, 2, 3, 4, 5, 6, 7, 9, 10, 16, 17)
                var slotIdx = 0
                for ((gate, state) in snap) {
                    if (slotIdx >= circuitSlots.size) break
                    val icon = if (state.isTripped) Items.REDSTONE_BLOCK else Items.EMERALD_BLOCK
                    setSlot(
                        circuitSlots[slotIdx++],
                        GuiElementBuilder(icon)
                            .setName(Component.literal("$gate: ${if (state.isTripped) "TRIPPED" else "CLOSED"}").withStyle(if (state.isTripped) ChatFormatting.RED else ChatFormatting.GREEN))
                            .addLoreLine(Component.literal(if (state.isTripped) "사유: ${state.reason}" else "정상 가동 중").withStyle(ChatFormatting.GRAY))
                            .addLoreLine(Component.literal(if (adminNow) "클릭: 15초 확인 토큰 요청" else "조회 전용 (staff_admin 필요)").withStyle(ChatFormatting.DARK_GRAY))
                            .setCallback(Runnable {
                                close()
                                if (!SuitCommandAuthz.isAdmin(player)) {
                                    player.sendSystemMessage(Component.literal("[Ops] 서킷 제어 권한(staff_admin)이 없습니다.").withStyle(ChatFormatting.RED))
                                    return@Runnable
                                }
                                val src = player.createCommandSourceStack()
                                if (state.isTripped) {
                                    OpsConfirmRegistry.promptConfirmation(
                                        source = src,
                                        summary = "서킷 브레이커 해제: $gate",
                                        reason = "dashboard reset",
                                        authorize = ::hasAdminOpsPermission
                                    ) { liveSrc ->
                                        setCircuit(liveSrc, gate, tripped = false, reason = "dashboard reset")
                                    }
                                } else {
                                    OpsConfirmRegistry.promptConfirmation(
                                        source = src,
                                        summary = "서킷 브레이커 차단: $gate",
                                        reason = "dashboard emergency trip",
                                        authorize = ::hasAdminOpsPermission
                                    ) { liveSrc ->
                                        setCircuit(liveSrc, gate, tripped = true, reason = "dashboard emergency trip")
                                    }
                                }
                            })
                            .build()
                    )
                }
                setSlot(
                    11,
                    GuiElementBuilder(Items.CLOCK)
                        .setName(Component.literal("Stale DELIVERING 조회").withStyle(ChatFormatting.GOLD))
                        .addLoreLine(Component.literal("장기 보류 정산/지급 목록 출력 (/ops stale)").withStyle(ChatFormatting.GRAY))
                        .setCallback(Runnable {
                            close()
                            if (!SuitCommandAuthz.isAdmin(player)) {
                                player.sendSystemMessage(Component.literal("[Ops] Stale 조회 권한(staff_admin)이 없습니다.").withStyle(ChatFormatting.RED))
                                return@Runnable
                            }
                            listStale(player.createCommandSourceStack())
                        })
                        .build()
                )
                val vanished = OpsStaffTools.isVanished(player.uuid)
                setSlot(
                    13,
                    GuiElementBuilder(if (vanished) Items.ENDER_EYE else Items.ENDER_PEARL)
                        .setName(Component.literal("Vanish: ${if (vanished) "ON" else "OFF"}").withStyle(ChatFormatting.AQUA))
                        .setCallback(Runnable {
                            if (!SuitCommandAuthz.isModerator(player)) {
                                close()
                                player.sendSystemMessage(Component.literal("[Ops] Vanish 권한이 없습니다.").withStyle(ChatFormatting.RED))
                                return@Runnable
                            }
                            toggleVanish(player.createCommandSourceStack())
                            render()
                        })
                        .build()
                )
                setSlot(
                    15,
                    GuiElementBuilder(Items.BEACON)
                        .setName(Component.literal("서버 상태 요약").withStyle(ChatFormatting.GREEN))
                        .addLoreLine(Component.literal("모듈: ${SuitCoreRuntime.registry.modulesInOrder().size}개 | PROD=${SuitCoreRuntime.isProdMode}").withStyle(ChatFormatting.GRAY))
                        .addLoreLine(Component.literal("차단 서킷: ${snap.values.count { it.isTripped }}개").withStyle(ChatFormatting.GRAY))
                        .build()
                )
                if (SuitCommandAuthz.isAdmin(player)) {
                    val disabledCount = prd.minecraft.suit.core.command.VanillaCommandManager.currentDisabledNames().size
                    val totalManaged = prd.minecraft.suit.core.command.VanillaCommandManager.ALL_COMMANDS.size
                    setSlot(
                        22,
                        GuiElementBuilder(Items.COMMAND_BLOCK)
                            .setName(Component.literal("바닐라 커맨드 메모리 관리 (/ops vanilla)").withStyle(ChatFormatting.GOLD))
                            .addLoreLine(
                                Component.literal("언로드됨: ${disabledCount}종 / 전체 ${totalManaged}종")
                                    .withStyle(ChatFormatting.GRAY)
                            )
                            .addLoreLine(
                                Component.literal("클릭 시 /me, /execute 등 핫로드·언로드 GUI를 엽니다.")
                                    .withStyle(ChatFormatting.YELLOW)
                            )
                            .setCallback(Runnable {
                                prd.minecraft.suit.core.gui.SuitUiSounds.playClick(player)
                                prd.minecraft.suit.core.command.SuitVanillaCommand.openGui(player) {
                                    openOpsDashboard(player)
                                }
                            })
                            .build()
                    )
                }
            }
        }
        gui.open()
    }

    private fun hasAnyOpsPermission(source: CommandSourceStack): Boolean =
        SuitCommandAuthz.isModerator(source)

    private fun hasAdminOpsPermission(source: CommandSourceStack): Boolean =
        SuitCommandAuthz.isAdmin(source)

    private fun hasSanctionPermission(source: CommandSourceStack): Boolean =
        SuitCommandAuthz.isModerator(source) ||
            (SuitCommandAuthz.isJudiciary(source) &&
                prd.minecraft.suit.config.MothershipGovernanceRegistry.effectiveMode(
                    prd.minecraft.suit.config.MothershipGovernanceService.CIVIC_SANCTIONS
                ) == prd.minecraft.suit.config.GovernanceMode.COUNCIL)

    private fun listCircuitBreakers(source: CommandSourceStack): Int {
        source.sendSuccess({ Component.literal("[Ops] 서킷 브레이커 현황:").withStyle(ChatFormatting.AQUA) }, false)
        for ((gate, state) in OpsRuntime.circuitBreakers.snapshot().toSortedMap()) {
            val status = if (state.isTripped) "TRIPPED (${state.reason})" else "CLOSED"
            val color = if (state.isTripped) ChatFormatting.RED else ChatFormatting.GREEN
            source.sendSuccess({ Component.literal("  - $gate: $status").withStyle(color) }, false)
        }
        return 1
    }

    private fun setCircuit(source: CommandSourceStack, gateKey: String, tripped: Boolean, reason: String): Int {
        val handle = DatabaseManager.handleOrNull() ?: run {
            source.sendFailure(Component.literal("[Ops] DB가 초기화되지 않았습니다."))
            return 0
        }
        val isConsole = SuitCommandAuthz.isConsoleBootstrap(source)
        val actorUuid: UUID? = source.player?.uuid
        SuitCoreRuntime.ioScope.launch {
            try {
                val res = OpsRuntime.circuitBreakers.setGate(handle, actorUuid, gateKey, tripped, reason, isConsole)
                source.server.execute {
                    if (res.success) {
                        source.sendSuccess({ Component.literal("[Ops] ${res.message}").withStyle(ChatFormatting.YELLOW) }, true)
                    } else {
                        source.sendFailure(Component.literal("[Ops] ${res.message}"))
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (ex: Exception) {
                SuitCoreRuntime.logger.error("Failed to update circuit gate {}", gateKey, ex)
                source.server.execute { source.sendFailure(Component.literal("[Ops] 서킷 변경 중 오류가 발생했습니다.")) }
            }
        }
        return 1
    }

    private fun issueSanction(
        source: CommandSourceStack,
        rawType: String,
        rawTarget: String,
        durationMinutes: Long,
        reason: String
    ): Int {
        val type = SanctionType.fromNameOrNull(rawType) ?: run {
            source.sendFailure(Component.literal("[Ops] 알 수 없는 제재 유형: $rawType"))
            return 0
        }
        val targetUuid = SuitCommandAuthz.resolvePlayerUuid(source, rawTarget) ?: run {
            source.sendFailure(Component.literal("[Ops] 대상 플레이어를 찾을 수 없거나 올바른 UUID가 아닙니다: $rawTarget"))
            return 0
        }
        val svc = OpsRuntime.sanctionServiceOrNull() ?: run {
            source.sendFailure(Component.literal("[Ops] DB가 초기화되지 않았습니다."))
            return 0
        }
        val isConsole = SuitCommandAuthz.isConsoleBootstrap(source)
        val actorUuid: UUID? = source.player?.uuid
        val duration = if (durationMinutes > 0L) Duration.ofMinutes(durationMinutes) else null
        SuitCoreRuntime.ioScope.launch {
            try {
                val res = svc.issueSanction(actorUuid, targetUuid, type, duration, reason, null, isConsole)
                source.server.execute {
                    if (res.success) {
                        source.sendSuccess({ Component.literal("[Ops] ${res.message}").withStyle(ChatFormatting.GOLD) }, true)
                    } else {
                        source.sendFailure(Component.literal("[Ops] ${res.message}"))
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (ex: Exception) {
                SuitCoreRuntime.logger.error("Failed to issue sanction {} for {}", type, targetUuid, ex)
                source.server.execute { source.sendFailure(Component.literal("[Ops] 제재 처리 중 오류가 발생했습니다.")) }
            }
        }
        return 1
    }

    private fun listStale(source: CommandSourceStack): Int {
        if (!hasAdminOpsPermission(source)) {
            source.sendFailure(Component.literal("[Ops] Stale 조회 권한(staff_admin)이 없습니다."))
            return 0
        }
        val handle = DatabaseManager.handleOrNull() ?: run {
            source.sendFailure(Component.literal("[Ops] DB가 초기화되지 않았습니다."))
            return 0
        }
        val threshold = StaleDeliveryMonitor.DEFAULT_STALE_THRESHOLD_MINUTES
        SuitCoreRuntime.ioScope.launch {
            try {
                val entries = OpsRuntime.staleRecovery.listAllStaleDeliveries(handle, threshold)
                source.server.execute {
                    if (entries.isEmpty()) {
                        source.sendSuccess({ Component.literal("[Ops] 지연된 DELIVERING 건이 없습니다.").withStyle(ChatFormatting.GREEN) }, false)
                    } else {
                        source.sendSuccess({ Component.literal("[Ops] Stale DELIVERING ${entries.size}건:").withStyle(ChatFormatting.YELLOW) }, false)
                        for (e in entries.take(20)) {
                            source.sendSuccess({ Component.literal("  [${e.domain}] ${e.summary}").withStyle(ChatFormatting.GRAY) }, false)
                        }
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (ex: Exception) {
                SuitCoreRuntime.logger.error("Failed to list stale deliveries", ex)
                source.server.execute { source.sendFailure(Component.literal("[Ops] Stale 조회 중 오류가 발생했습니다.")) }
            }
        }
        return 1
    }

    private fun resolveStale(
        source: CommandSourceStack,
        domain: String,
        recordId: String,
        rawAction: String,
        reason: String
    ): Int {
        val action = runCatching { StaleResolutionAction.valueOf(rawAction.trim().uppercase()) }.getOrElse {
            source.sendFailure(Component.literal("[Ops] action은 CONFIRM_DELIVERED 또는 REOPEN_AVAILABLE 여야 합니다."))
            return 0
        }
        val handle = DatabaseManager.handleOrNull() ?: run {
            source.sendFailure(Component.literal("[Ops] DB가 초기화되지 않았습니다."))
            return 0
        }
        val isConsole = SuitCommandAuthz.isConsoleBootstrap(source)
        val actorUuid: UUID? = source.player?.uuid
        val minAge = StaleDeliveryMonitor.DEFAULT_STALE_THRESHOLD_MINUTES
        SuitCoreRuntime.ioScope.launch {
            try {
                val out = OpsRuntime.staleRecovery.resolveStaleDelivery(
                    handle, actorUuid, domain, recordId, action, reason, minAge, isConsole
                )
                source.server.execute {
                    if (out.success) {
                        source.sendSuccess({ Component.literal("[Ops] ${out.message}").withStyle(ChatFormatting.GREEN) }, true)
                    } else {
                        source.sendFailure(Component.literal("[Ops] ${out.message}"))
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (ex: Exception) {
                SuitCoreRuntime.logger.error("Failed to resolve stale delivery {}/{}", domain, recordId, ex)
                source.server.execute { source.sendFailure(Component.literal("[Ops] Stale 복구 중 오류가 발생했습니다.")) }
            }
        }
        return 1
    }

    private fun toggleVanish(source: CommandSourceStack): Int {
        val player = source.player ?: run {
            source.sendFailure(Component.literal("[Ops] 플레이어만 Vanish를 토글할 수 있습니다."))
            return 0
        }
        val res = OpsStaffTools.toggleVanish(player.uuid, bypassAuthForConsole = hasAdminOpsPermission(source))
        if (res.success) {
            source.sendSuccess({ Component.literal("[Ops] ${res.message}").withStyle(ChatFormatting.AQUA) }, false)
            return 1
        }
        source.sendFailure(Component.literal("[Ops] ${res.message}"))
        return 0
    }

    private fun inspectPlayer(source: CommandSourceStack, playerName: String): Int {
        val target = source.server.playerList.getPlayerByName(playerName) ?: run {
            source.sendFailure(Component.literal("[Ops] 접속 중인 플레이어 '$playerName'을(를) 찾을 수 없습니다."))
            return 0
        }
        val handle = DatabaseManager.handleOrNull()
        val invSnap = OpsStaffTools.captureReadOnlyInventory(target, null, 0)
        if (handle == null) {
            source.sendSuccess(
                { Component.literal("[Ops Inspect] ${invSnap.playerName} | 인벤 ${invSnap.mainInventorySummary.size}칸 | ${invSnap.armorSummary.joinToString(", ")}").withStyle(ChatFormatting.AQUA) },
                false
            )
            return 1
        }
        val callerPlayer = source.player
        val targetUuid = target.uuid
        SuitCoreRuntime.ioScope.launch {
            try {
                val balance = UserRepository(handle).findByUuid(targetUuid)?.balance
                val activeSanctions = OpsSanctionService(handle).listActiveSanctions(targetUuid).size
                val report = Component.literal(
                    "[Ops Inspect] ${invSnap.playerName} | 잔고=${balance ?: 0} | 활성제재=$activeSanctions | 인벤=${invSnap.mainInventorySummary.size}칸"
                ).withStyle(ChatFormatting.AQUA)
                if (callerPlayer != null) {
                    ServerSessionGuard.runOnValidatedPlayer(source.server, callerPlayer.uuid, callerPlayer) {
                        callerPlayer.sendSystemMessage(report)
                    }
                } else {
                    source.server.execute { source.sendSuccess({ report }, false) }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (ex: Exception) {
                val err = Component.literal("[Ops] 조회 오류: ${ex.message}")
                if (callerPlayer != null) {
                    ServerSessionGuard.runOnValidatedPlayer(source.server, callerPlayer.uuid, callerPlayer) {
                        callerPlayer.sendSystemMessage(err)
                    }
                } else {
                    source.server.execute { source.sendFailure(err) }
                }
            }
        }
        return 1
    }

    private fun listPendingCouncilCmd(source: CommandSourceStack): Int {
        val reviewPort = SuitCoreRuntime.capabilities.getOrNull(
            prd.minecraft.suit.core.persistence.CouncilOpsReviewPort::class.java
        ) ?: run {
            source.sendFailure(Component.literal("[Ops Council] :suit-mothership 의회 검토 포트가 로드되지 않았습니다."))
            return 0
        }
        val caller = source.player
        SuitCoreRuntime.ioScope.launch {
            try {
                val pending = reviewPort.listPendingOpsReviews()
                val msg = buildString {
                    append("[Ops Council] 운영자 검토 대기 안건 (${pending.size}건)")
                    if (pending.isEmpty()) append(" — 없음")
                    for (p in pending) {
                        append("\n - ${p.proposalId} | [${p.proposalType}] ${p.title} (찬 ${p.yesVotes}/반 ${p.noVotes}) payload=${p.payloadJson}")
                    }
                }
                deliverOpsResult(source, caller, msg, ChatFormatting.GOLD)
            } catch (ce: CancellationException) {
                throw ce
            } catch (ex: Exception) {
                deliverOpsResult(source, caller, "[Ops Council] 조회 오류: ${ex.message}", ChatFormatting.RED)
            }
        }
        return 1
    }

    private fun approveCouncilCmd(source: CommandSourceStack, rawId: String, overrideJson: String?, reason: String): Int {
        val id = runCatching { UUID.fromString(rawId) }.getOrNull() ?: run {
            source.sendFailure(Component.literal("[Ops Council] 올바른 안건 UUID가 아닙니다: $rawId"))
            return 0
        }
        val isConsole = SuitCommandAuthz.isConsoleBootstrap(source)
        val actorUuid: UUID? = source.player?.uuid
        if (!isConsole && actorUuid == null) return 0
        val reviewPort = SuitCoreRuntime.capabilities.getOrNull(
            prd.minecraft.suit.core.persistence.CouncilOpsReviewPort::class.java
        ) ?: run {
            source.sendFailure(Component.literal("[Ops Council] :suit-mothership 모듈이 로드되지 않았습니다."))
            return 0
        }
        val caller = source.player
        SuitCoreRuntime.ioScope.launch {
            try {
                val (ok, msg) = reviewPort.approveReviewedProposal(id, actorUuid, overrideJson, reason)
                deliverOpsResult(source, caller, "[Ops Council] $msg", if (ok) ChatFormatting.GREEN else ChatFormatting.RED)
            } catch (ce: CancellationException) {
                throw ce
            } catch (ex: Exception) {
                deliverOpsResult(source, caller, "[Ops Council] 승인 오류: ${ex.message}", ChatFormatting.RED)
            }
        }
        return 1
    }

    private fun vetoCouncilCmd(source: CommandSourceStack, rawId: String, reason: String): Int {
        val id = runCatching { UUID.fromString(rawId) }.getOrNull() ?: run {
            source.sendFailure(Component.literal("[Ops Council] 올바른 안건 UUID가 아닙니다: $rawId"))
            return 0
        }
        val isConsole = SuitCommandAuthz.isConsoleBootstrap(source)
        val actorUuid: UUID? = source.player?.uuid
        if (!isConsole && actorUuid == null) return 0
        val reviewPort = SuitCoreRuntime.capabilities.getOrNull(
            prd.minecraft.suit.core.persistence.CouncilOpsReviewPort::class.java
        ) ?: run {
            source.sendFailure(Component.literal("[Ops Council] :suit-mothership 모듈이 로드되지 않았습니다."))
            return 0
        }
        val caller = source.player
        SuitCoreRuntime.ioScope.launch {
            try {
                val (ok, msg) = reviewPort.vetoProposal(id, actorUuid, reason)
                deliverOpsResult(source, caller, "[Ops Council] $msg", if (ok) ChatFormatting.YELLOW else ChatFormatting.RED)
            } catch (ce: CancellationException) {
                throw ce
            } catch (ex: Exception) {
                deliverOpsResult(source, caller, "[Ops Council] 거부 오류: ${ex.message}", ChatFormatting.RED)
            }
        }
        return 1
    }

    private fun toggleOrbitalSecurityCmd(source: CommandSourceStack, enabled: Boolean, reason: String): Int {
        val actorUuid = SuitCommandAuthz.actorUuidOrNull(source) ?: return 0
        val opsPort = SuitCoreRuntime.capabilities.getOrNull(
            prd.minecraft.suit.core.persistence.CataclysmOpsPort::class.java
        ) ?: run {
            source.sendFailure(Component.literal("[Ops Security] :suit-planets 모듈이 로드되지 않았습니다."))
            return 0
        }
        val caller = source.player
        SuitCoreRuntime.ioScope.launch {
            try {
                val (ok, msg) = opsPort.setOrbitalSecurityEnabled(actorUuid, enabled, reason)
                deliverOpsResult(source, caller, "[Ops Security] $msg", if (ok) ChatFormatting.GREEN else ChatFormatting.RED)
            } catch (ce: CancellationException) {
                throw ce
            } catch (ex: Exception) {
                deliverOpsResult(source, caller, "[Ops Security] 오류: ${ex.message}", ChatFormatting.RED)
            }
        }
        return 1
    }

    private fun adjustStandingCmd(source: CommandSourceStack, rawTarget: String, milli: Int, reason: String): Int {
        val target = SuitCommandAuthz.resolvePlayerUuid(source, rawTarget) ?: run {
            source.sendFailure(Component.literal("[Ops Security] 대상 플레이어를 찾을 수 없거나 올바른 UUID가 아닙니다: $rawTarget"))
            return 0
        }
        val actorUuid = SuitCommandAuthz.actorUuidOrNull(source) ?: return 0
        val opsPort = SuitCoreRuntime.capabilities.getOrNull(
            prd.minecraft.suit.core.persistence.CataclysmOpsPort::class.java
        ) ?: run {
            source.sendFailure(Component.literal("[Ops Security] :suit-planets 모듈이 로드되지 않았습니다."))
            return 0
        }
        val caller = source.player
        SuitCoreRuntime.ioScope.launch {
            try {
                val (ok, msg) = opsPort.adminAdjustStanding(actorUuid, target, milli, reason)
                deliverOpsResult(source, caller, "[Ops Security] $msg", if (ok) ChatFormatting.GREEN else ChatFormatting.RED)
            } catch (ce: CancellationException) {
                throw ce
            } catch (ex: Exception) {
                deliverOpsResult(source, caller, "[Ops Security] 오류: ${ex.message}", ChatFormatting.RED)
            }
        }
        return 1
    }

    private fun cataclysmStatusOpsCmd(source: CommandSourceStack): Int {
        val opsPort = SuitCoreRuntime.capabilities.getOrNull(
            prd.minecraft.suit.core.persistence.CataclysmOpsPort::class.java
        ) ?: run {
            source.sendFailure(Component.literal("[Ops Cataclysm] :suit-planets 모듈이 로드되지 않았습니다."))
            return 0
        }
        val caller = source.player
        SuitCoreRuntime.ioScope.launch {
            try {
                val s = opsPort.getActiveCampaignSummary()
                val msg = if (s == null) "[Ops Cataclysm] 활성 캠페인이 없습니다."
                else "[Ops Cataclysm] ${s.seasonKey} | 상태=${s.status} | 루트=${s.selectedRouteKey ?: "-"} | 공작자금=${s.rebelEscrowCoins} | 파괴노드=${s.destroyedNodes}/${s.totalNodes}"
                deliverOpsResult(source, caller, msg, ChatFormatting.LIGHT_PURPLE)
            } catch (ce: CancellationException) {
                throw ce
            } catch (ex: Exception) {
                deliverOpsResult(source, caller, "[Ops Cataclysm] 조회 오류: ${ex.message}", ChatFormatting.RED)
            }
        }
        return 1
    }

    private fun cataclysmTransitionCmd(source: CommandSourceStack, action: String, outcome: String?, reason: String): Int {
        val actorUuid = SuitCommandAuthz.actorUuidOrNull(source) ?: return 0
        val opsPort = SuitCoreRuntime.capabilities.getOrNull(
            prd.minecraft.suit.core.persistence.CataclysmOpsPort::class.java
        ) ?: run {
            source.sendFailure(Component.literal("[Ops Cataclysm] :suit-planets 모듈이 로드되지 않았습니다."))
            return 0
        }
        val caller = source.player
        SuitCoreRuntime.ioScope.launch {
            try {
                val (ok, msg) = when (action) {
                    "declare" -> opsPort.declareCataclysmPrep(actorUuid, reason)
                    "route" -> opsPort.selectCataclysmAttackRoute(actorUuid, outcome ?: "", reason)
                    "activate" -> opsPort.activateCataclysm(actorUuid, reason)
                    "conclude" -> opsPort.concludeCataclysm(actorUuid, outcome ?: "DEFENDED", reason)
                    "abort" -> opsPort.abortCataclysm(actorUuid, reason)
                    else -> false to "알 수 없는 명령: $action"
                }
                deliverOpsResult(source, caller, "[Ops Cataclysm] $msg", if (ok) ChatFormatting.GOLD else ChatFormatting.RED)
            } catch (ce: CancellationException) {
                throw ce
            } catch (ex: Exception) {
                deliverOpsResult(source, caller, "[Ops Cataclysm] 처리 오류: ${ex.message}", ChatFormatting.RED)
            }
        }
        return 1
    }

    private fun auditPlayerLedger(source: CommandSourceStack, rawTarget: String, days: Int): Int {
        val handle = DatabaseManager.handleOrNull() ?: run {
            source.sendFailure(Component.literal("[Ops Audit] DB가 초기화되지 않았습니다."))
            return 0
        }
        val onlineResolved = SuitCommandAuthz.resolvePlayerUuid(source, rawTarget)
        val caller = source.player
        SuitCoreRuntime.ioScope.launch {
            try {
                val auditSvc = OpsAuditService(handle)
                val targetUuid = onlineResolved ?: auditSvc.resolveTargetUuidByNameOrUuid(rawTarget)
                if (targetUuid == null) {
                    deliverOpsResult(source, caller, "[Ops Audit] 대상 플레이어를 찾을 수 없습니다: $rawTarget", ChatFormatting.RED)
                    return@launch
                }
                val report = auditSvc.buildAuditReport(targetUuid, days)
                val lines = report.formatLines()
                val text = lines.joinToString("\n")
                deliverOpsResult(source, caller, text, ChatFormatting.AQUA)
            } catch (ce: CancellationException) {
                throw ce
            } catch (ex: Exception) {
                SuitCoreRuntime.logger.error("Failed to run /ops audit for {}", rawTarget, ex)
                deliverOpsResult(source, caller, "[Ops Audit] 원장 감사 조회 중 오류가 발생했습니다.", ChatFormatting.RED)
            }
        }
        return 1
    }

    private fun listEventsOpsCmd(source: CommandSourceStack): Int {
        val scheduler = OpsRuntime.eventSchedulerOrNull() ?: run {
            source.sendFailure(Component.literal("[Ops Event] DB가 초기화되지 않았습니다."))
            return 0
        }
        val caller = source.player
        SuitCoreRuntime.ioScope.launch {
            try {
                val events = scheduler.listEvents(15)
                val msg = buildString {
                    append("[Ops Event] 예약/진행 이벤트 (${events.size}건)")
                    if (events.isEmpty()) append(" — 없음")
                    for (ev in events) {
                        append("\n - ${ev.eventId} | [${ev.status}/${ev.fundingSource}] ${ev.title} (예치 ${String.format("%,d", ev.escrowedCoins)}코인)")
                    }
                }
                deliverOpsResult(source, caller, msg, ChatFormatting.AQUA)
            } catch (ce: CancellationException) {
                throw ce
            } catch (ex: Exception) {
                deliverOpsResult(source, caller, "[Ops Event] 조회 오류: ${ex.message}", ChatFormatting.RED)
            }
        }
        return 1
    }

    private fun createEventOpsCmd(
        source: CommandSourceStack,
        rawFunding: String,
        escrowCoins: Long,
        durationHours: Int,
        rawTitle: String
    ): Int {
        val hostTier = when (rawFunding.trim().lowercase()) {
            "system", "faucet", "system_admin" -> EventHostTier.SYSTEM_ADMIN
            "treasury", "council" -> EventHostTier.COUNCIL
            else -> {
                source.sendFailure(Component.literal("[Ops Event] funding은 system 또는 treasury여야 합니다."))
                return 0
            }
        }
        val isConsole = SuitCommandAuthz.isConsoleBootstrap(source)
        val actorUuid: UUID? = source.player?.uuid
        if (!isConsole && actorUuid == null) return 0
        val scheduler = OpsRuntime.eventSchedulerOrNull() ?: run {
            source.sendFailure(Component.literal("[Ops Event] DB가 초기화되지 않았습니다."))
            return 0
        }
        val caller = source.player
        val now = java.time.Instant.now()
        val endsAt = now.plus(Duration.ofHours(durationHours.toLong()))
        SuitCoreRuntime.ioScope.launch {
            try {
                val res = scheduler.scheduleEvent(
                    hostUuid = actorUuid,
                    hostTier = hostTier,
                    title = rawTitle.trim(),
                    description = rawTitle.trim(),
                    escrowedCoins = escrowCoins,
                    startsAt = now,
                    endsAt = endsAt,
                    bypassAuthCheckForConsole = isConsole
                )
                val msg = if (res.success && res.data != null) {
                    "[Ops Event] 생성 완료: ${res.data.eventId} [${res.data.fundingSource}]"
                } else {
                    "[Ops Event] 생성 실패: ${res.message}"
                }
                deliverOpsResult(source, caller, msg, if (res.success) ChatFormatting.GREEN else ChatFormatting.RED)
            } catch (ce: CancellationException) {
                throw ce
            } catch (ex: Exception) {
                deliverOpsResult(source, caller, "[Ops Event] 생성 오류: ${ex.message}", ChatFormatting.RED)
            }
        }
        return 1
    }

    private fun cancelEventOpsCmd(source: CommandSourceStack, rawEventId: String, reason: String): Int {
        val eid = runCatching { UUID.fromString(rawEventId.trim()) }.getOrNull() ?: run {
            source.sendFailure(Component.literal("[Ops Event] 올바른 이벤트 UUID가 아닙니다: $rawEventId"))
            return 0
        }
        val isConsole = SuitCommandAuthz.isConsoleBootstrap(source)
        val actorUuid: UUID? = source.player?.uuid
        if (!isConsole && actorUuid == null) return 0
        val scheduler = OpsRuntime.eventSchedulerOrNull() ?: run {
            source.sendFailure(Component.literal("[Ops Event] DB가 초기화되지 않았습니다."))
            return 0
        }
        val caller = source.player
        SuitCoreRuntime.ioScope.launch {
            try {
                val res = scheduler.cancelEvent(actorUuid, eid, reason, bypassAuthCheckForConsole = isConsole)
                deliverOpsResult(source, caller, "[Ops Event] ${res.message}", if (res.success) ChatFormatting.YELLOW else ChatFormatting.RED)
            } catch (ce: CancellationException) {
                throw ce
            } catch (ex: Exception) {
                deliverOpsResult(source, caller, "[Ops Event] 취소 오류: ${ex.message}", ChatFormatting.RED)
            }
        }
        return 1
    }

    private fun listPlanetsOpsCmd(source: CommandSourceStack): Int {
        val opsPort = SuitCoreRuntime.capabilities.getOrNull(
            prd.minecraft.suit.core.persistence.CataclysmOpsPort::class.java
        ) ?: run {
            source.sendFailure(Component.literal("[Ops Planet] :suit-planets 모듈이 로드되지 않았습니다."))
            return 0
        }
        val caller = source.player
        SuitCoreRuntime.ioScope.launch {
            try {
                val rows = opsPort.listPlanetsSummary()
                val msg = buildString {
                    append("[Ops Planet] 등록 행성 (${rows.size}개)")
                    if (rows.isEmpty()) append(" — 없음")
                    for (r in rows) append("\n - $r")
                }
                deliverOpsResult(source, caller, msg, ChatFormatting.AQUA)
            } catch (ce: CancellationException) {
                throw ce
            } catch (ex: Exception) {
                deliverOpsResult(source, caller, "[Ops Planet] 조회 오류: ${ex.message}", ChatFormatting.RED)
            }
        }
        return 1
    }

    private fun registerPlanetOpsCmd(
        source: CommandSourceStack,
        planetKey: String,
        dimensionId: String,
        resourceTier: String,
        baseMilli: Int,
        minMilli: Int,
        maxMilli: Int,
        displayName: String
    ): Int {
        val actorUuid = SuitCommandAuthz.actorUuidOrNull(source) ?: return 0
        val opsPort = SuitCoreRuntime.capabilities.getOrNull(
            prd.minecraft.suit.core.persistence.CataclysmOpsPort::class.java
        ) ?: run {
            source.sendFailure(Component.literal("[Ops Planet] :suit-planets 모듈이 로드되지 않았습니다."))
            return 0
        }
        val caller = source.player
        SuitCoreRuntime.ioScope.launch {
            try {
                val (ok, msg) = opsPort.registerPlanet(
                    actorUuid = actorUuid,
                    planetKey = planetKey,
                    dimensionId = dimensionId,
                    displayName = displayName.trim(),
                    resourceTier = resourceTier.trim().uppercase(),
                    baseSecurityMilli = baseMilli,
                    minSecurityMilli = minMilli,
                    maxSecurityMilli = maxMilli,
                    orbitalAltitudeY = 320.0
                )
                deliverOpsResult(source, caller, "[Ops Planet] $msg", if (ok) ChatFormatting.GREEN else ChatFormatting.RED)
            } catch (ce: CancellationException) {
                throw ce
            } catch (ex: Exception) {
                deliverOpsResult(source, caller, "[Ops Planet] 등록 오류: ${ex.message}", ChatFormatting.RED)
            }
        }
        return 1
    }

    private fun setPlanetSecurityOpsCmd(
        source: CommandSourceStack,
        planetKey: String,
        baseMilli: Int,
        reason: String
    ): Int {
        val actorUuid = SuitCommandAuthz.actorUuidOrNull(source) ?: return 0
        val opsPort = SuitCoreRuntime.capabilities.getOrNull(
            prd.minecraft.suit.core.persistence.CataclysmOpsPort::class.java
        ) ?: run {
            source.sendFailure(Component.literal("[Ops Planet] :suit-planets 모듈이 로드되지 않았습니다."))
            return 0
        }
        val caller = source.player
        SuitCoreRuntime.ioScope.launch {
            try {
                val (ok, msg) = opsPort.setPlanetSecurityByOps(actorUuid, planetKey, baseMilli, reason)
                deliverOpsResult(source, caller, "[Ops Planet] $msg", if (ok) ChatFormatting.GREEN else ChatFormatting.RED)
            } catch (ce: CancellationException) {
                throw ce
            } catch (ex: Exception) {
                deliverOpsResult(source, caller, "[Ops Planet] 보안 조정 오류: ${ex.message}", ChatFormatting.RED)
            }
        }
        return 1
    }

    private fun deliverOpsResult(
        source: CommandSourceStack,
        caller: ServerPlayer?,
        message: String,
        color: ChatFormatting
    ) {
        val comp = Component.literal(message).withStyle(color)
        if (caller != null) {
            ServerSessionGuard.runOnValidatedPlayer(source.server, caller.uuid, caller) { live ->
                live.sendSystemMessage(comp)
            }
        } else {
            source.server.execute { source.sendSuccess({ comp }, false) }
        }
    }
}
