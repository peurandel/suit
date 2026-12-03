package prd.minecraft.suit.event

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents
import net.minecraft.network.chat.Component
import prd.minecraft.suit.Suit
import prd.minecraft.suit.bazaar.BazaarCoordinator
import prd.minecraft.suit.database.DatabaseManager
import prd.minecraft.suit.database.UserRepository
import prd.minecraft.suit.social.SocialRuntime

object PlayerJoinListener {
    fun register() {
        ServerPlayConnectionEvents.JOIN.register { handler, _, server ->
            val player = handler.player
            // INV-IDN-001: derive actor UUID solely from authenticated server-side player.
            val playerUuid = player.uuid
            val username = player.name.string

            SocialRuntime.partyManager.onPlayerReconnect(playerUuid)

            val handle = DatabaseManager.handleOrNull()
            if (handle == null) {
                if (Suit.isProdMode) {
                    Suit.logger.error(
                        "Rejecting player join for {} ({}) in PROD mode: database/zone snapshots not ready (fail-closed, C-02)",
                        username, playerUuid
                    )
                    handler.disconnect(
                        Component.literal("[Suit] 서버 데이터베이스 및 보호구역 동기화가 완료되지 않았습니다. 잠시 후 다시 접속해 주세요.")
                    )
                    return@register
                }
                Suit.logger.debug("Skipping user join sync for {} ({}): database not ready", username, playerUuid)
                return@register
            }

            // INV-THR-001: run PostgreSQL I/O on Suit.ioScope, never on the Minecraft server thread.
            Suit.ioScope.launch {
                try {
                    val user = UserRepository(handle).upsertOnJoin(playerUuid, username)
                    // INV-THR-002 & INV-THR-003: re-enter server thread and revalidate exact player session.
                    BazaarCoordinator.runOnValidatedPlayer(server, playerUuid, player) {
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
                    Suit.logger.error("Failed to sync user join record for {} ({})", username, playerUuid, ex)
                }
            }
        }

        ServerPlayConnectionEvents.DISCONNECT.register { handler, _ ->
            SocialRuntime.partyManager.onPlayerDisconnect(handler.player.uuid)
            prd.minecraft.suit.bazaar.BazaarReadGuard.clearPlayer(handler.player.uuid)
        }
    }
}

