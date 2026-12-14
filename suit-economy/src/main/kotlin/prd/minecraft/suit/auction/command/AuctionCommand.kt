package prd.minecraft.suit.auction.command

import com.mojang.brigadier.CommandDispatcher
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import net.minecraft.ChatFormatting
import net.minecraft.commands.CommandSourceStack
import net.minecraft.commands.Commands
import net.minecraft.network.chat.Component
import net.minecraft.world.item.Items
import prd.minecraft.suit.auction.AuctionCoordinator
import prd.minecraft.suit.auction.gui.AuctionHouseGui
import prd.minecraft.suit.auction.gui.AuctionListingCreateGui
import prd.minecraft.suit.bazaar.BazaarTreasurySweepService
import prd.minecraft.suit.core.SuitCoreRuntime
import prd.minecraft.suit.core.command.HelpTopic
import prd.minecraft.suit.core.command.MenuEntry
import prd.minecraft.suit.core.command.SuitCommandAuthz
import prd.minecraft.suit.core.command.SuitCommandRegistry
import prd.minecraft.suit.database.DatabaseManager
import prd.minecraft.suit.thread.ServerSessionGuard

/**
 * `/ah` (`/auction`) Non-Fungible Auction House commands + `/ops auction` staff sweeps (`ADR-027`).
 */
object AuctionCommand {
    fun register(dispatcher: CommandDispatcher<CommandSourceStack>) {
        SuitCommandRegistry.registerMenuEntry(
            MenuEntry(
                id = "auction",
                label = "경매장 (/ah)",
                description = "슈트 · 무기 · 청사진 · 희귀템 경매/즉구",
                icon = { Items.GOLD_BLOCK },
                order = 12,
                onClick = { player -> AuctionHouseGui.openFor(player) }
            )
        )
        SuitCommandRegistry.registerHelpTopic(
            HelpTopic(
                topic = "auction",
                title = "비대체 경매장 (/ah, /auction)",
                summary = "바자에서 취급하지 않는 슈트·SF 무기·청사진·희귀 장비를 입찰 또는 즉시구매로 거래합니다.",
                examples = listOf(
                    "/ah" to "경매장 탐색 GUI 열기 (별칭: /auction)",
                    "/ah sell" to "오른손 아이템 경매 등록 GUI 열기",
                    "/ah my" to "내가 등록한 활성 경매 보기",
                    "/ah claim" to "경매 대금 및 낙찰/반환 아이템 수령"
                )
            )
        )
        SuitCommandRegistry.registerWithAliases(dispatcher, "ah", listOf("auction")) {
            executes { ctx ->
                AuctionHouseGui.openFor(ctx.source.playerOrException)
                1
            }
            .then(
                Commands.literal("help").executes { ctx ->
                    ctx.source.server.commands.performPrefixedCommand(ctx.source, "help auction")
                    1
                }
            )
            .then(
                Commands.literal("sell").executes { ctx ->
                    AuctionListingCreateGui.openFor(ctx.source.playerOrException)
                    1
                }
            )
            .then(
                Commands.literal("my").executes { ctx ->
                    AuctionHouseGui.openFor(ctx.source.playerOrException, mineOnly = true)
                    1
                }
            )
            .then(
                Commands.literal("claim").executes { ctx ->
                    AuctionCoordinator.claimAllAuctionDeliveries(ctx.source.playerOrException)
                    1
                }
            )
        }

        SuitCommandRegistry.registerOpsBranch {
            Commands.literal("auction")
                .requires { SuitCommandAuthz.isAdmin(it) }
                .then(
                    Commands.literal("expire").executes { ctx ->
                        val handle = DatabaseManager.handleOrNull() ?: return@executes 0
                        val svc = AuctionCoordinator.serviceOrNull() ?: return@executes 0
                        val caller = ctx.source.player
                        SuitCoreRuntime.ioScope.launch {
                            try {
                                val count = svc.expireDueListings(200)
                                val msg = "[Ops Auction] 만료 경매 ${count}건을 수동 정산했습니다."
                                if (caller != null) {
                                    ServerSessionGuard.runOnValidatedPlayer(ctx.source.server, caller.uuid, caller) {
                                        it.sendSystemMessage(Component.literal(msg).withStyle(ChatFormatting.GREEN))
                                    }
                                } else {
                                    ctx.source.server.execute { ctx.source.sendSuccess({ Component.literal(msg) }, false) }
                                }
                            } catch (ce: CancellationException) {
                                throw ce
                            } catch (ex: Exception) {
                                SuitCoreRuntime.logger.error("Manual auction expire failed", ex)
                            }
                        }
                        1
                    }
                )
                .then(
                    Commands.literal("sweep-bazaar").executes { ctx ->
                        val handle = DatabaseManager.handleOrNull() ?: return@executes 0
                        val caller = ctx.source.player
                        SuitCoreRuntime.ioScope.launch {
                            try {
                                val res = BazaarTreasurySweepService(handle).sweepOnce(1000)
                                val msg = "[Ops Auction] 바자 세금 국고 스윕: ${res.tradesSwept}건, 국고 +${res.creditedToTreasuryCoins} 코인"
                                if (caller != null) {
                                    ServerSessionGuard.runOnValidatedPlayer(ctx.source.server, caller.uuid, caller) {
                                        it.sendSystemMessage(Component.literal(msg).withStyle(ChatFormatting.GREEN))
                                    }
                                } else {
                                    ctx.source.server.execute { ctx.source.sendSuccess({ Component.literal(msg) }, false) }
                                }
                            } catch (ce: CancellationException) {
                                throw ce
                            } catch (ex: Exception) {
                                SuitCoreRuntime.logger.error("Manual bazaar treasury sweep failed", ex)
                            }
                        }
                        1
                    }
                )
        }
    }
}
