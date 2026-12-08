package prd.minecraft.suit.core.command

import com.mojang.brigadier.CommandDispatcher
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import net.minecraft.commands.CommandSourceStack
import net.minecraft.commands.Commands
import net.minecraft.network.chat.Component
import prd.minecraft.suit.core.SuitCoreRuntime
import prd.minecraft.suit.database.DatabaseManager
import prd.minecraft.suit.database.UserRepository
import prd.minecraft.suit.thread.ServerSessionGuard

/**
 * `/balance` command reading the authenticated player's PostgreSQL balance (`INV-IDN-001`, `INV-THR-001`).
 */
object BalanceCommand {
    internal val cooldown = CommandCooldownThrottle(cooldownMs = 1_000L)

    fun register(dispatcher: CommandDispatcher<CommandSourceStack>) {
        SuitCommandRegistry.registerWithAliases(dispatcher, "balance", listOf("bal")) {
            executes { ctx ->
                    val player = ctx.source.playerOrException
                    val playerUuid = player.uuid
                    val handle = DatabaseManager.handleOrNull()
                    if (handle == null) {
                        ctx.source.sendFailure(Component.literal("[Suit] 데이터베이스가 아직 준비되지 않았습니다."))
                        return@executes 0
                    }
                    val remainingMs = cooldown.tryAcquire(playerUuid)
                    if (remainingMs > 0L) {
                        ctx.source.sendFailure(Component.literal("[Suit] 잠시 후 다시 시도하세요. (${(remainingMs + 999L) / 1000L}초 대기)"))
                        return@executes 0
                    }
                    val server = ctx.source.server

                    SuitCoreRuntime.ioScope.launch {
                        try {
                            val record = UserRepository(handle).findByUuid(playerUuid)
                            ServerSessionGuard.runOnValidatedPlayer(server, playerUuid, player) {
                                if (record == null) {
                                    player.sendSystemMessage(
                                        Component.literal("[Suit] 계정 정보를 찾을 수 없습니다. 재접속 후 다시 시도하세요.")
                                    )
                                } else {
                                    player.sendSystemMessage(
                                        Component.literal("[Suit] 현재 잔고: ${record.balance} 코인")
                                    )
                                }
                            }
                        } catch (ex: CancellationException) {
                            throw ex
                        } catch (ex: Exception) {
                            SuitCoreRuntime.logger.error("Failed to fetch balance for {}", playerUuid, ex)
                            ServerSessionGuard.runOnValidatedPlayer(server, playerUuid, player) {
                                player.sendSystemMessage(Component.literal("[Suit] 잔고 조회 중 오류가 발생했습니다."))
                            }
                        }
                    }
                    1
                }
        }
    }
}
