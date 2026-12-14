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
import prd.minecraft.suit.core.gui.SuitGuiLayout
import prd.minecraft.suit.core.gui.SuitUiSounds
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
                .then(
                    Commands.literal("help").executes { ctx ->
                        SuitCommandRegistry.showHelpTopic(ctx.source, "research")
                        1
                    }
                )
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

    private fun statusLabel(status: ResearchNodeStatus): Pair<String, ChatFormatting> = when (status) {
        ResearchNodeStatus.UNLOCKED -> "해금 완료" to ChatFormatting.GREEN
        ResearchNodeStatus.ACTIVE -> "진행 중" to ChatFormatting.GOLD
        ResearchNodeStatus.LOCKED -> "잠김" to ChatFormatting.DARK_GRAY
    }

    private fun showNodes(player: ServerPlayer, openGui: Boolean): Int {
        if (cooldown.tryAcquire(player.uuid) > 0L) {
            player.sendSystemMessage(Component.literal("[연구] 잠시 후 다시 시도하세요.").withStyle(ChatFormatting.YELLOW))
            return 0
        }
        val handle = DatabaseManager.handleOrNull() ?: run {
            player.sendSystemMessage(Component.literal("[연구] 데이터베이스가 준비되지 않았습니다.").withStyle(ChatFormatting.RED))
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
                            live.sendSystemMessage(Component.literal("[연구] 등록된 연구 노드가 없습니다.").withStyle(ChatFormatting.YELLOW))
                        } else {
                            live.sendSystemMessage(Component.literal("[연구] 연구 노드 (${nodes.size}개):").withStyle(ChatFormatting.AQUA))
                            for (n in nodes.take(20)) {
                                val (statusKr, color) = statusLabel(n.status)
                                live.sendSystemMessage(
                                    Component.literal("  - [${n.tier}단계] ${n.nodeKey}: $statusKr (${n.currentPoints}/${n.requiredPoints})")
                                        .withStyle(color)
                                )
                            }
                        }
                    } else {
                        SuitGuiApi.prepareGuiOpen(live, "suit_research_board")
                        val gui = object : SimpleGui(MenuType.GENERIC_9x3, live, false) {
                            init {
                                setLockPlayerInventory(true)
                                title = Component.literal("글로벌 연구 현황 (${nodes.size})")
                                if (nodes.isEmpty()) {
                                    setSlot(
                                        13,
                                        GuiElementBuilder(Items.BOOK)
                                            .setName(Component.literal("등록된 연구 노드가 없습니다").withStyle(ChatFormatting.YELLOW))
                                            .addLoreLine(Component.literal("시즌 글로벌 연구 과제가 개방되면 이곳에 표시됩니다.").withStyle(ChatFormatting.GRAY))
                                            .build()
                                    )
                                } else {
                                    for ((idx, n) in nodes.take(18).withIndex()) {
                                        val icon = when (n.status) {
                                            ResearchNodeStatus.UNLOCKED -> Items.EMERALD_BLOCK
                                            ResearchNodeStatus.ACTIVE -> Items.GOLD_INGOT
                                            ResearchNodeStatus.LOCKED -> Items.COAL
                                        }
                                        val (statusKr, color) = statusLabel(n.status)
                                        setSlot(
                                            idx,
                                            GuiElementBuilder(icon)
                                                .setName(Component.literal("[${n.tier}단계] ${n.nodeKey}").withStyle(ChatFormatting.AQUA))
                                                .addLoreLine(Component.literal("상태: $statusKr | ${n.currentPoints}/${n.requiredPoints}").withStyle(color))
                                                .build()
                                        )
                                    }
                                }
                                SuitGuiLayout.renderBottomBar(
                                    gui = this,
                                    onClose = {
                                        SuitUiSounds.playClick(live)
                                        close()
                                    }
                                )
                            }
                        }
                        SuitUiSounds.playClick(live)
                        gui.open()
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (ex: Exception) {
                SuitCoreRuntime.logger.error("Failed to list research nodes", ex)
                ServerSessionGuard.runOnValidatedPlayer(server, uuid, player) { live ->
                    live.sendSystemMessage(Component.literal("[연구] 조회 중 오류가 발생했습니다.").withStyle(ChatFormatting.RED))
                }
            }
        }
        return 1
    }
}
