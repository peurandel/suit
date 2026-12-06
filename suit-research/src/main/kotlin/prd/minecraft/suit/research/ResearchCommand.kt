package prd.minecraft.suit.research

import eu.pb4.sgui.api.elements.GuiElementBuilder
import eu.pb4.sgui.api.gui.SimpleGui
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import net.minecraft.ChatFormatting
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

/**
 * Mounts `/hub research` and a read-only `sgui` board for `:suit-research` without circular dependency on `:suit-mothership` (`INV-MOD-001`).
 */
object ResearchCommand {
    private val cooldown = CommandCooldownThrottle(1_000L)

    fun register() {
        SuitCommandRegistry.registerHubBranch {
            Commands.literal("research")
                .executes { ctx -> showNodes(ctx.source.playerOrException, openGui = true) }
                .then(Commands.literal("list").executes { ctx -> showNodes(ctx.source.playerOrException, openGui = false) })
        }
        SuitCommandRegistry.registerMenuEntry(
            MenuEntry(
                id = "research",
                label = "글로벌 연구 (/hub research)",
                description = "모선 연구 노드 진행도 & 해금 현황",
                icon = { Items.EXPERIENCE_BOTTLE },
                order = 55,
                onClick = { p -> showNodes(p, openGui = true) }
            )
        )
        SuitCommandRegistry.registerHelpTopic(
            HelpTopic(
                topic = "research",
                title = "글로벌 연구 (/hub research)",
                summary = "시즌 글로벌 연구 노드의 진행도와 해금 상태를 확인합니다.",
                examples = listOf(
                    "/hub research" to "글로벌 연구 현황 GUI 열기",
                    "/hub research list" to "채팅으로 연구 노드 목록 출력"
                )
            )
        )
    }

    private fun showNodes(player: ServerPlayer, openGui: Boolean): Int {
        if (cooldown.tryAcquire(player.uuid) > 0L) {
            player.sendSystemMessage(Component.literal("[Research] 잠시 후 다시 시도하세요.").withStyle(ChatFormatting.YELLOW))
            return 0
        }
        val handle = DatabaseManager.handleOrNull() ?: run {
            player.sendSystemMessage(Component.literal("[Research] DB가 준비되지 않았습니다.").withStyle(ChatFormatting.RED))
            return 0
        }
        val server = player.level().server
        val uuid = player.uuid
        SuitCoreRuntime.ioScope.launch {
            try {
                val nodes = ResearchService(handle).listNodes()
                ServerSessionGuard.runOnValidatedPlayer(server, uuid, player) { live ->
                    if (!openGui) {
                        if (nodes.isEmpty()) {
                            live.sendSystemMessage(Component.literal("[Research] 등록된 연구 노드가 없습니다.").withStyle(ChatFormatting.YELLOW))
                        } else {
                            live.sendSystemMessage(Component.literal("[Research] 연구 노드 (${nodes.size}개):").withStyle(ChatFormatting.AQUA))
                            for (n in nodes.take(20)) {
                                live.sendSystemMessage(
                                    Component.literal("  - [T${n.tier}] ${n.nodeKey}: ${n.status} (${n.currentPoints}/${n.requiredPoints})")
                                        .withStyle(ChatFormatting.GRAY)
                                )
                            }
                        }
                    } else {
                        SuitGuiApi.prepareGuiOpen(live, "suit_research_board")
                        val gui = object : SimpleGui(MenuType.GENERIC_9x3, live, false) {
                            init {
                                title = Component.literal("글로벌 연구 현황 (${nodes.size})")
                                for ((idx, n) in nodes.take(27).withIndex()) {
                                    val icon = when (n.status) {
                                        ResearchNodeStatus.UNLOCKED -> Items.EMERALD_BLOCK
                                        ResearchNodeStatus.ACTIVE -> Items.GOLD_INGOT
                                        ResearchNodeStatus.LOCKED -> Items.COAL
                                    }
                                    setSlot(
                                        idx,
                                        GuiElementBuilder(icon)
                                            .setName(Component.literal("[T${n.tier}] ${n.nodeKey}").withStyle(ChatFormatting.AQUA))
                                            .addLoreLine(Component.literal("상태: ${n.status} | ${n.currentPoints}/${n.requiredPoints}").withStyle(ChatFormatting.GRAY))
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
                SuitCoreRuntime.logger.error("Failed to list research nodes", ex)
                ServerSessionGuard.runOnValidatedPlayer(server, uuid, player) { live ->
                    live.sendSystemMessage(Component.literal("[Research] 조회 중 오류가 발생했습니다.").withStyle(ChatFormatting.RED))
                }
            }
        }
        return 1
    }
}
