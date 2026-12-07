package prd.minecraft.suit.newsquest

import com.mojang.brigadier.CommandDispatcher
import com.mojang.brigadier.arguments.StringArgumentType
import eu.pb4.sgui.api.elements.GuiElementBuilder
import eu.pb4.sgui.api.gui.SimpleGui
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import net.minecraft.ChatFormatting
import net.minecraft.commands.CommandSourceStack
import net.minecraft.commands.Commands
import net.minecraft.network.chat.Component
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.inventory.MenuType
import net.minecraft.world.item.Items
import prd.minecraft.suit.core.SuitCoreRuntime
import prd.minecraft.suit.core.command.CommandCooldownThrottle
import prd.minecraft.suit.core.command.HelpTopic
import prd.minecraft.suit.core.command.MenuEntry
import prd.minecraft.suit.core.command.SuitCommandRegistry
import prd.minecraft.suit.core.gui.SuitGuiApi
import prd.minecraft.suit.database.DatabaseManager
import prd.minecraft.suit.thread.ServerSessionGuard
import java.util.UUID

/**
 * `/quest` (`/q`) GUI-first contract quest board & CLI (`ADR-023`).
 * Delegates directly to [QuestContractService].
 */
object QuestCommand {
    private val cooldown = CommandCooldownThrottle(1_000L)

    fun register(dispatcher: CommandDispatcher<CommandSourceStack>) {
        SuitCommandRegistry.registerWithAliases(dispatcher, "quest", listOf("q")) {
            executes { ctx -> listQuests(ctx.source.playerOrException, openGui = true) }
            then(Commands.literal("list").executes { ctx -> listQuests(ctx.source.playerOrException, openGui = false) })
            then(
                Commands.literal("accept")
                    .then(
                        Commands.argument("contractUuid", StringArgumentType.string())
                            .executes { ctx ->
                                val cid = runCatching { UUID.fromString(StringArgumentType.getString(ctx, "contractUuid").trim()) }.getOrNull()
                                if (cid == null) {
                                    ctx.source.sendFailure(Component.literal("[Quest] 잘못된 계약 UUID입니다."))
                                    return@executes 0
                                }
                                acceptQuest(ctx.source.playerOrException, cid)
                            }
                    )
            )
        }
        SuitCommandRegistry.registerMenuEntry(
            MenuEntry(
                id = "quest",
                label = "퀘스트 게시판 (/quest)",
                description = "에스크로 계약 퀘스트 열람 및 수락",
                icon = { Items.WRITABLE_BOOK },
                order = 60,
                onClick = { p -> listQuests(p, openGui = true) }
            )
        )
        SuitCommandRegistry.registerHelpTopic(
            HelpTopic(
                topic = "quest",
                title = "퀘스트 계약 (/quest, /q)",
                summary = "100% 선에스크로 계약 퀘스트를 열람하고 수락합니다.",
                examples = listOf(
                    "/quest" to "열린 퀘스트 게시판 GUI 열기 (별칭: /q)",
                    "/quest list" to "열린 퀘스트 목록 채팅 출력",
                    "/quest accept " to "계약 UUID 수락"
                )
            )
        )
    }

    private fun listQuests(player: ServerPlayer, openGui: Boolean): Int {
        if (cooldown.tryAcquire(player.uuid) > 0L) {
            player.sendSystemMessage(Component.literal("[Quest] 잠시 후 다시 시도하세요.").withStyle(ChatFormatting.YELLOW))
            return 0
        }
        val handle = DatabaseManager.handleOrNull() ?: run {
            player.sendSystemMessage(Component.literal("[Quest] DB가 준비되지 않았습니다.").withStyle(ChatFormatting.RED))
            return 0
        }
        val server = player.level().server
        val uuid = player.uuid
        SuitCoreRuntime.ioScope.launch {
            try {
                val list = QuestContractService(handle).listOpenContracts(limit = 27)
                ServerSessionGuard.runOnValidatedPlayer(server, uuid, player) { live ->
                    if (!openGui) {
                        if (list.isEmpty()) {
                            live.sendSystemMessage(Component.literal("[Quest] 현재 열린 계약 퀘스트가 없습니다.").withStyle(ChatFormatting.YELLOW))
                        } else {
                            live.sendSystemMessage(Component.literal("[Quest] 열린 계약 (${list.size}건):").withStyle(ChatFormatting.AQUA))
                            for (q in list) {
                                live.sendSystemMessage(
                                    Component.literal("  - ${q.title} | 보상 ${q.rewardCoins} 코인 | 목표 ${q.objectiveTarget} x${q.targetAmount} (${q.contractId})")
                                        .withStyle(ChatFormatting.GRAY)
                                )
                            }
                        }
                    } else {
                        SuitGuiApi.prepareGuiOpen(live, "suit_quest_board")
                        val gui = object : SimpleGui(MenuType.GENERIC_9x3, live, false) {
                            init {
                                title = Component.literal("퀘스트 게시판 (${list.size})")
                                for ((idx, q) in list.take(27).withIndex()) {
                                    setSlot(
                                        idx,
                                        GuiElementBuilder(Items.PAPER)
                                            .setName(Component.literal(q.title).withStyle(ChatFormatting.GOLD))
                                            .addLoreLine(Component.literal("목표: ${q.objectiveTarget} x${q.targetAmount}").withStyle(ChatFormatting.GRAY))
                                            .addLoreLine(Component.literal("보상: ${q.rewardCoins} 코인 (클릭하여 수락)").withStyle(ChatFormatting.GREEN))
                                            .setCallback(Runnable {
                                                close()
                                                acceptQuest(live, q.contractId)
                                            })
                                            .build()
                                    )
                                }
                            }
                        }
                        gui.open()
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (ex: Exception) {
                SuitCoreRuntime.logger.error("Failed to list quests", ex)
                ServerSessionGuard.runOnValidatedPlayer(server, uuid, player) { live ->
                    live.sendSystemMessage(Component.literal("[Quest] 조회 중 오류가 발생했습니다.").withStyle(ChatFormatting.RED))
                }
            }
        }
        return 1
    }

    private fun acceptQuest(player: ServerPlayer, contractId: UUID): Int {
        if (cooldown.tryAcquire(player.uuid) > 0L) {
            player.sendSystemMessage(Component.literal("[Quest] 잠시 후 다시 시도하세요.").withStyle(ChatFormatting.YELLOW))
            return 0
        }
        val handle = DatabaseManager.handleOrNull() ?: run {
            player.sendSystemMessage(Component.literal("[Quest] DB가 준비되지 않았습니다.").withStyle(ChatFormatting.RED))
            return 0
        }
        val server = player.level().server
        val uuid = player.uuid
        SuitCoreRuntime.ioScope.launch {
            try {
                val res = QuestContractService(handle).acceptContract(contractId, uuid)
                ServerSessionGuard.runOnValidatedPlayer(server, uuid, player) { live ->
                    val claim = res.data
                    if (res.success && claim != null) {
                        live.sendSystemMessage(
                            Component.literal("[Quest] 계약 수락 완료: ${claim.claimId.toString().take(8)}").withStyle(ChatFormatting.GREEN)
                        )
                    } else {
                        live.sendSystemMessage(
                            Component.literal("[Quest] 수락 실패: ${res.message.ifBlank { "알 수 없는 오류" }}").withStyle(ChatFormatting.RED)
                        )
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (ex: Exception) {
                SuitCoreRuntime.logger.error("Failed to accept quest contract {} for {}", contractId, uuid, ex)
                ServerSessionGuard.runOnValidatedPlayer(server, uuid, player) { live ->
                    live.sendSystemMessage(Component.literal("[Quest] 계약 수락 중 오류가 발생했습니다.").withStyle(ChatFormatting.RED))
                }
            }
        }
        return 1
    }
}
