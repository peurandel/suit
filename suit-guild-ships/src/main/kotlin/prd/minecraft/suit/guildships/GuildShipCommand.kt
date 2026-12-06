package prd.minecraft.suit.guildships

import net.minecraft.ChatFormatting
import net.minecraft.commands.Commands
import net.minecraft.network.chat.Component
import prd.minecraft.suit.core.command.SuitCommandRegistry
import prd.minecraft.suit.social.SocialRuntime

/**
 * Mounts `/ship duel` onto shared `/ship` root without creating circular deps (`ADR-023`, `INV-MOD-001`).
 */
object GuildShipCommand {
    fun register() {
        SuitCommandRegistry.registerShipBranch {
            Commands.literal("duel")
                .executes { ctx ->
                    val player = ctx.source.playerOrException
                    val member = SocialRuntime.snapshotCache.snapshot().guildMemberByUser[player.uuid]
                    if (member == null) {
                        ctx.source.sendFailure(Component.literal("[Ship Duel] 길드 소속 플레이어만 함선 결투를 조회할 수 있습니다."))
                        return@executes 0
                    }
                    ctx.source.sendSuccess(
                        {
                            Component.literal(
                                "[Ship Duel] 길드 ${member.guildId.toString().take(8)} — 상호 동의 함선 결투는 길드 DIPLOMACY 권한자가 개시합니다."
                            ).withStyle(ChatFormatting.GOLD)
                        },
                        false
                    )
                    1
                }
        }
    }
}
