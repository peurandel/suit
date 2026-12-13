package prd.minecraft.suit.core.event

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import net.fabricmc.fabric.api.message.v1.ServerMessageEvents
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents
import net.minecraft.network.chat.ChatType
import net.minecraft.network.chat.Component
import prd.minecraft.suit.core.SuitCoreRuntime
import prd.minecraft.suit.core.authz.AuthzSubject
import prd.minecraft.suit.core.authz.SuitAuthzEngine
import prd.minecraft.suit.core.chat.ChatAuditRuntime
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

            if (SuitAuthzEngine.check(AuthzSubject.user(playerUuid), "server", "global", "banned")) {
                SuitCoreRuntime.logger.info("Blocking join for sanctioned player {} ({}) via server:global#banned", username, playerUuid)
                handler.disconnect(Component.literal("[Suit] 시스템 제재(SYSTEM_BAN)로 인해 서버 접속이 차단되었습니다."))
                return@register
            }

            val handle = DatabaseManager.handleOrNull()
            if (handle == null) {
                if (SuitCoreRuntime.isProdMode) {
                    SuitCoreRuntime.logger.error(
                        "Rejecting player join for {} ({}) in PROD mode: database/module snapshots not ready (fail-closed, C-02)",
                        username, playerUuid
                    )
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
                    // INV-THR-002 & INV-THR-003: re-enter server thread and revalidate exact player session.
                    ServerSessionGuard.runOnValidatedPlayer(server, playerUuid, player) {
                        val message = if (user.isFirstJoin) {
                            "[Suit] 환영합니다, ${user.username}! 계정이 등록되었습니다. (잔고: ${user.balance})"
                        } else {
                            "[Suit] 다시 오신 것을 환영합니다, ${user.username}! (잔고: ${user.balance})"
                        }
                        player.sendSystemMessage(Component.literal(message))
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
            prd.minecraft.suit.core.command.PlayerSettingsStore.remove(player.uuid)
            SuitCoreRuntime.events.postSync(PlayerDisconnectedEvent(server, player, player.uuid))
        }

        ServerMessageEvents.ALLOW_CHAT_MESSAGE.register { _, sender, _ ->
            if (ChatAuditRuntime.isMuted(sender.uuid)) {
                sender.sendSystemMessage(Component.literal("[Suit] 채팅 제한(CHAT_MUTE) 상태에서는 채팅을 보낼 수 없습니다."))
                false
            } else {
                true
            }
        }

        ServerMessageEvents.ALLOW_COMMAND_MESSAGE.register { _, source, _ ->
            val sender = source.player
            if (sender != null && ChatAuditRuntime.isMuted(sender.uuid)) {
                sender.sendSystemMessage(Component.literal("[Suit] 채팅 제한(CHAT_MUTE) 상태에서는 채팅을 보낼 수 없습니다."))
                false
            } else {
                true
            }
        }

        ServerMessageEvents.CHAT_MESSAGE.register { message, sender, boundChatType ->
            if (boundChatType.chatType().unwrapKey().orElse(null) == ChatType.CHAT) {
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
}
