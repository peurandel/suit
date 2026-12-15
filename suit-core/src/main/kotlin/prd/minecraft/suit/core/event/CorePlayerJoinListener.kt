package prd.minecraft.suit.core.event

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import net.fabricmc.fabric.api.message.v1.ServerMessageEvents
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents
import net.minecraft.ChatFormatting
import net.minecraft.network.chat.ChatType
import net.minecraft.network.chat.ClickEvent
import net.minecraft.network.chat.Component
import net.minecraft.network.chat.HoverEvent
import prd.minecraft.suit.core.SuitCoreRuntime
import prd.minecraft.suit.core.authz.AuthzSubject
import prd.minecraft.suit.core.authz.SuitAuthzEngine
import prd.minecraft.suit.core.chat.ChatAuditRuntime
import prd.minecraft.suit.core.command.PlayerSettingsStore
import prd.minecraft.suit.core.gui.SuitTelemetryApi
import prd.minecraft.suit.database.DatabaseManager
import prd.minecraft.suit.database.UserRepository
import prd.minecraft.suit.thread.ServerSessionGuard
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Core player join/disconnect listener (`INV-IDN-001`, `INV-THR-001 ~ 003`, `C-02` PROD fail-closed).
 * Publishes [PlayerJoinedEvent] and [PlayerDisconnectedEvent] on [SuitCoreRuntime.events] so
 * independent Service/Feature modules (`suit-social`, `suit-economy`) react without cross-module coupling.
 */
object CorePlayerJoinListener {
    private val registered = AtomicBoolean(false)

    fun register() {
        if (!registered.compareAndSet(false, true)) {
            return
        }
        ServerPlayConnectionEvents.JOIN.register { handler, _, server ->
            val player = handler.player
            val playerUuid = player.uuid
            val username = player.name.string

            val subj = AuthzSubject.user(playerUuid)
            if (!SuitAuthzEngine.check(subj, "server", "global", "staff_owner") &&
                SuitAuthzEngine.check(subj, "server", "global", "banned")
            ) {
                SuitCoreRuntime.logger.info("Blocking join for sanctioned player {} ({}) via server:global#banned", username, playerUuid)
                handler.disconnect(Component.literal("[Suit] 운영 정책에 따라 서버 이용이 제한되어 접속할 수 없습니다."))
                return@register
            }

            val joinEpoch = PlayerSettingsStore.onPlayerJoin(playerUuid)

            val handle = DatabaseManager.handleOrNull()
            if (handle == null) {
                if (SuitCoreRuntime.isProdMode) {
                    SuitCoreRuntime.logger.error(
                        "Rejecting player join for {} ({}) in PROD mode: database/module snapshots not ready (fail-closed, C-02)",
                        username, playerUuid
                    )
                    PlayerSettingsStore.onPlayerQuit(playerUuid)
                    handler.disconnect(
                        Component.literal("[Suit] 서버 데이터베이스 및 모듈 동기화가 완료되지 않았습니다. 잠시 후 다시 접속해 주세요.")
                    )
                    return@register
                }
                SuitCoreRuntime.events.postSync(PlayerJoinedEvent(server, player, playerUuid))
                SuitCoreRuntime.logger.debug("Skipping user join sync for {} ({}): database not ready", username, playerUuid)
                return@register
            }

            SuitCoreRuntime.events.postSync(PlayerJoinedEvent(server, player, playerUuid))

            if (SuitCoreRuntime.isShuttingDown) {
                return@register
            }

            // INV-THR-001: run PostgreSQL I/O on SuitCoreRuntime.ioScope, never on the Minecraft server thread.
            SuitCoreRuntime.ioScope.launch {
                try {
                    val user = UserRepository(handle).upsertOnJoin(playerUuid, username)
                    runCatching { PlayerSettingsStore.loadFromDatabase(handle, playerUuid, expectedEpoch = joinEpoch) }
                        .onFailure { ex ->
                            if (ex is CancellationException) throw ex
                            SuitCoreRuntime.logger.warn("Failed to load player_ui_settings on join for {}", playerUuid, ex)
                        }
                    // INV-THR-002 & INV-THR-003: re-enter server thread and revalidate exact player session.
                    ServerSessionGuard.runOnValidatedPlayer(server, playerUuid, player) { live ->
                        val headerText = if (user.isFirstJoin) {
                            "━━━ [Suit 궤도 네트워크] 첫 탑승을 환영합니다, ${user.username}! ━━━"
                        } else {
                            "━━━ [Suit 궤도 네트워크] 복귀를 환영합니다, ${user.username}! ━━━"
                        }
                        live.sendSystemMessage(SuitTelemetryApi.styled(headerText, SuitTelemetryApi.COLOR_PRIMARY).copy().withStyle(ChatFormatting.BOLD))
                        live.sendSystemMessage(
                            Component.literal("  현재 보유 크레딧: ${String.format("%,d", user.balance)} 코인")
                                .withStyle(ChatFormatting.GOLD)
                                .append(Component.literal("  |  도움말: /help").withStyle(ChatFormatting.GRAY))
                        )
                        val navBar = Component.literal("  바로가기: ")
                            .withStyle(ChatFormatting.GRAY)
                            .append(clickableChip("[메인 메뉴]", "/menu", "전체 시스템 메뉴 열기", ChatFormatting.AQUA))
                            .append(Component.literal(" "))
                            .append(clickableChip("[초보자 퀘스트]", "/quest", "진행 가능한 퀘스트 열기", ChatFormatting.GREEN))
                            .append(Component.literal(" "))
                            .append(clickableChip("[모선 허브]", "/hub", "모선 허브 및 보급소 열기", ChatFormatting.YELLOW))
                        live.sendSystemMessage(navBar)
                    }
                } catch (ex: CancellationException) {
                    throw ex
                } catch (ex: Exception) {
                    SuitCoreRuntime.logger.error("Failed to sync user join record for {} ({})", username, playerUuid, ex)
                }
            }
        }

        ServerPlayConnectionEvents.DISCONNECT.register { handler, server ->
            val player = handler.player
            prd.minecraft.suit.core.command.OpsConfirmRegistry.clearActor(player.uuid)
            PlayerSettingsStore.onPlayerQuit(player.uuid)
            SuitTelemetryApi.clearPlayer(player.uuid)
            SuitCoreRuntime.events.postSync(PlayerDisconnectedEvent(server, player, player.uuid))
        }

        ServerMessageEvents.ALLOW_CHAT_MESSAGE.register { _, sender, _ ->
            if (ChatAuditRuntime.isMuted(sender.uuid)) {
                sender.sendSystemMessage(Component.literal("[Suit] 현재 채팅 이용이 제한된 상태입니다."))
                false
            } else {
                true
            }
        }

        ServerMessageEvents.ALLOW_COMMAND_MESSAGE.register { _, source, _ ->
            val sender = source.player
            if (sender != null && ChatAuditRuntime.isMuted(sender.uuid)) {
                sender.sendSystemMessage(Component.literal("[Suit] 현재 채팅 이용이 제한된 상태입니다."))
                false
            } else {
                true
            }
        }

        ServerMessageEvents.COMMAND_MESSAGE.register { message, source, boundChatType ->
            // Player command broadcasts are routed through CHAT_MESSAGE as well; log console-originated /say or /me here (L-07).
            if (source.player == null) {
                val chatTypeKey = boundChatType.chatType().unwrapKey().orElse(null)
                if (chatTypeKey == ChatType.SAY_COMMAND || chatTypeKey == ChatType.EMOTE_COMMAND) {
                    ChatAuditRuntime.record(
                        channelType = "mc_command_console",
                        channelId = "mc:console",
                        senderUuid = null,
                        senderName = source.textName,
                        recipientUuid = null,
                        content = message.signedContent()
                    )
                }
            }
        }

        ServerMessageEvents.CHAT_MESSAGE.register { message, sender, boundChatType ->
            val chatTypeKey = boundChatType.chatType().unwrapKey().orElse(null)
            if (chatTypeKey == ChatType.CHAT ||
                chatTypeKey == ChatType.EMOTE_COMMAND ||
                chatTypeKey == ChatType.SAY_COMMAND
            ) {
                ChatAuditRuntime.record(
                    channelType = "mc_public",
                    channelId = "mc:public",
                    senderUuid = sender.uuid,
                    senderName = sender.scoreboardName,
                    recipientUuid = null,
                    content = message.signedContent()
                )
            }
        }

        // L-4 / INV-MOD-001: Clear PvP combat tag on confirmed death in suit-core so suit-zone works without suit-exosuit.
        net.fabricmc.fabric.api.entity.event.v1.ServerLivingEntityEvents.AFTER_DEATH.register { entity, _ ->
            if (entity is net.minecraft.server.level.ServerPlayer) {
                prd.minecraft.suit.core.combat.CombatTagTracker.clearPlayer(entity.uuid)
            }
        }
    }

    private fun clickableChip(
        label: String,
        command: String,
        hover: String,
        color: ChatFormatting
    ): Component = Component.literal(label).withStyle { style ->
        style.withColor(color)
            .withBold(true)
            .withClickEvent(ClickEvent.RunCommand(command))
            .withHoverEvent(HoverEvent.ShowText(Component.literal(hover)))
    }
}
