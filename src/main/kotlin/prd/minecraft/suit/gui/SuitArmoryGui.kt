package prd.minecraft.suit.gui

import eu.pb4.sgui.api.ClickType
import eu.pb4.sgui.api.elements.GuiElementBuilder
import eu.pb4.sgui.api.gui.SimpleGui
import kotlinx.coroutines.launch
import net.minecraft.ChatFormatting
import net.minecraft.network.chat.Component
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.entity.EquipmentSlot
import net.minecraft.world.inventory.ContainerInput
import net.minecraft.world.inventory.MenuType
import net.minecraft.world.item.Item
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.Items
import prd.minecraft.suit.Suit
import prd.minecraft.suit.bazaar.BazaarCoordinator
import prd.minecraft.suit.bazaar.InventoryDelivery
import prd.minecraft.suit.command.SuitCommand
import prd.minecraft.suit.config.DynamicParameterRegistry
import prd.minecraft.suit.database.DatabaseManager
import prd.minecraft.suit.exosuit.ArmorConstraintValidator
import prd.minecraft.suit.exosuit.ArmoryWorkbenchSession
import prd.minecraft.suit.exosuit.ExosuitCarrierItem
import prd.minecraft.suit.exosuit.SuitArmoryPreset
import prd.minecraft.suit.exosuit.SuitArmoryService
import prd.minecraft.suit.exosuit.SuitPartCatalog
import prd.minecraft.suit.exosuit.SuitPartRegistry
import prd.minecraft.suit.exosuit.SuitPartSlot
import prd.minecraft.suit.exosuit.SuitService
import prd.minecraft.suit.exosuit.SuitTuneResult
import prd.minecraft.suit.exosuit.WorkbenchCommitPlan
import prd.minecraft.suit.exosuit.WorkbenchInsertResult

/**
 * Per-player transactional sgui Armory Workbench (`REQ-3A1-005`, `REQ-3A1-006`, `INV-PART-CONSERVATION`).
 *
 * - Opened by right-clicking [prd.minecraft.suit.exosuit.ArmoryStationBlock] (or OP `/suit armory`).
 * - Clicking items in the player's own inventory auto-routes physical cores, mutable suits, 4-piece real armor,
 *   and physical parts into workbench slots; clicking a filled workbench slot returns the item.
 * - Closing or failing DB commit returns 100% of uncommitted player items without loss or duplication.
 */
class SuitArmoryGui private constructor(
    private val viewer: ServerPlayer
) : SimpleGui(MenuType.GENERIC_9x6, viewer, false) {

    private val session = ArmoryWorkbenchSession(viewer.level().registryAccess())
    private var committing: Boolean = false

    init {
        title = Component.literal("Suit 무기고 워크벤치 (Armory Station)")
        renderWorkbench()
    }

    override fun onAnyClick(index: Int, type: ClickType, action: ContainerInput): Boolean {
        if (committing) return false
        // Player inventory area starts at slot index 54 in GENERIC_9x6 (36 main slots: 54..89)
        if (index >= 54) {
            val invSlot = mapScreenPlayerSlotToInventoryIndex(index) ?: return false
            val stack = viewer.inventory.getItem(invSlot)
            if (stack.isEmpty) return false
            when (val res = session.autoInsertFromPlayerItem(stack)) {
                is WorkbenchInsertResult.Accepted -> {
                    stack.shrink(1)
                    viewer.inventory.setChanged()
                    viewer.sendOverlayMessage(Component.literal("[Armory] ${res.description}").withStyle(ChatFormatting.GREEN))
                    renderWorkbench()
                }
                is WorkbenchInsertResult.Rejected -> {
                    viewer.sendOverlayMessage(Component.literal("[Armory] ${res.reason}").withStyle(ChatFormatting.RED))
                }
            }
            return false
        }
        return super.onAnyClick(index, type, action)
    }

    override fun onRemoved() {
        if (!session.committed) {
            val returned = session.drainAllEscrowedItems()
            returnItemsToPlayer(returned)
            if (returned.isNotEmpty()) {
                viewer.sendSystemMessage(
                    Component.literal("[Suit Armory] 미적용 투입 아이템 ${returned.size}개를 인벤토리로 반환했습니다.")
                        .withStyle(ChatFormatting.YELLOW)
                )
            }
        }
        super.onRemoved()
    }

    private fun renderWorkbench() {
        for (slot in 0 until 54) clearSlot(slot)

        // Row 0: 4 Real Armor Slots (0..3) + Central Core/Suit Slot (4) + Guide (8)
        renderArmorSlot(0, EquipmentSlot.HEAD, Items.IRON_HELMET)
        renderArmorSlot(1, EquipmentSlot.CHEST, Items.IRON_CHESTPLATE)
        renderArmorSlot(2, EquipmentSlot.LEGS, Items.IRON_LEGGINGS)
        renderArmorSlot(3, EquipmentSlot.FEET, Items.IRON_BOOTS)
        renderPrimarySlot(4)
        setSlot(
            8,
            GuiElementBuilder(Items.BOOK)
                .setName(Component.literal("무기고 사용 안내").withStyle(ChatFormatting.AQUA))
                .addLoreLine(Component.literal("1. 하단 인벤토리에서 코어(또는 기존 슈트), 갑옷, 부품을 클릭해 투입").withStyle(ChatFormatting.GRAY))
                .addLoreLine(Component.literal("2. 상단 슬롯을 다시 클릭하면 회수 가능").withStyle(ChatFormatting.GRAY))
                .addLoreLine(Component.literal("3. GUI를 닫으면 미확정 아이템은 100% 반환됩니다.").withStyle(ChatFormatting.GREEN))
                .build()
        )

        // Row 1: 4 Core Functional Part Slots (10, 12, 14, 16)
        renderFunctionalSlot(10, SuitPartSlot.ARMOR, Items.IRON_CHESTPLATE)
        renderFunctionalSlot(12, SuitPartSlot.PROPULSION, Items.FIREWORK_ROCKET)
        renderFunctionalSlot(14, SuitPartSlot.FRAME, Items.PISTON)
        renderFunctionalSlot(16, SuitPartSlot.MUZZLE, Items.CROSSBOW)

        // Row 2: Variable Tactical Active Slots (19..24, up to core.tacticalSlotCount)
        val tacCap = session.tacticalCapacity()
        for (i in 0 until 6) {
            val guiSlot = 19 + i
            if (i >= tacCap) {
                setSlot(
                    guiSlot,
                    GuiElementBuilder(Items.IRON_BARS)
                        .setName(Component.literal("전술 슬롯 #${i + 1} (코어 미지원)").withStyle(ChatFormatting.DARK_GRAY))
                        .build()
                )
            } else {
                val stack = session.tacticalStack(i)
                if (stack.isEmpty) {
                    setSlot(
                        guiSlot,
                        GuiElementBuilder(Items.GLASS_PANE)
                            .setName(Component.literal("전술 슬롯 #${i + 1} (비어 있음)").withStyle(ChatFormatting.LIGHT_PURPLE))
                            .addLoreLine(Component.literal("인벤토리에서 전술 부품 클릭 투입").withStyle(ChatFormatting.GRAY))
                            .build()
                    )
                } else {
                    setSlot(guiSlot, stack.copy()) { _, _, _, _ ->
                        if (!committing) {
                            val removed = session.removeTactical(i)
                            if (!removed.isEmpty) returnItemsToPlayer(listOf(removed))
                            renderWorkbench()
                        }
                    }
                }
            }
        }

        // Row 3: Variable Software Chip Slots (28..31) + 3 Beginner Preset Guides (33, 34, 35)
        val swCap = session.softwareCapacity()
        for (i in 0 until 4) {
            val guiSlot = 28 + i
            if (i >= swCap) {
                setSlot(
                    guiSlot,
                    GuiElementBuilder(Items.IRON_BARS)
                        .setName(Component.literal("소프트웨어 #${i + 1} (코어 미지원)").withStyle(ChatFormatting.DARK_GRAY))
                        .build()
                )
            } else {
                val stack = session.softwareStack(i)
                if (stack.isEmpty) {
                    setSlot(
                        guiSlot,
                        GuiElementBuilder(Items.GLASS_PANE)
                            .setName(Component.literal("소프트웨어 슬롯 #${i + 1} (비어 있음)").withStyle(ChatFormatting.BLUE))
                            .addLoreLine(Component.literal("인벤토리에서 소프트웨어 칩 클릭 투입").withStyle(ChatFormatting.GRAY))
                            .build()
                    )
                } else {
                    setSlot(guiSlot, stack.copy()) { _, _, _, _ ->
                        if (!committing) {
                            val removed = session.removeSoftware(i)
                            if (!removed.isEmpty) returnItemsToPlayer(listOf(removed))
                            renderWorkbench()
                        }
                    }
                }
            }
        }

        renderPresetGuideSlot(33, SuitPartCatalog.PRESET_MOBILITY, Items.FEATHER)
        renderPresetGuideSlot(34, SuitPartCatalog.PRESET_HEAVY, Items.NETHERITE_CHESTPLATE)
        renderPresetGuideSlot(35, SuitPartCatalog.PRESET_SUPPORT, Items.SHIELD)

        // Row 4: Live Composed Preview (40)
        val defaultFee = DynamicParameterRegistry.snapshot().armoryDefaultTuningFeeCoins
        val planResult = session.buildCommitPlan(defaultFee)
        val plan = planResult.getOrNull()
        if (plan != null) {
            val composed = plan.assembly
            val sealLabel = if (composed.sealed) "출하 즉시 영구 봉인" else "재튜닝 가능"
            val feeLine = if (plan.mode == WorkbenchCommitPlan.Mode.TUNE_EXISTING) {
                "튜닝 수수료: ${plan.tuningFeeCoins} 코인"
            } else {
                "신규 조립 출하 (수수료 0 코인)"
            }
            setSlot(
                40,
                GuiElementBuilder(Items.NETHER_STAR)
                    .setName(Component.literal("조립/튜닝 예상 스펙").withStyle(ChatFormatting.AQUA))
                    .addLoreLine(Component.literal("연료: ${composed.bakedSpec.maxFuel} (도약 ${composed.bakedSpec.impulseFuelCost})").withStyle(ChatFormatting.GRAY))
                    .addLoreLine(Component.literal("발열: ${composed.bakedSpec.maxHeat.toInt()}°C | 냉각: ${String.format("%.1f", composed.bakedSpec.passiveCoolingPerSecond)}°C/s").withStyle(ChatFormatting.GRAY))
                    .addLoreLine(Component.literal("추력: ${String.format("%.2f", composed.bakedSpec.baseThrustSpeed)} | 스택: ${composed.bakedSpec.maxImpulseCharges}").withStyle(ChatFormatting.GRAY))
                    .addLoreLine(Component.literal("체적(Scale): x${String.format("%.2f", composed.loadout.scaleModifier)} | 실탄 -${(composed.loadout.ballisticMitigation * 100).toInt()}% / 폭발 -${(composed.loadout.explosionMitigation * 100).toInt()}%").withStyle(ChatFormatting.YELLOW))
                    .addLoreLine(Component.literal("전개 모드: ${composed.deploymentMode.displayName} | $sealLabel").withStyle(ChatFormatting.GOLD))
                    .addLoreLine(Component.literal(feeLine).withStyle(ChatFormatting.GREEN))
                    .build()
            )
        } else {
            setSlot(
                40,
                GuiElementBuilder(Items.GLASS_PANE)
                    .setName(Component.literal("조립 조건 미충족").withStyle(ChatFormatting.YELLOW))
                    .addLoreLine(Component.literal(planResult.exceptionOrNull()?.message ?: "필수 부품을 모두 투입하세요.").withStyle(ChatFormatting.GRAY))
                    .build()
            )
        }

        // Row 5: Cancel (45) & Commit (49)
        setSlot(
            45,
            GuiElementBuilder(Items.REDSTONE_BLOCK)
                .setName(Component.literal("취소 및 투입 아이템 전체 반환").withStyle(ChatFormatting.RED))
                .setCallback(Runnable {
                    if (!committing) close()
                })
                .build()
        )

        val canCommit = plan != null && !committing
        val commitLabel = when {
            committing -> "트랜잭션 처리 중..."
            plan?.mode == WorkbenchCommitPlan.Mode.TUNE_EXISTING -> "슈트 재튜닝 확정 (-${plan.tuningFeeCoins} 코인)"
            else -> "슈트 조립 출하 확정"
        }
        setSlot(
            49,
            GuiElementBuilder(if (canCommit) Items.ANVIL else Items.BARRIER)
                .setName(Component.literal(commitLabel).withStyle(if (canCommit) ChatFormatting.GREEN else ChatFormatting.DARK_GRAY))
                .addLoreLine(
                    Component.literal(
                        if (plan == null) planResult.exceptionOrNull()?.message ?: "필수 슬롯을 채워주세요."
                        else "클릭 시 PostgreSQL 트랜잭션으로 확정 및 출하합니다."
                    ).withStyle(ChatFormatting.GRAY)
                )
                .setCallback(Runnable {
                    if (plan != null && !committing) {
                        executeCommit(plan)
                    }
                })
                .build()
        )
    }

    private fun renderPrimarySlot(guiSlot: Int) {
        val stack = session.primaryItemStack()
        if (stack.isEmpty) {
            setSlot(
                guiSlot,
                GuiElementBuilder(Items.GOLD_BLOCK)
                    .setName(Component.literal("중앙 슬롯: 물리 코어 또는 기존 슈트").withStyle(ChatFormatting.GOLD))
                    .addLoreLine(Component.literal("인벤토리에서 물리 코어(신규) 또는 비봉인 슈트(재튜닝)를 클릭 투입").withStyle(ChatFormatting.GRAY))
                    .build()
            )
        } else {
            setSlot(guiSlot, stack.copy()) { _, _, _, _ ->
                if (!committing) {
                    val returned = session.removePrimary()
                    returnItemsToPlayer(returned)
                    renderWorkbench()
                }
            }
        }
    }

    private fun renderArmorSlot(guiSlot: Int, armorSlot: EquipmentSlot, placeholder: Item) {
        val stack = session.armorStack(armorSlot)
        if (stack.isEmpty) {
            setSlot(
                guiSlot,
                GuiElementBuilder(placeholder)
                    .setName(Component.literal("실물 갑옷: ${ArmorConstraintValidator.slotDisplayName(armorSlot)} (비어 있음)").withStyle(ChatFormatting.WHITE))
                    .addLoreLine(Component.literal("인벤토리에서 실제 갑옷(염색/트림/인챈트 유지)을 클릭 투입").withStyle(ChatFormatting.GRAY))
                    .build()
            )
        } else {
            setSlot(guiSlot, stack.copy()) { _, _, _, _ ->
                if (!committing) {
                    val removed = session.removeArmorPiece(armorSlot)
                    if (!removed.isEmpty) returnItemsToPlayer(listOf(removed))
                    renderWorkbench()
                }
            }
        }
    }

    private fun renderFunctionalSlot(guiSlot: Int, partSlot: SuitPartSlot, placeholder: Item) {
        val stack = session.partStack(partSlot)
        if (stack.isEmpty) {
            setSlot(
                guiSlot,
                GuiElementBuilder(placeholder)
                    .setName(Component.literal("${partSlot.displayName} 슬롯 (필수)").withStyle(ChatFormatting.AQUA))
                    .addLoreLine(Component.literal("인벤토리에서 물리 ${partSlot.displayName} 부품을 클릭 투입").withStyle(ChatFormatting.GRAY))
                    .build()
            )
        } else {
            setSlot(guiSlot, stack.copy()) { _, _, _, _ ->
                if (!committing) {
                    val removed = session.removeFunctionalPart(partSlot)
                    if (!removed.isEmpty) returnItemsToPlayer(listOf(removed))
                    renderWorkbench()
                }
            }
        }
    }

    private fun renderPresetGuideSlot(guiSlot: Int, preset: SuitArmoryPreset, icon: Item) {
        val builder = GuiElementBuilder(icon)
            .setName(Component.literal("프리셋 가이드: ${preset.displayName}").withStyle(ChatFormatting.GOLD))
            .addLoreLine(Component.literal(preset.description).withStyle(ChatFormatting.GRAY))
            .addLoreLine(Component.literal("클릭 시 보유 중인 실물 부품만 자동 배치 (무료 생성 불가)").withStyle(ChatFormatting.YELLOW))
        for (reqId in listOf(preset.corePartId) + preset.requiredFunctionalPartIds()) {
            val loaded = session.hasPartLoaded(reqId)
            val name = SuitPartRegistry.findPart(reqId)?.displayName ?: reqId
            builder.addLoreLine(
                Component.literal("  ${if (loaded) "[투입됨]" else "[필요]"} $name")
                    .withStyle(if (loaded) ChatFormatting.GREEN else ChatFormatting.GRAY)
            )
        }
        builder.setCallback(Runnable {
            if (!committing) {
                val report = session.applyPresetFromInventory(preset, viewer.inventory)
                if (report.missingPartIds.isEmpty()) {
                    viewer.sendOverlayMessage(
                        Component.literal("[Armory] 프리셋 부품 자동 배치 완료 (${report.placedPartIds.size}개)").withStyle(ChatFormatting.GREEN)
                    )
                } else {
                    viewer.sendOverlayMessage(
                        Component.literal(
                            "[Armory] ${report.placedPartIds.size}개 배치, 부족 부품 ${report.missingPartIds.size}개: ${report.missingPartIds.joinToString(", ")}"
                        ).withStyle(ChatFormatting.YELLOW)
                    )
                }
                renderWorkbench()
            }
        })
        setSlot(guiSlot, builder.build())
    }

    private fun executeCommit(plan: WorkbenchCommitPlan) {
        val handle = DatabaseManager.handleOrNull()
        if (handle == null) {
            viewer.sendSystemMessage(Component.literal("[Suit Armory] 데이터베이스가 준비되지 않았습니다.").withStyle(ChatFormatting.RED))
            return
        }
        committing = true
        renderWorkbench()

        val server = viewer.level().server
        val playerUuid = viewer.uuid
        Suit.ioScope.launch {
            try {
                val armory = SuitArmoryService(handle)
                when (plan.mode) {
                    WorkbenchCommitPlan.Mode.NEW_ASSEMBLY -> {
                        val coreUuid = requireNotNull(plan.coreUuid)
                        val assembled = armory.assembleSuitFromCore(playerUuid, coreUuid, plan.assembly)
                        if (assembled == null) {
                            BazaarCoordinator.runOnValidatedPlayer(server, playerUuid, viewer) {
                                committing = false
                                viewer.sendSystemMessage(
                                    Component.literal("[Suit Armory] 코어가 이미 사용되었거나 조립할 수 없습니다. 투입 아이템을 보존했습니다.")
                                        .withStyle(ChatFormatting.RED)
                                )
                                renderWorkbench()
                            }
                            return@launch
                        }

                        val reservation = SuitService(handle).reserveSuitDelivery(playerUuid, assembled.suitUuid)
                        BazaarCoordinator.runOnValidatedPlayer(server, playerUuid, viewer) {
                            session.markCommitted()
                            committing = false
                            if (reservation == null) {
                                viewer.sendSystemMessage(
                                    Component.literal("[Suit Armory] 조립 완료! `/suit claim`으로 수령하세요. (UUID: ${assembled.suitUuid.toString().take(8)})")
                                        .withStyle(ChatFormatting.YELLOW)
                                )
                                close()
                            } else {
                                SuitCommand.deliverReservedSuit(server, handle, viewer, playerUuid, reservation) { delivered ->
                                    if (delivered) {
                                        viewer.sendSystemMessage(
                                            Component.literal(
                                                "[Suit Armory] ${plan.assembly.displayName} 조립 및 지급 완료! (UUID: ${assembled.suitUuid.toString().take(8)})"
                                            ).withStyle(ChatFormatting.GREEN)
                                        )
                                    } else {
                                        viewer.sendSystemMessage(
                                            Component.literal(
                                                "[Suit Armory] 조립 완료! 인벤토리 부족으로 보관 중이니 `/suit claim`으로 수령하세요."
                                            ).withStyle(ChatFormatting.YELLOW)
                                        )
                                    }
                                    close()
                                }
                            }
                        }
                    }

                    WorkbenchCommitPlan.Mode.TUNE_EXISTING -> {
                        val suitUuid = requireNotNull(plan.existingSuitUuid)
                        val existingCarrier = requireNotNull(plan.existingCarrier)
                        when (val result = armory.tuneExistingSuit(playerUuid, suitUuid, plan.assembly, plan.tuningFeeCoins)) {
                            is SuitTuneResult.Success -> {
                                BazaarCoordinator.runOnValidatedPlayer(server, playerUuid, viewer) {
                                    session.markCommitted()
                                    committing = false
                                    val updatedCarrier = ExosuitCarrierItem.createAssembledCarrierStack(
                                        suitUuid = suitUuid,
                                        assembly = plan.assembly,
                                        cipher = existingCarrier.cipher
                                    )
                                    val toReturn = buildList {
                                        add(updatedCarrier)
                                        addAll(plan.returnedDetachedParts)
                                        addAll(plan.returnedDetachedArmor)
                                    }
                                    returnItemsToPlayer(toReturn)
                                    val destroyedMsg = if (plan.destroyedOnRemovePartIds.isNotEmpty()) {
                                        " (탈착 소각: ${plan.destroyedOnRemovePartIds.joinToString(", ")})"
                                    } else ""
                                    viewer.sendSystemMessage(
                                        Component.literal(
                                            "[Suit Armory] 슈트 재튜닝 #${result.updatedSuit.tuningCount} 완료! (-${result.feePaid} 코인, 회수 부품 ${plan.returnedDetachedParts.size}개)$destroyedMsg"
                                        ).withStyle(ChatFormatting.GREEN)
                                    )
                                    close()
                                }
                            }
                            is SuitTuneResult.InsufficientFunds -> {
                                BazaarCoordinator.runOnValidatedPlayer(server, playerUuid, viewer) {
                                    committing = false
                                    viewer.sendSystemMessage(
                                        Component.literal("[Suit Armory] 튜닝 수수료가 부족합니다. (필요: ${result.required}, 보유: ${result.currentBalance})")
                                            .withStyle(ChatFormatting.RED)
                                    )
                                    renderWorkbench()
                                }
                            }
                            SuitTuneResult.Sealed -> {
                                BazaarCoordinator.runOnValidatedPlayer(server, playerUuid, viewer) {
                                    committing = false
                                    viewer.sendSystemMessage(
                                        Component.literal("[Suit Armory] 영구 봉인된 슈트는 튜닝할 수 없습니다.").withStyle(ChatFormatting.RED)
                                    )
                                    renderWorkbench()
                                }
                            }
                            SuitTuneResult.NotFoundOrDestroyed -> {
                                BazaarCoordinator.runOnValidatedPlayer(server, playerUuid, viewer) {
                                    committing = false
                                    viewer.sendSystemMessage(
                                        Component.literal("[Suit Armory] 이미 파괴되었거나 존재하지 않는 슈트입니다.").withStyle(ChatFormatting.RED)
                                    )
                                    renderWorkbench()
                                }
                            }
                        }
                    }
                }
            } catch (ex: Exception) {
                Suit.logger.error("Failed armory transaction for {}", playerUuid, ex)
                BazaarCoordinator.runOnValidatedPlayer(server, playerUuid, viewer) {
                    committing = false
                    viewer.sendSystemMessage(Component.literal("[Suit Armory] 무기고 처리 중 오류가 발생했습니다. 투입 아이템을 보존했습니다.").withStyle(ChatFormatting.RED))
                    renderWorkbench()
                }
            }
        }
    }

    private fun returnItemsToPlayer(stacks: List<ItemStack>) {
        for (stack in stacks) {
            if (stack.isEmpty) continue
            val res = InventoryDelivery.insertUpTo(viewer.inventory, stack, stack.count)
            if (res.remainder > 0) {
                viewer.spawnAtLocation(viewer.level(), stack.copyWithCount(res.remainder))
            }
        }
        viewer.inventory.setChanged()
    }

    private fun mapScreenPlayerSlotToInventoryIndex(screenSlot: Int): Int? {
        val relative = screenSlot - 54
        if (relative !in 0 until 36) return null
        // Container slots 54..80 -> main inventory 9..35; slots 81..89 -> hotbar 0..8
        return if (relative < 27) relative + 9 else relative - 27
    }

    companion object {
        fun open(player: ServerPlayer) {
            SuitArmoryGui(player).open()
        }
    }
}
