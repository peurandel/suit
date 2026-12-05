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
import net.minecraft.network.chat.ClickEvent
import net.minecraft.network.chat.Component
import net.minecraft.network.chat.Style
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
import prd.minecraft.suit.core.gui.SuitSignInputGui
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
import prd.minecraft.suit.exosuit.SuitLoadoutBlueprintRecord
import prd.minecraft.suit.exosuit.SuitLoadoutBlueprintService
import prd.minecraft.suit.exosuit.SuitPartCatalog
import prd.minecraft.suit.exosuit.SuitPartRegistry
import prd.minecraft.suit.exosuit.SuitPartSlot
import prd.minecraft.suit.exosuit.SuitService
import prd.minecraft.suit.exosuit.SuitSlotLimits
import prd.minecraft.suit.exosuit.WorkbenchCommitPlan
import prd.minecraft.suit.exosuit.WorkbenchInsertResult
import prd.minecraft.suit.thread.ServerSessionGuard
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

enum class ArmoryEscrowReturnTarget {
    INVENTORY_WITH_DB_OVERFLOW,
    DROP_AT_DEATH_SITE,
    DB_ROLLBACK_ESCROW_ONLY
}

enum class ArmoryViewMode {
    MAIN,
    SOFTWARE,
    BLUEPRINTS
}

enum class BlueprintLibraryTab {
    MINE,
    PUBLIC
}

/**
 * Per-player transactional `sgui` Armory Workbench view (`REQ-3A1-005`, `REQ-3A1-006`, `INV-PART-CONSERVATION`).
 *
 * - 3 in-place sub-views on a single GUI instance (`MAIN` / `SOFTWARE` / `BLUEPRINTS`) so switching views
 *   never fires `onRemoved()` or prematurely drains [ArmoryWorkbenchSession].
 * - Main view: 4 real armor slots, central Core/Suit slot, 3 mandatory core part slots (`ARMOR`, `PROPULSION`,
 *   `FRAME`), and a full 1..8 virtual combat hotbar row (MUZZLE + TACTICAL direct mount & left-click swap)
 *   with slot 9 locked to Unequip/Dock.
 * - Software sub-view: paginated 36-slot grid governed by per-core `softwareSlotCount`.
 * - Blueprint sub-view: DB personal/public/official loadout recipes (`suit_loadout_blueprints`) with
 *   inventory-only auto-placement, `SBP2:` click-to-copy export, and `SignGui` save prompt.
 *   During `awaitingSignInput`, normal `onRemoved()` close return is suspended while `onPlayerConfirmedDeath`,
 *   `onPlayerDisconnect`, and `flushAllOpenGuisOnShutdown` remain 100% active (`C-5`/`C-6`/`M-3`).
 */
class SuitArmoryGui private constructor(
    private val viewer: ServerPlayer,
    private val stationPos: BlockPos? = null,
    private val stationLevelKey: ResourceKey<Level>? = null,
    private val session: ArmoryWorkbenchSession = ArmoryWorkbenchSession(viewer.level().registryAccess()),
    initialViewMode: ArmoryViewMode = ArmoryViewMode.MAIN,
    initialBlueprintTab: BlueprintLibraryTab = BlueprintLibraryTab.PUBLIC
) : SimpleGui(MenuType.GENERIC_9x6, viewer, false) {

    private var viewMode: ArmoryViewMode = initialViewMode
    private var selectedHotbarMoveIndex: Int? = null
    private var softwarePage: Int = 0
    private var blueprintTab: BlueprintLibraryTab = initialBlueprintTab
    private var blueprintPage: Int = 0
    private var blueprintRecords: List<SuitLoadoutBlueprintRecord> = emptyList()
    private var blueprintsLoading: Boolean = false
    private var blueprintLoadGeneration: Long = 0L

    @Volatile
    private var awaitingSignInput: Boolean = false

    init {
        renderWorkbench()
        if (viewMode == ArmoryViewMode.BLUEPRINTS) {
            loadBlueprintsAsync()
        }
    }

    private fun isStationContextValid(): Boolean {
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

    override fun onTick() {
        super.onTick()
        if (!isOpen || awaitingSignInput) return
        if (!isStationContextValid()) {
            viewer.sendSystemMessage(
                Component.literal("[Suit Armory] 무기고 설비에서 멀어지거나 설비가 제거되어 세션을 종료합니다.")
                    .withStyle(ChatFormatting.YELLOW)
            )
            close()
        }
    }

    override fun onAnyClick(index: Int, type: ClickType, action: ContainerInput): Boolean {
        if (!session.escrow.isEditable) return false
        if (action != ContainerInput.PICKUP && action != ContainerInput.QUICK_MOVE) return false
        if (index >= 54) {
            val invSlot = mapScreenPlayerSlotToInventoryIndex(index) ?: return false
            val stack = viewer.inventory.getItem(invSlot)
            if (stack.isEmpty) return false
            val heldKeys = CipherKeyAuthorization.collectHeldKeyUuids(viewer)
            when (val res = session.autoInsertFromPlayerItem(stack, heldKeys)) {
                is WorkbenchInsertResult.Accepted -> {
                    stack.shrink(1)
                    viewer.inventory.setChanged()
                    selectedHotbarMoveIndex = null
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

    override fun onManualClose() {
        if (!awaitingSignInput) {
            settleEscrowOnClose(isDeathHook = false, isDisconnectHook = false, synchronousDbFlush = false)
        }
        super.onManualClose()
    }

    override fun onRemoved() {
        if (!awaitingSignInput) {
            settleEscrowOnClose(isDeathHook = false, isDisconnectHook = false, synchronousDbFlush = false)
        }
        super.onRemoved()
    }

    internal fun settleEscrowOnClose(
        isDeathHook: Boolean,
        isDisconnectHook: Boolean,
        synchronousDbFlush: Boolean
    ) {
        awaitingSignInput = false
        openGuis.remove(viewer.uuid, this)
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

        val drained = session.onGuiRemovedDetailed()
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

    private fun renderWorkbench() {
        when (viewMode) {
            ArmoryViewMode.MAIN -> renderMainView()
            ArmoryViewMode.SOFTWARE -> renderSoftwareView()
            ArmoryViewMode.BLUEPRINTS -> renderBlueprintsView()
        }
    }

    // -------------------------------------------------------------------------
    // View 1: Main Workbench (4 armor + Core + 3 functional + 1..8 hotbar + sub-views)
    // -------------------------------------------------------------------------
    private fun renderMainView() {
        for (slot in 0 until 54) clearSlot(slot)
        title = Component.literal("Suit 무기고 워크벤치 (Armory Station)")

        // Row 0: 4 Real Armor (0..3) + Primary Core/Suit (4) + Software Sub-view (6) + Blueprints Sub-view (7) + Guide (8)
        renderArmorSlot(0, EquipmentSlot.HEAD, Items.IRON_HELMET)
        renderArmorSlot(1, EquipmentSlot.CHEST, Items.IRON_CHESTPLATE)
        renderArmorSlot(2, EquipmentSlot.LEGS, Items.IRON_LEGGINGS)
        renderArmorSlot(3, EquipmentSlot.FEET, Items.IRON_BOOTS)
        renderPrimarySlot(4)

        val swUsed = session.mountedSoftwareCount()
        val swCap = session.softwareCapacity()
        setSlot(
            6,
            GuiElementBuilder(Items.COMPARATOR)
                .setName(Component.literal("소프트웨어 관리 ($swUsed/$swCap)").withStyle(ChatFormatting.BLUE))
                .addLoreLine(Component.literal("코어 용량만큼 소프트웨어 칩을 페이지별로 장착합니다.").withStyle(ChatFormatting.GRAY))
                .addLoreLine(Component.literal("클릭하여 소프트웨어 창 열기 (투입 아이템 유지)").withStyle(ChatFormatting.YELLOW))
                .setCallback(Runnable {
                    selectedHotbarMoveIndex = null
                    viewMode = ArmoryViewMode.SOFTWARE
                    renderWorkbench()
                })
                .build()
        )

        setSlot(
            7,
            GuiElementBuilder(Items.WRITABLE_BOOK)
                .setName(Component.literal("설계 청사진 라이브러리").withStyle(ChatFormatting.GOLD))
                .addLoreLine(Component.literal("개인·공개·공식 청사진 조회/적용 및 SBP2 공유 코드 내보내기").withStyle(ChatFormatting.GRAY))
                .addLoreLine(Component.literal("가져오기: /suit bp import <SBP2:...> [이름]").withStyle(ChatFormatting.DARK_GRAY))
                .addLoreLine(Component.literal("클릭하여 청사진 창 열기").withStyle(ChatFormatting.YELLOW))
                .setCallback(Runnable {
                    selectedHotbarMoveIndex = null
                    viewMode = ArmoryViewMode.BLUEPRINTS
                    renderWorkbench()
                    loadBlueprintsAsync()
                })
                .build()
        )
        setSlot(8, GUIDE_BOOK_ELEMENT)

        // Row 1: 3 Core Functional Part Slots (11=ARMOR, 13=PROPULSION, 15=FRAME; MUZZLE is optional 0..N on hotbar!)
        renderFunctionalSlot(11, SuitPartSlot.ARMOR, Items.IRON_CHESTPLATE)
        renderFunctionalSlot(13, SuitPartSlot.PROPULSION, Items.FIREWORK_ROCKET)
        renderFunctionalSlot(15, SuitPartSlot.FRAME, Items.PISTON)

        // Row 2: Direct Virtual Combat Hotbar 1..8 (slots 18..25) + Fixed Slot 9 Unequip/Dock (slot 26)
        val muzzleUsed = session.mountedMuzzleCount()
        val muzzleCap = session.muzzleCapacity()
        val tacUsed = session.mountedTacticalCount()
        val tacCap = session.tacticalCapacity()
        for (hbIdx in 0 until SuitSlotLimits.MAX_HOTBAR_SLOTS) {
            renderHotbarSlot(18 + hbIdx, hbIdx, muzzleUsed, muzzleCap, tacUsed, tacCap)
        }
        setSlot(26, FIXED_UNEQUIP_HOTBAR_ELEMENT)

        // Row 3: Live Composed Preview (31)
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
                31,
                GuiElementBuilder(Items.NETHER_STAR)
                    .setName(Component.literal("조립/튜닝 예상 스펙").withStyle(ChatFormatting.AQUA))
                    .addLoreLine(Component.literal("연료: ${composed.bakedSpec.maxFuel} (도약 ${composed.bakedSpec.impulseFuelCost})").withStyle(ChatFormatting.GRAY))
                    .addLoreLine(Component.literal("발열: ${composed.bakedSpec.maxHeat.toInt()}°C | 냉각: ${String.format("%.1f", composed.bakedSpec.passiveCoolingPerSecond)}°C/s").withStyle(ChatFormatting.GRAY))
                    .addLoreLine(Component.literal("추력: ${String.format("%.2f", composed.bakedSpec.baseThrustSpeed)} | 스택: ${composed.bakedSpec.maxImpulseCharges}").withStyle(ChatFormatting.GRAY))
                    .addLoreLine(Component.literal("체적(Scale): x${String.format("%.2f", composed.loadout.scaleModifier)} | 실탄 -${(composed.loadout.ballisticMitigation * 100).toInt()}% / 폭발 -${(composed.loadout.explosionMitigation * 100).toInt()}%").withStyle(ChatFormatting.YELLOW))
                    .addLoreLine(Component.literal("하드포인트 — 포구 $muzzleUsed/$muzzleCap | 전술 $tacUsed/$tacCap | SW $swUsed/$swCap").withStyle(ChatFormatting.AQUA))
                    .addLoreLine(Component.literal("전개 모드: ${composed.deploymentMode.displayName} | $sealLabel").withStyle(ChatFormatting.GOLD))
                    .addLoreLine(Component.literal(feeLine).withStyle(ChatFormatting.GREEN))
                    .build()
            )
        } else {
            setSlot(
                31,
                GuiElementBuilder(Items.GLASS_PANE)
                    .setName(Component.literal("조립 조건 미충족").withStyle(ChatFormatting.YELLOW))
                    .addLoreLine(Component.literal(planResult.exceptionOrNull()?.message ?: "필수 부품(코어/장갑/추진/프레임)을 투입하세요.").withStyle(ChatFormatting.GRAY))
                    .addLoreLine(Component.literal("하드포인트 — 포구 $muzzleUsed/$muzzleCap | 전술 $tacUsed/$tacCap | SW $swUsed/$swCap").withStyle(ChatFormatting.DARK_GRAY))
                    .build()
            )
        }

        // Row 5: Cancel (45) & Commit (49)
        setSlot(
            45,
            GuiElementBuilder(Items.REDSTONE_BLOCK)
                .setName(Component.literal("취소 및 투입 아이템 전체 반환").withStyle(ChatFormatting.RED))
                .setCallback(Runnable {
                    if (!session.isCommitting) close()
                })
                .build()
        )

        val canCommit = plan != null && !session.isCommitting
        val commitLabel = when {
            session.isCommitting -> "트랜잭션 처리 중..."
            plan?.mode == WorkbenchCommitPlan.Mode.TUNE_EXISTING -> "슈트 재튜닝 확정 (-${plan.tuningFeeCoins} 코인)"
            else -> "슈트 조립 출하 확정"
        }
        setSlot(
            49,
            GuiElementBuilder(if (canCommit) Items.ANVIL else Items.BARRIER)
                .setName(Component.literal(commitLabel).withStyle(if (canCommit) ChatFormatting.GREEN else ChatFormatting.DARK_GRAY))
                .addLoreLine(
                    Component.literal(
                        if (plan == null) planResult.exceptionOrNull()?.message ?: "필수 4슬롯(코어/장갑/추진/프레임)을 채워주세요."
                        else "클릭 시 PostgreSQL 단일 트랜잭션으로 확정 및 출하합니다."
                    ).withStyle(ChatFormatting.GRAY)
                )
                .setCallback(Runnable {
                    if (plan != null && !session.isCommitting) {
                        submitCommit()
                    }
                })
                .build()
        )
    }

    private fun renderHotbarSlot(
        guiSlot: Int,
        hotbarIndex: Int,
        muzzleUsed: Int,
        muzzleCap: Int,
        tacUsed: Int,
        tacCap: Int
    ) {
        val stack = session.hotbarStack(hotbarIndex)
        val def = session.hotbarPartDef(hotbarIndex)
        val isMoveSource = selectedHotbarMoveIndex == hotbarIndex

        if (stack.isEmpty && def == null) {
            val isMoveTarget = selectedHotbarMoveIndex != null
            val emptyBuilder = GuiElementBuilder(Items.GLASS_PANE)
                .setName(
                    Component.literal(
                        if (isMoveTarget) "전투 핫바 [${hotbarIndex + 1}] — 클릭하여 여기로 이동"
                        else "전투 핫바 [${hotbarIndex + 1}] (비어 있음)"
                    ).withStyle(if (isMoveTarget) ChatFormatting.GREEN else ChatFormatting.GRAY)
                )
                .addLoreLine(Component.literal("포구(MUZZLE) 또는 전술(TACTICAL) 부품을 하단 인벤토리에서 클릭 투입").withStyle(ChatFormatting.GRAY))
                .addLoreLine(Component.literal("현재 용량 — 포구 $muzzleUsed/$muzzleCap (비필수·쌍포 가능) | 전술 $tacUsed/$tacCap").withStyle(ChatFormatting.DARK_GRAY))
                .setCallback { _, _, _, _ ->
                    val from = selectedHotbarMoveIndex
                    if (from != null && session.escrow.isEditable) {
                        if (session.moveOrSwapHotbarSlot(from, hotbarIndex)) {
                            viewer.sendOverlayMessage(
                                Component.literal("[Armory] 핫바 [${from + 1}] → [${hotbarIndex + 1}] 이동 완료")
                                    .withStyle(ChatFormatting.AQUA)
                            )
                        }
                        selectedHotbarMoveIndex = null
                        renderWorkbench()
                    }
                }
            if (isMoveTarget) emptyBuilder.glow()
            setSlot(guiSlot, emptyBuilder.build())
            return
        }

        val displayStack = if (!stack.isEmpty) stack.copy() else ItemStack(Items.AMETHYST_SHARD, 1)
        val kindTag = if (def?.slot == SuitPartSlot.MUZZLE) "포구" else "전술"
        val builder = GuiElementBuilder.from(displayStack)
            .addLoreLine(
                Component.literal("할당 슬롯: 전투 핫바 [${hotbarIndex + 1}] ($kindTag)")
                    .withStyle(if (def?.slot == SuitPartSlot.MUZZLE) ChatFormatting.RED else ChatFormatting.LIGHT_PURPLE)
            )
            .addLoreLine(
                Component.literal(
                    if (isMoveSource) "▶ 이동 선택됨 — 다른 핫바 칸 좌클릭으로 이동/스왑 (재클릭 취소)"
                    else "좌클릭: 위치 이동/스왑 선택 | 우클릭·Shift클릭: 회수"
                ).withStyle(if (isMoveSource) ChatFormatting.GREEN else ChatFormatting.YELLOW)
            )
        if (isMoveSource) builder.glow()
        builder.setCallback { _, clickType, _, _ ->
            if (!session.escrow.isEditable) return@setCallback
            val isRetrieve = clickType == ClickType.MOUSE_RIGHT ||
                clickType == ClickType.MOUSE_LEFT_SHIFT ||
                clickType == ClickType.MOUSE_RIGHT_SHIFT
            if (isRetrieve) {
                selectedHotbarMoveIndex = null
                tryRetrieveSingleSlotItem(
                    itemLabel = kindTag,
                    peek = { session.peekPlayerRemovableHotbar(hotbarIndex) },
                    remove = { session.removeHotbar(hotbarIndex) }
                )
            } else {
                val prev = selectedHotbarMoveIndex
                when {
                    prev == null -> {
                        selectedHotbarMoveIndex = hotbarIndex
                        renderWorkbench()
                    }
                    prev == hotbarIndex -> {
                        selectedHotbarMoveIndex = null
                        renderWorkbench()
                    }
                    else -> {
                        if (session.moveOrSwapHotbarSlot(prev, hotbarIndex)) {
                            viewer.sendOverlayMessage(
                                Component.literal("[Armory] 핫바 [${prev + 1}] ↔ [${hotbarIndex + 1}] 위치 교환")
                                    .withStyle(ChatFormatting.AQUA)
                            )
                        }
                        selectedHotbarMoveIndex = null
                        renderWorkbench()
                    }
                }
            }
        }
        setSlot(guiSlot, builder.build())
    }

    // -------------------------------------------------------------------------
    // View 2: Software Sub-View (Paginated up to SuitSlotLimits.MAX_SOFTWARE_SLOTS)
    // -------------------------------------------------------------------------
    private fun renderSoftwareView() {
        for (slot in 0 until 54) clearSlot(slot)
        val swCap = session.softwareCapacity()
        val swUsed = session.mountedSoftwareCount()
        val totalPages = ((maxOf(swCap, 1) + SOFTWARE_PAGE_SIZE - 1) / SOFTWARE_PAGE_SIZE).coerceAtLeast(1)
        softwarePage = softwarePage.coerceIn(0, totalPages - 1)
        title = Component.literal("소프트웨어 칩 슬롯 ($swUsed/$swCap | ${softwarePage + 1}/$totalPages)")

        val baseIdx = softwarePage * SOFTWARE_PAGE_SIZE
        for (local in 0 until SOFTWARE_PAGE_SIZE) {
            val idx = baseIdx + local
            if (idx >= swCap) {
                setSlot(
                    local,
                    GuiElementBuilder(Items.IRON_BARS)
                        .setName(Component.literal("소프트웨어 #${idx + 1} (코어 미지원)").withStyle(ChatFormatting.DARK_GRAY))
                        .addLoreLine(Component.literal("현재 코어 허용 용량: ${swCap}칸").withStyle(ChatFormatting.GRAY))
                        .build()
                )
            } else {
                val stack = session.softwareStack(idx)
                if (stack.isEmpty) {
                    setSlot(
                        local,
                        GuiElementBuilder(Items.GLASS_PANE)
                            .setName(Component.literal("소프트웨어 슬롯 #${idx + 1} (비어 있음)").withStyle(ChatFormatting.BLUE))
                            .addLoreLine(Component.literal("하단 인벤토리에서 소프트웨어 칩을 클릭해 투입하세요.").withStyle(ChatFormatting.GRAY))
                            .build()
                    )
                } else {
                    setSlot(local, stack.copy()) { _, _, _, _ ->
                        tryRetrieveSingleSlotItem(
                            itemLabel = "소프트웨어 칩",
                            peek = { session.peekPlayerRemovableSoftware(idx) },
                            remove = { session.removeSoftware(idx) }
                        )
                    }
                }
            }
        }

        // Row 4 divider
        val divider = GuiElementBuilder(Items.GLASS_PANE)
            .setName(Component.literal("소프트웨어 칩은 동일 부품 중복 장착 불가").withStyle(ChatFormatting.DARK_GRAY))
            .build()
        for (slot in 36..44) setSlot(slot, divider)

        // Row 5 controls
        setSlot(
            45,
            GuiElementBuilder(Items.ARROW)
                .setName(Component.literal("무기고 워크벤치로 돌아가기").withStyle(ChatFormatting.YELLOW))
                .setCallback(Runnable {
                    viewMode = ArmoryViewMode.MAIN
                    renderWorkbench()
                })
                .build()
        )
        if (softwarePage > 0) {
            setSlot(
                48,
                GuiElementBuilder(Items.ARROW)
                    .setName(Component.literal("이전 페이지").withStyle(ChatFormatting.YELLOW))
                    .setCallback(Runnable {
                        softwarePage--
                        renderWorkbench()
                    })
                    .build()
            )
        }
        setSlot(
            49,
            GuiElementBuilder(Items.COMPARATOR)
                .setName(Component.literal("소프트웨어 장착 현황: $swUsed / $swCap").withStyle(ChatFormatting.AQUA))
                .addLoreLine(Component.literal("코어: ${session.activeCoreDefinition()?.displayName ?: "미장착 (기본 $swCap)"}").withStyle(ChatFormatting.GRAY))
                .build()
        )
        if (softwarePage + 1 < totalPages) {
            setSlot(
                50,
                GuiElementBuilder(Items.ARROW)
                    .setName(Component.literal("다음 페이지").withStyle(ChatFormatting.YELLOW))
                    .setCallback(Runnable {
                        softwarePage++
                        renderWorkbench()
                    })
                    .build()
            )
        }
    }

    // -------------------------------------------------------------------------
    // View 3: Design Blueprint Library Sub-View (DB personal/public + SBP2 export)
    // -------------------------------------------------------------------------
    private fun renderBlueprintsView() {
        for (slot in 0 until 54) clearSlot(slot)
        val tabLabel = if (blueprintTab == BlueprintLibraryTab.MINE) "내 청사진" else "공개·공식 청사진"
        val totalPages = ((blueprintRecords.size + BLUEPRINT_PAGE_SIZE - 1) / BLUEPRINT_PAGE_SIZE).coerceAtLeast(1)
        blueprintPage = blueprintPage.coerceIn(0, totalPages - 1)
        title = Component.literal("설계 청사진 - $tabLabel (${blueprintPage + 1}/$totalPages)")

        if (blueprintsLoading) {
            setSlot(
                13,
                GuiElementBuilder(Items.CLOCK)
                    .setName(Component.literal("청사진 라이브러리를 불러오는 중...").withStyle(ChatFormatting.YELLOW))
                    .build()
            )
        } else if (blueprintRecords.isEmpty()) {
            setSlot(
                13,
                GuiElementBuilder(Items.PAPER)
                    .setName(
                        Component.literal(
                            if (blueprintTab == BlueprintLibraryTab.MINE) "저장된 내 청사진이 없습니다."
                            else "등록된 공개 청사진이 없습니다."
                        ).withStyle(ChatFormatting.GRAY)
                    )
                    .addLoreLine(Component.literal("하단 '현재 설계 저장' 또는 '/suit bp import <SBP2:...>'로 추가하세요.").withStyle(ChatFormatting.DARK_GRAY))
                    .build()
            )
        } else {
            val start = blueprintPage * BLUEPRINT_PAGE_SIZE
            val end = minOf(start + BLUEPRINT_PAGE_SIZE, blueprintRecords.size)
            val slice = blueprintRecords.subList(start, end)
            slice.forEachIndexed { idx, record ->
                renderBlueprintCard(idx, record)
            }
        }

        // Row 4 divider
        val divider = GuiElementBuilder(Items.GLASS_PANE)
            .setName(Component.literal("청사진은 보유 실물 부품만 자동 배치합니다 (무료 생성 불가)").withStyle(ChatFormatting.DARK_GRAY))
            .build()
        for (slot in 36..44) setSlot(slot, divider)

        // Row 5 controls
        setSlot(
            45,
            GuiElementBuilder(Items.ARROW)
                .setName(Component.literal("무기고 워크벤치로 돌아가기").withStyle(ChatFormatting.YELLOW))
                .setCallback(Runnable {
                    viewMode = ArmoryViewMode.MAIN
                    renderWorkbench()
                })
                .build()
        )

        setSlot(
            46,
            GuiElementBuilder(if (blueprintTab == BlueprintLibraryTab.MINE) Items.BOOK else Items.ENCHANTED_BOOK)
                .setName(Component.literal("탭 전환: 현재 [$tabLabel]").withStyle(ChatFormatting.AQUA))
                .addLoreLine(Component.literal("클릭하여 내 청사진 ↔ 공개·공식 청사진 전환").withStyle(ChatFormatting.GRAY))
                .setCallback(Runnable {
                    blueprintTab = if (blueprintTab == BlueprintLibraryTab.MINE) BlueprintLibraryTab.PUBLIC else BlueprintLibraryTab.MINE
                    blueprintPage = 0
                    loadBlueprintsAsync()
                })
                .build()
        )

        val canSnapshot = session.snapshotRecipe().isSuccess && !session.isCommitting
        setSlot(
            47,
            GuiElementBuilder(if (canSnapshot) Items.OAK_SIGN else Items.BARRIER)
                .setName(
                    Component.literal("현재 워크벤치 설계 저장 (표지판 입력)")
                        .withStyle(if (canSnapshot) ChatFormatting.GREEN else ChatFormatting.DARK_GRAY)
                )
                .addLoreLine(
                    Component.literal(
                        if (canSnapshot) "클릭 후 표지판에 청사진 이름을 입력해 DB에 저장합니다."
                        else "코어·장갑·추진·프레임 4부품을 먼저 워크벤치에 투입하세요."
                    ).withStyle(ChatFormatting.GRAY)
                )
                .setCallback(Runnable {
                    if (canSnapshot) openSaveBlueprintSignPrompt()
                })
                .build()
        )

        if (blueprintPage > 0) {
            setSlot(
                48,
                GuiElementBuilder(Items.ARROW)
                    .setName(Component.literal("이전 페이지").withStyle(ChatFormatting.YELLOW))
                    .setCallback(Runnable {
                        blueprintPage--
                        renderWorkbench()
                    })
                    .build()
            )
        }

        setSlot(
            49,
            GuiElementBuilder(Items.SUNFLOWER)
                .setName(Component.literal("새로고침").withStyle(ChatFormatting.GREEN))
                .setCallback(Runnable { loadBlueprintsAsync() })
                .build()
        )

        if (blueprintPage + 1 < totalPages) {
            setSlot(
                50,
                GuiElementBuilder(Items.ARROW)
                    .setName(Component.literal("다음 페이지").withStyle(ChatFormatting.YELLOW))
                    .setCallback(Runnable {
                        blueprintPage++
                        renderWorkbench()
                    })
                    .build()
            )
        }

        setSlot(
            52,
            GuiElementBuilder(Items.PAPER)
                .setName(Component.literal("SBP2 공유 코드 가져오기 안내").withStyle(ChatFormatting.YELLOW))
                .addLoreLine(Component.literal("채팅 명령: /suit bp import <SBP2:...> [이름]").withStyle(ChatFormatting.AQUA))
                .addLoreLine(Component.literal("공유 코드 복사: 청사진 카드 우클릭").withStyle(ChatFormatting.GRAY))
                .build()
        )
    }

    private fun renderBlueprintCard(guiSlot: Int, record: SuitLoadoutBlueprintRecord) {
        val icon = when {
            record.isOfficial -> Items.NETHER_STAR
            record.isPublic -> Items.ENCHANTED_BOOK
            else -> Items.BOOK
        }
        val tag = when {
            record.isOfficial -> "[공식] "
            record.isPublic -> "[공개] "
            else -> "[비공개] "
        }
        val builder = GuiElementBuilder(icon)
            .setName(Component.literal("$tag${record.name}").withStyle(ChatFormatting.GOLD))
        if (record.description.isNotBlank()) {
            builder.addLoreLine(Component.literal(record.description).withStyle(ChatFormatting.GRAY))
        }
        val recipe = record.recipe
        val coreName = SuitPartRegistry.findPart(recipe.corePartId)?.displayName ?: recipe.corePartId
        builder.addLoreLine(Component.literal("코어: $coreName").withStyle(ChatFormatting.AQUA))
        builder.addLoreLine(
            Component.literal("핫바 ${recipe.hotbarSlots.size}칸 | 소프트웨어 ${recipe.softwarePartIds.size}칩")
                .withStyle(ChatFormatting.LIGHT_PURPLE)
        )
        builder.addLoreLine(Component.literal("좌클릭: 보유 실물 부품 자동 배치 + 핫바 복원").withStyle(ChatFormatting.GREEN))
        builder.addLoreLine(Component.literal("우클릭: SBP2 공유 코드 채팅 출력(클릭 복사)").withStyle(ChatFormatting.YELLOW))
        if (!record.isOfficial && record.ownerUuid == viewer.uuid) {
            builder.addLoreLine(Component.literal("Shift+우클릭: 공개/비공개 전환").withStyle(ChatFormatting.DARK_GRAY))
        }

        builder.setCallback { _, clickType, _, _ ->
            if (session.isCommitting) return@setCallback
            when {
                clickType == ClickType.MOUSE_RIGHT_SHIFT && !record.isOfficial && record.ownerUuid == viewer.uuid -> {
                    toggleBlueprintPublicAsync(record)
                }
                clickType == ClickType.MOUSE_RIGHT -> {
                    sendShareCodeMessage(viewer, record)
                }
                else -> {
                    val report = session.applyRecipeFromInventory(recipe, viewer.inventory)
                    if (report.missingPartIds.isEmpty()) {
                        viewer.sendOverlayMessage(
                            Component.literal("[Armory] 청사진 '${record.name}' 자동 배치 완료 (${report.placedPartIds.size}개)")
                                .withStyle(ChatFormatting.GREEN)
                        )
                    } else {
                        viewer.sendOverlayMessage(
                            Component.literal(
                                "[Armory] ${report.placedPartIds.size}개 배치, 부족 부품 ${report.missingPartIds.size}개: ${report.missingPartIds.joinToString(", ")}"
                            ).withStyle(ChatFormatting.YELLOW)
                        )
                    }
                    viewMode = ArmoryViewMode.MAIN
                    renderWorkbench()
                }
            }
        }
        setSlot(guiSlot, builder.build())
    }

    private fun loadBlueprintsAsync() {
        val handle = DatabaseManager.handleOrNull()
        if (handle == null) {
            blueprintRecords = SuitPartCatalog.PRESETS.mapIndexed { i, p ->
                SuitLoadoutBlueprintRecord(
                    blueprintId = UUID(0L, i.toLong() + 1L),
                    ownerUuid = null,
                    name = p.displayName,
                    description = p.description,
                    isPublic = true,
                    isOfficial = true,
                    recipe = p.toRecipe(),
                    createdAt = java.time.Instant.EPOCH,
                    updatedAt = java.time.Instant.EPOCH
                )
            }
            blueprintsLoading = false
            if (isOpen && viewMode == ArmoryViewMode.BLUEPRINTS) renderBlueprintsView()
            return
        }
        val tab = blueprintTab
        val gen = ++blueprintLoadGeneration
        blueprintsLoading = true
        if (isOpen && viewMode == ArmoryViewMode.BLUEPRINTS) renderBlueprintsView()

        val server = viewer.level().server
        val playerUuid = viewer.uuid
        SuitCoreRuntime.ioScope.launch {
            try {
                val svc = SuitLoadoutBlueprintService(handle)
                val rows = when (tab) {
                    BlueprintLibraryTab.MINE -> svc.listOwnedBlueprints(playerUuid)
                    BlueprintLibraryTab.PUBLIC -> svc.listPublicBlueprints()
                }
                ServerSessionGuard.runOnValidatedPlayer(server, playerUuid, viewer) {
                    if (!isOpen || gen != blueprintLoadGeneration) return@runOnValidatedPlayer
                    blueprintRecords = rows
                    blueprintsLoading = false
                    if (viewMode == ArmoryViewMode.BLUEPRINTS) renderBlueprintsView()
                }
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: Exception) {
                SuitCoreRuntime.logger.error("Failed to load loadout blueprints for {}", playerUuid, ex)
                ServerSessionGuard.runOnValidatedPlayer(server, playerUuid, viewer) {
                    if (!isOpen || gen != blueprintLoadGeneration) return@runOnValidatedPlayer
                    blueprintsLoading = false
                    viewer.sendSystemMessage(Component.literal("[Suit Armory] 청사진 목록을 불러오지 못했습니다.").withStyle(ChatFormatting.RED))
                    if (viewMode == ArmoryViewMode.BLUEPRINTS) renderBlueprintsView()
                }
            }
        }
    }

    private fun toggleBlueprintPublicAsync(record: SuitLoadoutBlueprintRecord) {
        val handle = DatabaseManager.handleOrNull() ?: return
        val server = viewer.level().server
        val playerUuid = viewer.uuid
        SuitCoreRuntime.ioScope.launch {
            try {
                val updated = SuitLoadoutBlueprintService(handle).togglePublic(playerUuid, record.blueprintId)
                ServerSessionGuard.runOnValidatedPlayer(server, playerUuid, viewer) {
                    if (updated != null) {
                        viewer.sendSystemMessage(
                            Component.literal("[Suit Armory] 청사진 '${record.name}' 공개 설정: ${if (updated) "공개" else "비공개"}")
                                .withStyle(ChatFormatting.AQUA)
                        )
                        if (isOpen && viewMode == ArmoryViewMode.BLUEPRINTS) loadBlueprintsAsync()
                    }
                }
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: Exception) {
                SuitCoreRuntime.logger.error("Failed to toggle blueprint visibility {}", record.blueprintId, ex)
            }
        }
    }

    private fun openSaveBlueprintSignPrompt() {
        val recipe = session.snapshotRecipe().getOrElse { err ->
            viewer.sendSystemMessage(Component.literal("[Suit Armory] ${err.message}").withStyle(ChatFormatting.RED))
            return
        }
        val handle = DatabaseManager.handleOrNull()
        if (handle == null) {
            viewer.sendSystemMessage(Component.literal("[Suit Armory] 데이터베이스가 준비되지 않았습니다.").withStyle(ChatFormatting.RED))
            return
        }

        // Suspend ONLY normal closeContainer() escrow return while SignGui is active.
        // Death/Disconnect/Shutdown hooks still find `this` in `openGuis` and settle escrow safely!
        awaitingSignInput = true
        val opened = SuitSignInputGui.promptText(
            player = viewer,
            promptLines = listOf("▲▲▲▲▲▲▲▲▲▲", "청사진 이름 입력", "(비우면 취소)"),
            maxLength = 32,
            onSubmit = { activePlayer, name ->
                awaitingSignInput = false
                if (!session.escrow.isEditable) return@promptText
                val reopened = reopenWithExistingSession(activePlayer, ArmoryViewMode.BLUEPRINTS, BlueprintLibraryTab.MINE)
                val server = activePlayer.level().server
                val ownerUuid = activePlayer.uuid
                SuitCoreRuntime.ioScope.launch {
                    try {
                        val saved = SuitLoadoutBlueprintService(handle).createBlueprint(
                            ownerUuid = ownerUuid,
                            name = name,
                            description = "",
                            recipe = recipe,
                            isPublic = false
                        )
                        ServerSessionGuard.runOnValidatedPlayer(server, ownerUuid, activePlayer) { livePlayer ->
                            livePlayer.sendSystemMessage(
                                Component.literal("[Suit Armory] 설계 청사진 '${saved.name}' 저장 완료! (우클릭으로 SBP2 공유 코드 복사)")
                                    .withStyle(ChatFormatting.GREEN)
                            )
                            if (reopened != null && reopened.isOpen && reopened.viewMode == ArmoryViewMode.BLUEPRINTS) {
                                reopened.loadBlueprintsAsync()
                            }
                        }
                    } catch (ex: CancellationException) {
                        throw ex
                    } catch (ex: Exception) {
                        SuitCoreRuntime.logger.error("Failed to save loadout blueprint for {}", ownerUuid, ex)
                        ServerSessionGuard.runOnValidatedPlayer(server, ownerUuid, activePlayer) { livePlayer ->
                            livePlayer.sendSystemMessage(
                                Component.literal("[Suit Armory] 청사진 저장 실패: ${ex.message ?: "오류 발생"}")
                                    .withStyle(ChatFormatting.RED)
                            )
                        }
                    }
                }
            },
            onCancel = { activePlayer ->
                awaitingSignInput = false
                if (session.escrow.isEditable) {
                    reopenWithExistingSession(activePlayer, ArmoryViewMode.BLUEPRINTS, blueprintTab)
                }
            }
        )
        if (!opened) {
            awaitingSignInput = false
        }
    }

    private fun reopenWithExistingSession(
        activePlayer: ServerPlayer,
        targetView: ArmoryViewMode,
        targetTab: BlueprintLibraryTab
    ): SuitArmoryGui? {
        if (!isStationContextValid()) {
            settleEscrowOnClose(isDeathHook = false, isDisconnectHook = false, synchronousDbFlush = false)
            return null
        }
        val nextGui = SuitArmoryGui(
            viewer = activePlayer,
            stationPos = stationPos,
            stationLevelKey = stationLevelKey,
            session = session,
            initialViewMode = targetView,
            initialBlueprintTab = targetTab
        )
        openGuis[activePlayer.uuid] = nextGui
        nextGui.open()
        return nextGui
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
                if (session.escrow.isEditable) {
                    selectedHotbarMoveIndex = null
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
            val extraHint = if (partSlot == SuitPartSlot.FRAME) {
                "프레임이 장착 가능한 포구(MUZZLE) 최대 문수를 결정합니다."
            } else {
                "인벤토리에서 물리 ${partSlot.displayName} 부품을 클릭 투입"
            }
            setSlot(
                guiSlot,
                GuiElementBuilder(placeholder)
                    .setName(Component.literal("${partSlot.displayName} 슬롯 (필수)").withStyle(ChatFormatting.AQUA))
                    .addLoreLine(Component.literal(extraHint).withStyle(ChatFormatting.GRAY))
                    .build()
            )
        } else {
            setSlot(guiSlot, stack.copy()) { _, _, _, _ ->
                tryRetrieveSingleSlotItem(
                    itemLabel = "부품",
                    peek = { session.peekPlayerRemovableFunctionalPart(partSlot) },
                    remove = { session.removeFunctionalPart(partSlot) }
                )
            }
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
                viewer.sendOverlayMessage(
                    Component.literal("[Armory] 인벤토리 공간이 부족해 ${itemLabel}을(를) 회수할 수 없습니다.").withStyle(ChatFormatting.RED)
                )
            },
            onOverflow = { overflow ->
                persistOverflowOrDropLastResort(
                    player = viewer,
                    overflow = overflow,
                    synchronous = false,
                    notifyPlayerOnResult = true
                )
            },
            onCompleted = { renderWorkbench() }
        )
    }

    private fun submitCommit() {
        if (!isStationContextValid()) {
            viewer.sendSystemMessage(
                Component.literal("[Suit Armory] 무기고 설비 검증에 실패하여 커밋할 수 없습니다.")
                    .withStyle(ChatFormatting.RED)
            )
            close()
            return
        }
        val existingCarrier = session.escrow.existingCarrierSnapshot()
        if (existingCarrier != null && existingCarrier.cipher.isEncrypted) {
            val heldKeys = CipherKeyAuthorization.collectHeldKeyUuids(viewer)
            if (!CipherKeyAuthorization.canOperateSuit(existingCarrier.cipher, heldKeys)) {
                viewer.sendSystemMessage(
                    Component.literal("[Suit Armory] 활성 암호화 키가 확인되지 않아 재튜닝을 확정할 수 없습니다.")
                        .withStyle(ChatFormatting.RED)
                )
                return
            }
        }
        val params = DynamicParameterRegistry.snapshot()
        val plan = session.buildCommitPlan(params.armoryDefaultTuningFeeCoins).getOrElse { ex ->
            viewer.sendSystemMessage(
                Component.literal("[Suit Armory] 커밋 검증 실패: ${ex.message ?: "필수 슬롯을 확인하세요."}")
                    .withStyle(ChatFormatting.RED)
            )
            renderWorkbench()
            return
        }

        val handle = DatabaseManager.handleOrNull()
        if (handle == null) {
            viewer.sendSystemMessage(Component.literal("[Suit Armory] 데이터베이스가 준비되지 않았습니다.").withStyle(ChatFormatting.RED))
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

    private fun mapScreenPlayerSlotToInventoryIndex(screenSlot: Int): Int? {
        val relative = screenSlot - 54
        if (relative !in 0 until 36) return null
        return if (relative < 27) relative + 9 else relative - 27
    }

    companion object {
        private const val MAX_STATION_DISTANCE_SQ: Double = 64.0
        private const val SOFTWARE_PAGE_SIZE: Int = 36
        private const val BLUEPRINT_PAGE_SIZE: Int = 36

        private val openGuis = ConcurrentHashMap<UUID, SuitArmoryGui>()
        private val committingSessions = ConcurrentHashMap<UUID, java.util.concurrent.CopyOnWriteArrayList<ArmoryWorkbenchSession>>()

        private val GUIDE_BOOK_ELEMENT by lazy {
            GuiElementBuilder(Items.BOOK)
                .setName(Component.literal("무기고 사용 안내").withStyle(ChatFormatting.AQUA))
                .addLoreLine(Component.literal("1. 필수 4종: 코어(중앙), 장갑·추진체·프레임(2행)").withStyle(ChatFormatting.GRAY))
                .addLoreLine(Component.literal("2. 3행(1~8번): 포구(비필수·쌍포 가능)·전술을 핫바 칸에 직접 배치").withStyle(ChatFormatting.GRAY))
                .addLoreLine(Component.literal("   (좌클릭: 위치 이동/스왑 | 우클릭·Shift클릭: 회수)").withStyle(ChatFormatting.YELLOW))
                .addLoreLine(Component.literal("3. 소프트웨어·설계 청사진은 상단 전용 창에서 관리 (아이템 유지)").withStyle(ChatFormatting.GREEN))
                .build()
        }

        private val FIXED_UNEQUIP_HOTBAR_ELEMENT by lazy {
            GuiElementBuilder(Items.CHEST_MINECART)
                .setName(Component.literal("전투 핫바 [9] — 슈트 해제 / 도킹 (고정)").withStyle(ChatFormatting.YELLOW))
                .addLoreLine(Component.literal("9번 슬롯은 항상 슈트 해제/도킹 전용으로 고정됩니다.").withStyle(ChatFormatting.GRAY))
                .build()
        }

        fun sendShareCodeMessage(player: ServerPlayer, record: SuitLoadoutBlueprintRecord) {
            val code = record.encodeShareCode()
            val clickable = Component.literal("[클릭하여 SBP2 코드 복사]")
                .withStyle(
                    Style.EMPTY
                        .withColor(ChatFormatting.AQUA)
                        .withUnderlined(true)
                        .withClickEvent(ClickEvent.CopyToClipboard(code))
                )
            player.sendSystemMessage(
                Component.literal("[Suit 청사진] '${record.name}' 공유 코드: ")
                    .withStyle(ChatFormatting.GOLD)
                    .append(clickable)
            )
            player.sendSystemMessage(
                Component.literal("가져오기 명령: /suit bp import <복사한 SBP2 코드> [이름]").withStyle(ChatFormatting.GRAY)
            )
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
            prd.minecraft.suit.core.gui.SuitGuiApi.prepareGuiOpen(player, "suit_armory")
            if (SuitCombatModeController.isInCombatMode(player.uuid)) {
                SuitCombatModeController.exitCombatMode(player, notify = false)
            }
            openGuis.remove(player.uuid)?.let { previous ->
                previous.settleEscrowOnClose(isDeathHook = false, isDisconnectHook = false, synchronousDbFlush = false)
            }
            val gui = SuitArmoryGui(player, stationPos = stationPos, stationLevelKey = stationLevelKey)
            openGuis[player.uuid] = gui
            gui.open()
        }

        fun onPlayerConfirmedDeath(player: ServerPlayer) {
            val gui = openGuis.remove(player.uuid)
            gui?.settleEscrowOnClose(isDeathHook = true, isDisconnectHook = false, synchronousDbFlush = false)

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
            gui.settleEscrowOnClose(isDeathHook = false, isDisconnectHook = true, synchronousDbFlush = false)
        }

        fun flushAllOpenGuisOnShutdown() {
            val snapshot = openGuis.values.toList()
            openGuis.clear()
            for (gui in snapshot) {
                runCatching {
                    gui.settleEscrowOnClose(isDeathHook = false, isDisconnectHook = false, synchronousDbFlush = true)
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

        private fun persistOverflowOrDropLastResort(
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
                                "[Suit Armory] 인벤토리 공간 부족으로 미반환 아이템 ${payload.items.size}개를 안전 보관했습니다. 공간 확보 후 `/suit claim`으로 수령하세요."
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
                                            "[Suit Armory] 인벤토리 공간 부족으로 미반환 아이템 ${payload.items.size}개를 안전 보관했습니다. 공간 확보 후 `/suit claim`으로 수령하세요."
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
