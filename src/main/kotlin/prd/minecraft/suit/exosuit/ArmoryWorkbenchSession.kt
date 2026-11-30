package prd.minecraft.suit.exosuit

import net.minecraft.core.HolderLookup
import net.minecraft.world.entity.EquipmentSlot
import net.minecraft.world.entity.player.Inventory
import net.minecraft.world.item.ItemStack
import java.util.UUID

sealed class WorkbenchInsertResult {
    data class Accepted(val description: String) : WorkbenchInsertResult()
    data class Rejected(val reason: String) : WorkbenchInsertResult()
}

data class PresetAutoPlaceReport(
    val placedPartIds: List<String>,
    val missingPartIds: List<String>
)

data class WorkbenchCommitPlan(
    val mode: Mode,
    val coreUuid: UUID?,
    val existingSuitUuid: UUID?,
    val existingCarrier: SuitCarrierData?,
    val assembly: ComposedSuitAssembly,
    val tuningFeeCoins: Long,
    val returnedDetachedParts: List<ItemStack>,
    val destroyedOnRemovePartIds: List<String>,
    val returnedDetachedArmor: List<ItemStack>
) {
    enum class Mode { NEW_ASSEMBLY, TUNE_EXISTING }
}

/**
 * Pure per-player transactional Armory Workbench session (`INV-PART-CONSERVATION`, `REQ-3A1-005`, `REQ-3A1-006`).
 *
 * Guarantees:
 * - Physical items inserted by the player are escrowed in memory and NEVER destroyed until PostgreSQL commits.
 * - Loading an existing `MUTABLE_AT_ARMORY` suit carrier unpacks its virtual slot view for editing while
 *   keeping the original `ItemStack` intact; cancelling/closing returns ONLY the original carrier plus any
 *   newly player-inserted items (zero duplication, zero loss).
 * - Loading a `SEALED_ON_SHIP` (`sealed = true`) carrier is rejected immediately.
 * - Committing a re-tune computes exact `RECOVERABLE` vs `DESTROY_ON_REMOVE` part returns and removed armor returns.
 */
class ArmoryWorkbenchSession(
    private val lookup: HolderLookup.Provider? = null
) {
    private data class EscrowedSlot(
        val stack: ItemStack,
        val fromExistingSuit: Boolean,
        val originalPartDef: SuitPartDefinition? = null
    )

    var committed: Boolean = false
        private set

    // Either a physical SuitCoreItem OR an existing mutable ExosuitCarrierItem
    private var primaryStack: ItemStack = ItemStack.EMPTY
    private var primaryCoreData: PhysicalSuitCoreData? = null
    private var existingCarrierData: SuitCarrierData? = null
    private var existingCoreDef: SuitPartDefinition? = null

    private val armorSlots = mutableMapOf<EquipmentSlot, EscrowedSlot>()
    private val corePartSlots = mutableMapOf<SuitPartSlot, EscrowedSlot>()
    private val tacticalSlots = mutableMapOf<Int, EscrowedSlot>()
    private val softwareSlots = mutableMapOf<Int, EscrowedSlot>()

    // Track original items unpacked from an existing suit so detach/return accounting is exact
    private val originalPartInstances = mutableListOf<SuitPartDefinition>()
    private val originalArmorBySlot = mutableMapOf<EquipmentSlot, ItemStack>()

    fun isEditingExistingSuit(): Boolean = existingCarrierData != null

    fun activeCoreDefinition(): SuitPartDefinition? =
        primaryCoreData?.bakedDefinition ?: existingCoreDef

    fun primaryItemStack(): ItemStack = primaryStack

    fun armorStack(slot: EquipmentSlot): ItemStack = armorSlots[slot]?.stack ?: ItemStack.EMPTY

    fun partStack(slot: SuitPartSlot): ItemStack = corePartSlots[slot]?.stack ?: ItemStack.EMPTY

    fun tacticalStack(index: Int): ItemStack = tacticalSlots[index]?.stack ?: ItemStack.EMPTY

    fun softwareStack(index: Int): ItemStack = softwareSlots[index]?.stack ?: ItemStack.EMPTY

    fun tacticalCapacity(): Int = activeCoreDefinition()?.tacticalSlotCount ?: 2

    fun softwareCapacity(): Int = activeCoreDefinition()?.softwareSlotCount ?: 1

    /**
     * Inserts a physical core (`SuitCoreItem`) or an existing mutable suit (`ExosuitCarrierItem`).
     * Takes a single-item copy; caller must decrement source stack only when [WorkbenchInsertResult.Accepted].
     */
    fun insertPrimary(rawStack: ItemStack): WorkbenchInsertResult {
        if (committed) return WorkbenchInsertResult.Rejected("이미 확정된 작업 세션입니다.")
        if (!primaryStack.isEmpty) {
            return WorkbenchInsertResult.Rejected("중앙 슬롯에 이미 코어 또는 슈트가 투입되어 있습니다. 먼저 회수하세요.")
        }
        val single = rawStack.copyWithCount(1)

        // Case 1: Physical Core item
        val coreData = SuitCoreItem.readCoreData(single)
        if (coreData != null) {
            // Re-validate any already-inserted armor pieces against this core's ArmorConstraint
            val currentArmor = armorSlots.mapValues { it.value.stack }
            val armorCheck = ArmorConstraintValidator.validateAll(coreData.bakedDefinition.armorConstraint, currentArmor)
            if (!armorCheck.valid) {
                return WorkbenchInsertResult.Rejected("코어 갑옷 제약 불일치: ${armorCheck.reason}")
            }
            if (tacticalSlots.size > coreData.bakedDefinition.tacticalSlotCount) {
                return WorkbenchInsertResult.Rejected(
                    "이 코어는 전술 슬롯 ${coreData.bakedDefinition.tacticalSlotCount}칸만 지원합니다. 초과 부품을 먼저 빼세요."
                )
            }
            if (softwareSlots.size > coreData.bakedDefinition.softwareSlotCount) {
                return WorkbenchInsertResult.Rejected(
                    "이 코어는 소프트웨어 슬롯 ${coreData.bakedDefinition.softwareSlotCount}칸만 지원합니다. 초과 칩을 먼저 빼세요."
                )
            }
            primaryStack = single
            primaryCoreData = coreData
            return WorkbenchInsertResult.Accepted("코어 투입: ${coreData.bakedDefinition.displayName}")
        }

        // Case 2: Existing ExosuitCarrierItem for re-tuning
        val carrier = SuitCarrierCodec.readActiveFromStack(single)
        if (carrier != null) {
            if (carrier.sealed) {
                return WorkbenchInsertResult.Rejected("영구 봉인(SEALED)된 슈트는 무기고에서 재튜닝할 수 없습니다.")
            }
            val loadout = carrier.loadout
                ?: return WorkbenchInsertResult.Rejected("부품 로드아웃이 없는 레거시 슈트는 재튜닝할 수 없습니다.")
            if (armorSlots.isNotEmpty() || corePartSlots.isNotEmpty() || tacticalSlots.isNotEmpty() || softwareSlots.isNotEmpty()) {
                return WorkbenchInsertResult.Rejected("기존 슈트를 올려 재튜닝하려면 먼저 다른 슬롯을 비워야 합니다.")
            }
            val coreDef = loadout.resolvePart(loadout.corePartId)
                ?: return WorkbenchInsertResult.Rejected("슈트의 코어 정의(${loadout.corePartId})를 복원할 수 없습니다.")

            primaryStack = single
            existingCarrierData = carrier
            existingCoreDef = coreDef
            originalPartInstances.clear()
            originalArmorBySlot.clear()

            // Unpack existing functional parts as virtual views backed by originalPartInstances
            fun loadPart(slot: SuitPartSlot, partId: String) {
                val def = loadout.resolvePart(partId) ?: return
                originalPartInstances += def
                corePartSlots[slot] = EscrowedSlot(
                    stack = SuitPartItem.createPartStack(def, 1),
                    fromExistingSuit = true,
                    originalPartDef = def
                )
            }
            loadPart(SuitPartSlot.ARMOR, loadout.armorPartId)
            loadPart(SuitPartSlot.PROPULSION, loadout.propulsionPartId)
            loadPart(SuitPartSlot.FRAME, loadout.framePartId)
            loadPart(SuitPartSlot.MUZZLE, loadout.muzzlePartId)
            loadout.tacticalPartIds.forEachIndexed { idx, id ->
                val def = loadout.resolvePart(id) ?: return@forEachIndexed
                originalPartInstances += def
                tacticalSlots[idx] = EscrowedSlot(
                    stack = SuitPartItem.createPartStack(def, 1),
                    fromExistingSuit = true,
                    originalPartDef = def
                )
            }
            loadout.softwarePartIds.forEachIndexed { idx, id ->
                val def = loadout.resolvePart(id) ?: return@forEachIndexed
                originalPartInstances += def
                softwareSlots[idx] = EscrowedSlot(
                    stack = SuitPartItem.createPartStack(def, 1),
                    fromExistingSuit = true,
                    originalPartDef = def
                )
            }
            // Unpack existing 4-piece armor snapshot
            carrier.armorSnapshot?.toArmorStacks(lookup)?.forEach { (slot, stack) ->
                originalArmorBySlot[slot] = stack.copy()
                armorSlots[slot] = EscrowedSlot(stack = stack.copy(), fromExistingSuit = true)
            }

            return WorkbenchInsertResult.Accepted("기존 슈트 로드(재튜닝): ${carrier.identity.displayName}")
        }

        return WorkbenchInsertResult.Rejected("물리 코어 또는 재튜닝 가능한 슈트 캐리어만 중앙 슬롯에 넣을 수 있습니다.")
    }

    /**
     * Removes the primary core or existing suit.
     * When removing an existing suit, clears its unpacked virtual slots and returns any newly added player items
     * along with the original unmodified suit carrier (`INV-PART-CONSERVATION`).
     */
    fun removePrimary(): List<ItemStack> {
        if (committed || primaryStack.isEmpty) return emptyList()
        val returned = mutableListOf<ItemStack>()
        returned += primaryStack
        if (existingCarrierData != null) {
            // Return only newly player-inserted items; discard virtual unpacked copies of the original suit
            armorSlots.values.filter { !it.fromExistingSuit }.forEach { returned += it.stack }
            corePartSlots.values.filter { !it.fromExistingSuit }.forEach { returned += it.stack }
            tacticalSlots.values.filter { !it.fromExistingSuit }.forEach { returned += it.stack }
            softwareSlots.values.filter { !it.fromExistingSuit }.forEach { returned += it.stack }
            armorSlots.clear()
            corePartSlots.clear()
            tacticalSlots.clear()
            softwareSlots.clear()
            originalPartInstances.clear()
            originalArmorBySlot.clear()
        }
        primaryStack = ItemStack.EMPTY
        primaryCoreData = null
        existingCarrierData = null
        existingCoreDef = null
        return returned
    }

    fun insertArmorPiece(slot: EquipmentSlot, rawStack: ItemStack): WorkbenchInsertResult {
        if (committed) return WorkbenchInsertResult.Rejected("이미 확정된 작업 세션입니다.")
        if (slot !in ArmorConstraint.ARMOR_SLOTS) {
            return WorkbenchInsertResult.Rejected("유효하지 않은 갑옷 슬롯입니다.")
        }
        if (armorSlots.containsKey(slot)) {
            return WorkbenchInsertResult.Rejected("${ArmorConstraintValidator.slotDisplayName(slot)} 슬롯이 이미 차 있습니다.")
        }
        val single = rawStack.copyWithCount(1)
        val constraint = activeCoreDefinition()?.armorConstraint ?: ArmorConstraint.ANY
        val check = ArmorConstraintValidator.validatePiece(constraint, slot, single)
        if (!check.valid) {
            return WorkbenchInsertResult.Rejected(check.reason ?: "갑옷 제약 조건에 맞지 않습니다.")
        }
        armorSlots[slot] = EscrowedSlot(stack = single, fromExistingSuit = false)
        return WorkbenchInsertResult.Accepted("${ArmorConstraintValidator.slotDisplayName(slot)} 투입 완료")
    }

    fun removeArmorPiece(slot: EquipmentSlot): ItemStack {
        if (committed) return ItemStack.EMPTY
        val removed = armorSlots.remove(slot) ?: return ItemStack.EMPTY
        // If it belonged to an existing suit, removing it marks it detached (will be returned on commit,
        // NOT immediately, so cancel/close cannot duplicate it out of the original carrier!).
        return if (removed.fromExistingSuit) ItemStack.EMPTY else removed.stack
    }

    fun insertFunctionalPart(rawStack: ItemStack): WorkbenchInsertResult {
        if (committed) return WorkbenchInsertResult.Rejected("이미 확정된 작업 세션입니다.")
        val single = rawStack.copyWithCount(1)
        val def = SuitPartItem.readPartDefinition(single)
            ?: return WorkbenchInsertResult.Rejected("유효한 물리 슈트 부품이 아닙니다.")

        return when (def.slot) {
            SuitPartSlot.CORE -> WorkbenchInsertResult.Rejected("코어는 중앙 코어 슬롯에 투입하세요.")
            SuitPartSlot.ARMOR, SuitPartSlot.PROPULSION, SuitPartSlot.FRAME, SuitPartSlot.MUZZLE -> {
                if (corePartSlots.containsKey(def.slot)) {
                    WorkbenchInsertResult.Rejected("${def.slot.displayName} 슬롯이 이미 차 있습니다. 먼저 회수하세요.")
                } else {
                    corePartSlots[def.slot] = EscrowedSlot(stack = single, fromExistingSuit = false)
                    WorkbenchInsertResult.Accepted("${def.slot.displayName} 투입: ${def.displayName}")
                }
            }
            SuitPartSlot.TACTICAL -> {
                val cap = tacticalCapacity()
                if (tacticalSlots.values.any { SuitPartItem.readPartId(it.stack) == def.partId }) {
                    return WorkbenchInsertResult.Rejected("동일한 전술 모듈(${def.displayName})은 중복 장착할 수 없습니다.")
                }
                val emptyIdx = (0 until cap).firstOrNull { !tacticalSlots.containsKey(it) }
                    ?: return WorkbenchInsertResult.Rejected("전술 슬롯(${cap}칸)이 모두 가득 찼습니다.")
                tacticalSlots[emptyIdx] = EscrowedSlot(stack = single, fromExistingSuit = false)
                WorkbenchInsertResult.Accepted("전술 #${emptyIdx + 1} 투입: ${def.displayName}")
            }
            SuitPartSlot.SOFTWARE -> {
                val cap = softwareCapacity()
                if (softwareSlots.values.any { SuitPartItem.readPartId(it.stack) == def.partId }) {
                    return WorkbenchInsertResult.Rejected("동일한 소프트웨어 칩(${def.displayName})은 중복 장착할 수 없습니다.")
                }
                val emptyIdx = (0 until cap).firstOrNull { !softwareSlots.containsKey(it) }
                    ?: return WorkbenchInsertResult.Rejected("소프트웨어 슬롯(${cap}칸)이 모두 가득 찼습니다.")
                softwareSlots[emptyIdx] = EscrowedSlot(stack = single, fromExistingSuit = false)
                WorkbenchInsertResult.Accepted("소프트웨어 #${emptyIdx + 1} 투입: ${def.displayName}")
            }
        }
    }

    fun removeFunctionalPart(slot: SuitPartSlot): ItemStack {
        if (committed) return ItemStack.EMPTY
        val removed = corePartSlots.remove(slot) ?: return ItemStack.EMPTY
        return if (removed.fromExistingSuit) ItemStack.EMPTY else removed.stack
    }

    fun removeTactical(index: Int): ItemStack {
        if (committed) return ItemStack.EMPTY
        val removed = tacticalSlots.remove(index) ?: return ItemStack.EMPTY
        return if (removed.fromExistingSuit) ItemStack.EMPTY else removed.stack
    }

    fun removeSoftware(index: Int): ItemStack {
        if (committed) return ItemStack.EMPTY
        val removed = softwareSlots.remove(index) ?: return ItemStack.EMPTY
        return if (removed.fromExistingSuit) ItemStack.EMPTY else removed.stack
    }

    /**
     * Auto-routes a clicked player inventory item into the appropriate workbench slot.
     */
    fun autoInsertFromPlayerItem(stack: ItemStack): WorkbenchInsertResult {
        if (stack.isEmpty) return WorkbenchInsertResult.Rejected("빈 슬롯입니다.")
        if (SuitItems.isCoreItemType(stack) || ExosuitCarrierItem.isActiveSuitStack(stack)) {
            return insertPrimary(stack)
        }
        if (SuitItems.isPartItemType(stack)) {
            return insertFunctionalPart(stack)
        }
        for (slot in ArmorConstraint.ARMOR_SLOTS) {
            if (ArmorConstraintValidator.isValidItemForArmorSlot(slot, stack)) {
                return insertArmorPiece(slot, stack)
            }
        }
        return WorkbenchInsertResult.Rejected("무기고에 투입할 수 없는 아이템입니다.")
    }

    /**
     * Beginner preset guide & auto-placement (`REQ-3A1-006`):
     * NEVER mints free parts; only moves matching physical items already in [inventory] into empty slots.
     */
    fun applyPresetFromInventory(preset: SuitArmoryPreset, inventory: Inventory): PresetAutoPlaceReport {
        val placed = mutableListOf<String>()
        val missing = mutableListOf<String>()

        // 1. Core (if empty)
        if (primaryStack.isEmpty) {
            val coreSlotIdx = findInventorySlot(inventory) { stack ->
                SuitCoreItem.readCoreData(stack)?.bakedDefinition?.partId == preset.corePartId
            }
            if (coreSlotIdx != null) {
                val stack = inventory.getItem(coreSlotIdx)
                if (insertPrimary(stack) is WorkbenchInsertResult.Accepted) {
                    stack.shrink(1)
                    placed += preset.corePartId
                } else {
                    missing += preset.corePartId
                }
            } else {
                missing += preset.corePartId
            }
        }

        // 2. Functional parts
        for (partId in preset.requiredFunctionalPartIds()) {
            if (hasPartLoaded(partId)) {
                continue
            }
            val invIdx = findInventorySlot(inventory) { stack ->
                SuitPartItem.readPartId(stack) == partId
            }
            if (invIdx != null) {
                val stack = inventory.getItem(invIdx)
                if (insertFunctionalPart(stack) is WorkbenchInsertResult.Accepted) {
                    stack.shrink(1)
                    placed += partId
                } else {
                    missing += partId
                }
            } else {
                missing += partId
            }
        }
        inventory.setChanged()
        return PresetAutoPlaceReport(placedPartIds = placed, missingPartIds = missing)
    }

    fun hasPartLoaded(partId: String): Boolean {
        if (activeCoreDefinition()?.partId == partId) return true
        if (corePartSlots.values.any { SuitPartItem.readPartId(it.stack) == partId }) return true
        if (tacticalSlots.values.any { SuitPartItem.readPartId(it.stack) == partId }) return true
        if (softwareSlots.values.any { SuitPartItem.readPartId(it.stack) == partId }) return true
        return false
    }

    /**
     * Evaluates whether the current workbench state is ready for assembly or re-tuning commit.
     */
    fun buildCommitPlan(defaultTuningFeeCoins: Long): Result<WorkbenchCommitPlan> {
        val coreDef = activeCoreDefinition()
            ?: return Result.failure(IllegalStateException("중앙 슬롯에 물리 코어 또는 기존 슈트를 투입하세요."))
        val armorDef = corePartSlots[SuitPartSlot.ARMOR]?.let { SuitPartItem.readPartDefinition(it.stack) }
            ?: return Result.failure(IllegalStateException("장갑 모듈(ARMOR) 부품이 필요합니다."))
        val propDef = corePartSlots[SuitPartSlot.PROPULSION]?.let { SuitPartItem.readPartDefinition(it.stack) }
            ?: return Result.failure(IllegalStateException("추진계(PROPULSION) 부품이 필요합니다."))
        val frameDef = corePartSlots[SuitPartSlot.FRAME]?.let { SuitPartItem.readPartDefinition(it.stack) }
            ?: return Result.failure(IllegalStateException("골격(FRAME) 부품이 필요합니다."))
        val muzzleDef = corePartSlots[SuitPartSlot.MUZZLE]?.let { SuitPartItem.readPartDefinition(it.stack) }
            ?: return Result.failure(IllegalStateException("주무장 포구(MUZZLE) 부품이 필요합니다."))

        val tacticalDefs = tacticalSlots.entries.sortedBy { it.key }
            .mapNotNull { SuitPartItem.readPartDefinition(it.value.stack) }
        val softwareDefs = softwareSlots.entries.sortedBy { it.key }
            .mapNotNull { SuitPartItem.readPartDefinition(it.value.stack) }
        val armorPieces = armorSlots.mapValues { it.value.stack }

        val armorCheck = ArmorConstraintValidator.validateAll(coreDef.armorConstraint, armorPieces)
        if (!armorCheck.valid) {
            return Result.failure(IllegalStateException(armorCheck.reason ?: "갑옷 제약 위반"))
        }

        val existing = existingCarrierData
        val nextTuningCount = if (existing != null) existing.tuningCount + 1 else 0
        val assembly = runCatching {
            SuitAssemblyComposer.composeFromDefinitions(
                core = coreDef,
                armor = armorDef,
                propulsion = propDef,
                frame = frameDef,
                muzzle = muzzleDef,
                tacticals = tacticalDefs,
                softwares = softwareDefs,
                armorPieces = armorPieces,
                lookup = lookup,
                customDisplayName = existing?.identity?.displayName,
                tuningCount = nextTuningCount
            )
        }.getOrElse { return Result.failure(it) }

        if (existing == null) {
            val coreData = requireNotNull(primaryCoreData)
            return Result.success(
                WorkbenchCommitPlan(
                    mode = WorkbenchCommitPlan.Mode.NEW_ASSEMBLY,
                    coreUuid = coreData.coreUuid,
                    existingSuitUuid = null,
                    existingCarrier = null,
                    assembly = assembly,
                    tuningFeeCoins = 0L,
                    returnedDetachedParts = emptyList(),
                    destroyedOnRemovePartIds = emptyList(),
                    returnedDetachedArmor = emptyList()
                )
            )
        }

        // Re-tuning existing suit: compute which original parts/armor were detached
        val retainedOriginalPartDefs = buildList {
            corePartSlots.values.filter { it.fromExistingSuit }.mapNotNull { it.originalPartDef }.forEach { add(it) }
            tacticalSlots.values.filter { it.fromExistingSuit }.mapNotNull { it.originalPartDef }.forEach { add(it) }
            softwareSlots.values.filter { it.fromExistingSuit }.mapNotNull { it.originalPartDef }.forEach { add(it) }
        }.toMutableList()

        val returnedParts = mutableListOf<ItemStack>()
        val destroyedPartIds = mutableListOf<String>()
        for (origDef in originalPartInstances) {
            val keptIdx = retainedOriginalPartDefs.indexOfFirst { it === origDef || it == origDef }
            if (keptIdx >= 0) {
                retainedOriginalPartDefs.removeAt(keptIdx)
            } else {
                when (origDef.detachPolicy) {
                    PartDetachPolicy.RECOVERABLE -> returnedParts += SuitPartItem.createPartStack(origDef, 1)
                    PartDetachPolicy.DESTROY_ON_REMOVE -> destroyedPartIds += origDef.partId
                }
            }
        }

        val returnedArmor = mutableListOf<ItemStack>()
        for ((slot, origArmor) in originalArmorBySlot) {
            val current = armorSlots[slot]
            if (current == null || !current.fromExistingSuit) {
                returnedArmor += origArmor.copy()
            }
        }

        val fee = coreDef.tuningFeeCoins ?: defaultTuningFeeCoins
        return Result.success(
            WorkbenchCommitPlan(
                mode = WorkbenchCommitPlan.Mode.TUNE_EXISTING,
                coreUuid = null,
                existingSuitUuid = existing.identity.suitUuid,
                existingCarrier = existing,
                assembly = assembly,
                tuningFeeCoins = fee,
                returnedDetachedParts = returnedParts,
                destroyedOnRemovePartIds = destroyedPartIds,
                returnedDetachedArmor = returnedArmor
            )
        )
    }

    /**
     * Marks this session committed after PostgreSQL transaction succeeds, clearing all escrowed inputs.
     */
    fun markCommitted() {
        committed = true
        primaryStack = ItemStack.EMPTY
        primaryCoreData = null
        existingCarrierData = null
        existingCoreDef = null
        armorSlots.clear()
        corePartSlots.clear()
        tacticalSlots.clear()
        softwareSlots.clear()
        originalPartInstances.clear()
        originalArmorBySlot.clear()
    }

    /**
     * Drains all uncommitted player-owned escrowed items on GUI close, cancel, disconnect, or DB failure
     * (`INV-PART-CONSERVATION`). Guaranteed idempotent: calling twice returns empty on the second call.
     */
    fun drainAllEscrowedItems(): List<ItemStack> {
        if (committed) return emptyList()
        val returned = mutableListOf<ItemStack>()
        if (!primaryStack.isEmpty) {
            returned += primaryStack
        }
        val isExisting = existingCarrierData != null
        fun collect(slots: Collection<EscrowedSlot>) {
            for (s in slots) {
                if (!isExisting || !s.fromExistingSuit) {
                    if (!s.stack.isEmpty) returned += s.stack
                }
            }
        }
        collect(armorSlots.values)
        collect(corePartSlots.values)
        collect(tacticalSlots.values)
        collect(softwareSlots.values)

        primaryStack = ItemStack.EMPTY
        primaryCoreData = null
        existingCarrierData = null
        existingCoreDef = null
        armorSlots.clear()
        corePartSlots.clear()
        tacticalSlots.clear()
        softwareSlots.clear()
        originalPartInstances.clear()
        originalArmorBySlot.clear()
        return returned
    }

    private fun findInventorySlot(inventory: Inventory, predicate: (ItemStack) -> Boolean): Int? {
        for (i in 0 until Inventory.INVENTORY_SIZE) {
            val s = inventory.getItem(i)
            if (!s.isEmpty && predicate(s)) return i
        }
        return null
    }

    companion object {
        data class DetachAccountingResult(
            val recoveredParts: List<SuitPartDefinition>,
            val destroyedPartIds: List<String>,
            val recoveredArmorSlots: Set<EquipmentSlot>
        )

        /**
         * Pure deterministic detach accounting for `INV-PART-CONSERVATION` unit testing and verification:
         * computes exact `RECOVERABLE` vs `DESTROY_ON_REMOVE` parts and detached armor slots when re-tuning.
         */
        fun computeDetachAccounting(
            originalParts: List<SuitPartDefinition>,
            retainedOriginalParts: List<SuitPartDefinition>,
            originalArmorSlots: Set<EquipmentSlot>,
            retainedOriginalArmorSlots: Set<EquipmentSlot>
        ): DetachAccountingResult {
            val remainingRetained = retainedOriginalParts.toMutableList()
            val recovered = mutableListOf<SuitPartDefinition>()
            val destroyed = mutableListOf<String>()
            for (orig in originalParts) {
                val idx = remainingRetained.indexOfFirst { it === orig || it == orig }
                if (idx >= 0) {
                    remainingRetained.removeAt(idx)
                } else {
                    when (orig.detachPolicy) {
                        PartDetachPolicy.RECOVERABLE -> recovered += orig
                        PartDetachPolicy.DESTROY_ON_REMOVE -> destroyed += orig.partId
                    }
                }
            }
            val recoveredArmor = originalArmorSlots - retainedOriginalArmorSlots
            return DetachAccountingResult(recovered, destroyed, recoveredArmor)
        }
    }
}

