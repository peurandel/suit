package prd.minecraft.suit.core.command

import eu.pb4.sgui.api.elements.GuiElementBuilder
import eu.pb4.sgui.api.gui.SimpleGui
import net.minecraft.ChatFormatting
import net.minecraft.network.chat.Component
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.inventory.MenuType
import net.minecraft.world.item.Items
import prd.minecraft.suit.core.gui.SuitGuiApi

/**
 * `/menu` (`/m`) 9×3 server-side GUI listing every currently mounted Suit module entry.
 */
class SuitMainMenuGui private constructor(
    private val viewer: ServerPlayer
) : SimpleGui(MenuType.GENERIC_9x3, viewer, false) {
    init {
        title = Component.literal("Suit 통합 메뉴")
        val entries = SuitCommandRegistry.snapshotMenuEntries(viewer).take(27)
        for ((idx, entry) in entries.withIndex()) {
            setSlot(
                idx,
                GuiElementBuilder(entry.icon())
                    .setName(Component.literal(entry.label).withStyle(ChatFormatting.AQUA))
                    .addLoreLine(Component.literal(entry.description).withStyle(ChatFormatting.GRAY))
                    .setCallback(Runnable {
                        close()
                        if (!entry.visible(viewer)) {
                            viewer.sendSystemMessage(Component.literal("[Menu] 권한이 변경되어 항목을 열 수 없습니다.").withStyle(ChatFormatting.RED))
                            return@Runnable
                        }
                        entry.onClick(viewer)
                    })
                    .build()
            )
        }
    }

    companion object {
        fun open(player: ServerPlayer) {
            SuitGuiApi.prepareGuiOpen(player, "suit_main_menu")
            SuitMainMenuGui(player).open()
        }
    }
}

/**
 * `/settings` (`/opt`) 9×3 personal preference GUI.
 */
class SuitSettingsGui private constructor(
    private val viewer: ServerPlayer
) : SimpleGui(MenuType.GENERIC_9x3, viewer, false) {
    init {
        title = Component.literal("Suit 개인 설정")
        render()
    }

    private fun render() {
        val s = PlayerSettingsStore.get(viewer.uuid)
        setSlot(
            13,
            GuiElementBuilder(if (s.recoilKick) Items.EMERALD else Items.COAL)
                .setName(Component.literal("카메라 반동 킥: ${if (s.recoilKick) "ON" else "OFF"}").withStyle(ChatFormatting.AQUA))
                .addLoreLine(Component.literal("멀미 완화용 화면 흔들림 토글 (서버 집탄은 동일)").withStyle(ChatFormatting.GRAY))
                .setCallback(Runnable {
                    PlayerSettingsStore.update(viewer.uuid) { it.copy(recoilKick = !it.recoilKick) }
                    render()
                })
                .build()
        )
        setSlot(
            26,
            GuiElementBuilder(Items.ARROW)
                .setName(Component.literal("메인 메뉴로 돌아가기").withStyle(ChatFormatting.YELLOW))
                .setCallback(Runnable { SuitMainMenuGui.open(viewer) })
                .build()
        )
    }

    companion object {
        fun open(player: ServerPlayer) {
            SuitGuiApi.prepareGuiOpen(player, "suit_settings")
            SuitSettingsGui(player).open()
        }
    }
}
