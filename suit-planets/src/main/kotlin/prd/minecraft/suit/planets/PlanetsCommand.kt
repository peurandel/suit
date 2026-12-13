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

    fun register(dispatcher: CommandDispatcher<CommandSourceStack>) {
        dispatcher.register(
            Commands.literal("planet")
                .executes { ctx -> listPlanetsCmd(ctx.source) }
                .then(Commands.literal("list").executes { ctx -> listPlanetsCmd(ctx.source) })
                .then(Commands.literal("info").executes { ctx -> currentPlanetInfoCmd(ctx.source) })
        )

        dispatcher.register(
            Commands.literal("security")
                .executes { ctx -> securityStatusCmd(ctx.source) }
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
                .then(Commands.literal("status").executes { ctx -> cataclysmStatusCmd(ctx.source) })
                .then(
                    Commands.literal("contribute")
                        .then(
                            Commands.argument("coins", LongArgumentType.longArg(1L))
                                .executes { ctx -> contributeCataclysmCmd(ctx.source, LongArgumentType.getLong(ctx, "coins")) }
                        )
                )
                .then(
                    Commands.literal("route")
                        // Global campaign route is an operator decision, never a free-for-all player write (INV-IDN-001).
                        .requires { SuitCommandAuthz.isAdmin(it) }
                        .then(
                            Commands.argument("routeKey", StringArgumentType.word())
                                .executes { ctx -> selectRouteCmd(ctx.source, StringArgumentType.getString(ctx, "routeKey")) }
                        )
                )
        )

        SuitCommandRegistry.registerMenuEntry(
            MenuEntry(
                id = "security",
                label = "보안 사무소 (/security)",
                description = "개인 보안 등급 · 안전핀 · 속죄 트랙",
                icon = { Items.SHIELD },
                order = 42,
                onClick = { p ->
                    securityStatusCmd(p.createCommandSourceStack())
                }
            )
        )
        SuitCommandRegistry.registerHelpTopic(
            HelpTopic(
                topic = "security",
                title = "행성 궤도 보안 & 속죄 (/planet, /security, /cataclysm)",
                summary = "행성 보안 등급, 개인 보안 등급(-20.0~+5.0), 안전핀 및 4대 속죄 트랙을 관리합니다.",
                examples = listOf(
                    "/planet list" to "등록된 행성 및 현재 보안 등급·모선 정박 여부 조회",
                    "/security status" to "내 개인 보안 등급 · 안전핀 · 금지 구역 확인",
                    "/security safety on|off" to "보호 구역 오발 방지 안전핀 전환",
                    "/security fine <points>" to "금전 납부 복구 (0.0 ~ -10.0)",
                    "/security enlist" to "'모선의 전사' 입대 속죄 신청 (0.0 ~ -3.0)",
                    "/security diplomacy standard|fallback|pay <dealId>" to "모선 의회 외교 거래 (-10.1 ~ -20.0)"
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

    private fun listPlanetsCmd(source: CommandSourceStack): Int {
        val snap = PlanetsRuntime.snapshotCache.snapshot()
        val enabled = SecurityLawConfig.from(DynamicParameterRegistry.snapshot()).orbitalSecurityEnabled
        val msg = buildString {
            append("[행성 보안] 궤도 보안 체계: ${if (enabled) "활성(ON)" else "비활성(OFF — CBT/시즌1 모드)"}")
            append("\n - 모선 정박 행성: ${snap.orbitedPlanetKey ?: "미배치"} (정박 행성 자동 1.0 / 모선 내부 상시 1.0)")
            if (snap.planetsByKey.isEmpty()) {
                append("\n - 등록된 행성이 없습니다.")
            } else {
                for (p in snap.planetsByKey.values.sortedByDescending { it.baseSecurityMilli }) {
                    val isOrbited = p.planetKey == snap.orbitedPlanetKey || p.dimensionId == snap.orbitedDimensionId
                    val eff = if (isOrbited) 1000 else p.baseSecurityMilli
                    append("\n - [${p.planetKey}] ${p.displayName} (${p.dimensionId}) | ${p.resourceTier} | 보안 ${String.format("%.1f", eff / 1000.0)}${if (isOrbited) " ★모선 정박" else ""}")
                }
            }
        }
        source.sendSuccess({ Component.literal(msg).withStyle(ChatFormatting.AQUA) }, false)
        return 1
    }

    private fun currentPlanetInfoCmd(source: CommandSourceStack): Int {
        val player = source.player ?: return listPlanetsCmd(source)
        val dimId = player.level().dimension().identifier().toString()
        val sec = PlanetsRuntime.evaluator.resolveSecurityAt(dimId, player.x, player.y, player.z)
        source.sendSuccess(
            {
                Component.literal(
                    "[행성 보안] 현재 위치: $dimId | 등급: ${String.format("%.1f", sec.effectiveSecurityMilli / 1000.0)} (${sec.tier}) | 궤도공간=${sec.isOrbitalSpace}"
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
        val msg = "[보안 사무소] 개인 보안 등급: ${String.format("%.1f", st.standingMilli / 1000.0)}\n" +
            " - 안전핀: ${if (st.safetyPinEnabled) "ON (오발 보호)" else "OFF (선제 공격 가능)"}\n" +
            " - 접근 금지 구역: ${bannedFrom?.let { "${String.format("%.1f", it / 1000.0)}+" } ?: "없음"}\n" +
            " - 상태: 수배=${st.isOutlaw} | 모선적대=${st.isMothershipHostile} | 모선의전사=${st.hasActiveEnlistmentPass} | 거래제재=${st.tradeSanctioned}"
        source.sendSuccess({ Component.literal(msg).withStyle(ChatFormatting.GOLD) }, false)
        return 1
    }

    private fun showLawsCmd(source: CommandSourceStack): Int {
        val law = SecurityLawConfig.from(DynamicParameterRegistry.snapshot())
        val msg = "[모선 보안 법률] 활성=${law.orbitalSecurityEnabled} | 고보안>=${law.highSecMinMilli / 1000.0} | 저보안>=${law.lowSecMinMilli / 1000.0} | 저보안WAR예외=${law.lowSecWarExempt} | 벌금기초=${law.fineBaseCoinsPer100Milli} (x${law.fineEscalationFactor}, 일일상한 ${law.fineDailyCapMilli / 1000.0}) | 입대한계=${law.enlistmentMinStandingMilli / 1000.0}"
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

    private fun cataclysmStatusCmd(source: CommandSourceStack): Int {
        if (!tryAcquirePlayerCooldown(source)) return 0
        val handle = DatabaseManager.handleOrNull() ?: return 0
        val player = source.player
        val server = source.server
        SuitCoreRuntime.ioScope.launch {
            try {
                val summary = CataclysmService(handle, PlanetsRuntime.snapshotCache).getActiveCampaignSummary()
                val msg = if (summary == null) {
                    "[대격변] 현재 활성 캠페인이 없습니다 (평시)."
                } else {
                    "[대격변] 시즌=${summary.seasonKey} | 상태=${summary.status} | 루트=${summary.selectedRouteKey ?: "미설정"} | 공작자금=${summary.rebelEscrowCoins} | 파괴된 보급거점=${summary.destroyedNodes}/${summary.totalNodes}"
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

    private fun selectRouteCmd(source: CommandSourceStack, routeKey: String): Int {
        if (!requireOrbitalSecurityEnabled(source)) return 0
        if (!tryAcquirePlayerCooldown(source)) return 0
        val actorUuid = SuitCommandAuthz.actorUuidOrNull(source) ?: run {
            source.sendFailure(Component.literal("[대격변] 관리자 권한으로만 공격 루트를 설정할 수 있습니다."))
            return 0
        }
        val handle = DatabaseManager.handleOrNull() ?: return 0
        val player = source.player
        val server = source.server
        SuitCoreRuntime.ioScope.launch {
            try {
                val res = CataclysmService(handle, PlanetsRuntime.snapshotCache).selectAttackRoute(routeKey)
                if (res.success) logger.info("Cataclysm attack route set to '{}' by operator {}", routeKey, actorUuid)
                val suffix = if (res.success) " (감사 사유 포함 2단계 확인은 /ops cataclysm route 사용 권장)" else ""
                sendAsyncFeedback(
                    server,
                    source,
                    player,
                    "[대격변] ${res.message}$suffix",
                    if (res.success) ChatFormatting.GOLD else ChatFormatting.RED
                )
            } catch (ce: CancellationException) {
                throw ce
            } catch (ex: Exception) {
                logger.error("Failed to select cataclysm route", ex)
                sendAsyncFeedback(server, source, player, "[대격변] 루트 설정 중 오류가 발생했습니다.", ChatFormatting.RED)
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
