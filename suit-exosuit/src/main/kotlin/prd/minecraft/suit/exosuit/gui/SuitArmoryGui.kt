package prd.minecraft.suit.exosuit.gui

import eu.pb4.sgui.api.ClickType
import eu.pb4.sgui.api.elements.GuiElementBuilder
import eu.pb4.sgui.api.gui.SimpleGui
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents
import net.minecraft.ChatFormatting
import net.minecraft.core.BlockPos
import net.minecraft.network.chat.Component
import net.minecraft.resources.ResourceKey
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.entity.EquipmentSlot
import net.minecraft.world.entity.item.ItemEntity
import net.minecraft.world.inventory.ContainerInput
import net.minecraft.world.inventory.MenuType
import net.minecraft.world.item.Item
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.Items
import net.minecraft.world.item.enchantment.EnchantmentEffectComponents
import net.minecraft.world.item.enchantment.EnchantmentHelper
import net.minecraft.world.level.Level
import net.minecraft.world.level.gamerules.GameRules
import prd.minecraft.suit.config.DynamicParameterRegistry
import prd.minecraft.suit.core.SuitCoreRuntime
import prd.minecraft.suit.core.gui.SuitGuiApi
import prd.minecraft.suit.core.gui.SuitGuiLayout
import prd.minecraft.suit.core.gui.SuitTelemetryApi
import prd.minecraft.suit.core.gui.SuitTelemetryApi.HudChannelPriority
import prd.minecraft.suit.core.gui.SuitUiSounds
import prd.minecraft.suit.core.inventory.InventoryDelivery
import prd.minecraft.suit.database.DatabaseManager
import prd.minecraft.suit.exosuit.ArmorConstraintValidator
import prd.minecraft.suit.exosuit.ArmoryCommitCoordinator
import prd.minecraft.suit.exosuit.ArmoryDeliveryItemEntry
import prd.minecraft.suit.exosuit.ArmoryDeliveryPackageType
import prd.minecraft.suit.exosuit.ArmoryDeliveryPayload
import prd.minecraft.suit.exosuit.ArmorySessionDeliveryAdapter
import prd.minecraft.suit.exosuit.ArmoryStationBlock
import prd.minecraft.suit.exosuit.ArmoryWorkbenchSession
import prd.minecraft.suit.exosuit.CipherKeyAuthorization
import prd.minecraft.suit.exosuit.EscrowDrainResult
import prd.minecraft.suit.exosuit.ExosuitCarrierItem
import prd.minecraft.suit.exosuit.PayloadInsertOutcome
import prd.minecraft.suit.exosuit.SuitArmorSnapshot
import prd.minecraft.suit.exosuit.SuitArmoryService
import prd.minecraft.suit.exosuit.SuitCombatModeController
import prd.minecraft.suit.exosuit.SuitDeliveryReservation
import prd.minecraft.suit.exosuit.SuitDeploymentMode
import prd.minecraft.suit.exosuit.SuitPartItem
import prd.minecraft.suit.exosuit.SuitPartSlot
import prd.minecraft.suit.exosuit.SuitService
import prd.minecraft.suit.exosuit.SuitSlotLimits
import prd.minecraft.suit.exosuit.WorkbenchCommitPlan
import prd.minecraft.suit.exosuit.WorkbenchInsertResult
import prd.minecraft.suit.exosuit.armoryDefaultTuningFeeCoins
import prd.minecraft.suit.exosuit.armoryRequireZone
import prd.minecraft.suit.thread.ServerSessionGuard
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

enum class ArmoryEscrowReturnTarget {
    INVENTORY_WITH_DB_OVERFLOW,
    DROP_AT_DEATH_SITE,
    DB_ROLLBACK_ESCROW_ONLY
}

/**
 * Common session holder implemented by [SuitArmoryGui], [ArmorySoftwareGui], and [ArmoryBlueprintGui]
 * so sub-GUI switching and SignGui prompts share one [ArmoryWorkbenchSession] and remain 100% covered
 * by death, disconnect, and shutdown escrow settlement (`INV-PART-CONSERVATION`, C-5/C-6).
 */
internal interface ArmorySessionView {
    val viewer: ServerPlayer
    val session: ArmoryWorkbenchSession
    val stationPos: BlockPos?
    val stationLevelKey: ResourceKey<Level>?
    val isExplicitCancel: Boolean
        get() = false
    val lockToken: Long
        get() = 0L
    val originalWorkspaceOwnerUuid: UUID?
        get() = null

    fun settleEscrowOnClose(
        isDeathHook: Boolean,
        isDisconnectHook: Boolean,
        synchronousDbFlush: Boolean,
        forceSettle: Boolean = false
    )
}

/**
 * Per-player transactional `sgui` Armory Workbench v2 Main Screen (`ADR-022`, `INV-PART-CONSERVATION`).
 *
 * - Row 0 (`0..8`): 4 real armor slots (`0..3`) + Central Core/Suit (`4`) + Guide (`8`)
 * - Row 1 (`9..17`): Mandatory 3 structural parts — ARMOR (`10`), PROPULSION (`13`), FRAME (`16`)
 * - Row 2 (`18..26`): Unified Combat Hotbar 1..8 (`18..25`) + fixed `[9] 슈트 해제/도킹` preview (`26`)
 * - Row 4 (`36..44`): Blueprints (`39`) + Composed Spec Preview (`40`) + Software Bay (`41`)
 * - Row 5 (`45..53`): Cancel & Return (`45`) + Commit (`49`)
 */
class SuitArmoryGui internal constructor(
    override val viewer: ServerPlayer,
    override val session: ArmoryWorkbenchSession = ArmoryWorkbenchSession(viewer.level().registryAccess()),
    override val stationPos: BlockPos? = null,
    override val stationLevelKey: ResourceKey<Level>? = null,
    override val lockToken: Long = 0L,
    override val originalWorkspaceOwnerUuid: UUID? = null
) : SimpleGui(MenuType.GENERIC_9x6, viewer, false), ArmorySessionView {

    override var isExplicitCancel: Boolean = false

    /** Optional selected active hotbar index (`0..7`) for right-click slot move/swap. */
    private var pendingSwapSlot: Int? = null

    init {
        setLockPlayerInventory(true)
        title = Component.literal("Suit 무기고 (필수 3골격 · 통합 핫바 1~8)")
        renderWorkbench()
    }

    override fun afterOpen() {
        super.afterOpen()
        session.finishSubGuiSwitch()
    }

    override fun onTick() {
        super.onTick()
        if (!isOpen) return
        if (!isStationContextValid(viewer, stationPos, stationLevelKey)) {
            viewer.sendSystemMessage(
                Component.literal("[Suit Armory] 무기고 설비에서 멀어지거나 설비가 제거되어 세션을 종료합니다.")
                    .withStyle(ChatFormatting.YELLOW)
            )
            close()
        }
    }

    override fun click(index: Int, type: ClickType, action: ContainerInput): Boolean {
        if (!session.escrow.isEditable) return false
        if (!isStationContextValid(viewer, stationPos, stationLevelKey)) {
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
            val invSlot = mapScreenPlayerSlotToInventoryIndex(index) ?: return true
            val stack = viewer.inventory.getItem(invSlot)
            if (stack.isEmpty) return true
            val heldKeys = CipherKeyAuthorization.collectHeldKeyUuids(viewer)
            when (val res = session.autoInsertFromPlayerItem(stack, heldKeys)) {
                is WorkbenchInsertResult.Accepted -> {
                    stack.shrink(1)
                    viewer.inventory.setChanged()
                    pendingSwapSlot = null
                    SuitTelemetryApi.publishActionBar(
                        viewer,
                        HudChannelPriority.SHIELD_COMBAT,
                        1_500L,
                        Component.literal("[무기고] ${res.description}").withStyle(ChatFormatting.GREEN)
                    )
                    SuitUiSounds.playSuccess(viewer)
                    renderWorkbench()
                }
                is WorkbenchInsertResult.Rejected -> {
                    SuitTelemetryApi.publishActionBar(
                        viewer,
                        HudChannelPriority.CRITICAL_ALERT,
                        2_000L,
                        Component.literal("[무기고] ${res.reason}").withStyle(ChatFormatting.RED)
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
        settleSessionViewOnClose(
            view = this,
            isDeathHook = isDeathHook,
            isDisconnectHook = isDisconnectHook,
            synchronousDbFlush = synchronousDbFlush,
            forceSettle = forceSettle
        )
    }

    internal fun renderWorkbench() {
        for (slot in 0 until 54) clearSlot(slot)

        // Row 0: 4 Real Armor Slots (0..3) + Central Core/Suit Slot (4) + Guide (8)
        renderArmorSlot(0, EquipmentSlot.HEAD, Items.IRON_HELMET)
        renderArmorSlot(1, EquipmentSlot.CHEST, Items.IRON_CHESTPLATE)
        renderArmorSlot(2, EquipmentSlot.LEGS, Items.IRON_LEGGINGS)
        renderArmorSlot(3, EquipmentSlot.FEET, Items.IRON_BOOTS)
        renderPrimarySlot(4)
        setSlot(8, GUIDE_BOOK_ELEMENT)

        // Row 1: 3 Mandatory Structural Part Slots (10, 13, 16) — MUZZLE is optional
        renderFunctionalSlot(10, SuitPartSlot.ARMOR, Items.IRON_CHESTPLATE)
        renderFunctionalSlot(13, SuitPartSlot.PROPULSION, Items.FIREWORK_ROCKET)
        renderFunctionalSlot(16, SuitPartSlot.FRAME, Items.PISTON)

        // Row 2: Unified Combat Hotbar 1..8 (18..25) + fixed [9] Unequip/Dock preview (26)
        val activeCap = session.activeCapacity()
        val maxWeapons = session.maxWeaponCapacity()
        val equippedWeapons = session.equippedWeaponCount()
        if (pendingSwapSlot != null && pendingSwapSlot!! >= activeCap) {
            pendingSwapSlot = null
        }

        for (i in 0 until SuitSlotLimits.MAX_ACTIVE_SLOTS) {
            val guiSlot = 18 + i
            val entry = session.activeSlotEntry(i)
            val stack = session.activeSlotStack(i)
            if (i >= activeCap && (stack.isEmpty || entry == null)) {
                setSlot(guiSlot, LOCKED_ACTIVE_ELEMENTS[i])
            } else {
                val isOverCapacity = i >= activeCap
                val isSwapOrigin = pendingSwapSlot == i
                if (stack.isEmpty || entry == null) {
                    val emptyBuilder = GuiElementBuilder(Items.GLASS_PANE)
                        .setName(
                            Component.literal(
                                if (pendingSwapSlot != null) "[핫바 ${i + 1}] 클릭하여 여기로 이동"
                                else "[핫바 ${i + 1}] 빈 활성 슬롯 (무장 또는 전술)"
                            ).withStyle(if (pendingSwapSlot != null) ChatFormatting.GREEN else ChatFormatting.AQUA)
                        )
                    if (pendingSwapSlot != null) emptyBuilder.glow()
                    emptyBuilder
                        .addLoreLine(
                            Component.literal("무장 한도: $equippedWeapons / $maxWeapons (프레임 + 장갑 보정)")
                                .withStyle(ChatFormatting.GOLD)
                        )
                        .addLoreLine(Component.literal("하단 인벤토리에서 무장/전술 부품 클릭 투입").withStyle(ChatFormatting.GRAY))
                        .setCallback(Runnable {
                            val from = pendingSwapSlot
                            if (from != null && session.swapActiveSlots(from, i)) {
                                pendingSwapSlot = null
                                SuitTelemetryApi.publishActionBar(
                                    viewer,
                                    HudChannelPriority.SHIELD_COMBAT,
                                    1_500L,
                                    Component.literal("[무기고] 핫바 ${from + 1}번 → ${i + 1}번 이동 완료").withStyle(ChatFormatting.GREEN)
                                )
                                SuitUiSounds.playSuccess(viewer)
                                renderWorkbench()
                            }
                        })
                    setSlot(guiSlot, emptyBuilder.build())
                } else {
                    val def = entry.partDef ?: SuitPartItem.readPartDefinition(stack)
                    val slotTag = if (def?.slot == SuitPartSlot.MUZZLE) "무장" else "전술"
                    val display = stack.copy()
                    val builder = GuiElementBuilder.from(display)
                        .addLoreLine(
                            Component.literal("[핫바 ${i + 1}] $slotTag · 무장 $equippedWeapons/$maxWeapons")
                                .withStyle(if (def?.slot == SuitPartSlot.MUZZLE) ChatFormatting.RED else ChatFormatting.LIGHT_PURPLE)
                        )
                    if (isOverCapacity) {
                        builder.addLoreLine(
                            Component.literal("코어 용량 초과 슬롯 — 클릭하여 회수하세요").withStyle(ChatFormatting.RED)
                        )
                    } else {
                        builder.addLoreLine(
                            Component.literal(
                                if (isSwapOrigin) "▶ 이동 선택됨: 이동할 다른 핫바 칸을 클릭하세요 (재클릭 취소)"
                                else "좌클릭: 회수 | 우클릭: 다른 핫바 칸으로 이동/스왑"
                            ).withStyle(if (isSwapOrigin) ChatFormatting.GREEN else ChatFormatting.YELLOW)
                        )
                    }
                    if (isSwapOrigin) builder.glow()
                    builder.setCallback { _, clickType, _, _ ->
                        val from = pendingSwapSlot
                        if (!isOverCapacity && clickType.isRight) {
                            SuitUiSounds.playClick(viewer)
                            pendingSwapSlot = if (from == i) null else i
                            renderWorkbench()
                        } else if (!isOverCapacity && from != null) {
                            if (from == i) {
                                pendingSwapSlot = null
                            } else if (session.swapActiveSlots(from, i)) {
                                pendingSwapSlot = null
                                SuitTelemetryApi.publishActionBar(
                                    viewer,
                                    HudChannelPriority.SHIELD_COMBAT,
                                    1_500L,
                                    Component.literal("[무기고] 핫바 ${from + 1}번 ↔ ${i + 1}번 위치 교환 완료").withStyle(ChatFormatting.GREEN)
                                )
                                SuitUiSounds.playSuccess(viewer)
                            }
                            renderWorkbench()
                        } else {
                            tryRetrieveSingleSlotItem(
                                itemLabel = "활성 부품",
                                peek = { session.peekPlayerRemovableActiveSlot(i) },
                                remove = { session.removeActiveSlot(i) }
                            )
                        }
                    }
                    setSlot(guiSlot, builder.build())
                }
            }
        }

        val deployMode = session.activeCoreDefinition()?.deploymentMode ?: SuitDeploymentMode.DIRECT_CHEST
        val dockIcon = when (deployMode) {
            SuitDeploymentMode.ARMOR_STAND_DOCK -> Items.ARMOR_STAND
            SuitDeploymentMode.NANO_DEPLOY -> Items.AMETHYST_SHARD
            else -> Items.CHEST_MINECART
        }
        setSlot(
            26,
            GuiElementBuilder(dockIcon)
                .setName(Component.literal("[핫바 9] 슈트 해제 / 도킹 (고정)").withStyle(ChatFormatting.YELLOW))
                .addLoreLine(Component.literal("전개 모드: ${deployMode.displayName}").withStyle(ChatFormatting.GRAY))
                .addLoreLine(Component.literal("전투 모드 9번 슬롯 고정 미리보기").withStyle(ChatFormatting.DARK_GRAY))
                .build()
        )

        // Row 4: Blueprints (39), Live Composed Preview (40), Software Bay (41)
        setSlot(
            39,
            GuiElementBuilder(Items.FILLED_MAP)
                .setName(Component.literal("설계 청사진 창 열기 (공식 3 + 내 저장 18)").withStyle(ChatFormatting.AQUA))
                .addLoreLine(Component.literal("청사진 저장 · 공유 코드 · 물리 종이 발급 · 자동 배치").withStyle(ChatFormatting.GRAY))
                .addLoreLine(Component.literal("투입한 부품을 유지한 채 전환됩니다.").withStyle(ChatFormatting.YELLOW))
                .setCallback(Runnable {
                    if (session.escrow.isEditable) {
                        SuitUiSounds.playClick(viewer)
                        switchToSubGui(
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
                })
                .build()
        )

        val defaultFee = DynamicParameterRegistry.snapshot().armoryDefaultTuningFeeCoins
        val planResult = session.buildCommitPlan(defaultFee)
        val plan = planResult.getOrNull()
        val swInstalled = session.softwareInstalledCount()
        val swCap = session.softwareCapacity()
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
                    .addLoreLine(
                        Component.literal(
                            "무장: $equippedWeapons/$maxWeapons | 활성 핫바: ${composed.loadout.activeSlots.size}/$activeCap | 칩: $swInstalled/$swCap"
                        ).withStyle(ChatFormatting.YELLOW)
                    )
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
                    .addLoreLine(Component.literal(planResult.exceptionOrNull()?.message ?: "필수 골격(코어+장갑+추진+프레임)을 투입하세요.").withStyle(ChatFormatting.GRAY))
                    .addLoreLine(Component.literal("무장 0개 비무장 슈트도 조립 가능합니다.").withStyle(ChatFormatting.DARK_GRAY))
                    .build()
            )
        }

        setSlot(
            41,
            GuiElementBuilder(Items.COMPARATOR)
                .setName(Component.literal("소프트웨어 베이 열기 ($swInstalled / $swCap 칩)").withStyle(ChatFormatting.BLUE))
                .addLoreLine(Component.literal("최대 27칸 전용 소프트웨어 칩 창을 엽니다.").withStyle(ChatFormatting.GRAY))
                .addLoreLine(Component.literal("투입한 부품을 유지한 채 전환됩니다.").withStyle(ChatFormatting.YELLOW))
                .setCallback(Runnable {
                    if (session.escrow.isEditable) {
                        SuitUiSounds.playClick(viewer)
                        switchToSubGui(
                            this,
                            ArmorySoftwareGui(
                                viewer,
                                session,
                                stationPos,
                                stationLevelKey,
                                lockToken,
                                originalWorkspaceOwnerUuid
                            )
                        )
                    }
                })
                .build()
        )

        val canCommit = plan != null && !session.isCommitting
        val commitLabel = when {
            session.isCommitting -> "조립 출하 처리 중..."
            plan?.mode == WorkbenchCommitPlan.Mode.TUNE_EXISTING -> "슈트 재튜닝 확정 (-${plan.tuningFeeCoins} 코인)"
            else -> "슈트 조립 출하 확정"
        }
        val commitBuilder = GuiElementBuilder(if (canCommit) Items.ANVIL else Items.BARRIER)
            .setName(Component.literal(commitLabel).withStyle(if (canCommit) ChatFormatting.GREEN else ChatFormatting.DARK_GRAY))
            .addLoreLine(
                Component.literal(
                    if (plan == null) planResult.exceptionOrNull()?.message ?: "필수 슬롯을 채워주세요."
                    else "클릭 시 조립·튜닝을 확정하고 슈트를 출하합니다."
                ).withStyle(ChatFormatting.GRAY)
            )
            .setCallback(Runnable {
                if (plan != null && !session.isCommitting) {
                    SuitUiSounds.playClick(viewer)
                    submitCommit()
                }
            })
        SuitGuiLayout.renderBottomBar(
            gui = this,
            centerItem = commitBuilder,
            onClose = {
                SuitUiSounds.playClick(viewer)
                close()
            }
        )

        // Row 5: Cancel (45) with explicit public vs private workspace persistence explanation
        val isPublicStation = resolveStationBlockEntity(viewer, stationLevelKey, stationPos)?.let { be ->
            (be.level as? net.minecraft.server.level.ServerLevel)
                ?.let { SuitGuiApi.isPublicMothershipZone(it, be.blockPos) } == true
        } == true
        setSlot(
            45,
            GuiElementBuilder(Items.REDSTONE_BLOCK)
                .setName(Component.literal("취소 및 투입 부품 전체 반환").withStyle(ChatFormatting.RED))
                .addLoreLine(
                    Component.literal(
                        if (isPublicStation) "공용 무기고: 창을 닫으면 미조립 부품이 인벤토리로 자동 반환됩니다."
                        else "개인 무기고: 창을 닫아도 미완료 부품이 작업대에 보관됩니다."
                    ).withStyle(if (isPublicStation) ChatFormatting.YELLOW else ChatFormatting.AQUA)
                )
                .addLoreLine(Component.literal("클릭 시 즉시 모든 부품을 반환하고 닫습니다.").withStyle(ChatFormatting.GRAY))
                .setCallback(Runnable {
                    if (!session.isCommitting) {
                        SuitUiSounds.playClick(viewer)
                        isExplicitCancel = true
                        close()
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
            val coreDef = session.activeCoreDefinition()
            val builder = GuiElementBuilder.from(stack.copy())
            if (coreDef != null) {
                builder.addLoreLine(
                    Component.literal("핫바 활성 슬롯: ${coreDef.effectiveActiveSlotCount()}/${SuitSlotLimits.MAX_ACTIVE_SLOTS}칸 | 소프트웨어: ${coreDef.softwareSlotCount}/${SuitSlotLimits.MAX_SOFTWARE_SLOTS}칸")
                        .withStyle(ChatFormatting.AQUA)
                )
            }
            builder.setCallback(Runnable {
                if (session.escrow.isEditable) {
                    val returned = session.removePrimary()
                    val overflow = insertIntoInventoryReturningOverflow(viewer, returned)
                    if (overflow.isNotEmpty()) {
                        persistOverflowOrDropLastResort(
                            player = viewer,
                            overflow = overflow,
                            synchronous = false,
                            notifyPlayerOnResult = true
                        )
                    }
                    pendingSwapSlot = null
                    renderWorkbench()
                }
            })
            setSlot(guiSlot, builder.build())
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
                tryRetrieveSingleSlotItem(
                    itemLabel = "갑옷",
                    peek = { session.peekPlayerRemovableArmor(armorSlot) },
                    remove = { session.removeArmorPiece(armorSlot) }
                )
            }
        }
    }

    private fun renderFunctionalSlot(guiSlot: Int, partSlot: SuitPartSlot, placeholder: Item) {
        val stack = session.partStack(partSlot)
        if (stack.isEmpty) {
            val hint = when (partSlot) {
                SuitPartSlot.FRAME -> "기본 무기 하드포인트 수를 결정합니다 (1~2+)"
                SuitPartSlot.ARMOR -> "외장 무기 하드포인트 보정치를 부여합니다"
                else -> "인벤토리에서 물리 ${partSlot.displayName} 부품을 클릭 투입"
            }
            setSlot(
                guiSlot,
                GuiElementBuilder(placeholder)
                    .setName(Component.literal("${partSlot.displayName} 슬롯 (필수)").withStyle(ChatFormatting.AQUA))
                    .addLoreLine(Component.literal(hint).withStyle(ChatFormatting.GRAY))
                    .build()
            )
        } else {
            val def = SuitPartItem.readPartDefinition(stack)
            val builder = GuiElementBuilder.from(stack.copy())
            if (partSlot == SuitPartSlot.FRAME && def != null) {
                builder.addLoreLine(
                    Component.literal("기본 무기 하드포인트: ${def.effectiveWeaponHardpointCount()} (총 한도 ${session.maxWeaponCapacity()})")
                        .withStyle(ChatFormatting.GOLD)
                )
            } else if (partSlot == SuitPartSlot.ARMOR && def != null) {
                val mod = def.weaponHardpointModifier
                val sign = if (mod >= 0) "+$mod" else "$mod"
                builder.addLoreLine(
                    Component.literal("외장 무기 하드포인트 보정: $sign (총 한도 ${session.maxWeaponCapacity()})")
                        .withStyle(ChatFormatting.GOLD)
                )
            }
            builder.setCallback(Runnable {
                tryRetrieveSingleSlotItem(
                    itemLabel = "부품",
                    peek = { session.peekPlayerRemovableFunctionalPart(partSlot) },
                    remove = { session.removeFunctionalPart(partSlot) }
                )
            })
            setSlot(guiSlot, builder.build())
        }
    }

    private fun tryRetrieveSingleSlotItem(
        itemLabel: String,
        peek: () -> ItemStack?,
        remove: () -> ItemStack
    ) {
        executeSingleSlotRetrieval(
            isEditable = session.escrow.isEditable,
            peek = peek,
            canFit = { stack -> InventoryDelivery.canFitAll(viewer.inventory, stack, stack.count) },
            remove = { remove().takeIf { !it.isEmpty } },
            insertReturningOverflow = { stack -> insertIntoInventoryReturningOverflow(viewer, listOf(stack)) },
            onCannotFit = {
                SuitTelemetryApi.publishActionBar(
                    viewer,
                    HudChannelPriority.CRITICAL_ALERT,
                    2_000L,
                    Component.literal("[무기고] 인벤토리 공간이 부족해 ${itemLabel}을(를) 회수할 수 없습니다.").withStyle(ChatFormatting.RED)
                )
                SuitUiSounds.playError(viewer)
            },
            onOverflow = { overflow ->
                persistOverflowOrDropLastResort(
                    player = viewer,
                    overflow = overflow,
                    synchronous = false,
                    notifyPlayerOnResult = true
                )
            },
            onCompleted = {
                SuitUiSounds.playClick(viewer)
                renderWorkbench()
            }
        )
    }

    private fun submitCommit() {
        if (!isStationContextValid(viewer, stationPos, stationLevelKey)) {
            viewer.sendSystemMessage(
                Component.literal("[무기고] 무기고 설비 검증에 실패하여 조립을 확정할 수 없습니다.")
                    .withStyle(ChatFormatting.RED)
            )
            SuitUiSounds.playError(viewer)
            close()
            return
        }
        val existingCarrier = session.escrow.existingCarrierSnapshot()
        if (existingCarrier != null && existingCarrier.cipher.isEncrypted) {
            val heldKeys = CipherKeyAuthorization.collectHeldKeyUuids(viewer)
            if (!CipherKeyAuthorization.canOperateSuit(existingCarrier.cipher, heldKeys)) {
                viewer.sendSystemMessage(
                    Component.literal("[무기고] 활성 암호화 키가 확인되지 않아 재튜닝을 확정할 수 없습니다.")
                        .withStyle(ChatFormatting.RED)
                )
                SuitUiSounds.playError(viewer)
                return
            }
        }
        val params = DynamicParameterRegistry.snapshot()
        val plan = session.buildCommitPlan(params.armoryDefaultTuningFeeCoins).getOrElse { ex ->
            viewer.sendSystemMessage(
                Component.literal("[무기고] 조립 조건 확인 실패: ${ex.message ?: "필수 슬롯을 확인하세요."}")
                    .withStyle(ChatFormatting.RED)
            )
            SuitUiSounds.playError(viewer)
            renderWorkbench()
            return
        }

        val handle = DatabaseManager.handleOrNull()
        if (handle == null) {
            viewer.sendSystemMessage(Component.literal("[무기고] 데이터베이스가 준비되지 않았습니다.").withStyle(ChatFormatting.RED))
            SuitUiSounds.playError(viewer)
            return
        }
        val server = viewer.level().server
        val coordinator = ArmoryCommitCoordinator(
            armoryService = SuitArmoryService(handle),
            suitService = SuitService(handle),
            runtime = ServerSessionGuard.minecraftRuntime(server),
            adapter = createPlayerDeliveryAdapter(this)
        )
        val launched = coordinator.submitCommit(
            playerUuid = viewer.uuid,
            expectedSession = viewer,
            workbench = session,
            plan = plan
        )
        if (launched != null) {
            registerCommittingSession(viewer.uuid, session)
            renderWorkbench()
        }
    }

    companion object {
        private const val MAX_STATION_DISTANCE_SQ: Double = 64.0
        private val openGuis = ConcurrentHashMap<UUID, ArmorySessionView>()
        private val committingSessions = ConcurrentHashMap<UUID, java.util.concurrent.CopyOnWriteArrayList<ArmoryWorkbenchSession>>()

        private val GUIDE_BOOK_ELEMENT by lazy {
            GuiElementBuilder(Items.BOOK)
                .setName(Component.literal("무기고 사용 안내").withStyle(ChatFormatting.AQUA))
                .addLoreLine(Component.literal("1. 필수: 코어 + 장갑판 + 추진체 + 프레임 (무장 0개도 가능)").withStyle(ChatFormatting.GRAY))
                .addLoreLine(Component.literal("2. 무장·전술 슬롯이 전투 핫바 1~8번과 1:1 매핑됩니다.").withStyle(ChatFormatting.GREEN))
                .addLoreLine(Component.literal("3. 핫바 슬롯 좌클릭=회수, 우클릭=위치 이동/스왑").withStyle(ChatFormatting.YELLOW))
                .addLoreLine(Component.literal("4. 소프트웨어/청사진 창 전환 시 투입 부품이 100% 유지됩니다.").withStyle(ChatFormatting.AQUA))
                .build()
        }

        private val LOCKED_ACTIVE_ELEMENTS by lazy {
            Array(SuitSlotLimits.MAX_ACTIVE_SLOTS) { i ->
                GuiElementBuilder(Items.IRON_BARS)
                    .setName(Component.literal("[핫바 ${i + 1}] 잠김 (코어 미지원)").withStyle(ChatFormatting.DARK_GRAY))
                    .addLoreLine(Component.literal("상위 코어 장착 시 해금됩니다.").withStyle(ChatFormatting.GRAY))
                    .build()
            }
        }

        internal fun mapScreenPlayerSlotToInventoryIndex(screenSlot: Int): Int? {
            val relative = screenSlot - 54
            if (relative !in 0 until 36) return null
            // Container slots 54..80 -> main inventory 9..35; slots 81..89 -> hotbar 0..8
            return if (relative < 27) relative + 9 else relative - 27
        }

        internal fun isStationContextValid(
            viewer: ServerPlayer,
            stationPos: BlockPos?,
            stationLevelKey: ResourceKey<Level>?
        ): Boolean {
            if (!ServerSessionGuard.isLivePlayer(viewer) || viewer.isSpectator) return false
            val pos = stationPos ?: return true
            val expectedDim = stationLevelKey ?: return true
            val level = viewer.level()
            if (level.dimension() != expectedDim) return false
            val dx = viewer.x - (pos.x + 0.5)
            val dy = viewer.y - (pos.y + 0.5)
            val dz = viewer.z - (pos.z + 0.5)
            if ((dx * dx + dy * dy + dz * dz) > MAX_STATION_DISTANCE_SQ) return false
            if (level.getBlockState(pos).block !is ArmoryStationBlock) return false
            val params = DynamicParameterRegistry.snapshot()
            if (params.armoryRequireZone) {
                val dimId = level.dimension().identifier().toString()
                val policy = prd.minecraft.suit.zone.ZoneRuntime.policyEvaluator.evaluateSuitPolicy(
                    playerUuid = viewer.uuid,
                    dimensionId = dimId,
                    x = pos.x + 0.5,
                    y = pos.y + 0.5,
                    z = pos.z + 0.5,
                    isAdminBypass = prd.minecraft.suit.zone.world.ZoneEnforcementController.isZoneAdmin(viewer)
                )
                if (!policy.armoryStationAllowed) return false
            }
            return true
        }

        /**
         * Transitions smoothly between Armory main screen and sub-screens while keeping the exact same
         * [ArmoryWorkbenchSession] and registering the target screen in [openGuis] before opening.
         */
        internal fun <T> switchToSubGui(current: ArmorySessionView, target: T)
            where T : SimpleGui, T : ArmorySessionView {
            val session = current.session
            if (!session.escrow.isEditable) return
            session.beginSubGuiSwitch()
            openGuis[target.viewer.uuid] = target
            val opened = target.open()
            if (!opened) {
                session.finishSubGuiSwitch()
                openGuis.remove(target.viewer.uuid, target)
                current.settleEscrowOnClose(
                    isDeathHook = false,
                    isDisconnectHook = false,
                    synchronousDbFlush = false,
                    forceSettle = true
                )
            }
        }

        internal fun reopenMain(current: ArmorySessionView) {
            switchToSubGui(
                current,
                SuitArmoryGui(
                    viewer = current.viewer,
                    session = current.session,
                    stationPos = current.stationPos,
                    stationLevelKey = current.stationLevelKey,
                    lockToken = current.lockToken,
                    originalWorkspaceOwnerUuid = current.originalWorkspaceOwnerUuid
                )
            )
        }

        internal fun settleSessionViewOnClose(
            view: ArmorySessionView,
            isDeathHook: Boolean,
            isDisconnectHook: Boolean,
            synchronousDbFlush: Boolean,
            forceSettle: Boolean = false
        ) {
            val viewer = view.viewer
            val session = view.session
            // Intentional sub-GUI / SignGui handoff or superseded view: preserve escrow & lock for the active view.
            if (!forceSettle && !isDeathHook && !isDisconnectHook && !synchronousDbFlush) {
                if (session.escrow.subGuiSwitching) return
                val current = openGuis[viewer.uuid]
                if (current != null && current !== view) return
            }
            openGuis.remove(viewer.uuid, view)
            val stationBe = resolveStationBlockEntity(viewer, view.stationLevelKey, view.stationPos)
            val isPublicStation = stationBe != null &&
                (stationBe.level as? net.minecraft.server.level.ServerLevel)
                    ?.let { prd.minecraft.suit.core.gui.SuitGuiApi.isPublicMothershipZone(it, stationBe.blockPos) } == true
            val canPersistWorkspace = !isDeathHook && !isPublicStation
            if (stationBe != null &&
                canPersistWorkspace &&
                !view.isExplicitCancel &&
                session.escrow.isEditable &&
                stationBe.editorLock.isHeldBy(viewer.uuid, view.lockToken)
            ) {
                val captured = prd.minecraft.suit.exosuit.PersistedArmoryWorkspace
                    .captureFromEscrow(session.escrow, ownerUuid = view.originalWorkspaceOwnerUuid ?: viewer.uuid)
                if (stationBe.storeWorkspaceIfEmpty(captured)) {
                    session.onGuiRemovedDetailed(forceSettle = true)
                    stationBe.editorLock.release(viewer.uuid, view.lockToken)
                    if (!captured.isEmpty() && !isDisconnectHook && !isDeathHook && !synchronousDbFlush && ServerSessionGuard.isLivePlayer(viewer)) {
                        viewer.sendSystemMessage(
                            Component.literal("[Suit Armory] 미적용 투입 부품을 내 작업대에 보관했습니다. (전체 반환: 취소 버튼)")
                                .withStyle(ChatFormatting.AQUA)
                        )
                    }
                    return
                }
            }
            stationBe?.editorLock?.release(viewer.uuid, view.lockToken)
            val keepInventory = if (isDeathHook) {
                viewer.level().gameRules.get(GameRules.KEEP_INVENTORY)
            } else {
                false
            }
            if (isDeathHook && session.isCommitting) {
                val deathLevel = viewer.level()
                val deathPos = viewer.position()
                session.escrow.recordDeathDuringCommit(
                    keepInventory = keepInventory,
                    dropCallback = { drained ->
                        spawnDeathSiteDrops(deathLevel, deathPos.x, deathPos.y + 0.5, deathPos.z, drained.stacks, viewer.uuid)
                    }
                )
            }

            val drained = session.onGuiRemovedDetailed(forceSettle = forceSettle || isDeathHook || isDisconnectHook || synchronousDbFlush)
            if (drained.isEmpty) return

            val target = decideCloseReturnAction(
                isAlive = viewer.isAlive,
                isDeadOrDying = viewer.isDeadOrDying,
                hasDisconnected = viewer.hasDisconnected() || isDisconnectHook,
                isRemoved = viewer.isRemoved,
                isDeathHook = isDeathHook,
                keepInventory = keepInventory
            )

            when (target) {
                ArmoryEscrowReturnTarget.INVENTORY_WITH_DB_OVERFLOW -> {
                    val overflow = insertIntoInventoryReturningOverflow(viewer, drained.stacks)
                    if (overflow.isEmpty()) {
                        viewer.sendSystemMessage(
                            Component.literal("[Suit Armory] 미적용 투입 아이템 ${drained.stacks.size}개를 인벤토리로 반환했습니다.")
                                .withStyle(ChatFormatting.YELLOW)
                        )
                    } else {
                        persistOverflowOrDropLastResort(
                            player = viewer,
                            overflow = overflow,
                            synchronous = synchronousDbFlush,
                            notifyPlayerOnResult = true
                        )
                    }
                }
                ArmoryEscrowReturnTarget.DROP_AT_DEATH_SITE -> {
                    val level = viewer.level()
                    val pos = viewer.position()
                    spawnDeathSiteDrops(level, pos.x, pos.y + 0.5, pos.z, drained.stacks, viewer.uuid)
                }
                ArmoryEscrowReturnTarget.DB_ROLLBACK_ESCROW_ONLY -> {
                    persistOverflowOrDropLastResort(
                        player = viewer,
                        overflow = drained.stacks,
                        prebuiltEntries = drained.entries,
                        synchronous = synchronousDbFlush,
                        allowGroundDropFallback = !isDisconnectHook && viewer.isAlive && !viewer.isRemoved
                    )
                }
            }
        }

        internal fun <T> executeSingleSlotRetrieval(
            isEditable: Boolean,
            peek: () -> T?,
            canFit: (T) -> Boolean,
            remove: () -> T?,
            insertReturningOverflow: (T) -> List<T>,
            onCannotFit: () -> Unit,
            onOverflow: (List<T>) -> Unit,
            onCompleted: () -> Unit
        ): Boolean {
            if (!isEditable) return false
            val removable = peek()
            if (removable != null && !canFit(removable)) {
                onCannotFit()
                return false
            }
            val removed = remove()
            if (removed != null) {
                val overflow = insertReturningOverflow(removed)
                if (overflow.isNotEmpty()) {
                    onOverflow(overflow)
                }
            }
            onCompleted()
            return true
        }

        fun registerCommittingSession(playerUuid: UUID, session: ArmoryWorkbenchSession) {
            val list = committingSessions.computeIfAbsent(playerUuid) { java.util.concurrent.CopyOnWriteArrayList() }
            if (!list.contains(session)) {
                list.add(session)
            }
            session.escrow.setOnLeaveCommitting {
                unregisterCommittingSession(playerUuid, session)
            }
        }

        fun unregisterCommittingSession(playerUuid: UUID, session: ArmoryWorkbenchSession) {
            committingSessions.computeIfPresent(playerUuid) { _, list ->
                list.remove(session)
                if (list.isEmpty()) null else list
            }
        }

        fun clearCommittingSessionsForShutdown() {
            committingSessions.clear()
        }

        fun activeCommittingSessionCount(playerUuid: UUID): Int =
            committingSessions[playerUuid]?.count { it.isCommitting } ?: 0

        fun register() {
            // C-5: Settle open Armory GUIs on disconnect BEFORE PlayerList.remove saves & discards inventory.
            ServerPlayConnectionEvents.DISCONNECT.register { handler, _ ->
                onPlayerDisconnect(handler.player)
            }
        }

        internal fun spawnDeathSiteDrops(
            level: Level,
            x: Double,
            y: Double,
            z: Double,
            stacks: List<ItemStack>,
            playerUuid: UUID
        ) {
            var dropped = 0
            for (stack in stacks) {
                if (stack.isEmpty) continue
                if (EnchantmentHelper.has(stack, EnchantmentEffectComponents.PREVENT_EQUIPMENT_DROP)) {
                    continue
                }
                val itemEntity = ItemEntity(level, x, y, z, stack)
                itemEntity.setDefaultPickUpDelay()
                level.addFreshEntity(itemEntity)
                dropped++
            }
            SuitCoreRuntime.logger.info(
                "Dropped {} uncommitted Armory GUI escrowed items at death site for {} ({} vanished by curse)",
                dropped, playerUuid, stacks.count { !it.isEmpty } - dropped
            )
        }

        fun decideCloseReturnAction(
            isAlive: Boolean,
            isDeadOrDying: Boolean,
            hasDisconnected: Boolean,
            isRemoved: Boolean,
            isDeathHook: Boolean,
            keepInventory: Boolean
        ): ArmoryEscrowReturnTarget = when {
            isDeathHook -> if (keepInventory) {
                ArmoryEscrowReturnTarget.DB_ROLLBACK_ESCROW_ONLY
            } else {
                ArmoryEscrowReturnTarget.DROP_AT_DEATH_SITE
            }
            !ServerSessionGuard.isLivePlayerSession(isAlive, isDeadOrDying, hasDisconnected, isRemoved) ->
                ArmoryEscrowReturnTarget.DB_ROLLBACK_ESCROW_ONLY
            else -> ArmoryEscrowReturnTarget.INVENTORY_WITH_DB_OVERFLOW
        }

        private fun resolveStationBlockEntity(
            viewer: ServerPlayer,
            levelKey: ResourceKey<Level>?,
            pos: BlockPos?
        ): prd.minecraft.suit.exosuit.ArmoryStationBlockEntity? {
            if (levelKey == null || pos == null) return null
            val level = viewer.level().server.getLevel(levelKey) ?: return null
            if (!level.isLoaded(pos)) return null
            val be = level.getBlockEntity(pos) as? prd.minecraft.suit.exosuit.ArmoryStationBlockEntity ?: return null
            if (be.isRemoved || level.getBlockState(pos).block !is ArmoryStationBlock) return null
            return be
        }

        /**
         * Force-closes any active viewer(s) editing the broken [ArmoryStationBlock] at ([levelKey], [pos])
         * and drains their uncommitted session escrow ONCE so parts drop on the ground without duplication.
         */
        internal fun forceCloseAndDrainForBrokenBlock(
            levelKey: ResourceKey<Level>,
            pos: BlockPos
        ): List<ItemStack> {
            val views = openGuis.values.filter { it.stationLevelKey == levelKey && it.stationPos == pos }
            if (views.isEmpty()) return emptyList()
            val out = mutableListOf<ItemStack>()
            for (view in views) {
                openGuis.remove(view.viewer.uuid, view)
                val drained = view.session.onGuiRemovedDetailed(forceSettle = true)
                out.addAll(drained.stacks)
                runCatching { (view as? SimpleGui)?.close() }
            }
            return out
        }

        fun open(
            player: ServerPlayer,
            stationPos: BlockPos? = null,
            stationLevelKey: ResourceKey<Level>? = null
        ) {
            if (SuitCoreRuntime.isShuttingDown) {
                player.sendSystemMessage(
                    Component.literal("[Suit Armory] 서버 종료 중이므로 무기고를 열 수 없습니다.")
                        .withStyle(ChatFormatting.RED)
                )
                return
            }
            if (!ServerSessionGuard.isLivePlayer(player) || player.isSpectator) {
                player.sendSystemMessage(
                    Component.literal("[Suit Armory] 사망/관전 또는 비정상 세션 상태에서는 무기고를 열 수 없습니다.")
                        .withStyle(ChatFormatting.RED)
                )
                return
            }
            // Close & settle any prior Armory GUI for this player BEFORE acquiring the block lock so
            // prior onRemoved()/settle cannot wipe the new session's lock or clobber workspace items (29-C1).
            openGuis.remove(player.uuid)?.let { previous ->
                previous.settleEscrowOnClose(
                    isDeathHook = false,
                    isDisconnectHook = false,
                    synchronousDbFlush = false,
                    forceSettle = true
                )
                runCatching { (previous as? SimpleGui)?.close() }
            }
            val stationBe = resolveStationBlockEntity(player, stationLevelKey, stationPos)
            val lockToken: Long = if (stationBe != null) {
                val token = stationBe.editorLock.tryAcquireToken(player.uuid) { holder ->
                    val otherView = openGuis[holder]
                    otherView != null &&
                        otherView.stationLevelKey == stationLevelKey &&
                        otherView.stationPos == stationPos &&
                        ServerSessionGuard.isLivePlayer(otherView.viewer)
                }
                if (token == null) {
                    player.sendSystemMessage(
                        Component.literal("[Suit Armory] 다른 플레이어가 이 무기고 설비를 편집 중입니다.")
                            .withStyle(ChatFormatting.YELLOW)
                    )
                    return
                }
                token
            } else {
                0L
            }
            prd.minecraft.suit.core.gui.SuitGuiApi.prepareGuiOpen(player, "suit_armory")
            if (SuitCombatModeController.isInCombatMode(player.uuid)) {
                SuitCombatModeController.exitCombatMode(player, notify = false)
            }
            val session = ArmoryWorkbenchSession(player.level().registryAccess())
            var loadedWorkspaceOwnerUuid: java.util.UUID = player.uuid
            if (stationBe != null) {
                if (stationBe.hasPersistedWorkspace()) {
                    val savedOwner = stationBe.peekOwnerUuid()
                    val lvl = stationBe.level as? net.minecraft.server.level.ServerLevel
                    val allowed = savedOwner == null ||
                        savedOwner == player.uuid ||
                        prd.minecraft.suit.core.command.SuitCommandAuthz.isAdmin(player.createCommandSourceStack()) ||
                        (lvl != null && prd.minecraft.suit.core.gui.SuitGuiApi.isBreachedContainer(lvl, stationBe.blockPos))
                    if (!allowed) {
                        stationBe.editorLock.release(player.uuid, lockToken)
                        prd.minecraft.suit.core.gui.SuitUiSounds.playError(player)
                        player.sendSystemMessage(
                            Component.literal("[슈트 무기고] 다른 사용자의 미완료 작업이 보관 중인 개인 무기고입니다.")
                                .withStyle(ChatFormatting.RED)
                        )
                        return
                    }
                }
                val saved = stationBe.takeWorkspace()
                if (!saved.isEmpty()) {
                    loadedWorkspaceOwnerUuid = saved.ownerUuid ?: player.uuid
                    val heldKeys = CipherKeyAuthorization.collectHeldKeyUuids(player)
                    val err = prd.minecraft.suit.exosuit.PersistedArmoryWorkspace.restoreIntoSession(saved, session, heldKeys)
                    if (err != null) {
                        // Restore untouched workspace back into BE & release lock (e.g. cipher-locked suit)
                        session.onGuiRemovedDetailed(forceSettle = true)
                        stationBe.storeWorkspace(saved)
                        stationBe.editorLock.release(player.uuid, lockToken)
                        player.sendSystemMessage(
                            Component.literal("[슈트 무기고] 보관된 작업대를 열 수 없습니다: $err")
                                .withStyle(ChatFormatting.RED)
                        )
                        return
                    }
                }
            }
            val gui = SuitArmoryGui(
                viewer = player,
                session = session,
                stationPos = stationPos,
                stationLevelKey = stationLevelKey,
                lockToken = lockToken,
                originalWorkspaceOwnerUuid = loadedWorkspaceOwnerUuid
            )
            openGuis[player.uuid] = gui
            if (!gui.open()) {
                openGuis.remove(player.uuid, gui)
                if (stationBe != null && session.escrow.isEditable && stationBe.editorLock.isHeldBy(player.uuid, lockToken)) {
                    val rollback = prd.minecraft.suit.exosuit.PersistedArmoryWorkspace.captureFromEscrow(
                        session.escrow,
                        ownerUuid = loadedWorkspaceOwnerUuid
                    )
                    session.onGuiRemovedDetailed(forceSettle = true)
                    stationBe.storeWorkspaceIfEmpty(rollback)
                    stationBe.editorLock.release(player.uuid, lockToken)
                } else {
                    stationBe?.editorLock?.release(player.uuid, lockToken)
                }
            }
        }

        fun onPlayerConfirmedDeath(player: ServerPlayer) {
            val gui = openGuis.remove(player.uuid)
            gui?.settleEscrowOnClose(
                isDeathHook = true,
                isDisconnectHook = false,
                synchronousDbFlush = false,
                forceSettle = true
            )

            val sessions = committingSessions[player.uuid] ?: return
            val keepInventory = player.level().gameRules.get(GameRules.KEEP_INVENTORY)
            val deathLevel = player.level()
            val deathPos = player.position()
            for (session in sessions) {
                if (session.isCommitting) {
                    session.escrow.recordDeathDuringCommit(
                        keepInventory = keepInventory,
                        dropCallback = { drained ->
                            spawnDeathSiteDrops(deathLevel, deathPos.x, deathPos.y + 0.5, deathPos.z, drained.stacks, player.uuid)
                        }
                    )
                } else {
                    unregisterCommittingSession(player.uuid, session)
                }
            }
        }

        fun onPlayerDisconnect(player: ServerPlayer) {
            val gui = openGuis.remove(player.uuid) ?: return
            gui.settleEscrowOnClose(
                isDeathHook = false,
                isDisconnectHook = true,
                synchronousDbFlush = false,
                forceSettle = true
            )
        }

        fun flushAllOpenGuisOnShutdown() {
            val snapshot = openGuis.values.toList()
            openGuis.clear()
            for (gui in snapshot) {
                runCatching {
                    gui.settleEscrowOnClose(
                        isDeathHook = false,
                        isDisconnectHook = false,
                        synchronousDbFlush = true,
                        forceSettle = true
                    )
                }.onFailure { ex ->
                    SuitCoreRuntime.logger.error("Failed to flush open Armory GUI for {} during shutdown", gui.viewer.uuid, ex)
                }
            }
        }

        internal fun insertIntoInventoryReturningOverflow(
            player: ServerPlayer,
            stacks: List<ItemStack>
        ): List<ItemStack> {
            val overflow = mutableListOf<ItemStack>()
            for (stack in stacks) {
                if (stack.isEmpty) continue
                val res = InventoryDelivery.insertUpTo(player.inventory, stack, stack.count)
                if (res.remainder > 0) {
                    overflow += stack.copyWithCount(res.remainder)
                }
            }
            player.inventory.setChanged()
            return overflow
        }

        internal fun insertPayloadIntoPlayerInventory(
            player: ServerPlayer,
            payload: ArmoryDeliveryPayload
        ): PayloadInsertOutcome {
            val lookup = player.level().registryAccess()
            var inserted = 0
            val remaining = mutableListOf<ArmoryDeliveryItemEntry>()
            for (entry in payload.items) {
                val stack = entry.toItemStack(lookup)
                if (stack.isEmpty) continue
                val res = InventoryDelivery.insertUpTo(player.inventory, stack, stack.count)
                if (res.inserted > 0) {
                    inserted++
                }
                if (res.remainder > 0) {
                    remaining += when (entry) {
                        is ArmoryDeliveryItemEntry.PhysicalPart -> entry.copy(count = res.remainder)
                        is ArmoryDeliveryItemEntry.RawItemSnbt ->
                            SuitArmorSnapshot.encodeStack(stack.copyWithCount(res.remainder), lookup)
                                ?.let { entry.copy(snbt = it) } ?: entry
                        else -> entry
                    }
                }
            }
            player.inventory.setChanged()
            return PayloadInsertOutcome(insertedEntries = inserted, remainingEntries = remaining)
        }

        internal fun createPlayerDeliveryAdapter(
            gui: SuitArmoryGui? = null
        ): ArmorySessionDeliveryAdapter<ServerPlayer> = object : ArmorySessionDeliveryAdapter<ServerPlayer> {
            override fun insertSuitReservation(session: ServerPlayer, reservation: SuitDeliveryReservation): Boolean {
                val stack = ExosuitCarrierItem.createFromReservationSnapshot(reservation)
                val inserted = InventoryDelivery.insertUpTo(session.inventory, stack, 1).inserted == 1
                session.inventory.setChanged()
                return inserted
            }

            override fun insertDeliveryPayload(session: ServerPlayer, payload: ArmoryDeliveryPayload): PayloadInsertOutcome =
                insertPayloadIntoPlayerInventory(session, payload)

            override fun returnEscrowedItems(session: ServerPlayer, drained: EscrowDrainResult): ArmoryDeliveryPayload {
                val overflowStacks = insertIntoInventoryReturningOverflow(session, drained.stacks)
                return ArmoryDeliveryPayload.fromStacks(overflowStacks, session.level().registryAccess())
            }

            override fun onUiFeedback(session: ServerPlayer, message: String, isError: Boolean, isWarning: Boolean) {
                val color = when {
                    isError -> ChatFormatting.RED
                    isWarning -> ChatFormatting.YELLOW
                    else -> ChatFormatting.GREEN
                }
                session.sendSystemMessage(Component.literal(message).withStyle(color))
            }

            override fun onCommitFinished(session: ServerPlayer, shouldCloseGui: Boolean) {
                if (gui == null) return
                if (shouldCloseGui) {
                    if (gui.isOpen) gui.close()
                } else {
                    if (gui.isOpen) gui.renderWorkbench()
                }
            }
        }

        internal fun persistOverflowOrDropLastResort(
            player: ServerPlayer,
            overflow: List<ItemStack>,
            prebuiltEntries: List<ArmoryDeliveryItemEntry> = emptyList(),
            synchronous: Boolean = false,
            allowGroundDropFallback: Boolean = true,
            notifyPlayerOnResult: Boolean = false
        ) {
            val handle = DatabaseManager.handleOrNull()
            val payload = if (prebuiltEntries.isNotEmpty() && overflow.isEmpty()) {
                ArmoryDeliveryPayload(prebuiltEntries)
            } else {
                val fromStacks = ArmoryDeliveryPayload.fromStacks(overflow, player.level().registryAccess())
                if (fromStacks.items.isNotEmpty()) fromStacks else ArmoryDeliveryPayload(prebuiltEntries)
            }
            val server = player.level().server
            val ownerUuid = player.uuid
            val overflowCopies = if (allowGroundDropFallback) overflow.map { it.copy() } else emptyList()

            if (handle != null && payload.items.isNotEmpty()) {
                if (synchronous) {
                    val persisted = runBlocking(Dispatchers.IO) {
                        withTimeoutOrNull(3_000L) {
                            runCatching {
                                SuitArmoryService(handle).createRollbackEscrowDelivery(
                                    ownerUuid = ownerUuid,
                                    payload = payload,
                                    packageType = ArmoryDeliveryPackageType.ROLLBACK_ESCROW
                                )
                            }.onFailure { ex ->
                                SuitCoreRuntime.logger.error(
                                    "CRITICAL: Failed synchronous ROLLBACK_ESCROW flush ({} items, json={}) for {}",
                                    payload.items.size, payload.toJson(), ownerUuid, ex
                                )
                            }.isSuccess
                        } == true
                    }
                    if (!persisted) {
                        SuitCoreRuntime.logger.error(
                            "CRITICAL: Timed out or failed synchronous ROLLBACK_ESCROW flush ({} items, json={}) for {}",
                            payload.items.size, payload.toJson(), ownerUuid
                        )
                    } else if (notifyPlayerOnResult) {
                        player.sendSystemMessage(
                            Component.literal(
                                "[무기고] 인벤토리 공간 부족으로 미반환 아이템 ${payload.items.size}개를 안전 보관했습니다. 공간 확보 후 /suit claim 으로 수령하세요."
                            ).withStyle(ChatFormatting.YELLOW)
                        )
                    }
                } else {
                    SuitCoreRuntime.ioScope.launch {
                        val persisted = try {
                            SuitArmoryService(handle).createRollbackEscrowDelivery(
                                ownerUuid = ownerUuid,
                                payload = payload,
                                packageType = ArmoryDeliveryPackageType.ROLLBACK_ESCROW
                            )
                            true
                        } catch (ex: CancellationException) {
                            throw ex
                        } catch (ex: Exception) {
                            SuitCoreRuntime.logger.error(
                                "CRITICAL: Failed to persist ROLLBACK_ESCROW overflow ({} items, json={}) for {}",
                                payload.items.size, payload.toJson(), ownerUuid, ex
                            )
                            false
                        }
                        if (persisted) {
                            if (notifyPlayerOnResult) {
                                ServerSessionGuard.runOnValidatedPlayer(server, ownerUuid, player) {
                                    player.sendSystemMessage(
                                        Component.literal(
                                            "[무기고] 인벤토리 공간 부족으로 미반환 아이템 ${payload.items.size}개를 안전 보관했습니다. 공간 확보 후 /suit claim 으로 수령하세요."
                                        ).withStyle(ChatFormatting.YELLOW)
                                    )
                                }
                            }
                        } else if (allowGroundDropFallback && overflowCopies.isNotEmpty()) {
                            ServerSessionGuard.runOnValidatedPlayer(server, ownerUuid, player) {
                                for (stack in overflowCopies) {
                                    if (!stack.isEmpty) {
                                        player.spawnAtLocation(player.level(), stack)
                                    }
                                }
                                player.sendSystemMessage(
                                    Component.literal(
                                        "[Suit Armory] DB 보관에 실패하여 미반환 아이템 ${overflowCopies.size}개를 발밑에 드롭했습니다."
                                    ).withStyle(ChatFormatting.RED)
                                )
                            }
                        } else if (notifyPlayerOnResult) {
                            ServerSessionGuard.runOnValidatedPlayer(server, ownerUuid, player) {
                                player.sendSystemMessage(
                                    Component.literal(
                                        "[Suit Armory] 경고: 미반환 아이템 ${payload.items.size}개의 DB 보관에 실패했습니다. 관리자에게 문의하세요."
                                    ).withStyle(ChatFormatting.RED)
                                )
                            }
                        }
                    }
                }
                return
            }
            if (allowGroundDropFallback) {
                for (stack in overflow) {
                    if (!stack.isEmpty) {
                        player.spawnAtLocation(player.level(), stack)
                    }
                }
                if (notifyPlayerOnResult && overflow.isNotEmpty()) {
                    player.sendSystemMessage(
                        Component.literal(
                            "[Suit Armory] DB 미연결 상태로 미반환 아이템 ${overflow.size}개를 발밑에 드롭했습니다."
                        ).withStyle(ChatFormatting.YELLOW)
                    )
                }
            } else {
                SuitCoreRuntime.logger.error(
                    "CRITICAL: DB unavailable while persisting disconnected/dead Armory escrow ({} items, json={}) for {}",
                    payload.items.size, payload.toJson(), player.uuid
                )
            }
        }
    }
}
