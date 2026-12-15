package prd.minecraft.suit.exosuit.gui

import eu.pb4.sgui.api.ClickType
import eu.pb4.sgui.api.elements.GuiElementBuilder
import eu.pb4.sgui.api.gui.SimpleGui
import net.minecraft.ChatFormatting
import net.minecraft.core.BlockPos
import net.minecraft.network.chat.Component
import net.minecraft.resources.ResourceKey
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.inventory.ContainerInput
import net.minecraft.world.inventory.MenuType
import net.minecraft.world.item.Items
import net.minecraft.world.level.Level
import prd.minecraft.suit.core.gui.SuitGuiLayout
import prd.minecraft.suit.core.gui.SuitTelemetryApi
import prd.minecraft.suit.core.gui.SuitTelemetryApi.HudChannelPriority
import prd.minecraft.suit.core.gui.SuitUiSounds
import prd.minecraft.suit.core.inventory.InventoryDelivery
import prd.minecraft.suit.exosuit.ArmoryWorkbenchSession
import prd.minecraft.suit.exosuit.SuitPartItem
import prd.minecraft.suit.exosuit.SuitPartSlot
import prd.minecraft.suit.exosuit.SuitSlotLimits
import prd.minecraft.suit.exosuit.WorkbenchInsertResult
import java.util.UUID

/**
 * Armory Sub-Screen 1 — Dedicated Software Bay (`9x6`, up to 27 chip slots, `ADR-022`).
 * Shares the parent [ArmoryWorkbenchSession] seamlessly without breaking escrow (`INV-PART-CONSERVATION`).
 */
class ArmorySoftwareGui internal constructor(
    override val viewer: ServerPlayer,
    override val session: ArmoryWorkbenchSession,
    override val stationPos: BlockPos?,
    override val stationLevelKey: ResourceKey<Level>?,
    override val lockToken: Long = 0L,
    override val originalWorkspaceOwnerUuid: UUID? = null
) : SimpleGui(MenuType.GENERIC_9x6, viewer, false), ArmorySessionView {

    init {
        setLockPlayerInventory(true)
        title = Component.literal("무기고 — 소프트웨어 베이 (최대 ${SuitSlotLimits.MAX_SOFTWARE_SLOTS}칸)")
        renderBay()
    }

    override fun afterOpen() {
        super.afterOpen()
        session.finishSubGuiSwitch()
    }

    override fun onTick() {
        super.onTick()
        if (!isOpen) return
        if (!SuitArmoryGui.isStationContextValid(viewer, stationPos, stationLevelKey)) {
            viewer.sendSystemMessage(
                Component.literal("[Suit Armory] 무기고 설비에서 멀어져 세션을 종료합니다.").withStyle(ChatFormatting.YELLOW)
            )
            close()
        }
    }

    override fun click(index: Int, type: ClickType, action: ContainerInput): Boolean {
        if (!session.escrow.isEditable) return false
        if (!SuitArmoryGui.isStationContextValid(viewer, stationPos, stationLevelKey)) {
            close()
            return false
        }
        val zoneAccess = prd.minecraft.suit.core.gui.SuitGuiApi.reevaluateContainerAccess(viewer)
        if (zoneAccess == prd.minecraft.suit.core.gui.SuitGuiApi.ZoneContainerAccessState.DENY_CLOSED) {
            close()
            return false
        }
        if (index < 0) return true
        if (action != ContainerInput.PICKUP && action != ContainerInput.QUICK_MOVE) return true
        if (index >= 54) {
            if (zoneAccess == prd.minecraft.suit.core.gui.SuitGuiApi.ZoneContainerAccessState.WITHDRAW_ONLY) {
                SuitTelemetryApi.publishActionBar(
                    viewer,
                    HudChannelPriority.CRITICAL_ALERT,
                    2_000L,
                    Component.literal("[보안 구역] 반출 유예 기간에는 부품을 투입할 수 없습니다.").withStyle(ChatFormatting.RED)
                )
                SuitUiSounds.playError(viewer)
                return true
            }
            val invSlot = SuitArmoryGui.mapScreenPlayerSlotToInventoryIndex(index) ?: return true
            val stack = viewer.inventory.getItem(invSlot)
            if (stack.isEmpty) return true
            val def = SuitPartItem.readPartDefinition(stack)
            if (def == null || def.slot != SuitPartSlot.SOFTWARE) {
                SuitTelemetryApi.publishActionBar(
                    viewer,
                    HudChannelPriority.CRITICAL_ALERT,
                    2_000L,
                    Component.literal("[소프트웨어 베이] 소프트웨어 칩만 투입할 수 있습니다. 일반 부품은 메인 화면에서 투입하세요.")
                        .withStyle(ChatFormatting.YELLOW)
                )
                SuitUiSounds.playError(viewer)
                return true
            }
            when (val res = session.insertFunctionalPart(stack)) {
                is WorkbenchInsertResult.Accepted -> {
                    stack.shrink(1)
                    viewer.inventory.setChanged()
                    SuitTelemetryApi.publishActionBar(
                        viewer,
                        HudChannelPriority.SHIELD_COMBAT,
                        1_500L,
                        Component.literal("[소프트웨어 베이] ${res.description}").withStyle(ChatFormatting.GREEN)
                    )
                    SuitUiSounds.playSuccess(viewer)
                    renderBay()
                }
                is WorkbenchInsertResult.Rejected -> {
                    SuitTelemetryApi.publishActionBar(
                        viewer,
                        HudChannelPriority.CRITICAL_ALERT,
                        2_000L,
                        Component.literal("[소프트웨어 베이] ${res.reason}").withStyle(ChatFormatting.RED)
                    )
                    SuitUiSounds.playError(viewer)
                }
            }
            return true
        }
        return super.click(index, type, action)
    }

    override fun onManualClose() {
        settleEscrowOnClose(isDeathHook = false, isDisconnectHook = false, synchronousDbFlush = false)
        super.onManualClose()
    }

    override fun onRemoved() {
        settleEscrowOnClose(isDeathHook = false, isDisconnectHook = false, synchronousDbFlush = false)
        super.onRemoved()
    }

    override fun settleEscrowOnClose(
        isDeathHook: Boolean,
        isDisconnectHook: Boolean,
        synchronousDbFlush: Boolean,
        forceSettle: Boolean
    ) {
        SuitArmoryGui.settleSessionViewOnClose(
            view = this,
            isDeathHook = isDeathHook,
            isDisconnectHook = isDisconnectHook,
            synchronousDbFlush = synchronousDbFlush,
            forceSettle = forceSettle
        )
    }

    private fun renderBay() {
        for (slot in 0 until 54) clearSlot(slot)

        val swCap = session.softwareCapacity()
        val installed = session.installedSoftwareDefinitions()

        // Row 0 (4): Status summary
        setSlot(
            4,
            GuiElementBuilder(Items.COMPARATOR)
                .setName(
                    Component.literal("소프트웨어 베이 (장착 ${installed.size} / 코어 용량 $swCap / 최대 ${SuitSlotLimits.MAX_SOFTWARE_SLOTS}칸)")
                        .withStyle(ChatFormatting.AQUA)
                )
                .addLoreLine(Component.literal("하단 인벤토리에서 소프트웨어 칩을 클릭해 투입하세요.").withStyle(ChatFormatting.GRAY))
                .addLoreLine(Component.literal("동일한 소프트웨어 칩은 1개만 장착할 수 있습니다.").withStyle(ChatFormatting.YELLOW))
                .build()
        )

        // Row 1..3 (9..35, 27 slots)
        for (i in 0 until SuitSlotLimits.MAX_SOFTWARE_SLOTS) {
            val guiSlot = 9 + i
            val stack = session.softwareStack(i)
            if (i >= swCap && stack.isEmpty) {
                setSlot(guiSlot, LOCKED_SOFTWARE_ELEMENTS[i])
            } else if (stack.isEmpty) {
                setSlot(guiSlot, EMPTY_SOFTWARE_ELEMENTS[i])
            } else {
                val builder = GuiElementBuilder.from(stack.copy())
                if (i >= swCap) {
                    builder.addLoreLine(
                        Component.literal("코어 용량 초과 슬롯 — 클릭하여 회수하세요").withStyle(ChatFormatting.RED)
                    )
                }
                builder.setCallback(Runnable {
                    SuitArmoryGui.executeSingleSlotRetrieval(
                        isEditable = session.escrow.isEditable,
                        peek = { session.peekPlayerRemovableSoftware(i) },
                        canFit = { s -> InventoryDelivery.canFitAll(viewer.inventory, s, s.count) },
                        remove = { session.removeSoftware(i).takeIf { !it.isEmpty } },
                        insertReturningOverflow = { s -> SuitArmoryGui.insertIntoInventoryReturningOverflow(viewer, listOf(s)) },
                        onCannotFit = {
                            SuitTelemetryApi.publishActionBar(
                                viewer,
                                HudChannelPriority.CRITICAL_ALERT,
                                2_000L,
                                Component.literal("[소프트웨어 베이] 인벤토리 공간이 부족해 칩을 회수할 수 없습니다.").withStyle(ChatFormatting.RED)
                            )
                            SuitUiSounds.playError(viewer)
                        },
                        onOverflow = { overflow ->
                            SuitArmoryGui.persistOverflowOrDropLastResort(
                                player = viewer,
                                overflow = overflow,
                                synchronous = false,
                                notifyPlayerOnResult = true
                            )
                        },
                        onCompleted = {
                            SuitUiSounds.playClick(viewer)
                            renderBay()
                        }
                    )
                })
                setSlot(guiSlot, builder.build())
            }
        }

        val summaryBuilder = GuiElementBuilder(Items.BOOK)
            .setName(Component.literal("장착 중인 칩 스탯 합산 (${installed.size}/$swCap)").withStyle(ChatFormatting.GREEN))
        if (installed.isEmpty()) {
            summaryBuilder.addLoreLine(Component.literal("장착된 소프트웨어 칩이 없습니다.").withStyle(ChatFormatting.GRAY))
        } else {
            val fuelSum = installed.sumOf { it.fuelDelta }
            val heatSum = installed.sumOf { it.heatCapacityDelta }
            var coolMult = 1.0
            var recoilSum = 0.0
            for (chip in installed) {
                coolMult *= chip.coolingPerSecMultiplier
                recoilSum += chip.recoilReduction
            }
            summaryBuilder.addLoreLine(
                Component.literal(
                    "연료 ${if (fuelSum >= 0) "+$fuelSum" else "$fuelSum"} | 발열한계 ${if (heatSum >= 0) "+${heatSum.toInt()}" else "${heatSum.toInt()}"}°C | 냉각 x${String.format("%.2f", coolMult)} | 반동 -${(recoilSum * 100).toInt()}%"
                ).withStyle(ChatFormatting.AQUA)
            )
            for (chip in installed.take(8)) {
                summaryBuilder.addLoreLine(Component.literal(" • ${chip.displayName}").withStyle(ChatFormatting.GRAY))
            }
            if (installed.size > 8) {
                summaryBuilder.addLoreLine(Component.literal(" ... 외 ${installed.size - 8}개").withStyle(ChatFormatting.DARK_GRAY))
            }
        }
        SuitGuiLayout.renderBottomBar(
            gui = this,
            backLabel = "무기고 메인으로 돌아가기",
            onBack = {
                SuitUiSounds.playClick(viewer)
                SuitArmoryGui.reopenMain(this)
            },
            centerItem = summaryBuilder,
            onClose = {
                SuitUiSounds.playClick(viewer)
                close()
            }
        )
    }

    companion object {
        private val LOCKED_SOFTWARE_ELEMENTS by lazy {
            Array(SuitSlotLimits.MAX_SOFTWARE_SLOTS) { i ->
                GuiElementBuilder(Items.IRON_BARS)
                    .setName(Component.literal("소프트웨어 슬롯 #${i + 1} (코어 미지원)").withStyle(ChatFormatting.DARK_GRAY))
                    .addLoreLine(Component.literal("상위 코어로 교체 시 해금 (최대 27칸)").withStyle(ChatFormatting.GRAY))
                    .build()
            }
        }

        private val EMPTY_SOFTWARE_ELEMENTS by lazy {
            Array(SuitSlotLimits.MAX_SOFTWARE_SLOTS) { i ->
                GuiElementBuilder(Items.GLASS_PANE)
                    .setName(Component.literal("소프트웨어 슬롯 #${i + 1} (비어 있음)").withStyle(ChatFormatting.BLUE))
                    .addLoreLine(Component.literal("하단 인벤토리에서 칩을 클릭해 투입").withStyle(ChatFormatting.GRAY))
                    .build()
            }
        }
    }
}
