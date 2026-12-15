package prd.minecraft.suit.planets

import com.mojang.brigadier.CommandDispatcher
import com.mojang.brigadier.arguments.DoubleArgumentType
import com.mojang.brigadier.arguments.LongArgumentType
import com.mojang.brigadier.arguments.StringArgumentType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import net.minecraft.ChatFormatting
import net.minecraft.commands.CommandSourceStack
import net.minecraft.commands.Commands
import net.minecraft.network.chat.Component
import net.minecraft.server.MinecraftServer
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.item.Items
import org.slf4j.LoggerFactory
import prd.minecraft.suit.config.DynamicParameterRegistry
import prd.minecraft.suit.core.SuitCoreRuntime
import prd.minecraft.suit.core.command.CommandCooldownThrottle
import prd.minecraft.suit.core.command.HelpTopic
import prd.minecraft.suit.core.command.MenuEntry
import prd.minecraft.suit.core.command.SuitCommandAuthz
import prd.minecraft.suit.core.command.SuitCommandRegistry
import prd.minecraft.suit.database.DatabaseManager
import prd.minecraft.suit.thread.ServerSessionGuard
import java.util.UUID
import kotlin.math.roundToInt

/**
 * Player-facing `/planet`, `/security`, and `/cataclysm` commands (`ADR-024`, `ADR-023`).
 */
object PlanetsCommand {
    private val logger = LoggerFactory.getLogger(PlanetsCommand::class.java)
    internal val cooldown = CommandCooldownThrottle(cooldownMs = 1_000L)

    private fun tryAcquirePlayerCooldown(source: CommandSourceStack): Boolean {
        val player = source.player ?: return true
        val wait = cooldown.tryAcquire(player.uuid)
        if (wait > 0L) {
            source.sendFailure(Component.literal("[행성 보안] 잠시 후 다시 시도하세요."))
            return false
        }
        return true
    }

    private fun showPlanetsHelp(source: CommandSourceStack): Int {
        if (PlanetsRuntime.evaluator.isOrbitalSecurityActive()) {
            return SuitCommandRegistry.showHelpTopic(source, "security")
        }
        val msg = "━━ 행성 안내 (/planet) ━━\n" +
            "  /planet list — 등록된 행성 및 모선 정박 상태 조회\n" +
            "  /planet info — 현재 위치 구역 및 보안 등급 확인\n" +
            "  (현재 시즌1 평시 모드로 궤도 보안 제재 및 입대/사면 절차가 비활성화되어 있습니다.)"
        source.sendSuccess({ Component.literal(msg).withStyle(ChatFormatting.AQUA) }, false)
        return 1
    }

    fun register(dispatcher: CommandDispatcher<CommandSourceStack>) {
        dispatcher.register(
            Commands.literal("planet")
                .executes { ctx -> listPlanetsCmd(ctx.source) }
                .then(
                    Commands.literal("help").executes { ctx ->
                        showPlanetsHelp(ctx.source)
                    }
                )
                .then(Commands.literal("list").executes { ctx -> listPlanetsCmd(ctx.source) })
                .then(Commands.literal("info").executes { ctx -> currentPlanetInfoCmd(ctx.source) })
        )

        dispatcher.register(
            Commands.literal("security")
                .executes { ctx -> securityStatusCmd(ctx.source) }
                .then(
                    Commands.literal("help").executes { ctx ->
                        showPlanetsHelp(ctx.source)
                    }
                )
                .then(Commands.literal("status").executes { ctx -> securityStatusCmd(ctx.source) })
                .then(Commands.literal("laws").executes { ctx -> showLawsCmd(ctx.source) })
                .then(
                    Commands.literal("safety")
                        .then(Commands.literal("on").executes { ctx -> setSafetyPinCmd(ctx.source, true) })
                        .then(Commands.literal("off").executes { ctx -> setSafetyPinCmd(ctx.source, false) })
                )
                .then(
                    Commands.literal("fine")
                        .then(
                            Commands.argument("points", DoubleArgumentType.doubleArg(0.1, 10.0))
                                .executes { ctx ->
                                    val milli = (DoubleArgumentType.getDouble(ctx, "points") * 1000.0).roundToInt()
                                    payFineCmd(ctx.source, milli)
                                }
                        )
                )
                .then(
                    Commands.literal("enlist")
                        .executes { ctx -> enlistCmd(ctx.source) }
                        .then(Commands.literal("desert").executes { ctx -> desertCmd(ctx.source) })
                )
                .then(
                    Commands.literal("diplomacy")
                        .executes { ctx -> diplomacyStatusCmd(ctx.source) }
                        .then(Commands.literal("status").executes { ctx -> diplomacyStatusCmd(ctx.source) })
                        .then(Commands.literal("standard").executes { ctx -> openDiplomacyCmd(ctx.source, fallback = false) })
                        .then(Commands.literal("fallback").executes { ctx -> openDiplomacyCmd(ctx.source, fallback = true) })
                        .then(
                            Commands.literal("pay")
                                .then(
                                    Commands.argument("dealId", StringArgumentType.word())
                                        .executes { ctx -> payAmnestyCmd(ctx.source, StringArgumentType.getString(ctx, "dealId")) }
                                )
                        )
                        .then(
                            Commands.literal("complete")
                                .then(
                                    Commands.argument("dealId", StringArgumentType.word())
                                        .executes { ctx -> completeAmnestyCmd(ctx.source, StringArgumentType.getString(ctx, "dealId")) }
                                )
                        )
                )
        )

        dispatcher.register(
            Commands.literal("cataclysm")
                .executes { ctx -> cataclysmStatusCmd(ctx.source) }
                .then(
                    Commands.literal("help").executes { ctx ->
                        showPlanetsHelp(ctx.source)
                    }
                )
                .then(Commands.literal("status").executes { ctx -> cataclysmStatusCmd(ctx.source) })
                .then(
                    Commands.literal("contribute")
                        .then(
                            Commands.argument("coins", LongArgumentType.longArg(1L))
                                .executes { ctx -> contributeCataclysmCmd(ctx.source, LongArgumentType.getLong(ctx, "coins")) }
                        )
                )
        )

        SuitCommandRegistry.registerMenuEntry(
            MenuEntry(
                id = "security",
                label = "보안 사무소 (/security)",
                description = "개인 보안 등급 · 안전핀 · 속죄 절차",
                icon = { Items.SHIELD },
                order = 42,
                visible = { PlanetsRuntime.evaluator.isOrbitalSecurityActive() },
                onClick = { p ->
                    securityStatusCmd(p.createCommandSourceStack())
                }
            )
        )
        SuitCommandRegistry.registerHelpTopic(
            HelpTopic(
                topic = "security",
                title = "행성 궤도 보안 & 속죄 (/planet, /security, /cataclysm)",
                summary = "행성 보안 등급, 개인 보안 등급(-20.0~+5.0), 안전핀 및 속죄 절차를 확인·관리합니다.",
                visible = { PlanetsRuntime.evaluator.isOrbitalSecurityActive() },
                examples = listOf(
                    "/planet list" to "등록된 행성 및 현재 보안 등급·모선 정박 여부 조회",
                    "/security status" to "내 개인 보안 등급 · 안전핀 · 금지 구역 확인",
                    "/security safety on|off" to "보호 구역 오발 방지 안전핀 전환",
                    "/security fine <점수>" to "벌금 납부로 보안 등급 복구 (0.0 ~ -10.0)",
                    "/security enlist" to "'모선의 전사' 입대 복구 신청 (0.0 ~ -3.0)",
                    "/security diplomacy status" to "진행 중인 외교 사면 계약 확인 및 납부"
                )
            )
        )
    }

    internal fun isOrbitalSecurityMutationAllowed(
        config: SecurityLawConfig = SecurityLawConfig.from(DynamicParameterRegistry.snapshot())
    ): Boolean = config.orbitalSecurityEnabled

    /**
     * `planets.orbital_security_enabled=false` (CBT/Season 1) keeps every state-mutating planets command closed;
     * read-only status/laws/list commands stay available.
     */
    private fun requireOrbitalSecurityEnabled(source: CommandSourceStack): Boolean {
        if (isOrbitalSecurityMutationAllowed()) return true
        source.sendFailure(Component.literal("[행성 보안] 궤도 보안 체계가 비활성(CBT/시즌1) 상태라 사용할 수 없는 명령입니다."))
        return false
    }

    private fun resourceTierLabel(tier: PlanetResourceTier): String = when (tier) {
        PlanetResourceTier.LOW_TIER -> "기초 자원권"
        PlanetResourceTier.MID_TIER -> "중급 자원권"
        PlanetResourceTier.HIGH_TIER_CATALYST -> "고급 촉매권"
        PlanetResourceTier.HUB -> "모선 허브"
    }

    private fun securityTierLabel(tier: prd.minecraft.suit.core.persistence.SecurityTier): String = when (tier) {
        prd.minecraft.suit.core.persistence.SecurityTier.MOTHERSHIP_CORE -> "모선 핵심 보안"
        prd.minecraft.suit.core.persistence.SecurityTier.HIGH_SEC -> "고보안"
        prd.minecraft.suit.core.persistence.SecurityTier.LOW_SEC -> "저보안"
        prd.minecraft.suit.core.persistence.SecurityTier.NULL_SEC -> "무법 지대"
    }

    private fun listPlanetsCmd(source: CommandSourceStack): Int {
        val snap = PlanetsRuntime.snapshotCache.snapshot()
        val enabled = SecurityLawConfig.from(DynamicParameterRegistry.snapshot()).orbitalSecurityEnabled
        val msg = buildString {
            append("[행성 보안] 궤도 보안 체계: ${if (enabled) "활성" else "비활성 (시즌1 평시 모드)"}")
            append("\n - 모선 정박 행성: ${snap.orbitedPlanetKey ?: "미배치"} (정박 행성 자동 1.0 / 모선 내부 상시 1.0)")
            if (snap.planetsByKey.isEmpty()) {
                append("\n - 등록된 행성이 없습니다.")
            } else {
                for (p in snap.planetsByKey.values.sortedByDescending { it.baseSecurityMilli }) {
                    val isOrbited = p.planetKey == snap.orbitedPlanetKey || p.dimensionId == snap.orbitedDimensionId
                    val eff = if (isOrbited) 1000 else p.baseSecurityMilli
                    append("\n - ${p.displayName} [${p.planetKey}] | ${resourceTierLabel(p.resourceTier)} | 보안 ${String.format("%.1f", eff / 1000.0)}${if (isOrbited) " ★모선 정박" else ""}")
                }
            }
        }
        source.sendSuccess({ Component.literal(msg).withStyle(ChatFormatting.AQUA) }, false)
        return 1
    }

    private fun currentPlanetInfoCmd(source: CommandSourceStack): Int {
        val player = source.player ?: return listPlanetsCmd(source)
        val dimId = player.level().dimension().identifier().toString()
        val isMothership = prd.minecraft.suit.zone.ZoneRuntime.policyEvaluator
            .primaryZoneAt(dimId, player.x, player.y, player.z)
            ?.zoneType == prd.minecraft.suit.zone.ZoneType.MOTHERSHIP
        val sec = PlanetsRuntime.evaluator.resolveSecurityAt(dimId, player.x, player.y, player.z, isMothershipInterior = isMothership)
        val zoneSpace = if (sec.isOrbitalSpace) "궤도 공간" else "행성 권역"
        source.sendSuccess(
            {
                Component.literal(
                    "[행성 보안] 현재 구역: $zoneSpace | 보안 등급 ${String.format("%.1f", sec.effectiveSecurityMilli / 1000.0)} (${securityTierLabel(sec.tier)})"
                ).withStyle(ChatFormatting.AQUA)
            },
            false
        )
        return 1
    }

    private fun securityStatusCmd(source: CommandSourceStack): Int {
        val player = source.player ?: run {
            source.sendFailure(Component.literal("[보안 사무소] 플레이어만 조회할 수 있습니다."))
            return 0
        }
        val law = SecurityLawConfig.from(DynamicParameterRegistry.snapshot())
        val st = PlanetsRuntime.evaluator.playerStanding(player.uuid)
        val bannedFrom = PlanetarySecurityEvaluator.computeForbiddenSecurityFromMilli(st.standingMilli, law)
        val flagText = buildList {
            if (st.isOutlaw) add("수배 중")
            if (st.isMothershipHostile) add("모선 적대")
            if (st.hasActiveEnlistmentPass) add("모선의 전사 복무")
            if (st.tradeSanctioned) add("거래 제한")
        }.joinToString(" · ").ifEmpty { "정상 (제한 없음)" }
        val msg = "[보안 사무소] 개인 보안 등급: ${String.format("%.1f", st.standingMilli / 1000.0)}\n" +
            " - 안전핀: ${if (st.safetyPinEnabled) "활성 (오발 보호)" else "해제 (선제 공격 가능)"}\n" +
            " - 출입 금지 구역: ${bannedFrom?.let { "보안 ${String.format("%.1f", it / 1000.0)} 이상" } ?: "없음"}\n" +
            " - 신분 상태: $flagText"
        source.sendSuccess({ Component.literal(msg).withStyle(ChatFormatting.GOLD) }, false)
        return 1
    }

    private fun showLawsCmd(source: CommandSourceStack): Int {
        val law = SecurityLawConfig.from(DynamicParameterRegistry.snapshot())
        val msg = "[모선 보안 법률] 체계: ${if (law.orbitalSecurityEnabled) "활성" else "비활성"} | " +
            "고보안 ≥ ${String.format("%.1f", law.highSecMinMilli / 1000.0)} | 저보안 ≥ ${String.format("%.1f", law.lowSecMinMilli / 1000.0)} | " +
            "저보안 전시 예외: ${if (law.lowSecWarExempt) "허용" else "불허"} | " +
            "벌금 기준: ${law.fineBaseCoinsPer100Milli} 코인/0.1 (가중 ×${law.fineEscalationFactor}, 일일 상한 ${String.format("%.1f", law.fineDailyCapMilli / 1000.0)}) | " +
            "입대 허용 한계: ${String.format("%.1f", law.enlistmentMinStandingMilli / 1000.0)}"
        source.sendSuccess({ Component.literal(msg).withStyle(ChatFormatting.YELLOW) }, false)
        return 1
    }

    private fun setSafetyPinCmd(source: CommandSourceStack, enabled: Boolean): Int {
        if (!requireOrbitalSecurityEnabled(source)) return 0
        if (!tryAcquirePlayerCooldown(source)) return 0
        val player = source.player ?: return 0
        val handle = DatabaseManager.handleOrNull() ?: return 0
        val server = source.server
        val uuid = player.uuid
        SuitCoreRuntime.ioScope.launch {
            try {
                val res = SecurityStandingService(handle, PlanetsRuntime.snapshotCache).setSafetyPin(uuid, enabled)
                sendPlayerMsg(server, player, "[보안 사무소] ${res.message}", if (res.success) ChatFormatting.GREEN else ChatFormatting.RED)
            } catch (ce: CancellationException) {
                throw ce
            } catch (ex: Exception) {
                logger.error("Failed to toggle safety pin for {}", uuid, ex)
                sendPlayerMsg(server, player, "[보안 사무소] 안전핀 변경 중 오류가 발생했습니다.", ChatFormatting.RED)
            }
        }
        return 1
    }

    private fun payFineCmd(source: CommandSourceStack, recoverMilli: Int): Int {
        if (!requireOrbitalSecurityEnabled(source)) return 0
        if (!tryAcquirePlayerCooldown(source)) return 0
        val player = source.player ?: return 0
        val handle = DatabaseManager.handleOrNull() ?: return 0
        val server = source.server
        val uuid = player.uuid
        SuitCoreRuntime.ioScope.launch {
            try {
                val res = SecurityStandingService(handle, PlanetsRuntime.snapshotCache).payFineRecovery(uuid, recoverMilli)
                sendPlayerMsg(server, player, "[보안 사무소] ${res.message}", if (res.success) ChatFormatting.GREEN else ChatFormatting.RED)
            } catch (ce: CancellationException) {
                throw ce
            } catch (ex: Exception) {
                logger.error("Failed to pay fine recovery for {}", uuid, ex)
                sendPlayerMsg(server, player, "[보안 사무소] 벌금 복구 처리 중 오류가 발생했습니다.", ChatFormatting.RED)
            }
        }
        return 1
    }

    private fun enlistCmd(source: CommandSourceStack): Int {
        if (!requireOrbitalSecurityEnabled(source)) return 0
        if (!tryAcquirePlayerCooldown(source)) return 0
        val player = source.player ?: return 0
        val handle = DatabaseManager.handleOrNull() ?: return 0
        val server = source.server
        val uuid = player.uuid
        SuitCoreRuntime.ioScope.launch {
            try {
                val res = SecurityStandingService(handle, PlanetsRuntime.snapshotCache).enlistMothershipTrooper(uuid)
                sendPlayerMsg(server, player, "[보안 사무소] ${res.message}", if (res.success) ChatFormatting.AQUA else ChatFormatting.RED)
            } catch (ce: CancellationException) {
                throw ce
            } catch (ex: Exception) {
                logger.error("Failed to enlist {}", uuid, ex)
                sendPlayerMsg(server, player, "[보안 사무소] 입대 신청 처리 중 오류가 발생했습니다.", ChatFormatting.RED)
            }
        }
        return 1
    }

    private fun desertCmd(source: CommandSourceStack): Int {
        if (!requireOrbitalSecurityEnabled(source)) return 0
        if (!tryAcquirePlayerCooldown(source)) return 0
        val player = source.player ?: return 0
        val handle = DatabaseManager.handleOrNull() ?: return 0
        val server = source.server
        val uuid = player.uuid
        SuitCoreRuntime.ioScope.launch {
            try {
                val res = SecurityStandingService(handle, PlanetsRuntime.snapshotCache).desertEnlistment(uuid, "플레이어 자진 탈영")
                val msg = if (res.success && res.data != null) {
                    "[보안 사무소] 탈영 처리 — 불명예 제대 및 보안 등급 ${String.format("%.1f", res.data.standingMilli / 1000.0)} 추락, 재입대 영구 박탈."
                } else {
                    "[보안 사무소] ${res.message}"
                }
                sendPlayerMsg(server, player, msg, ChatFormatting.RED)
            } catch (ce: CancellationException) {
                throw ce
            } catch (ex: Exception) {
                logger.error("Failed to desert enlistment {}", uuid, ex)
                sendPlayerMsg(server, player, "[보안 사무소] 탈영 처리 중 오류가 발생했습니다.", ChatFormatting.RED)
            }
        }
        return 1
    }

    private fun openDiplomacyCmd(source: CommandSourceStack, fallback: Boolean): Int {
        if (!requireOrbitalSecurityEnabled(source)) return 0
        if (!tryAcquirePlayerCooldown(source)) return 0
        val player = source.player ?: return 0
        val handle = DatabaseManager.handleOrNull() ?: return 0
        val server = source.server
        val uuid = player.uuid
        SuitCoreRuntime.ioScope.launch {
            try {
                val res = SecurityStandingService(handle, PlanetsRuntime.snapshotCache).openStatutoryAmnestyDeal(uuid, useFallbackTrack = fallback)
                val msg = if (res.success && res.data != null) {
                    "[의회 외교] 계약 ID: ${res.data.dealId} — ${res.message}"
                } else {
                    "[의회 외교] ${res.message}"
                }
                sendPlayerMsg(server, player, msg, if (res.success) ChatFormatting.GOLD else ChatFormatting.RED)
            } catch (ce: CancellationException) {
                throw ce
            } catch (ex: Exception) {
                logger.error("Failed to open statutory amnesty deal for {}", uuid, ex)
                sendPlayerMsg(server, player, "[의회 외교] 계약 개시 중 오류가 발생했습니다.", ChatFormatting.RED)
            }
        }
        return 1
    }

    private fun payAmnestyCmd(source: CommandSourceStack, rawId: String): Int {
        if (!requireOrbitalSecurityEnabled(source)) return 0
        if (!tryAcquirePlayerCooldown(source)) return 0
        val player = source.player ?: return 0
        val dealId = runCatching { UUID.fromString(rawId) }.getOrNull() ?: run {
            source.sendFailure(Component.literal("[의회 외교] 올바른 계약 UUID가 아닙니다."))
            return 0
        }
        val handle = DatabaseManager.handleOrNull() ?: return 0
        val server = source.server
        val uuid = player.uuid
        SuitCoreRuntime.ioScope.launch {
            try {
                val res = SecurityStandingService(handle, PlanetsRuntime.snapshotCache).payAmnestyIndemnity(uuid, dealId)
                sendPlayerMsg(server, player, "[의회 외교] ${res.message}", if (res.success) ChatFormatting.GREEN else ChatFormatting.RED)
            } catch (ce: CancellationException) {
                throw ce
            } catch (ex: Exception) {
                logger.error("Failed to pay amnesty {}", dealId, ex)
                sendPlayerMsg(server, player, "[의회 외교] 배상금 납부 중 오류가 발생했습니다.", ChatFormatting.RED)
            }
        }
        return 1
    }

    private fun completeAmnestyCmd(source: CommandSourceStack, rawId: String): Int {
        if (!requireOrbitalSecurityEnabled(source)) return 0
        if (!tryAcquirePlayerCooldown(source)) return 0
        val player = source.player ?: return 0
        val dealId = runCatching { UUID.fromString(rawId) }.getOrNull() ?: run {
            source.sendFailure(Component.literal("[의회 외교] 올바른 계약 UUID가 아닙니다."))
            return 0
        }
        val handle = DatabaseManager.handleOrNull() ?: return 0
        val server = source.server
        val uuid = player.uuid
        SuitCoreRuntime.ioScope.launch {
            try {
                val res = SecurityStandingService(handle, PlanetsRuntime.snapshotCache).completeAmnestyProbation(uuid, dealId)
                sendPlayerMsg(server, player, "[의회 외교] ${res.message}", if (res.success) ChatFormatting.GREEN else ChatFormatting.RED)
            } catch (ce: CancellationException) {
                throw ce
            } catch (ex: Exception) {
                logger.error("Failed to complete amnesty {}", dealId, ex)
                sendPlayerMsg(server, player, "[의회 외교] 유예 종료 처리 중 오류가 발생했습니다.", ChatFormatting.RED)
            }
        }
        return 1
    }

    private fun amnestyTrackLabel(track: AmnestyDealTrack): String = when (track) {
        AmnestyDealTrack.STANDARD_STATUTORY -> "표준 법정 속죄"
        AmnestyDealTrack.COUNCIL_PLENARY -> "의회 특별 사면"
        AmnestyDealTrack.STATUTORY_FALLBACK -> "고비용 법정 속죄"
    }

    private fun amnestyStatusLabel(status: AmnestyDealStatus): String = when (status) {
        AmnestyDealStatus.PENDING_PAYMENT -> "배상금 납부 대기"
        AmnestyDealStatus.PROBATION -> "보호 관찰 진행 중"
        AmnestyDealStatus.COMPLETED -> "사면 완료"
        AmnestyDealStatus.REVOKED -> "취소됨"
        AmnestyDealStatus.EXPIRED -> "기한 만료"
    }

    private fun cataclysmStatusLabel(rawStatus: String): String = when (rawStatus.trim().uppercase()) {
        "PEACETIME" -> "평시"
        "ELIGIBLE" -> "발동 요건 충족"
        "CATACLYSM_PREP" -> "전야 준비 중"
        "CATACLYSM_ACTIVE" -> "대격변 진행 중"
        "CONCLUDED" -> "종결됨"
        "ABORTED" -> "중단됨"
        else -> rawStatus
    }

    private fun diplomacyStatusCmd(source: CommandSourceStack): Int {
        if (!tryAcquirePlayerCooldown(source)) return 0
        val player = source.player ?: run {
            source.sendFailure(Component.literal("[의회 외교] 플레이어만 조회할 수 있습니다."))
            return 0
        }
        val handle = DatabaseManager.handleOrNull() ?: run {
            source.sendFailure(Component.literal("[의회 외교] 시스템이 아직 초기화되지 않았습니다."))
            return 0
        }
        val server = source.server
        val uuid = player.uuid
        SuitCoreRuntime.ioScope.launch {
            try {
                val deals = SecurityStandingService(handle, PlanetsRuntime.snapshotCache).listAmnestyDealsForUser(uuid)
                val now = java.time.Instant.now()
                ServerSessionGuard.runOnValidatedPlayer(server, uuid, player) { live ->
                    if (deals.isEmpty()) {
                        live.sendSystemMessage(
                            Component.literal("[의회 외교] 진행 중이거나 최근에 체결된 사면 계약이 없습니다.").withStyle(ChatFormatting.GRAY)
                        )
                    } else {
                        live.sendSystemMessage(
                            Component.literal("=== [의회 외교] 사면 계약 현황 (${deals.size}건) ===").withStyle(ChatFormatting.AQUA)
                        )
                        for (d in deals.take(10)) {
                            val header = Component.literal(
                                " - [${amnestyTrackLabel(d.dealTrack)} · ${amnestyStatusLabel(d.status)}] 배상 ${String.format("%,d", d.paidCoins)}/${String.format("%,d", d.indemnityCoins)} 코인 · 유예 ${d.probationHours}시간 "
                            ).withStyle(ChatFormatting.WHITE)
                            when (d.status) {
                                AmnestyDealStatus.PENDING_PAYMENT -> {
                                    header.append(
                                        Component.literal("[배상금 납부]").withStyle { s ->
                                            s.withColor(ChatFormatting.GOLD)
                                                .withBold(true)
                                                .withClickEvent(net.minecraft.network.chat.ClickEvent.RunCommand("/security diplomacy pay ${d.dealId}"))
                                        }
                                    )
                                }
                                AmnestyDealStatus.PROBATION -> {
                                    val endsAt = d.probationEndsAt
                                    if (endsAt != null && !now.isBefore(endsAt)) {
                                        header.append(
                                            Component.literal("[유예 완료]").withStyle { s ->
                                                s.withColor(ChatFormatting.GREEN)
                                                    .withBold(true)
                                                    .withClickEvent(net.minecraft.network.chat.ClickEvent.RunCommand("/security diplomacy complete ${d.dealId}"))
                                            }
                                        )
                                    } else if (endsAt != null) {
                                        val mins = java.time.Duration.between(now, endsAt).toMinutes().coerceAtLeast(1L)
                                        header.append(Component.literal("(남은 유예 약 ${mins}분)").withStyle(ChatFormatting.YELLOW))
                                    }
                                }
                                else -> Unit
                            }
                            live.sendSystemMessage(header)
                        }
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (ex: Exception) {
                logger.error("Failed to list diplomacy deals for {}", uuid, ex)
                sendPlayerMsg(server, player, "[의회 외교] 계약 목록을 불러오는 중 오류가 발생했습니다.", ChatFormatting.RED)
            }
        }
        return 1
    }

    private fun cataclysmStatusCmd(source: CommandSourceStack): Int {
        if (!tryAcquirePlayerCooldown(source)) return 0
        val handle = DatabaseManager.handleOrNull() ?: return 0
        val player = source.player
        val server = source.server
        SuitCoreRuntime.ioScope.launch {
            try {
                val cataclysm = CataclysmService(handle, PlanetsRuntime.snapshotCache)
                cataclysm.evaluateAndAdvanceEligibility()
                val summary = cataclysm.getActiveCampaignSummary()
                val msg = if (summary == null) {
                    "[대격변] 현재 활성 캠페인이 없습니다 (평시)."
                } else {
                    "[대격변] 시즌: ${summary.seasonKey} | 상태: ${cataclysmStatusLabel(summary.status)} | 경로: ${summary.selectedRouteKey ?: "미설정"} | 공작 자금: ${String.format("%,d", summary.rebelEscrowCoins)} 코인 | 파괴된 거점: ${summary.destroyedNodes}/${summary.totalNodes}"
                }
                sendAsyncFeedback(server, source, player, msg, ChatFormatting.LIGHT_PURPLE)
            } catch (ce: CancellationException) {
                throw ce
            } catch (ex: Exception) {
                logger.error("Failed to query cataclysm status", ex)
            }
        }
        return 1
    }

    private fun contributeCataclysmCmd(source: CommandSourceStack, coins: Long): Int {
        if (!requireOrbitalSecurityEnabled(source)) return 0
        if (!tryAcquirePlayerCooldown(source)) return 0
        val player = source.player ?: return 0
        val handle = DatabaseManager.handleOrNull() ?: return 0
        val server = source.server
        val uuid = player.uuid
        SuitCoreRuntime.ioScope.launch {
            try {
                val res = CataclysmService(handle, PlanetsRuntime.snapshotCache).contributeRebelEscrow(uuid, coins)
                sendPlayerMsg(server, player, "[대격변] ${res.message}", if (res.success) ChatFormatting.GOLD else ChatFormatting.RED)
            } catch (ce: CancellationException) {
                throw ce
            } catch (ex: Exception) {
                logger.error("Failed to contribute cataclysm escrow", ex)
                sendPlayerMsg(server, player, "[대격변] 공작 자금 예치 중 오류가 발생했습니다.", ChatFormatting.RED)
            }
        }
        return 1
    }

    private fun sendAsyncFeedback(
        server: MinecraftServer,
        source: CommandSourceStack,
        player: ServerPlayer?,
        msg: String,
        color: ChatFormatting
    ) {
        if (player != null) {
            sendPlayerMsg(server, player, msg, color)
        } else {
            server.execute { source.sendSuccess({ Component.literal(msg).withStyle(color) }, false) }
        }
    }

    private fun sendPlayerMsg(server: MinecraftServer, player: ServerPlayer, msg: String, color: ChatFormatting) {
        ServerSessionGuard.runOnValidatedPlayer(server, player.uuid, player) { live ->
            live.sendSystemMessage(Component.literal(msg).withStyle(color))
        }
    }
}
