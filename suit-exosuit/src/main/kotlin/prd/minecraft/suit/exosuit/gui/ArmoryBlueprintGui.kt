package prd.minecraft.suit.exosuit.gui

import eu.pb4.sgui.api.ClickType
import eu.pb4.sgui.api.elements.GuiElementBuilder
import eu.pb4.sgui.api.gui.SimpleGui
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import net.minecraft.ChatFormatting
import net.minecraft.core.BlockPos
import net.minecraft.network.chat.ClickEvent
import net.minecraft.network.chat.Component
import net.minecraft.network.chat.Style
import net.minecraft.resources.ResourceKey
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.entity.player.Inventory
import net.minecraft.world.inventory.ContainerInput
import net.minecraft.world.inventory.MenuType
import net.minecraft.world.item.Item
import net.minecraft.world.item.Items
import net.minecraft.world.level.Level
import prd.minecraft.suit.core.SuitCoreRuntime
import prd.minecraft.suit.core.gui.SuitGuiApi
import prd.minecraft.suit.core.gui.SuitGuiLayout
import prd.minecraft.suit.core.gui.SuitInputGui
import prd.minecraft.suit.core.gui.SuitTelemetryApi
import prd.minecraft.suit.core.gui.SuitTelemetryApi.HudChannelPriority
import prd.minecraft.suit.core.gui.SuitUiSounds
import prd.minecraft.suit.core.inventory.InventoryDelivery
import prd.minecraft.suit.database.DatabaseManager
import prd.minecraft.suit.exosuit.ArmoryWorkbenchSession
import prd.minecraft.suit.exosuit.PresetAutoPlaceReport
import prd.minecraft.suit.exosuit.SuitArmoryPreset
import prd.minecraft.suit.exosuit.SuitLoadoutBlueprintCodec
import prd.minecraft.suit.exosuit.SuitLoadoutBlueprintPayload
import prd.minecraft.suit.exosuit.SuitLoadoutBlueprintRecord
import prd.minecraft.suit.exosuit.SuitLoadoutBlueprintService
import prd.minecraft.suit.exosuit.SuitPartCatalog
import prd.minecraft.suit.exosuit.SuitPartRegistry
import prd.minecraft.suit.exosuit.SuitPartSlot
import prd.minecraft.suit.thread.ServerSessionGuard
import java.util.UUID

/**
 * Armory Sub-Screen 2 — Blueprint Manager (`9x6`, `ADR-022`, `INV-PART-CONSERVATION`).
 *
 * - Row 0 (`0..2`): 3 official presets (Mobility / Heavy / Support)
 * - Row 1..2 (`9..26`): 18 player-owned PostgreSQL blueprints (`suit_loadout_blueprints`)
 * - Bottom player inventory click on physical blueprint paper (`CUSTOM_DATA["suit_loadout_blueprint"]`):
 *   Left-click = auto-place owned physical parts | Right-click = save to personal DB
 * - Row 5: `45` Back to Armory · `48` Save current layout (`SuitInputGui`) · `49` Mint tradable paper (1 paper) · `50` `SLB1:` chat copy
 */
class ArmoryBlueprintGui internal constructor(
    override val viewer: ServerPlayer,
    override val session: ArmoryWorkbenchSession,
    override val stationPos: BlockPos?,
    override val stationLevelKey: ResourceKey<Level>?,
    override val lockToken: Long = 0L,
    override val originalWorkspaceOwnerUuid: UUID? = null
) : SimpleGui(MenuType.GENERIC_9x6, viewer, false), ArmorySessionView {

    private var savedBlueprints: List<SuitLoadoutBlueprintRecord> = emptyList()
    private var loading: Boolean = true
    private var pendingDeleteId: UUID? = null
    private var loadGeneration: Long = 0L

    init {
        setLockPlayerInventory(true)
        title = Component.literal("무기고 — 설계 청사진 (공식 3 · 내 저장 18 · 공유)")
        renderBlueprints()
    }

    override fun onOpen() {
        super.onOpen()
        refreshSavedBlueprintsAsync()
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
            val invSlot = SuitArmoryGui.mapScreenPlayerSlotToInventoryIndex(index) ?: return true
            val stack = viewer.inventory.getItem(invSlot)
            val paperPayload = SuitLoadoutBlueprintCodec.readPaperStack(stack) ?: return true
            if (type.isRight) {
                savePayloadToDbAsync(paperPayload.name, paperPayload, reopenAfter = false)
            } else {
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
                val report = session.applyBlueprintPayloadFromInventory(paperPayload, viewer.inventory)
                notifyAutoPlaceReport(paperPayload.name, report)
                renderBlueprints()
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

    private fun refreshSavedBlueprintsAsync() {
        val handle = DatabaseManager.handleOrNull()
        if (handle == null) {
            loading = false
            savedBlueprints = emptyList()
            renderBlueprints()
            return
        }
        val playerUuid = viewer.uuid
        val server = viewer.level().server
        val gen = ++loadGeneration
        loading = true
        renderBlueprints()

        SuitCoreRuntime.ioScope.launch {
            try {
                val list = SuitLoadoutBlueprintService(handle).listByOwner(playerUuid)
                ServerSessionGuard.runOnValidatedPlayer(server, playerUuid, viewer) {
                    if (!isOpen || gen != loadGeneration) return@runOnValidatedPlayer
                    savedBlueprints = list
                    loading = false
                    renderBlueprints()
                }
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: Exception) {
                SuitCoreRuntime.logger.error("Failed to load personal loadout blueprints for {}", playerUuid, ex)
                ServerSessionGuard.runOnValidatedPlayer(server, playerUuid, viewer) {
                    if (!isOpen || gen != loadGeneration) return@runOnValidatedPlayer
                    loading = false
                    renderBlueprints()
                }
            }
        }
    }

    private fun renderBlueprints() {
        for (slot in 0 until 54) clearSlot(slot)

        // Row 0 (0..2): 3 official presets
        renderOfficialPresetSlot(0, SuitPartCatalog.PRESET_MOBILITY, Items.FEATHER)
        renderOfficialPresetSlot(1, SuitPartCatalog.PRESET_HEAVY, Items.NETHERITE_CHESTPLATE)
        renderOfficialPresetSlot(2, SuitPartCatalog.PRESET_SUPPORT, Items.SHIELD)

        setSlot(
            8,
            GuiElementBuilder(Items.BOOK)
                .setName(Component.literal("청사진 사용 안내").withStyle(ChatFormatting.AQUA))
                .addLoreLine(Component.literal("• 공식/개인 청사진 좌클릭: 보유 실물 부품만 자동 배치").withStyle(ChatFormatting.GRAY))
                .addLoreLine(Component.literal("• 개인 청사진 우클릭 2회: 삭제").withStyle(ChatFormatting.GRAY))
                .addLoreLine(Component.literal("• 인벤토리 물리 청사진 종이 클릭: 좌=배치 / 우=내 DB 저장").withStyle(ChatFormatting.YELLOW))
                .addLoreLine(Component.literal("• 무료 부품 생성 0%").withStyle(ChatFormatting.GREEN))
                .build()
        )

        // Row 1..2 (9..26, 18 personal DB slots)
        if (loading) {
            setSlot(
                13,
                GuiElementBuilder(Items.CLOCK)
                    .setName(Component.literal("개인 청사진을 불러오는 중...").withStyle(ChatFormatting.YELLOW))
                    .build()
            )
        } else {
            for (i in 0 until SuitLoadoutBlueprintService.MAX_BLUEPRINTS_PER_OWNER) {
                val guiSlot = 9 + i
                val record = savedBlueprints.getOrNull(i)
                if (record == null) {
                    setSlot(
                        guiSlot,
                        GuiElementBuilder(Items.GLASS_PANE)
                            .setName(Component.literal("개인 청사진 슬롯 #${i + 1} (비어 있음)").withStyle(ChatFormatting.DARK_GRAY))
                            .addLoreLine(Component.literal("하단 저장 버튼으로 현재 무기고 배치를 저장하세요.").withStyle(ChatFormatting.GRAY))
                            .build()
                    )
                } else {
                    val isPendingDelete = pendingDeleteId == record.blueprintUuid
                    val weapons = record.payload.activeSlots.values.count { pid ->
                        SuitPartRegistry.findPart(pid)?.slot == SuitPartSlot.MUZZLE
                    }
                    val builder = GuiElementBuilder(if (isPendingDelete) Items.TNT else Items.FILLED_MAP)
                        .setName(
                            Component.literal(
                                if (isPendingDelete) "[삭제 확인] ${record.name} (우클릭 재확인)"
                                else "내 청사진 #${i + 1}: ${record.name}"
                            ).withStyle(if (isPendingDelete) ChatFormatting.RED else ChatFormatting.AQUA)
                        )
                        .addLoreLine(
                            Component.literal(
                                "ID ${record.blueprintUuid.toString().take(8)}… | 무장 ${weapons} | 활성 ${record.payload.activeSlots.size} | 칩 ${record.payload.softwarePartIds.size}"
                            ).withStyle(ChatFormatting.GRAY)
                        )
                    appendChecklistLore(builder, record.payload)
                    builder.addLoreLine(
                        Component.literal(
                            if (isPendingDelete) "한 번 더 우클릭하면 영구 삭제됩니다 (좌클릭 취소)"
                            else "좌클릭: 자동 배치 | 우클릭: 삭제 | Shift+클릭: ID/코드 공유"
                        ).withStyle(if (isPendingDelete) ChatFormatting.RED else ChatFormatting.YELLOW)
                    )
                    if (isPendingDelete) builder.glow()
                    builder.setCallback { _, clickType, _, _ ->
                        if (clickType.shift) {
                            SuitUiSounds.playClick(viewer)
                            pendingDeleteId = null
                            sendSavedBlueprintShareMessage(viewer, record)
                        } else if (clickType.isRight) {
                            if (!session.escrow.isEditable) return@setCallback
                            if (pendingDeleteId == record.blueprintUuid) {
                                SuitUiSounds.playClick(viewer)
                                pendingDeleteId = null
                                deleteBlueprintAsync(record)
                            } else {
                                SuitUiSounds.playClick(viewer)
                                pendingDeleteId = record.blueprintUuid
                                renderBlueprints()
                            }
                        } else {
                            if (pendingDeleteId != null) {
                                SuitUiSounds.playClick(viewer)
                                pendingDeleteId = null
                                renderBlueprints()
                            } else if (session.escrow.isEditable) {
                                val zoneAccess = prd.minecraft.suit.core.gui.SuitGuiApi.reevaluateContainerAccess(viewer)
                                if (zoneAccess == prd.minecraft.suit.core.gui.SuitGuiApi.ZoneContainerAccessState.DENY_CLOSED) {
                                    close()
                                    return@setCallback
                                }
                                if (zoneAccess == prd.minecraft.suit.core.gui.SuitGuiApi.ZoneContainerAccessState.WITHDRAW_ONLY) {
                                    SuitTelemetryApi.publishActionBar(
                                        viewer,
                                        HudChannelPriority.CRITICAL_ALERT,
                                        2_000L,
                                        Component.literal("[보안 구역] 반출 유예 기간에는 부품을 투입할 수 없습니다.").withStyle(ChatFormatting.RED)
                                    )
                                    SuitUiSounds.playError(viewer)
                                    return@setCallback
                                }
                                val report = session.applyBlueprintPayloadFromInventory(record.payload, viewer.inventory)
                                notifyAutoPlaceReport(record.name, report)
                                renderBlueprints()
                            }
                        }
                    }
                    setSlot(guiSlot, builder.build())
                }
            }
        }

        // Row 5 (45): Back to Armory Main
        setSlot(
            45,
            GuiElementBuilder(Items.ARROW)
                .setName(Component.literal("무기고 메인으로 돌아가기").withStyle(ChatFormatting.YELLOW))
                .addLoreLine(Component.literal("투입한 부품을 유지한 채 메인 창으로 복귀합니다.").withStyle(ChatFormatting.GRAY))
                .setCallback(Runnable {
                    SuitUiSounds.playClick(viewer)
                    SuitArmoryGui.reopenMain(this)
                })
                .build()
        )

        // Row 5 (48): Save current layout via SuitInputGui (keeps escrow alive across SignGui!)
        setSlot(
            48,
            GuiElementBuilder(Items.WRITABLE_BOOK)
                .setName(Component.literal("현재 배치를 내 청사진으로 저장").withStyle(ChatFormatting.GREEN))
                .addLoreLine(Component.literal("표지판에 이름(1..16자)을 입력해 개인 보관함(최대 18칸)에 저장").withStyle(ChatFormatting.GRAY))
                .addLoreLine(Component.literal("저장 시 디스코드 공유용 청사진 ID가 발급됩니다.").withStyle(ChatFormatting.AQUA))
                .setCallback(Runnable {
                    if (!session.escrow.isEditable) return@Runnable
                    val preview = session.exportCurrentBlueprintPayload("preview")
                    if (preview.isEmpty()) {
                        SuitTelemetryApi.publishActionBar(
                            viewer,
                            HudChannelPriority.CRITICAL_ALERT,
                            2_000L,
                            Component.literal("[청사진] 저장할 부품이 무기고에 투입되어 있지 않습니다.").withStyle(ChatFormatting.YELLOW)
                        )
                        SuitUiSounds.playError(viewer)
                        return@Runnable
                    }
                    SuitUiSounds.playClick(viewer)
                    // Keep escrow & openGuis active during SignGui input (death/disconnect still settles via forceSettle)
                    session.beginSubGuiSwitch()
                    val opened = SuitInputGui.promptText(
                        player = viewer,
                        promptLines = listOf("^^^^^^^^^^^^^^^", "청사진 이름 (1~16자)", "빈칸 완료 시 취소"),
                        maxLength = 16,
                        onSubmit = { enteredName ->
                            if (!session.escrow.isEditable) return@promptText
                            val payload = session.exportCurrentBlueprintPayload(enteredName)
                            savePayloadToDbAsync(enteredName, payload, reopenAfter = true)
                        },
                        onCancel = { reopenBlueprintGui() },
                        onTickGuard = {
                            SuitArmoryGui.isStationContextValid(viewer, stationPos, stationLevelKey) && session.escrow.isEditable
                        }
                    )
                    if (!opened) {
                        session.finishSubGuiSwitch()
                        if (!isOpen) {
                            settleEscrowOnClose(
                                isDeathHook = false,
                                isDisconnectHook = false,
                                synchronousDbFlush = false,
                                forceSettle = true
                            )
                        }
                    }
                })
                .build()
        )

        // Row 5 (49): Mint tradable physical blueprint paper (consumes 1 plain vanilla paper)
        setSlot(
            49,
            GuiElementBuilder(Items.PAPER)
                .setName(Component.literal("물리 청사진 종이 발급 (거래/공유용)").withStyle(ChatFormatting.AQUA))
                .addLoreLine(Component.literal("인벤토리의 일반 종이 1장을 소모해 설계 종이 아이템 발급").withStyle(ChatFormatting.GRAY))
                .addLoreLine(Component.literal("무료 부품 생성 불가 · 적용 시 보유 실물 부품만 배치").withStyle(ChatFormatting.YELLOW))
                .setCallback(Runnable { mintBlueprintPaper() })
                .build()
        )

        // Row 5 (50): Export share code to chat with ClickEvent.CopyToClipboard
        setSlot(
            50,
            GuiElementBuilder(Items.NAME_TAG)
                .setName(Component.literal("공유 코드 내보내기").withStyle(ChatFormatting.YELLOW))
                .addLoreLine(Component.literal("저장 없이 현재 배치를 공유 코드로 즉시 복사할 수 있습니다.").withStyle(ChatFormatting.GRAY))
                .addLoreLine(Component.literal("저장된 청사진은 Shift+클릭으로 짧은 ID 공유 가능").withStyle(ChatFormatting.AQUA))
                .setCallback(Runnable { exportShareCodeToChat() })
                .build()
        )

        // Row 5 (51): Import by Blueprint ID or share code via chat command suggestion
        setSlot(
            51,
            GuiElementBuilder(Items.COMPASS)
                .setName(Component.literal("청사진 ID / 공유 코드 불러오기").withStyle(ChatFormatting.GREEN))
                .addLoreLine(Component.literal("디스코드 등에서 공유받은 청사진 ID나 공유 코드를").withStyle(ChatFormatting.GRAY))
                .addLoreLine(Component.literal("종이 없이 /suit blueprint import <ID|코드> 로 즉시 등록!").withStyle(ChatFormatting.YELLOW))
                .setCallback(Runnable {
                    val suggestBtn = Component.literal("[클릭하여 /suit blueprint import 입력]")
                        .withStyle(
                            Style.EMPTY
                                .withColor(ChatFormatting.GREEN)
                                .withUnderlined(true)
                                .withClickEvent(ClickEvent.SuggestCommand("/suit blueprint import "))
                        )
                    val infoBtn = Component.literal("  [미리보기: /suit blueprint info <ID>]")
                        .withStyle(
                            Style.EMPTY
                                .withColor(ChatFormatting.GRAY)
                                .withClickEvent(ClickEvent.SuggestCommand("/suit blueprint info "))
                        )
                    viewer.sendSystemMessage(
                        Component.literal("[슈트 청사진] ").withStyle(ChatFormatting.GOLD)
                            .append(suggestBtn)
                            .append(infoBtn)
                    )
                    SuitTelemetryApi.publishActionBar(
                        viewer,
                        HudChannelPriority.SHIELD_COMBAT,
                        1_800L,
                        Component.literal("[청사진] 채팅창에 ID/코드 가져오기 명령을 출력했습니다.").withStyle(ChatFormatting.GREEN)
                    )
                    SuitUiSounds.playSuccess(viewer)
                })
                .build()
        )
    }

    private fun renderOfficialPresetSlot(guiSlot: Int, preset: SuitArmoryPreset, icon: Item) {
        val payload = SuitLoadoutBlueprintPayload.fromPreset(preset)
        val builder = GuiElementBuilder(icon)
            .setName(Component.literal("공식 프리셋: ${preset.displayName}").withStyle(ChatFormatting.GOLD))
            .addLoreLine(Component.literal(preset.description).withStyle(ChatFormatting.GRAY))
            .addLoreLine(Component.literal("클릭 시 보유 중인 실물 부품만 자동 배치 (무료 생성 불가)").withStyle(ChatFormatting.YELLOW))
        appendChecklistLore(builder, payload)
        builder.setCallback(Runnable {
            if (session.escrow.isEditable) {
                val zoneAccess = prd.minecraft.suit.core.gui.SuitGuiApi.reevaluateContainerAccess(viewer)
                if (zoneAccess == prd.minecraft.suit.core.gui.SuitGuiApi.ZoneContainerAccessState.DENY_CLOSED) {
                    close()
                    return@Runnable
                }
                if (zoneAccess == prd.minecraft.suit.core.gui.SuitGuiApi.ZoneContainerAccessState.WITHDRAW_ONLY) {
                    SuitTelemetryApi.publishActionBar(
                        viewer,
                        HudChannelPriority.CRITICAL_ALERT,
                        2_000L,
                        Component.literal("[보안 구역] 반출 유예 기간에는 부품을 투입할 수 없습니다.").withStyle(ChatFormatting.RED)
                    )
                    SuitUiSounds.playError(viewer)
                    return@Runnable
                }
                val report = session.applyPresetFromInventory(preset, viewer.inventory)
                notifyAutoPlaceReport(preset.displayName, report)
                renderBlueprints()
            }
        })
        setSlot(guiSlot, builder.build())
    }

    private fun appendChecklistLore(builder: GuiElementBuilder, payload: SuitLoadoutBlueprintPayload) {
        for (reqId in payload.allRequiredPartIds().take(8)) {
            val loaded = session.hasPartLoaded(reqId)
            val name = SuitPartRegistry.findPart(reqId)?.displayName ?: reqId
            builder.addLoreLine(
                Component.literal("  ${if (loaded) "[투입됨]" else "[필요]"} $name")
                    .withStyle(if (loaded) ChatFormatting.GREEN else ChatFormatting.GRAY)
            )
        }
        val extra = payload.allRequiredPartIds().size - 8
        if (extra > 0) {
            builder.addLoreLine(Component.literal("  ... 외 ${extra}개 부품").withStyle(ChatFormatting.DARK_GRAY))
        }
    }

    private fun notifyAutoPlaceReport(label: String, report: PresetAutoPlaceReport) {
        if (report.missingPartIds.isEmpty()) {
            SuitTelemetryApi.publishActionBar(
                viewer,
                HudChannelPriority.SHIELD_COMBAT,
                1_800L,
                Component.literal("[청사진:$label] 부품 자동 배치 완료 (${report.placedPartIds.size}개)").withStyle(ChatFormatting.GREEN)
            )
            SuitUiSounds.playSuccess(viewer)
        } else {
            val missingNames = report.missingPartIds.take(4).joinToString(", ") {
                SuitPartRegistry.findPart(it)?.displayName ?: it
            }
            val suffix = if (report.missingPartIds.size > 4) " 외 ${report.missingPartIds.size - 4}개" else ""
            SuitTelemetryApi.publishActionBar(
                viewer,
                HudChannelPriority.CRITICAL_ALERT,
                2_200L,
                Component.literal("[청사진:$label] ${report.placedPartIds.size}개 배치, 부족 ${report.missingPartIds.size}개: $missingNames$suffix")
                    .withStyle(ChatFormatting.YELLOW)
            )
            SuitUiSounds.playClick(viewer)
        }
    }

    private fun reopenBlueprintGui() {
        if (!session.escrow.isEditable) return
        val pos = stationPos
        if (pos != null) {
            SuitGuiApi.reattachBlockContainer(viewer, pos)
            if (SuitGuiApi.reevaluateContainerAccess(viewer) == SuitGuiApi.ZoneContainerAccessState.DENY_CLOSED) {
                viewer.sendSystemMessage(
                    Component.literal("[무기고] 보안 구역 권한 변경으로 무기고 세션을 종료합니다.")
                        .withStyle(ChatFormatting.RED)
                )
                settleEscrowOnClose(
                    isDeathHook = false,
                    isDisconnectHook = false,
                    synchronousDbFlush = false,
                    forceSettle = true
                )
                return
            }
        }
        if (!SuitArmoryGui.isStationContextValid(viewer, stationPos, stationLevelKey)) {
            viewer.sendSystemMessage(
                Component.literal("[무기고] 무기고 설비에서 멀어지거나 설비가 제거되어 세션을 종료합니다.")
                    .withStyle(ChatFormatting.YELLOW)
            )
            settleEscrowOnClose(
                isDeathHook = false,
                isDisconnectHook = false,
                synchronousDbFlush = false,
                forceSettle = true
            )
            return
        }
        SuitArmoryGui.switchToSubGui(
            this,
            ArmoryBlueprintGui(
                viewer,
                session,
                stationPos,
                stationLevelKey,
                lockToken,
                originalWorkspaceOwnerUuid
            )
        )
    }

    private fun savePayloadToDbAsync(
        name: String,
        payload: SuitLoadoutBlueprintPayload,
        reopenAfter: Boolean
    ) {
        val handle = DatabaseManager.handleOrNull()
        if (handle == null) {
            viewer.sendSystemMessage(Component.literal("[슈트 청사진] 데이터베이스가 준비되지 않았습니다.").withStyle(ChatFormatting.RED))
            SuitUiSounds.playError(viewer)
            if (reopenAfter) reopenBlueprintGui()
            return
        }
        val playerUuid = viewer.uuid
        val server = viewer.level().server
        SuitCoreRuntime.ioScope.launch {
            try {
                val saved = SuitLoadoutBlueprintService(handle).saveBlueprint(playerUuid, name, payload)
                ServerSessionGuard.runOnValidatedPlayer(server, playerUuid, viewer) { livePlayer ->
                    SuitUiSounds.playSuccess(livePlayer)
                    sendSavedBlueprintShareMessage(livePlayer, saved, prefixText = "'${saved.name}' 저장 완료! ")
                    if (reopenAfter) {
                        reopenBlueprintGui()
                    } else if (isOpen) {
                        refreshSavedBlueprintsAsync()
                    }
                }
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: Exception) {
                val msg = when (ex) {
                    is IllegalStateException, is IllegalArgumentException -> ex.message ?: "청사진을 저장할 수 없습니다."
                    else -> {
                        SuitCoreRuntime.logger.error("Failed to save loadout blueprint for {}", playerUuid, ex)
                        "청사진 저장 중 오류가 발생했습니다."
                    }
                }
                ServerSessionGuard.runOnValidatedPlayer(server, playerUuid, viewer) { livePlayer ->
                    SuitUiSounds.playError(livePlayer)
                    livePlayer.sendSystemMessage(Component.literal("[슈트 청사진] $msg").withStyle(ChatFormatting.RED))
                    if (reopenAfter) reopenBlueprintGui()
                }
            }
        }
    }

    private fun deleteBlueprintAsync(record: SuitLoadoutBlueprintRecord) {
        val handle = DatabaseManager.handleOrNull() ?: return
        val playerUuid = viewer.uuid
        val server = viewer.level().server
        SuitCoreRuntime.ioScope.launch {
            try {
                val deleted = SuitLoadoutBlueprintService(handle).deleteBlueprint(playerUuid, record.blueprintUuid)
                ServerSessionGuard.runOnValidatedPlayer(server, playerUuid, viewer) { livePlayer ->
                    if (deleted) {
                        SuitUiSounds.playClick(livePlayer)
                        livePlayer.sendSystemMessage(
                            Component.literal("[슈트 청사진] '${record.name}' 삭제 완료.").withStyle(ChatFormatting.YELLOW)
                        )
                    }
                    if (isOpen) refreshSavedBlueprintsAsync()
                }
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: Exception) {
                SuitCoreRuntime.logger.error("Failed to delete loadout blueprint {} for {}", record.blueprintUuid, playerUuid, ex)
            }
        }
    }

    private fun defaultBlueprintName(): String {
        val rawCore = session.activeCoreDefinition()?.displayName?.substringBefore(' ').orEmpty()
        val sanitized = rawCore.filter { it.code >= 0x20 && it.code != 0x7F && it != '§' }.trim()
        val prefix = sanitized.ifEmpty { "커스텀" }
        return "${prefix} 로드아웃".take(SuitLoadoutBlueprintPayload.MAX_NAME_LENGTH).trim()
    }

    private fun mintBlueprintPaper() {
        if (!session.escrow.isEditable) return
        val payload = session.exportCurrentBlueprintPayload(defaultBlueprintName())
        if (payload.isEmpty()) {
            SuitTelemetryApi.publishActionBar(
                viewer,
                HudChannelPriority.CRITICAL_ALERT,
                2_000L,
                Component.literal("[청사진] 발급할 부품이 무기고에 투입되어 있지 않습니다.").withStyle(ChatFormatting.YELLOW)
            )
            SuitUiSounds.playError(viewer)
            return
        }
        val paperSlot = findPlainPaperSlot(viewer.inventory)
        if (paperSlot == null) {
            SuitTelemetryApi.publishActionBar(
                viewer,
                HudChannelPriority.CRITICAL_ALERT,
                2_000L,
                Component.literal("[청사진] 인벤토리에 일반 종이 1장이 필요합니다.").withStyle(ChatFormatting.RED)
            )
            SuitUiSounds.playError(viewer)
            return
        }
        val paperStack = SuitLoadoutBlueprintCodec.createPaperStack(payload)
        // Consume 1 plain paper first (or check space if stack > 1 and inventory full)
        val sourceStack = viewer.inventory.getItem(paperSlot)
        if (sourceStack.count > 1 && !InventoryDelivery.canFitAll(viewer.inventory, paperStack, 1)) {
            SuitTelemetryApi.publishActionBar(
                viewer,
                HudChannelPriority.CRITICAL_ALERT,
                2_000L,
                Component.literal("[청사진] 인벤토리에 빈 슬롯 1칸이 필요합니다.").withStyle(ChatFormatting.RED)
            )
            SuitUiSounds.playError(viewer)
            return
        }
        sourceStack.shrink(1)
        val res = InventoryDelivery.insertUpTo(viewer.inventory, paperStack, 1)
        viewer.inventory.setChanged()
        if (res.inserted == 1) {
            SuitTelemetryApi.publishActionBar(
                viewer,
                HudChannelPriority.SHIELD_COMBAT,
                1_800L,
                Component.literal("[청사진] 거래용 물리 청사진 종이를 발급했습니다!").withStyle(ChatFormatting.GREEN)
            )
            SuitUiSounds.playSuccess(viewer)
        }
    }

    private fun exportShareCodeToChat() {
        val payload = session.exportCurrentBlueprintPayload(defaultBlueprintName())
        if (payload.isEmpty()) {
            SuitTelemetryApi.publishActionBar(
                viewer,
                HudChannelPriority.CRITICAL_ALERT,
                2_000L,
                Component.literal("[청사진] 내보낼 부품이 무기고에 투입되어 있지 않습니다.").withStyle(ChatFormatting.YELLOW)
            )
            SuitUiSounds.playError(viewer)
            return
        }
        val code = SuitLoadoutBlueprintCodec.encode(payload)
        val copyButton = Component.literal("[클릭하여 공유 코드 복사]")
            .withStyle(
                Style.EMPTY
                    .withColor(ChatFormatting.AQUA)
                    .withUnderlined(true)
                    .withClickEvent(ClickEvent.CopyToClipboard(code))
            )
        val importHint = Component.literal("  (불러오기: /suit blueprint import <ID|코드>)")
            .withStyle(
                Style.EMPTY
                    .withColor(ChatFormatting.GRAY)
                    .withClickEvent(ClickEvent.SuggestCommand("/suit blueprint import "))
            )
        viewer.sendSystemMessage(
            Component.literal("[슈트 청사진] ").withStyle(ChatFormatting.GOLD)
                .append(copyButton)
                .append(importHint)
        )
        SuitTelemetryApi.publishActionBar(
            viewer,
            HudChannelPriority.SHIELD_COMBAT,
            1_800L,
            Component.literal("[청사진] 채팅창에 공유 코드 복사 링크를 출력했습니다.").withStyle(ChatFormatting.GREEN)
        )
        SuitUiSounds.playSuccess(viewer)
    }

    private fun findPlainPaperSlot(inventory: Inventory): Int? {
        val plainPaper = net.minecraft.world.item.ItemStack(Items.PAPER)
        for (i in 0 until Inventory.INVENTORY_SIZE) {
            val stack = inventory.getItem(i)
            if (!stack.isEmpty && net.minecraft.world.item.ItemStack.isSameItemSameComponents(stack, plainPaper)) {
                return i
            }
        }
        return null
    }

    companion object {
        internal fun sendSavedBlueprintShareMessage(
            player: ServerPlayer,
            record: SuitLoadoutBlueprintRecord,
            prefixText: String = "'${record.name}' 공유 — "
        ) {
            val idStr = record.blueprintUuid.toString()
            val code = SuitLoadoutBlueprintCodec.encode(record.payload)
            val copyIdBtn = Component.literal("[ID 복사: ${idStr.take(8)}…]")
                .withStyle(
                    Style.EMPTY
                        .withColor(ChatFormatting.AQUA)
                        .withUnderlined(true)
                        .withClickEvent(ClickEvent.CopyToClipboard(idStr))
                )
            val copyCodeBtn = Component.literal(" [공유 코드 복사]")
                .withStyle(
                    Style.EMPTY
                        .withColor(ChatFormatting.YELLOW)
                        .withUnderlined(true)
                        .withClickEvent(ClickEvent.CopyToClipboard(code))
                )
            val hint = Component.literal(" (타인 불러오기: /suit blueprint import <ID>)")
                .withStyle(ChatFormatting.GRAY)
            player.sendSystemMessage(
                Component.literal("[슈트 청사진] $prefixText").withStyle(ChatFormatting.GREEN)
                    .append(copyIdBtn)
                    .append(copyCodeBtn)
                    .append(hint)
            )
        }
    }
}
