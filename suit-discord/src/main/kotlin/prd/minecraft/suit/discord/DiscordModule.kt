package prd.minecraft.suit.discord

import com.fasterxml.jackson.databind.ObjectMapper
import com.mojang.brigadier.CommandDispatcher
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import net.minecraft.ChatFormatting
import net.minecraft.commands.CommandSourceStack
import net.minecraft.commands.Commands
import net.minecraft.network.chat.ClickEvent
import net.minecraft.network.chat.Component
import net.minecraft.network.chat.Style
import net.minecraft.server.MinecraftServer
import org.slf4j.LoggerFactory
import prd.minecraft.suit.core.CoreModuleBootstrap
import prd.minecraft.suit.core.SuitCoreRuntime
import prd.minecraft.suit.core.combat.CombatTagTracker
import prd.minecraft.suit.core.command.CommandCooldownThrottle
import prd.minecraft.suit.core.command.HelpTopic
import prd.minecraft.suit.core.command.SuitCommandRegistry
import prd.minecraft.suit.core.module.ModuleMigrationSpec
import prd.minecraft.suit.core.module.ModuleTier
import prd.minecraft.suit.core.module.SuitModuleBootstrap
import prd.minecraft.suit.core.module.SuitModuleContext
import prd.minecraft.suit.core.module.registerCapability
import prd.minecraft.suit.core.persistence.EconomyAnomalyAlert
import prd.minecraft.suit.core.persistence.OpsEconomyAnomalySink
import prd.minecraft.suit.core.persistence.StaleDeliveryAlertSink
import prd.minecraft.suit.core.persistence.StaleDeliveryEntry
import prd.minecraft.suit.database.DatabaseHandle
import prd.minecraft.suit.database.DatabaseManager
import prd.minecraft.suit.thread.ServerSessionGuard
import java.util.concurrent.atomic.AtomicReference

object DiscordModule {
    const val MODULE_ID: String = "suit-discord"

    val requiredModules: List<String> = listOf(CoreModuleBootstrap.MODULE_ID)

    val MIGRATION_SPEC = ModuleMigrationSpec(
        moduleId = MODULE_ID,
        historyTable = "flyway_history_discord",
        location = "classpath:db/migration/discord",
        legacyBaselineVersion = null,
        requiredLegacyTables = emptyList()
    )
}

object DiscordRuntime {
    private val logger = LoggerFactory.getLogger(DiscordRuntime::class.java)
    private val outboxJob = AtomicReference<Job?>(null)

    fun startIfTokenConfigured(
        botToken: String? = System.getenv("SUIT_DISCORD_BOT_TOKEN")
    ): Boolean {
        val token = botToken?.trim()?.takeIf { it.isNotEmpty() } ?: run {
            logger.info("SUIT_DISCORD_BOT_TOKEN not set; :suit-discord outbox worker remains safely disabled.")
            return false
        }
        val handle = DatabaseManager.handleOrNull() ?: return false
        val worker = DiscordOutboxWorker(handle, DiscordRestClient(token))
        val job = SuitCoreRuntime.ioScope.launch {
            var cycle = 0
            while (isActive && !SuitCoreRuntime.isShuttingDown) {
                try {
                    if (cycle % 30 == 0) {
                        worker.recoverStuckSending()
                    }
                    worker.drainBatch(10)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (ex: Exception) {
                    logger.warn("Discord outbox drain cycle error", ex)
                }
                cycle++
                delay(2_000L)
            }
        }
        outboxJob.getAndSet(job)?.cancel()
        return true
    }

    fun stop() {
        outboxJob.getAndSet(null)?.cancel()
    }
}

object DiscordCommand {
    private val logger = LoggerFactory.getLogger(DiscordCommand::class.java)
    internal val cooldown = CommandCooldownThrottle(cooldownMs = 1_000L)

    private fun tryAcquirePlayerCooldown(source: CommandSourceStack): Boolean {
        val player = source.player ?: return true
        val wait = cooldown.tryAcquire(player.uuid)
        if (wait > 0L) {
            source.sendFailure(Component.literal("[디스코드] 잠시 후 다시 시도하세요."))
            return false
        }
        return true
    }

    fun register(dispatcher: CommandDispatcher<CommandSourceStack>) {
        dispatcher.register(
            Commands.literal("discord")
                .executes { ctx -> executeStatus(ctx.source) }
                .then(
                    Commands.literal("link")
                        .executes { ctx -> executeLink(ctx.source) }
                )
                .then(
                    Commands.literal("status")
                        .executes { ctx -> executeStatus(ctx.source) }
                )
                .then(
                    Commands.literal("unlink")
                        .executes { ctx -> executeUnlink(ctx.source) }
                )
                .then(
                    Commands.literal("help")
                        .executes { ctx ->
                            SuitCommandRegistry.showHelpTopic(ctx.source, "discord")
                            1
                        }
                )
        )
        SuitCommandRegistry.registerHelpTopic(
            HelpTopic(
                topic = "discord",
                title = "Discord 계정 연동 (/discord)",
                summary = "1:1 OTP 코드로 마인크래프트 계정과 Discord 계정을 연동하고 상태를 관리합니다.",
                examples = listOf(
                    "/discord" to "현재 Discord 연동 상태 조회",
                    "/discord link" to "5분 유효 1회용 OTP 연동 코드 발급",
                    "/discord status" to "현재 연동 상태 조회",
                    "/discord unlink" to "Discord 계정 연동 해제"
                )
            )
        )
    }

    private fun executeLink(source: CommandSourceStack): Int {
        if (!tryAcquirePlayerCooldown(source)) return 0
        val player = source.player ?: run {
            source.sendFailure(Component.literal("[디스코드] 플레이어만 연동 코드를 발급할 수 있습니다."))
            return 0
        }
        val handle = DatabaseManager.handleOrNull() ?: run {
            source.sendFailure(Component.literal("[디스코드] 데이터베이스가 초기화되지 않았습니다."))
            return 0
        }
        val server = source.server
        val playerUuid = player.uuid
        SuitCoreRuntime.ioScope.launch {
            try {
                val res = DiscordAccountLinkService(handle).issueOtpChallenge(playerUuid)
                ServerSessionGuard.runOnValidatedPlayer(server, playerUuid, player) { live ->
                    val issuedCode = res.code
                    if (res.success && issuedCode != null) {
                        val copyBtn = Component.literal("[코드 복사: $issuedCode]")
                            .withStyle(
                                Style.EMPTY
                                    .withColor(ChatFormatting.GREEN)
                                    .withUnderlined(true)
                                    .withClickEvent(ClickEvent.CopyToClipboard(issuedCode))
                            )
                        live.sendSystemMessage(
                            Component.literal("[디스코드] 5분간 유효한 연동 코드가 발급되었습니다. ")
                                .withStyle(ChatFormatting.AQUA)
                                .append(copyBtn)
                                .append(Component.literal(" (디스코드 봇 /link 에 입력)").withStyle(ChatFormatting.GRAY))
                        )
                    } else {
                        live.sendSystemMessage(Component.literal("[디스코드] ${res.message}").withStyle(ChatFormatting.RED))
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (ex: Exception) {
                logger.error("Failed to issue Discord OTP challenge for {}", playerUuid, ex)
                ServerSessionGuard.runOnValidatedPlayer(server, playerUuid, player) { live ->
                    live.sendSystemMessage(
                        Component.literal("[디스코드] 연동 코드 발급 중 오류가 발생했습니다. 잠시 후 다시 시도하세요.")
                            .withStyle(ChatFormatting.RED)
                    )
                }
            }
        }
        return 1
    }

    private fun executeStatus(source: CommandSourceStack): Int {
        if (!tryAcquirePlayerCooldown(source)) return 0
        val player = source.player ?: run {
            source.sendFailure(Component.literal("[디스코드] 플레이어만 연동 상태를 조회할 수 있습니다."))
            return 0
        }
        val handle = DatabaseManager.handleOrNull() ?: run {
            source.sendFailure(Component.literal("[디스코드] 데이터베이스가 초기화되지 않았습니다."))
            return 0
        }
        val server = source.server
        val playerUuid = player.uuid
        SuitCoreRuntime.ioScope.launch {
            try {
                val linked = DiscordAccountLinkService(handle).findDiscordIdByMinecraftUuid(playerUuid)
                ServerSessionGuard.runOnValidatedPlayer(server, playerUuid, player) { live ->
                    if (linked != null) {
                        live.sendSystemMessage(
                            Component.literal("[디스코드] 연동된 계정 ID: $linked").withStyle(ChatFormatting.GREEN)
                        )
                    } else {
                        val linkBtn = Component.literal("[연동 코드 발급]")
                            .withStyle(
                                Style.EMPTY
                                    .withColor(ChatFormatting.AQUA)
                                    .withBold(true)
                                    .withClickEvent(ClickEvent.RunCommand("/discord link"))
                            )
                        live.sendSystemMessage(
                            Component.literal("[디스코드] 연동된 계정이 없습니다. ")
                                .withStyle(ChatFormatting.YELLOW)
                                .append(linkBtn)
                        )
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (ex: Exception) {
                logger.error("Failed to query Discord link status for {}", playerUuid, ex)
                ServerSessionGuard.runOnValidatedPlayer(server, playerUuid, player) { live ->
                    live.sendSystemMessage(
                        Component.literal("[디스코드] 연동 상태 조회 중 오류가 발생했습니다.")
                            .withStyle(ChatFormatting.RED)
                    )
                }
            }
        }
        return 1
    }

    private fun executeUnlink(source: CommandSourceStack): Int {
        if (!tryAcquirePlayerCooldown(source)) return 0
        val player = source.player ?: run {
            source.sendFailure(Component.literal("[디스코드] 플레이어만 연동을 해제할 수 있습니다."))
            return 0
        }
        val handle = DatabaseManager.handleOrNull() ?: run {
            source.sendFailure(Component.literal("[디스코드] 데이터베이스가 초기화되지 않았습니다."))
            return 0
        }
        val server = source.server
        val playerUuid = player.uuid
        SuitCoreRuntime.ioScope.launch {
            try {
                val (ok, msg) = DiscordAccountLinkService(handle).unlinkAccount(playerUuid)
                ServerSessionGuard.runOnValidatedPlayer(server, playerUuid, player) { live ->
                    val color = if (ok) ChatFormatting.YELLOW else ChatFormatting.RED
                    live.sendSystemMessage(Component.literal("[디스코드] $msg").withStyle(color))
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (ex: Exception) {
                logger.error("Failed to unlink Discord account for {}", playerUuid, ex)
                ServerSessionGuard.runOnValidatedPlayer(server, playerUuid, player) { live ->
                    live.sendSystemMessage(
                        Component.literal("[디스코드] 연동 해제 중 오류가 발생했습니다.")
                            .withStyle(ChatFormatting.RED)
                    )
                }
            }
        }
        return 1
    }
}

internal class StaleDeliveryAlertDeduplicator(
    private val remindIntervalMs: Long = REMIND_INTERVAL_MS,
    private val nowProvider: () -> Long = CombatTagTracker::monotonicMillis
) {
    private val lastAlertedAtByDomain = HashMap<String, MutableMap<String, Long>>()

    // shortcut: StaleDeliveryMonitor skips sink calls on empty sweeps, so a lone resolved key clears on next non-empty sweep or 60m TTL.
    @Synchronized
    fun selectDueEntries(domain: String, entries: List<StaleDeliveryEntry>): List<StaleDeliveryEntry> {
        val nowMs = nowProvider()
        if (entries.isEmpty()) {
            lastAlertedAtByDomain.remove(domain)
            return emptyList()
        }
        val seen = lastAlertedAtByDomain[domain]
        val currentKeys = HashSet<String>(entries.size * 2)
        val due = ArrayList<StaleDeliveryEntry>()
        for (entry in entries) {
            val key = entry.recordKey ?: entry.summary
            if (!currentKeys.add(key)) continue
            val last = seen?.get(key)
            if (last == null || (nowMs - last) !in 0L until remindIntervalMs) {
                due.add(entry)
            }
        }
        if (seen != null) {
            seen.keys.retainAll(currentKeys)
            if (seen.isEmpty()) {
                lastAlertedAtByDomain.remove(domain)
            }
        }
        return due
    }

    @Synchronized
    fun recordAlerted(domain: String, entries: List<StaleDeliveryEntry>) {
        if (entries.isEmpty()) return
        val nowMs = nowProvider()
        val seen = lastAlertedAtByDomain.computeIfAbsent(domain) { HashMap() }
        for (entry in entries) {
            seen[entry.recordKey ?: entry.summary] = nowMs
        }
    }

    @Synchronized
    fun clear() {
        lastAlertedAtByDomain.clear()
    }

    companion object {
        const val REMIND_INTERVAL_MS: Long = 3_600_000L
    }
}

internal fun createStaleDeliveryAlertSink(
    alertChannelId: String?,
    deduplicator: StaleDeliveryAlertDeduplicator = StaleDeliveryAlertDeduplicator(),
    handleProvider: () -> DatabaseHandle? = DatabaseManager::handleOrNull,
    mapper: ObjectMapper = ObjectMapper()
): StaleDeliveryAlertSink = object : StaleDeliveryAlertSink {
    override suspend fun onStaleDeliveriesDetected(
        domain: String,
        thresholdMinutes: Long,
        entries: List<StaleDeliveryEntry>
    ) {
        val channel = alertChannelId ?: return
        val handle = handleProvider() ?: return
        val due = deduplicator.selectDueEntries(domain, entries)
        if (due.isEmpty()) return
        val payload = mapper.writeValueAsString(
            mapOf(
                "content" to "[ALERT] Stale DELIVERING detected in `$domain` (>=${thresholdMinutes}m): ${due.size} new/reminder (${entries.size} total)".take(1900),
                "allowed_mentions" to mapOf("parse" to emptyList<String>())
            )
        )
        DiscordOutboxWorker.enqueue(
            db = handle,
            routeBucket = "channel-msg:$channel",
            httpMethod = "POST",
            endpointPath = "/channels/$channel/messages",
            payloadJson = payload
        )
        deduplicator.recordAlerted(domain, due)
    }
}

class DiscordModuleBootstrap : SuitModuleBootstrap {
    override val moduleId: String = DiscordModule.MODULE_ID
    override val tier: ModuleTier = ModuleTier.SERVICE
    override val requiredModules: List<String> = DiscordModule.requiredModules
    override val migrationSpec: ModuleMigrationSpec = DiscordModule.MIGRATION_SPEC
    override val failClosedInProdOnPreloadFailure: Boolean = false

    private val staleAlertDeduplicator = StaleDeliveryAlertDeduplicator()

    override fun onInitialize(context: SuitModuleContext) {
        val botTokenConfigured = !System.getenv("SUIT_DISCORD_BOT_TOKEN")?.trim().isNullOrEmpty()
        val rawAlertChannelId = System.getenv("SUIT_DISCORD_STAFF_ALERT_CHANNEL_ID")?.trim()?.takeIf { it.isNotEmpty() }
        val alertChannelId = if (botTokenConfigured) rawAlertChannelId else null
        val alertMapper = ObjectMapper()
        context.capabilities.registerCapability<StaleDeliveryAlertSink>(
            createStaleDeliveryAlertSink(alertChannelId, staleAlertDeduplicator, mapper = alertMapper)
        )
        context.capabilities.registerCapability<OpsEconomyAnomalySink>(object : OpsEconomyAnomalySink {
            override suspend fun onAnomaliesDetected(alerts: List<EconomyAnomalyAlert>) {
                val channel = alertChannelId ?: return
                val handle = DatabaseManager.handleOrNull() ?: return
                if (alerts.isEmpty()) return
                val body = buildString {
                    append("[ECONOMY ANOMALY] 경제 이상 징후 ${alerts.size}건 탐지 (경보 전용 — 자동 제재 없음):")
                    for (alert in alerts) {
                        append("\n- [${alert.severity}/${alert.ruleId}] ${alert.summary}")
                        if (alert.details.isNotBlank()) {
                            append(" (${alert.details.take(180)})")
                        }
                    }
                }.take(1900)
                val payload = alertMapper.writeValueAsString(
                    mapOf(
                        "content" to body,
                        "allowed_mentions" to mapOf("parse" to emptyList<String>())
                    )
                )
                DiscordOutboxWorker.enqueue(
                    db = handle,
                    routeBucket = "channel-msg:$channel",
                    httpMethod = "POST",
                    endpointPath = "/channels/$channel/messages",
                    payloadJson = payload
                )
            }
        })
        context.events.subscribeAsync<prd.minecraft.suit.core.event.CouncilProposalAwaitingOpsReviewEvent> { ev ->
            val channel = alertChannelId ?: return@subscribeAsync
            val handle = DatabaseManager.handleOrNull() ?: return@subscribeAsync
            val payload = alertMapper.writeValueAsString(
                mapOf(
                    "content" to "[COUNCIL REVIEW] 보안 법률 개정 가결 (`${ev.proposalId}`): **${ev.title}**\nPayload: `${ev.payloadJson.take(1200)}`\n인게임 `/ops council pending`으로 검토 후 수동 반영하세요.".take(1900),
                    "allowed_mentions" to mapOf("parse" to emptyList<String>())
                )
            )
            DiscordOutboxWorker.enqueue(
                db = handle,
                routeBucket = "channel-msg:$channel",
                httpMethod = "POST",
                endpointPath = "/channels/$channel/messages",
                payloadJson = payload
            )
        }
        context.events.subscribeAsync<prd.minecraft.suit.core.event.CataclysmEligibilityReachedEvent> { ev ->
            val channel = alertChannelId ?: return@subscribeAsync
            val handle = DatabaseManager.handleOrNull() ?: return@subscribeAsync
            val payload = alertMapper.writeValueAsString(
                mapOf(
                    "content" to "[CATACLYSM ELIGIBLE] 대격변 발동 조건 충족 (`${ev.seasonKey}`): ${ev.satisfiedCriteriaSummary}\n운영자 선언 대기: `/ops cataclysm declare <reason>`".take(1900),
                    "allowed_mentions" to mapOf("parse" to emptyList<String>())
                )
            )
            DiscordOutboxWorker.enqueue(
                db = handle,
                routeBucket = "channel-msg:$channel",
                httpMethod = "POST",
                endpointPath = "/channels/$channel/messages",
                payloadJson = payload
            )
        }
        context.events.subscribeAsync<prd.minecraft.suit.core.event.OrbitalExecutionEvasionDetectedEvent> { ev ->
            val channel = alertChannelId ?: return@subscribeAsync
            val handle = DatabaseManager.handleOrNull() ?: return@subscribeAsync
            val payload = alertMapper.writeValueAsString(
                mapOf(
                    "content" to "[ORBITAL EVASION] 궤도 처형 회피 감지 (자동 밴 없음 — 재접속 강제 처형 영장 발부): target=`${ev.targetUuid}`, dim=`${ev.lastDimensionId}`, reason=`${ev.reason}`. 반복 악용 시 운영진 기간 밴(`/ops sanction`)을 검토하세요.".take(1900),
                    "allowed_mentions" to mapOf("parse" to emptyList<String>())
                )
            )
            DiscordOutboxWorker.enqueue(
                db = handle,
                routeBucket = "channel-msg:$channel",
                httpMethod = "POST",
                endpointPath = "/channels/$channel/messages",
                payloadJson = payload
            )
        }
    }

    override fun onRegisterCommands(
        dispatcher: CommandDispatcher<CommandSourceStack>,
        context: SuitModuleContext
    ) {
        DiscordCommand.register(dispatcher)
        prd.minecraft.suit.core.command.SuitCommandRegistry.registerMenuEntry(
            prd.minecraft.suit.core.command.MenuEntry(
                id = "discord",
                label = "Discord 연동 (/discord)",
                description = "1:1 OTP 계정 연동 및 상태 확인",
                icon = { net.minecraft.world.item.Items.BELL },
                order = 80,
                onClick = { p ->
                    p.sendSystemMessage(
                        net.minecraft.network.chat.Component.literal("[Discord] /discord link | status | unlink 명령을 사용하세요.")
                            .withStyle(net.minecraft.ChatFormatting.AQUA)
                    )
                }
            )
        )
    }

    override fun onServerStarted(server: MinecraftServer, context: SuitModuleContext) {
        DiscordRuntime.startIfTokenConfigured()
    }

    override fun onServerStoppingBeforeDrain(server: MinecraftServer, context: SuitModuleContext) {
        DiscordRuntime.stop()
        staleAlertDeduplicator.clear()
    }
}
