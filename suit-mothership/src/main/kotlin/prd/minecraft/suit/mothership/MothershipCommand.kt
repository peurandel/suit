package prd.minecraft.suit.mothership

import eu.pb4.sgui.api.elements.GuiElementBuilder
import eu.pb4.sgui.api.gui.SimpleGui
import net.minecraft.ChatFormatting
import net.minecraft.commands.Commands
import net.minecraft.network.chat.Component
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.inventory.MenuType
import net.minecraft.world.item.Items
import prd.minecraft.suit.core.SuitCoreRuntime
import prd.minecraft.suit.core.command.HelpTopic
import prd.minecraft.suit.core.command.MenuEntry
import prd.minecraft.suit.core.command.SuitCommandRegistry
import prd.minecraft.suit.core.gui.SuitGuiApi
import prd.minecraft.suit.core.module.SuitModuleContext

/**
 * `/hub` (`/warp`) shared Mothership Hub command & `sgui` launcher (`ADR-023`, `INV-MOD-001`).
 * Optional modules (`:suit-research`, etc.) attach their own subcommands via [SuitCommandRegistry.registerHubBranch].
 */
object MothershipCommand {
    fun register(context: SuitModuleContext) {
        SuitCommandRegistry.setHubRootExecutor { src ->
            val player = src.player
            if (player != null) {
                openHubGui(player, context)
            } else {
                val cfg = prd.minecraft.suit.config.DynamicParameterRegistry.snapshot().safezone
                src.sendSuccess(
                    { Component.literal("[Hub] 모선 안전구역: ${cfg.dimensionId} (${cfg.centerX}, ${cfg.centerZ}) r=${cfg.radius}").withStyle(ChatFormatting.AQUA) },
                    false
                )
            }
            1
        }
        SuitCommandRegistry.setHubCouncilRootExecutor { src ->
            src.sendSuccess(
                { Component.literal("[Hub 의회] 모선 의회 거버넌스 안건은 1인 1표(mothership:main#council_member)로 처리됩니다.").withStyle(ChatFormatting.LIGHT_PURPLE) },
                false
            )
            1
        }
        SuitCommandRegistry.registerHubBranch {
            Commands.literal("shipyard")
                .executes { ctx ->
                    ctx.source.sendSuccess(
                        { Component.literal("[Hub 조선소] 모선 조선소 건조 서비스가 가동 중입니다. 함선 상태는 `/ship`에서 확인하세요.").withStyle(ChatFormatting.GOLD) },
                        false
                    )
                    1
                }
        }
        SuitCommandRegistry.registerMenuEntry(
            MenuEntry(
                id = "hub",
                label = "모선 허브 (/hub)",
                description = "의회 · 조선소 · 글로벌 연구 안내",
                icon = { Items.BEACON },
                order = 15,
                onClick = { p -> openHubGui(p, context) }
            )
        )
        SuitCommandRegistry.registerHelpTopic(
            HelpTopic(
                topic = "hub",
                title = "모선 허브 (/hub, /warp)",
                summary = "모선 안전구역 좌표와 장착된 허브 서비스(의회·조선소·연구)를 엽니다.",
                examples = listOf(
                    "/hub" to "모선 허브 통합 GUI 열기 (별칭: /warp)",
                    "/hub council" to "모선 의회 안내",
                    "/hub council config" to "의회 동적 설정 조회/변경 (`council_member`)",
                    "/hub council sanction" to "의회 CIVIC 제재 발급 (`judiciary`)",
                    "/hub shipyard" to "모선 조선소 안내",
                    "/hub research" to "글로벌 연구 노드 현황 (`:suit-research` 로드 시)"
                )
            )
        )
    }

    private fun openHubGui(player: ServerPlayer, context: SuitModuleContext) {
        SuitGuiApi.prepareGuiOpen(player, "suit_mothership_hub")
        val cfg = prd.minecraft.suit.config.DynamicParameterRegistry.snapshot().safezone
        val mounts = context.capabilities.getAll(MothershipHubService::class.java)
            .flatMap { it.mountedServices().values }
        val gui = object : SimpleGui(MenuType.GENERIC_9x3, player, false) {
            init {
                title = Component.literal("모선 허브 (/hub)")
                setSlot(
                    4,
                    GuiElementBuilder(Items.BEACON)
                        .setName(Component.literal("모선 안전구역").withStyle(ChatFormatting.AQUA))
                        .addLoreLine(Component.literal("차원: ${cfg.dimensionId}").withStyle(ChatFormatting.GRAY))
                        .addLoreLine(Component.literal("중심: (${cfg.centerX.toInt()}, ${cfg.centerZ.toInt()}) 반경 ${cfg.radius.toInt()}m").withStyle(ChatFormatting.GRAY))
                        .build()
                )
                for ((idx, m) in mounts.take(9).withIndex()) {
                    setSlot(
                        9 + idx,
                        GuiElementBuilder(Items.LODESTONE)
                            .setName(Component.literal(m.displayName).withStyle(ChatFormatting.GOLD))
                            .addLoreLine(Component.literal("명령: ${m.commandHint}").withStyle(ChatFormatting.YELLOW))
                            .setCallback(Runnable {
                                close()
                                val cmd = m.commandHint.removePrefix("/").trim()
                                if (cmd.isNotEmpty()) {
                                    SuitCoreRuntime.logger.debug("Hub GUI invoking /{} for {}", cmd, player.uuid)
                                    player.level().server.commands.performPrefixedCommand(player.createCommandSourceStack(), cmd)
                                }
                            })
                            .build()
                    )
                }
            }
        }
        gui.open()
    }
}
