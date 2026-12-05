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
import prd.minecraft.suit.core.SuitCoreRuntime
import prd.minecraft.suit.core.inventory.InventoryDelivery
import prd.minecraft.suit.config.DynamicParameterRegistry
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
import prd.minecraft.suit.exosuit.SuitArmoryPreset
import prd.minecraft.suit.exosuit.SuitArmoryService
import prd.minecraft.suit.exosuit.SuitCombatModeController
import prd.minecraft.suit.exosuit.SuitDeliveryReservation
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

/**
 * Per-player transactional `sgui` Armory Workbench view (`REQ-3A1-005`, `REQ-3A1-006`, `INV-PART-CONSERVATION`).
 *
 * - Pure UI view & click router: all domain escrow/validation lives in [ArmoryWorkbenchSession]
 *   and all async DB/session/delivery orchestration lives in [ArmoryCommitCoordinator].
 * - While a commit is in-flight (`session.isCommitting`), `onRemoved()` NEVER drains or returns
 *   escrowed items (`REQ-HARD-03`); [ArmoryCommitCoordinator] finalizes either `COMMITTED`
 *   (output delivered or preserved as `AVAILABLE` for `/suit claim`) or `ABORTED` (safe return).
 */
class SuitArmoryGui private constructor(
    private val viewer: ServerPlayer,
    private val stationPos: BlockPos? = null,
    private val stationLevelKey: ResourceKey<Level>? = null
) : SimpleGui(MenuType.GENERIC_9x6, viewer, false) {

    private val session = ArmoryWorkbenchSession(viewer.level().registryAccess())

    init {
        title = Component.literal("Suit 무기고 워크벤치 (Armory Station)")
        renderWorkbench()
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
        if (!isOpen) return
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
        // M-2: Filter out THROW (Q), SWAP (F/1-9), CLONE, PICKUP_ALL, and QUICK_CRAFT drags so
        // accidental hovers or key presses never insert items or fire irreversible DB commits.
        if (action != ContainerInput.PICKUP && action != ContainerInput.QUICK_MOVE) return false
        // Player inventory area starts at slot index 54 in GENERIC_9x6 (36 main slots: 54..89)
        if (index >= 54) {
            val invSlot = mapScreenPlayerSlotToInventoryIndex(index) ?: return false
            val stack = viewer.inventory.getItem(invSlot)
            if (stack.isEmpty) return false
            val heldKeys = CipherKeyAuthorization.collectHeldKeyUuids(viewer)
            when (val res = session.autoInsertFromPlayerItem(stack, heldKeys)) {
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

    override fun onManualClose() {
        // sgui$onDeath invokes close(true) -> onManualClose() without calling onRemoved() (C-6).
        // Route through the same idempotent state-machine settlement so escrowed items NEVER vanish.
        settleEscrowOnClose(isDeathHook = false, isDisconnectHook = false, synchronousDbFlush = false)
        super.onManualClose()
    }

    override fun onRemoved() {
        settleEscrowOnClose(isDeathHook = false, isDisconnectHook = false, synchronousDbFlush = false)
        super.onRemoved()
    }

    internal fun settleEscrowOnClose(
        isDeathHook: Boolean,
        isDisconnectHook: Boolean,
        synchronousDbFlush: Boolean
    ) {
        openGuis.remove(viewer.uuid, this)
        val keepInventory = if (isDeathHook) {
            viewer.level().gameRules.get(GameRules.KEEP_INVENTORY)
        } else {
            false
        }
        // M-3: If player dies while COMMITTING on keepInventory=false, record death context so
        // a definitive rollback drops uncommitted items at the death site instead of hiding PvP loot in DB.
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

        // State-machine guarded: returns items ONLY if in EDITING; returns empty while COMMITTING/COMMITTED/ABORTED!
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
                    // H-8: Only confirm safe storage AFTER PostgreSQL commit succeeds; otherwise fall back safely.
                    persistOverflowOrDropLastResort(
                        player = viewer,
                        overflow = overflow,
                        synchronous = synchronousDbFlush,
                        notifyPlayerOnResult = true
                    )
                }
            }

            ArmoryEscrowReturnTarget.DROP_AT_DEATH_SITE -> {
                // C-6 / M-3: Drop EDITING escrowed items at death site (respecting Curse of Vanishing).
                val level = viewer.level()
                val pos = viewer.position()
                spawnDeathSiteDrops(level, pos.x, pos.y + 0.5, pos.z, drained.stacks, viewer.uuid)
            }

            ArmoryEscrowReturnTarget.DB_ROLLBACK_ESCROW_ONLY -> {
                // C-5 / C-6: NEVER write to an already-saved disconnecting player or discarded corpse inventory.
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
        for (slot in 0 until 54) clearSlot(slot)

        // Row 0: 4 Real Armor Slots (0..3) + Central Core/Suit Slot (4) + Guide (8)
        renderArmorSlot(0, EquipmentSlot.HEAD, Items.IRON_HELMET)
        renderArmorSlot(1, EquipmentSlot.CHEST, Items.IRON_CHESTPLATE)
        renderArmorSlot(2, EquipmentSlot.LEGS, Items.IRON_LEGGINGS)
        renderArmorSlot(3, EquipmentSlot.FEET, Items.IRON_BOOTS)
        renderPrimarySlot(4)
        setSlot(8, GUIDE_BOOK_ELEMENT)

        // Row 1: 4 Core Functional Part Slots (10, 12, 14, 16)
        renderFunctionalSlot(10, SuitPartSlot.ARMOR, Items.IRON_CHESTPLATE)
        renderFunctionalSlot(12, SuitPartSlot.PROPULSION, Items.FIREWORK_ROCKET)
        renderFunctionalSlot(14, SuitPartSlot.FRAME, Items.PISTON)
        renderFunctionalSlot(16, SuitPartSlot.MUZZLE, Items.CROSSBOW)

        // Row 2: Variable Tactical Active Slots (19..24, aligned with SuitSlotLimits.MAX_TACTICAL_SLOTS)
        val tacCap = session.tacticalCapacity()
        for (i in 0 until SuitSlotLimits.MAX_TACTICAL_SLOTS) {
            val guiSlot = 19 + i
            if (i >= tacCap) {
                setSlot(guiSlot, LOCKED_TACTICAL_ELEMENTS[i])
            } else {
                val stack = session.tacticalStack(i)
                if (stack.isEmpty) {
                    setSlot(guiSlot, EMPTY_TACTICAL_ELEMENTS[i])
                } else {
                    setSlot(guiSlot, stack.copy()) { _, _, _, _ ->
                        tryRetrieveSingleSlotItem(
                            itemLabel = "부품",
                            peek = { session.peekPlayerRemovableTactical(i) },
                            remove = { session.removeTactical(i) }
                        )
                    }
                }
            }
        }

        // Row 3: Variable Software Chip Slots (28..31, aligned with SuitSlotLimits.MAX_SOFTWARE_SLOTS) + 3 Presets (33..35)
        val swCap = session.softwareCapacity()
        for (i in 0 until SuitSlotLimits.MAX_SOFTWARE_SLOTS) {
            val guiSlot = 28 + i
            if (i >= swCap) {
                setSlot(guiSlot, LOCKED_SOFTWARE_ELEMENTS[i])
            } else {
                val stack = session.softwareStack(i)
                if (stack.isEmpty) {
                    setSlot(guiSlot, EMPTY_SOFTWARE_ELEMENTS[i])
                } else {
                    setSlot(guiSlot, stack.copy()) { _, _, _, _ ->
                        tryRetrieveSingleSlotItem(
                            itemLabel = "칩",
                            peek = { session.peekPlayerRemovableSoftware(i) },
                            remove = { session.removeSoftware(i) }
                        )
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
                        if (plan == null) planResult.exceptionOrNull()?.message ?: "필수 슬롯을 채워주세요."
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
                    val returned = session.removePrimary()
                    val overflow = insertIntoInventoryReturningOverflow(viewer, returned)
                    if (overflow.isNotEmpty()) {
                        // H-8 / M-2: Confirm safe storage ONLY AFTER PostgreSQL commit succeeds.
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
            setSlot(
                guiSlot,
                GuiElementBuilder(placeholder)
                    .setName(Component.literal("${partSlot.displayName} 슬롯 (필수)").withStyle(ChatFormatting.AQUA))
                    .addLoreLine(Component.literal("인벤토리에서 물리 ${partSlot.displayName} 부품을 클릭 투입").withStyle(ChatFormatting.GRAY))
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
            if (!session.isCommitting) {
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

    private fun submitCommit() {
        if (!isStationContextValid()) {
            viewer.sendSystemMessage(
                Component.literal("[Suit Armory] 무기고 설비 검증에 실패하여 커밋할 수 없습니다.")
                    .withStyle(ChatFormatting.RED)
            )
            close()
            return
        }
        // M-2 / L-4: Recompute plan at click time with live dynamic tuning fee and re-verify CipherKey authorization.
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
        // Container slots 54..80 -> main inventory 9..35; slots 81..89 -> hotbar 0..8
        return if (relative < 27) relative + 9 else relative - 27
    }

    companion object {
        private const val MAX_STATION_DISTANCE_SQ: Double = 64.0
        private val openGuis = ConcurrentHashMap<UUID, SuitArmoryGui>()
        private val committingSessions = ConcurrentHashMap<UUID, java.util.concurrent.CopyOnWriteArrayList<ArmoryWorkbenchSession>>()

        private val GUIDE_BOOK_ELEMENT by lazy {
            GuiElementBuilder(Items.BOOK)
                .setName(Component.literal("무기고 사용 안내").withStyle(ChatFormatting.AQUA))
                .addLoreLine(Component.literal("1. 하단 인벤토리에서 코어(또는 기존 슈트), 갑옷, 부품을 클릭해 투입").withStyle(ChatFormatting.GRAY))
                .addLoreLine(Component.literal("2. 상단 슬롯을 다시 클릭하면 회수 가능").withStyle(ChatFormatting.GRAY))
                .addLoreLine(Component.literal("3. GUI를 닫으면 미확정 아이템은 100% 안전 반환(만석 시 /suit claim 보관).").withStyle(ChatFormatting.GREEN))
                .build()
        }

        private val LOCKED_TACTICAL_ELEMENTS by lazy {
            Array(SuitSlotLimits.MAX_TACTICAL_SLOTS) { i ->
                GuiElementBuilder(Items.IRON_BARS)
                    .setName(Component.literal("전술 슬롯 #${i + 1} (코어 미지원)").withStyle(ChatFormatting.DARK_GRAY))
                    .build()
            }
        }

        private val EMPTY_TACTICAL_ELEMENTS by lazy {
            Array(SuitSlotLimits.MAX_TACTICAL_SLOTS) { i ->
                GuiElementBuilder(Items.GLASS_PANE)
                    .setName(Component.literal("전술 슬롯 #${i + 1} (비어 있음)").withStyle(ChatFormatting.LIGHT_PURPLE))
                    .addLoreLine(Component.literal("인벤토리에서 전술/유틸 부품 클릭 투입").withStyle(ChatFormatting.GRAY))
                    .build()
            }
        }

        private val LOCKED_SOFTWARE_ELEMENTS by lazy {
            Array(SuitSlotLimits.MAX_SOFTWARE_SLOTS) { i ->
                GuiElementBuilder(Items.IRON_BARS)
                    .setName(Component.literal("소프트웨어 #${i + 1} (코어 미지원)").withStyle(ChatFormatting.DARK_GRAY))
                    .build()
            }
        }

        private val EMPTY_SOFTWARE_ELEMENTS by lazy {
            Array(SuitSlotLimits.MAX_SOFTWARE_SLOTS) { i ->
                GuiElementBuilder(Items.GLASS_PANE)
                    .setName(Component.literal("소프트웨어 슬롯 #${i + 1} (비어 있음)").withStyle(ChatFormatting.BLUE))
                    .addLoreLine(Component.literal("인벤토리에서 소프트웨어 칩 클릭 투입").withStyle(ChatFormatting.GRAY))
                    .build()
            }
        }

        /**
         * Unified single-slot Armory retrieval flow (`BUG-01`, `INV-PART-CONSERVATION`):
         * Enforces `isEditable` + `peek` + capacity precheck, and guarantees any post-insert overflow
         * is forwarded to [onOverflow] (DB rollback escrow or ground-drop last resort) rather than discarded.
         */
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

        /**
         * Spawns uncommitted escrowed items at the death site while respecting Curse of Vanishing (`M-3`).
         */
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

        /**
         * Pure deterministic close-settlement policy (`C-5`, `C-6`, `INV-PART-CONSERVATION`):
         * - Confirmed death: drop at death site when `keepInventory = false`, or persist to
         *   `ROLLBACK_ESCROW` when `keepInventory = true`.
         * - Disconnected / removed / dead-screen player: NEVER write to memory inventory (already saved
         *   or about to be discarded); persist strictly to PostgreSQL `ROLLBACK_ESCROW`.
         * - Live connected player: return to inventory and persist only overflow to `ROLLBACK_ESCROW`.
         */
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

        /**
         * Invoked from `SuitDeathListener.onConfirmedPlayerDeath` BEFORE `dropAllDeathLoot` and `sgui$onDeath` (`C-6`, `M-10`).
         */
        fun onPlayerConfirmedDeath(player: ServerPlayer) {
            val gui = openGuis.remove(player.uuid)
            gui?.settleEscrowOnClose(isDeathHook = true, isDisconnectHook = false, synchronousDbFlush = false)

            // M-10: Also notify any COMMITTING workbench sessions whose GUI was already closed before death!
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

        /**
         * Invoked on `ServerPlayConnectionEvents.DISCONNECT` (`C-5`).
         */
        fun onPlayerDisconnect(player: ServerPlayer) {
            val gui = openGuis.remove(player.uuid) ?: return
            gui.settleEscrowOnClose(isDeathHook = false, isDisconnectHook = true, synchronousDbFlush = false)
        }

        /**
         * Invoked on `SERVER_STOPPING` BEFORE `playerList.saveAll()`, `ioScope.cancel()`, and `DatabaseManager.shutdown()` (`C-5`).
         */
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
                    // SERVER_STOPPING path: run on Dispatchers.IO so INV-THR-001 holds while guaranteeing persistence before DB close.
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
                            // H-8: DB persistence failed while player is live — drop at feet rather than silently evaporating.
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
                // Last resort only when DB is offline and player is live in-world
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
