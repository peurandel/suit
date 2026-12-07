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
import net.minecraft.network.chat.Component
import net.minecraft.server.MinecraftServer
import org.slf4j.LoggerFactory
import prd.minecraft.suit.core.CoreModuleBootstrap
import prd.minecraft.suit.core.SuitCoreRuntime
import prd.minecraft.suit.core.module.ModuleMigrationSpec
import prd.minecraft.suit.core.module.ModuleTier
import prd.minecraft.suit.core.module.SuitModuleBootstrap
import prd.minecraft.suit.core.module.SuitModuleContext
import prd.minecraft.suit.core.module.registerCapability
import prd.minecraft.suit.core.persistence.StaleDeliveryAlertSink
import prd.minecraft.suit.core.persistence.StaleDeliveryEntry
import prd.minecraft.suit.database.DatabaseManager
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
    private val restClientRef = AtomicReference<DiscordRestClient?>(null)

    fun startIfTokenConfigured(
        botToken: String? = System.getenv("SUIT_DISCORD_BOT_TOKEN")
    ): Boolean {
        val token = botToken?.trim()?.takeIf { it.isNotEmpty() } ?: run {
            logger.info("SUIT_DISCORD_BOT_TOKEN not set; :suit-discord outbox worker remains safely disabled.")
            return false
        }
        val handle = DatabaseManager.handleOrNull() ?: return false
        val client = DiscordRestClient(token)
        val worker = DiscordOutboxWorker(handle, client)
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
        closeClientAsync(restClientRef.getAndSet(client))
        return true
    }

    fun stop() {
        outboxJob.getAndSet(null)?.cancel()
        closeClientAsync(restClientRef.getAndSet(null))
    }

    private fun closeClientAsync(client: DiscordRestClient?) {
        if (client == null) return
        client.shutdownNow()
        Thread({ runCatching { client.close() } }, "suit-discord-http-close")
            .apply { isDaemon = true }
            .start()
    }
}

object DiscordCommand {
    private val logger = LoggerFactory.getLogger(DiscordCommand::class.java)
    internal val cooldown = prd.minecraft.suit.core.command.CommandCooldownThrottle(1_000L)

    fun register(dispatcher: CommandDispatcher<CommandSourceStack>) {
        dispatcher.register(
            Commands.literal("discord")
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
        )
    }

    private fun acquirePlayerAndDb(source: CommandSourceStack): Pair<net.minecraft.server.level.ServerPlayer, prd.minecraft.suit.database.DatabaseHandle>? {
        val player = source.player ?: run {
            source.sendFailure(Component.literal("[Discord] 플레이어만 사용할 수 있습니다."))
            return null
        }
        val wait = cooldown.tryAcquire(player.uuid)
        if (wait > 0L) {
            source.sendFailure(Component.literal("[Discord] 잠시 후 다시 시도하세요. (${(wait + 999L) / 1000L}초 대기)"))
            return null
        }
        val handle = DatabaseManager.handleOrNull() ?: run {
            source.sendFailure(Component.literal("[Discord] DB가 초기화되지 않았습니다."))
            return null
        }
        return player to handle
    }

    private fun executeLink(source: CommandSourceStack): Int {
        val (player, handle) = acquirePlayerAndDb(source) ?: return 0
        val playerUuid = player.uuid
        val server = source.server
        SuitCoreRuntime.ioScope.launch {
            try {
                val res = DiscordAccountLinkService(handle).issueOtpChallenge(playerUuid)
                prd.minecraft.suit.thread.ServerSessionGuard.runOnValidatedPlayer(server, playerUuid, player) { livePlayer ->
                    livePlayer.sendSystemMessage(
                        Component.literal("[Discord] ${res.message}")
                            .withStyle(if (res.success) ChatFormatting.AQUA else ChatFormatting.RED)
                    )
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (ex: Exception) {
                logger.error("Failed to issue Discord link OTP for {}", playerUuid, ex)
                prd.minecraft.suit.thread.ServerSessionGuard.runOnValidatedPlayer(server, playerUuid, player) { livePlayer ->
                    livePlayer.sendSystemMessage(Component.literal("[Discord] 연동 코드 발급 중 오류가 발생했습니다.").withStyle(ChatFormatting.RED))
                }
            }
        }
        return 1
    }

    private fun executeStatus(source: CommandSourceStack): Int {
        val (player, handle) = acquirePlayerAndDb(source) ?: return 0
        val playerUuid = player.uuid
        val server = source.server
        SuitCoreRuntime.ioScope.launch {
            try {
                val linked = DiscordAccountLinkService(handle).findDiscordIdByMinecraftUuid(playerUuid)
                prd.minecraft.suit.thread.ServerSessionGuard.runOnValidatedPlayer(server, playerUuid, player) { livePlayer ->
                    val msg = if (linked != null) "[Discord] 연동된 Discord ID: $linked" else "[Discord] 연동된 계정이 없습니다 (/discord link)."
                    livePlayer.sendSystemMessage(Component.literal(msg).withStyle(ChatFormatting.YELLOW))
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (ex: Exception) {
                logger.error("Failed to query Discord link status for {}", playerUuid, ex)
                prd.minecraft.suit.thread.ServerSessionGuard.runOnValidatedPlayer(server, playerUuid, player) { livePlayer ->
                    livePlayer.sendSystemMessage(Component.literal("[Discord] 연동 상태 조회 중 오류가 발생했습니다.").withStyle(ChatFormatting.RED))
                }
            }
        }
        return 1
    }

    private fun executeUnlink(source: CommandSourceStack): Int {
        val (player, handle) = acquirePlayerAndDb(source) ?: return 0
        val playerUuid = player.uuid
        val server = source.server
        SuitCoreRuntime.ioScope.launch {
            try {
                val (ok, msg) = DiscordAccountLinkService(handle).unlinkAccount(playerUuid)
                prd.minecraft.suit.thread.ServerSessionGuard.runOnValidatedPlayer(server, playerUuid, player) { livePlayer ->
                    livePlayer.sendSystemMessage(
                        Component.literal("[Discord] $msg")
                            .withStyle(if (ok) ChatFormatting.YELLOW else ChatFormatting.RED)
                    )
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (ex: Exception) {
                logger.error("Failed to unlink Discord account for {}", playerUuid, ex)
                prd.minecraft.suit.thread.ServerSessionGuard.runOnValidatedPlayer(server, playerUuid, player) { livePlayer ->
                    livePlayer.sendSystemMessage(Component.literal("[Discord] 연동 해제 중 오류가 발생했습니다.").withStyle(ChatFormatting.RED))
                }
            }
        }
        return 1
    }
}

class DiscordModuleBootstrap : SuitModuleBootstrap {
    override val moduleId: String = DiscordModule.MODULE_ID
    override val tier: ModuleTier = ModuleTier.SERVICE
    override val requiredModules: List<String> = DiscordModule.requiredModules
    override val migrationSpec: ModuleMigrationSpec = DiscordModule.MIGRATION_SPEC
    override val failClosedInProdOnPreloadFailure: Boolean = false

    override fun onInitialize(context: SuitModuleContext) {
        val alertChannelId = System.getenv("SUIT_DISCORD_STAFF_ALERT_CHANNEL_ID")?.trim()?.takeIf { it.isNotEmpty() }
        val alertMapper = ObjectMapper()
        context.capabilities.registerCapability<StaleDeliveryAlertSink>(object : StaleDeliveryAlertSink {
            override suspend fun onStaleDeliveriesDetected(
                domain: String,
                thresholdMinutes: Long,
                entries: List<StaleDeliveryEntry>
            ) {
                val channel = alertChannelId ?: return
                val handle = DatabaseManager.handleOrNull() ?: return
                val payload = alertMapper.writeValueAsString(
                    mapOf("content" to "[ALERT] Stale DELIVERING detected in `$domain` (>=${thresholdMinutes}m): ${entries.size} row(s)".take(1900))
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
    }

    override fun onRegisterCommands(
        dispatcher: CommandDispatcher<CommandSourceStack>,
        context: SuitModuleContext
    ) {
        DiscordCommand.register(dispatcher)
        prd.minecraft.suit.core.command.SuitCommandRegistry.registerHelpTopic(
            prd.minecraft.suit.core.command.HelpTopic(
                topic = "discord",
                title = "Discord 계정 연동 (/discord)",
                summary = "1:1 OTP 코드로 마인크래프트 계정과 Discord를 연동합니다.",
                examples = listOf(
                    "/discord link" to "1회용 OTP 연동 코드 발급",
                    "/discord status" to "현재 연동 상태 조회",
                    "/discord unlink" to "Discord 계정 연동 해제"
                )
            )
        )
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
    }
}
