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

/**
 * Handles item insertion/removal validation, automatic slot routing, hotbar 1..8 direct mounting & swapping,
 * existing-suit unpacking, and blueprint recipe auto-placement on top of [WorkbenchEscrow].
 */
class WorkbenchInventory(
    private val escrow: WorkbenchEscrow,
    private val lookup: HolderLookup.Provider? = null
) {
    fun insertPrimary(rawStack: ItemStack, heldKeyUuids: Set<UUID> = emptySet()): WorkbenchInsertResult {
        if (!escrow.isEditable) return WorkbenchInsertResult.Rejected("트랜잭션 처리 중이거나 이미 종료된 작업 세션입니다.")
        if (escrow.hasPrimaryLoaded()) {
            return WorkbenchInsertResult.Rejected("중앙 슬롯에 이미 코어 또는 슈트가 투입되어 있습니다. 먼저 회수하세요.")
        }
        val single = rawStack.copyWithCount(1)

        val coreData = SuitCoreItem.readCoreData(single)
        if (coreData != null) {
            return acceptPhysicalCore(single, coreData)
        }

        val carrier = SuitCarrierCodec.readActiveFromStack(single)
        if (carrier != null) {
            return unpackExistingSuit(single, carrier, createVirtualStacks = true, heldKeyUuids = heldKeyUuids)
        }

        return WorkbenchInsertResult.Rejected("물리 코어 또는 재튜닝 가능한 슈트 캐리어만 중앙 슬롯에 넣을 수 있습니다.")
    }

    fun insertPhysicalCoreData(coreData: PhysicalSuitCoreData): WorkbenchInsertResult {
        if (!escrow.isEditable) return WorkbenchInsertResult.Rejected("트랜잭션 처리 중이거나 이미 종료된 작업 세션입니다.")
        if (escrow.hasPrimaryLoaded()) {
            return WorkbenchInsertResult.Rejected("중앙 슬롯에 이미 코어 또는 슈트가 투입되어 있습니다. 먼저 회수하세요.")
        }
        return acceptPhysicalCore(ItemStack.EMPTY, coreData)
    }

    fun insertExistingCarrierData(carrier: SuitCarrierData, heldKeyUuids: Set<UUID> = emptySet()): WorkbenchInsertResult {
        if (!escrow.isEditable) return WorkbenchInsertResult.Rejected("트랜잭션 처리 중이거나 이미 종료된 작업 세션입니다.")
        if (escrow.hasPrimaryLoaded()) {
            return WorkbenchInsertResult.Rejected("중앙 슬롯에 이미 코어 또는 슈트가 투입되어 있습니다. 먼저 회수하세요.")
        }
        return unpackExistingSuit(ItemStack.EMPTY, carrier, createVirtualStacks = false, heldKeyUuids = heldKeyUuids)
    }

    private fun acceptPhysicalCore(single: ItemStack, coreData: PhysicalSuitCoreData): WorkbenchInsertResult {
        val currentArmor = escrow.armorSlots.mapValues { it.value.stack }.filterValues { !it.isEmpty }
        if (currentArmor.isNotEmpty()) {
            val armorCheck = ArmorConstraintValidator.validateAll(coreData.bakedDefinition.armorConstraint, currentArmor)
            if (!armorCheck.valid) {
                return WorkbenchInsertResult.Rejected("코어 갑옷 제약 불일치: ${armorCheck.reason}")
            }
        }
        if (escrow.mountedTacticalCount() > coreData.bakedDefinition.tacticalSlotCount) {
            return WorkbenchInsertResult.Rejected(
                "이 코어는 전술 모듈 ${coreData.bakedDefinition.tacticalSlotCount}개만 지원합니다. 초과 부품을 먼저 빼세요."
            )
        }
        if (escrow.softwareSlots.size > coreData.bakedDefinition.softwareSlotCount) {
            return WorkbenchInsertResult.Rejected(
                "이 코어는 소프트웨어 슬롯 ${coreData.bakedDefinition.softwareSlotCount}칸만 지원합니다. 초과 칩을 먼저 빼세요."
            )
        }
        escrow.compactSoftwareSlots()
        escrow.primaryStack = single
        escrow.primaryEntry = ArmoryDeliveryItemEntry.PhysicalCore(coreData.coreUuid, coreData.bakedDefinition)
        escrow.primaryCoreData = coreData
        return WorkbenchInsertResult.Accepted("코어 투입: ${coreData.bakedDefinition.displayName}")
    }

    private fun unpackExistingSuit(
        single: ItemStack,
        carrier: SuitCarrierData,
        createVirtualStacks: Boolean,
        heldKeyUuids: Set<UUID> = emptySet()
    ): WorkbenchInsertResult {
        if (carrier.sealed) {
            return WorkbenchInsertResult.Rejected("영구 봉인(SEALED)된 슈트는 무기고에서 재튜닝할 수 없습니다.")
        }
        if (!CipherKeyAuthorization.canOperateSuit(carrier.cipher, heldKeyUuids)) {
            val shortKey = carrier.cipher.encryptionUuid.toString().take(8)
            return WorkbenchInsertResult.Rejected(
                "암호화된 슈트(키 [$shortKey])는 활성 암호화 키를 소지해야 무기고에서 재튜닝할 수 있습니다."
            )
        }
        val loadout = carrier.loadout
            ?: return WorkbenchInsertResult.Rejected("부품 로드아웃이 없는 레거시 슈트는 재튜닝할 수 없습니다.")
        if (escrow.armorSlots.isNotEmpty() || escrow.corePartSlots.isNotEmpty() ||
            escrow.hotbarSlots.isNotEmpty() || escrow.softwareSlots.isNotEmpty()
        ) {
            return WorkbenchInsertResult.Rejected("기존 슈트를 올려 재튜닝하려면 먼저 다른 슬롯을 비워야 합니다.")
        }
        val coreDef = loadout.resolvePart(loadout.corePartId)
            ?: return WorkbenchInsertResult.Rejected("슈트의 코어 정의(${loadout.corePartId})를 복원할 수 없습니다.")

        escrow.primaryStack = single
        escrow.primaryEntry = ArmoryDeliveryItemEntry.TunedSuitCarrier(
            suitUuid = carrier.identity.suitUuid,
            modelId = carrier.identity.blueprintId,
            displayName = carrier.identity.displayName,
            projectionItemId = carrier.identity.projectionItemId,
            tintRgb = carrier.identity.tintRgb,
            bakedSpec = carrier.bakedSpec,
            loadout = loadout,
            armorSnapshot = carrier.armorSnapshot,
            deploymentMode = carrier.deploymentMode,
            sealed = carrier.sealed,
            tuningCount = carrier.tuningCount,
            cipher = carrier.cipher,
            blueprintRevision = carrier.identity.blueprintRevision,
            trimPattern = carrier.identity.trimPattern,
            trimMaterial = carrier.identity.trimMaterial,
            runtimeState = carrier.runtimeState
        )
        escrow.existingCarrierData = carrier
        escrow.existingCoreDef = coreDef
        escrow.originalPartInstances.clear()
        escrow.originalArmorBySlot.clear()
        escrow.originalArmorSnbts.clear()

        fun loadCorePart(slot: SuitPartSlot, partId: String) {
            val def = loadout.resolvePart(partId) ?: return
            escrow.originalPartInstances += def
            escrow.corePartSlots[slot] = EscrowedSlot(
                stack = if (createVirtualStacks) SuitPartItem.createPartStack(def, 1) else ItemStack.EMPTY,
                fromExistingSuit = true,
                originalPartDef = def,
                partDef = def,
                deliveryEntry = ArmoryDeliveryItemEntry.PhysicalPart(def, 1)
            )
        }
        loadCorePart(SuitPartSlot.ARMOR, loadout.armorPartId)
        loadCorePart(SuitPartSlot.PROPULSION, loadout.propulsionPartId)
        loadCorePart(SuitPartSlot.FRAME, loadout.framePartId)

        for (idx in loadout.hotbarSlots.keys.sorted()) {
            val def = loadout.resolveHotbarPart(idx) ?: continue
            escrow.originalPartInstances += def
            escrow.hotbarSlots[idx] = EscrowedSlot(
                stack = if (createVirtualStacks) SuitPartItem.createPartStack(def, 1) else ItemStack.EMPTY,
                fromExistingSuit = true,
                originalPartDef = def,
                partDef = def,
                deliveryEntry = ArmoryDeliveryItemEntry.PhysicalPart(def, 1)
            )
        }

        loadout.softwarePartIds.forEachIndexed { idx, id ->
            val def = loadout.resolvePart(id) ?: return@forEachIndexed
            escrow.originalPartInstances += def
            escrow.softwareSlots[idx] = EscrowedSlot(
                stack = if (createVirtualStacks) SuitPartItem.createPartStack(def, 1) else ItemStack.EMPTY,
                fromExistingSuit = true,
                originalPartDef = def,
                partDef = def,
                deliveryEntry = ArmoryDeliveryItemEntry.PhysicalPart(def, 1)
            )
        }

        carrier.armorSnapshot?.let { snap ->
            for (slot in ArmorConstraint.ARMOR_SLOTS) {
                val snbt = snap.snbtFor(slot) ?: continue
                escrow.originalArmorSnbts[slot] = snbt
                if (createVirtualStacks) {
                    val decoded = SuitArmorSnapshot.decodeStack(snbt, lookup)
                    if (!decoded.isEmpty) {
                        escrow.originalArmorBySlot[slot] = decoded.copy()
                        escrow.armorSlots[slot] = EscrowedSlot(
                            stack = decoded.copy(),
                            fromExistingSuit = true,
                            deliveryEntry = ArmoryDeliveryItemEntry.RawItemSnbt(snbt, ArmorConstraintValidator.slotDisplayName(slot))
                        )
                    }
                } else {
                    escrow.armorSlots[slot] = EscrowedSlot(
                        stack = ItemStack.EMPTY,
                        fromExistingSuit = true,
                        deliveryEntry = ArmoryDeliveryItemEntry.RawItemSnbt(snbt, ArmorConstraintValidator.slotDisplayName(slot))
                    )
                }
            }
        }

        return WorkbenchInsertResult.Accepted("기존 슈트 로드(재튜닝): ${carrier.identity.displayName}")
    }

    fun removePrimary(): List<ItemStack> {
        if (!escrow.isEditable || !escrow.hasPrimaryLoaded()) return emptyList()
        val returned = mutableListOf<ItemStack>()
        if (!escrow.primaryStack.isEmpty) {
            returned += escrow.primaryStack
        }
        if (escrow.existingCarrierData != null) {
            escrow.armorSlots.values.filter { !it.fromExistingSuit && !it.stack.isEmpty }.forEach { returned += it.stack }
            escrow.corePartSlots.values.filter { !it.fromExistingSuit && !it.stack.isEmpty }.forEach { returned += it.stack }
            escrow.hotbarSlots.values.filter { !it.fromExistingSuit && !it.stack.isEmpty }.forEach { returned += it.stack }
            escrow.softwareSlots.values.filter { !it.fromExistingSuit && !it.stack.isEmpty }.forEach { returned += it.stack }
            escrow.armorSlots.clear()
            escrow.corePartSlots.clear()
            escrow.hotbarSlots.clear()
            escrow.softwareSlots.clear()
            escrow.originalPartInstances.clear()
            escrow.originalArmorBySlot.clear()
            escrow.originalArmorSnbts.clear()
        }
        escrow.primaryStack = ItemStack.EMPTY
        escrow.primaryEntry = null
        escrow.primaryCoreData = null
        escrow.existingCarrierData = null
        escrow.existingCoreDef = null
        return returned
    }

    fun insertArmorPiece(slot: EquipmentSlot, rawStack: ItemStack): WorkbenchInsertResult {
        if (!escrow.isEditable) return WorkbenchInsertResult.Rejected("트랜잭션 처리 중이거나 이미 종료된 작업 세션입니다.")
        if (slot !in ArmorConstraint.ARMOR_SLOTS) {
            return WorkbenchInsertResult.Rejected("유효하지 않은 갑옷 슬롯입니다.")
        }
        if (escrow.armorSlots.containsKey(slot)) {
            return WorkbenchInsertResult.Rejected("${ArmorConstraintValidator.slotDisplayName(slot)} 슬롯이 이미 차 있습니다.")
        }
        val single = rawStack.copyWithCount(1)
        val constraint = escrow.activeCoreDefinition()?.armorConstraint ?: ArmorConstraint.ANY
        val check = ArmorConstraintValidator.validatePiece(constraint, slot, single)
        if (!check.valid) {
            return WorkbenchInsertResult.Rejected(check.reason ?: "갑옷 제약 조건에 맞지 않습니다.")
        }
        val snbt = SuitArmorSnapshot.encodeStack(single, lookup)
        if (lookup != null && snbt == null) {
            return WorkbenchInsertResult.Rejected("갑옷 데이터를 안전하게 직렬화할 수 없어 투입이 거부되었습니다.")
        }
        if (snbt != null && snbt.length > ArmorConstraintValidator.MAX_ARMOR_SNBT_LENGTH) {
            return WorkbenchInsertResult.Rejected("갑옷 메타데이터 크기가 허용 한도(${ArmorConstraintValidator.MAX_ARMOR_SNBT_LENGTH}B)를 초과했습니다.")
        }
        val entry = snbt?.let {
            ArmoryDeliveryItemEntry.RawItemSnbt(it, ArmorConstraintValidator.slotDisplayName(slot))
        }
        escrow.armorSlots[slot] = EscrowedSlot(stack = single, fromExistingSuit = false, deliveryEntry = entry)
        return WorkbenchInsertResult.Accepted("${ArmorConstraintValidator.slotDisplayName(slot)} 투입 완료")
    }

    fun peekPlayerRemovableArmor(slot: EquipmentSlot): ItemStack? {
        val entry = escrow.armorSlots[slot] ?: return null
        return if (entry.fromExistingSuit) null else entry.stack
    }

    fun removeArmorPiece(slot: EquipmentSlot): ItemStack {
        if (!escrow.isEditable) return ItemStack.EMPTY
        val removed = escrow.armorSlots.remove(slot) ?: return ItemStack.EMPTY
        return if (removed.fromExistingSuit) ItemStack.EMPTY else removed.stack
    }

    fun insertFunctionalPart(rawStack: ItemStack, preferredHotbarIndex: Int? = null): WorkbenchInsertResult {
        if (!escrow.isEditable) return WorkbenchInsertResult.Rejected("트랜잭션 처리 중이거나 이미 종료된 작업 세션입니다.")
        val single = rawStack.copyWithCount(1)
        val def = SuitPartItem.readPartDefinition(single)
            ?: return WorkbenchInsertResult.Rejected("유효한 물리 슈트 부품이 아닙니다.")
        return insertPartDefinitionInternal(single, def, preferredHotbarIndex)
    }

    fun insertPartDefinition(def: SuitPartDefinition, preferredHotbarIndex: Int? = null): WorkbenchInsertResult {
        if (!escrow.isEditable) return WorkbenchInsertResult.Rejected("트랜잭션 처리 중이거나 이미 종료된 작업 세션입니다.")
        return insertPartDefinitionInternal(ItemStack.EMPTY, def, preferredHotbarIndex)
    }

    private fun insertPartDefinitionInternal(
        single: ItemStack,
        def: SuitPartDefinition,
        preferredHotbarIndex: Int?
    ): WorkbenchInsertResult {
        val deliveryEntry = ArmoryDeliveryItemEntry.PhysicalPart(def, 1)
        return when (def.slot) {
            SuitPartSlot.CORE -> WorkbenchInsertResult.Rejected("코어는 중앙 코어 슬롯에 투입하세요.")
            SuitPartSlot.ARMOR, SuitPartSlot.PROPULSION -> {
                if (escrow.corePartSlots.containsKey(def.slot)) {
                    WorkbenchInsertResult.Rejected("${def.slot.displayName} 슬롯이 이미 차 있습니다. 먼저 회수하세요.")
                } else {
                    escrow.corePartSlots[def.slot] = EscrowedSlot(
                        stack = single,
                        fromExistingSuit = false,
                        partDef = def,
                        deliveryEntry = deliveryEntry
                    )
                    WorkbenchInsertResult.Accepted("${def.slot.displayName} 투입: ${def.displayName}")
                }
            }
            SuitPartSlot.FRAME -> {
                if (escrow.corePartSlots.containsKey(SuitPartSlot.FRAME)) {
                    return WorkbenchInsertResult.Rejected("골격/프레임 슬롯이 이미 차 있습니다. 먼저 회수하세요.")
                }
                if (escrow.mountedMuzzleCount() > def.muzzleSlotCount) {
                    return WorkbenchInsertResult.Rejected(
                        "이 프레임은 포구 ${def.muzzleSlotCount}문만 지원합니다. 초과 포구를 먼저 빼세요."
                    )
                }
                escrow.corePartSlots[SuitPartSlot.FRAME] = EscrowedSlot(
                    stack = single,
                    fromExistingSuit = false,
                    partDef = def,
                    deliveryEntry = deliveryEntry
                )
                WorkbenchInsertResult.Accepted("프레임 투입: ${def.displayName} (포구 최대 ${def.muzzleSlotCount}문)")
            }
            SuitPartSlot.MUZZLE -> {
                val cap = escrow.muzzleCapacity()
                if (escrow.mountedMuzzleCount() >= cap) {
                    return WorkbenchInsertResult.Rejected("현재 프레임 포구 한도(${cap}문)에 도달했습니다.")
                }
                val targetIdx = pickHotbarSlot(preferredHotbarIndex)
                    ?: return WorkbenchInsertResult.Rejected("전투 핫바(1~8번)가 모두 가득 찼습니다.")
                // Duplicate MUZZLE parts are intentionally permitted (dual-mount / 쌍포).
                escrow.hotbarSlots[targetIdx] = EscrowedSlot(
                    stack = single,
                    fromExistingSuit = false,
                    partDef = def,
                    deliveryEntry = deliveryEntry
                )
                WorkbenchInsertResult.Accepted("핫바 [${targetIdx + 1}] 포구 투입: ${def.displayName}")
            }
            SuitPartSlot.TACTICAL -> {
                val cap = escrow.tacticalCapacity()
                if (escrow.mountedTacticalCount() >= cap) {
                    return WorkbenchInsertResult.Rejected("현재 코어 전술 모듈 한도(${cap}개)에 도달했습니다.")
                }
                val duplicateTactical = escrow.hotbarSlots.values.any { entry ->
                    val existingDef = entry.partDef ?: SuitPartItem.readPartDefinition(entry.stack)
                    existingDef?.slot == SuitPartSlot.TACTICAL && existingDef.partId == def.partId
                }
                if (duplicateTactical) {
                    return WorkbenchInsertResult.Rejected("동일한 전술 모듈(${def.displayName})은 중복 장착할 수 없습니다.")
                }
                val targetIdx = pickHotbarSlot(preferredHotbarIndex)
                    ?: return WorkbenchInsertResult.Rejected("전투 핫바(1~8번)가 모두 가득 찼습니다.")
                escrow.hotbarSlots[targetIdx] = EscrowedSlot(
                    stack = single,
                    fromExistingSuit = false,
                    partDef = def,
                    deliveryEntry = deliveryEntry
                )
                WorkbenchInsertResult.Accepted("핫바 [${targetIdx + 1}] 전술 투입: ${def.displayName}")
            }
            SuitPartSlot.SOFTWARE -> {
                val cap = escrow.softwareCapacity()
                if (escrow.softwareSlots.size >= cap) {
                    return WorkbenchInsertResult.Rejected("소프트웨어 슬롯(${cap}칸)이 모두 가득 찼습니다.")
                }
                if (escrow.softwareSlots.values.any { (it.partDef?.partId ?: SuitPartItem.readPartId(it.stack)) == def.partId }) {
                    return WorkbenchInsertResult.Rejected("동일한 소프트웨어 칩(${def.displayName})은 중복 장착할 수 없습니다.")
                }
                val emptyIdx = (0 until cap).firstOrNull { !escrow.softwareSlots.containsKey(it) }
                    ?: return WorkbenchInsertResult.Rejected("소프트웨어 슬롯(${cap}칸)이 모두 가득 찼습니다.")
                escrow.softwareSlots[emptyIdx] = EscrowedSlot(
                    stack = single,
                    fromExistingSuit = false,
                    partDef = def,
                    deliveryEntry = deliveryEntry
                )
                WorkbenchInsertResult.Accepted("소프트웨어 #${emptyIdx + 1} 투입: ${def.displayName}")
            }
        }
    }

    private fun pickHotbarSlot(preferred: Int?): Int? {
        if (preferred != null && preferred in 0 until SuitSlotLimits.MAX_HOTBAR_SLOTS && !escrow.hotbarSlots.containsKey(preferred)) {
            return preferred
        }
        return (0 until SuitSlotLimits.MAX_HOTBAR_SLOTS).firstOrNull { !escrow.hotbarSlots.containsKey(it) }
    }

    fun moveOrSwapHotbarSlot(fromIndex: Int, toIndex: Int): Boolean {
        if (!escrow.isEditable) return false
        if (fromIndex !in 0 until SuitSlotLimits.MAX_HOTBAR_SLOTS || toIndex !in 0 until SuitSlotLimits.MAX_HOTBAR_SLOTS) {
            return false
        }
        if (fromIndex == toIndex) return false
        val fromEntry = escrow.hotbarSlots.remove(fromIndex) ?: return false
        val toEntry = escrow.hotbarSlots.remove(toIndex)
        escrow.hotbarSlots[toIndex] = fromEntry
        if (toEntry != null) {
            escrow.hotbarSlots[fromIndex] = toEntry
        }
        return true
    }

    fun peekPlayerRemovableFunctionalPart(slot: SuitPartSlot): ItemStack? {
        val entry = escrow.corePartSlots[slot] ?: return null
        return if (entry.fromExistingSuit) null else entry.stack
    }

    fun removeFunctionalPart(slot: SuitPartSlot): ItemStack {
        if (!escrow.isEditable) return ItemStack.EMPTY
        val removed = escrow.corePartSlots.remove(slot) ?: return ItemStack.EMPTY
        return if (removed.fromExistingSuit) ItemStack.EMPTY else removed.stack
    }

    fun peekPlayerRemovableHotbar(index: Int): ItemStack? {
        val entry = escrow.hotbarSlots[index] ?: return null
        return if (entry.fromExistingSuit) null else entry.stack
    }

    /** Removes a hotbar slot while preserving sparse 1..8 placement of remaining parts. */
    fun removeHotbar(index: Int): ItemStack {
        if (!escrow.isEditable) return ItemStack.EMPTY
        val removed = escrow.hotbarSlots.remove(index) ?: return ItemStack.EMPTY
        return if (removed.fromExistingSuit) ItemStack.EMPTY else removed.stack
    }

    fun peekPlayerRemovableSoftware(index: Int): ItemStack? {
        val entry = escrow.softwareSlots[index] ?: return null
        return if (entry.fromExistingSuit) null else entry.stack
    }

    fun removeSoftware(index: Int): ItemStack {
        if (!escrow.isEditable) return ItemStack.EMPTY
        val removed = escrow.softwareSlots.remove(index) ?: return ItemStack.EMPTY
        escrow.compactSoftwareSlots()
        return if (removed.fromExistingSuit) ItemStack.EMPTY else removed.stack
    }

    fun autoInsertFromPlayerItem(stack: ItemStack, heldKeyUuids: Set<UUID> = emptySet()): WorkbenchInsertResult {
        if (stack.isEmpty) return WorkbenchInsertResult.Rejected("빈 슬롯입니다.")
        if (SuitItems.isCoreItemType(stack) || ExosuitCarrierItem.isActiveSuitStack(stack)) {
            return insertPrimary(stack, heldKeyUuids)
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

    /** Captures the currently loaded workbench layout as a shareable [SuitLoadoutRecipe]. */
    fun snapshotRecipe(): Result<SuitLoadoutRecipe> {
        val coreId = escrow.activeCoreDefinition()?.partId
            ?: return Result.failure(IllegalStateException("코어가 투입되어야 청사진으로 저장할 수 있습니다."))
        val armorId = escrow.corePartSlots[SuitPartSlot.ARMOR]?.let { it.partDef?.partId ?: SuitPartItem.readPartId(it.stack) }
            ?: return Result.failure(IllegalStateException("장갑 모듈이 투입되어야 청사진으로 저장할 수 있습니다."))
        val propId = escrow.corePartSlots[SuitPartSlot.PROPULSION]?.let { it.partDef?.partId ?: SuitPartItem.readPartId(it.stack) }
            ?: return Result.failure(IllegalStateException("추진계가 투입되어야 청사진으로 저장할 수 있습니다."))
        val frameId = escrow.corePartSlots[SuitPartSlot.FRAME]?.let { it.partDef?.partId ?: SuitPartItem.readPartId(it.stack) }
            ?: return Result.failure(IllegalStateException("프레임이 투입되어야 청사진으로 저장할 수 있습니다."))

        val hotbar = escrow.hotbarSlots.entries.sortedBy { it.key }.mapNotNull { (idx, entry) ->
            val id = entry.partDef?.partId ?: SuitPartItem.readPartId(entry.stack)
            if (id != null) idx to id else null
        }.toMap()
        val softwares = escrow.softwareSlots.entries.sortedBy { it.key }.mapNotNull { (_, entry) ->
            entry.partDef?.partId ?: SuitPartItem.readPartId(entry.stack)
        }

        return runCatching {
            SuitLoadoutRecipe(
                corePartId = coreId,
                armorPartId = armorId,
                propulsionPartId = propId,
                framePartId = frameId,
                hotbarSlots = hotbar,
                softwarePartIds = softwares
            )
        }
    }

    /**
     * Auto-places matching physical parts ALREADY OWNED in [inventory] according to [recipe],
     * restoring exact 1..8 hotbar slot positions and dual-muzzle counts. NEVER spawns free parts (`INV-PART-CONSERVATION`).
     */
    fun applyRecipeFromInventory(recipe: SuitLoadoutRecipe, inventory: Inventory): PresetAutoPlaceReport {
        if (!escrow.isEditable) {
            return PresetAutoPlaceReport(emptyList(), listOf(recipe.corePartId) + recipe.requiredFunctionalPartIds())
        }
        val placed = mutableListOf<String>()
        val missing = mutableListOf<String>()

        if (!escrow.hasPrimaryLoaded()) {
            val coreSlotIdx = findInventorySlot(inventory) { stack ->
                SuitCoreItem.readCoreData(stack)?.bakedDefinition?.partId == recipe.corePartId
            }
            if (coreSlotIdx != null) {
                val stack = inventory.getItem(coreSlotIdx)
                if (insertPrimary(stack) is WorkbenchInsertResult.Accepted) {
                    stack.shrink(1)
                    placed += recipe.corePartId
                } else {
                    missing += recipe.corePartId
                }
            } else {
                missing += recipe.corePartId
            }
        }

        // Core structural parts first (FRAME must enter before MUZZLEs so frame hardpoint limit applies!)
        for ((slot, partId) in listOf(
            SuitPartSlot.FRAME to recipe.framePartId,
            SuitPartSlot.ARMOR to recipe.armorPartId,
            SuitPartSlot.PROPULSION to recipe.propulsionPartId
        )) {
            val alreadyLoaded = escrow.corePartSlots[slot]?.let { it.partDef?.partId ?: SuitPartItem.readPartId(it.stack) } == partId
            if (alreadyLoaded) continue
            if (escrow.corePartSlots.containsKey(slot)) {
                missing += partId
                continue
            }
            val invIdx = findInventorySlot(inventory) { SuitPartItem.readPartId(it) == partId }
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

        // Hotbar 1..8 parts (exact slot placement, supports duplicate muzzles!)
        for (idx in recipe.hotbarSlots.keys.sorted()) {
            val partId = recipe.hotbarSlots[idx] ?: continue
            val existingAtSlot = escrow.hotbarSlots[idx]?.let { it.partDef?.partId ?: SuitPartItem.readPartId(it.stack) }
            if (existingAtSlot == partId) continue
            val invIdx = findInventorySlot(inventory) { SuitPartItem.readPartId(it) == partId }
            if (invIdx != null) {
                val stack = inventory.getItem(invIdx)
                if (insertFunctionalPart(stack, preferredHotbarIndex = idx) is WorkbenchInsertResult.Accepted) {
                    stack.shrink(1)
                    placed += partId
                } else {
                    missing += partId
                }
            } else {
                missing += partId
            }
        }

        // Software chips
        for (partId in recipe.softwarePartIds) {
            if (escrow.softwareSlots.values.any { (it.partDef?.partId ?: SuitPartItem.readPartId(it.stack)) == partId }) continue
            val invIdx = findInventorySlot(inventory) { SuitPartItem.readPartId(it) == partId }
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

    fun applyPresetFromInventory(preset: SuitArmoryPreset, inventory: Inventory): PresetAutoPlaceReport =
        applyRecipeFromInventory(preset.toRecipe(), inventory)

    fun hasPartLoaded(partId: String): Boolean {
        if (escrow.activeCoreDefinition()?.partId == partId) return true
        if (escrow.corePartSlots.values.any { (it.partDef?.partId ?: SuitPartItem.readPartId(it.stack)) == partId }) return true
        if (escrow.hotbarSlots.values.any { (it.partDef?.partId ?: SuitPartItem.readPartId(it.stack)) == partId }) return true
        if (escrow.softwareSlots.values.any { (it.partDef?.partId ?: SuitPartItem.readPartId(it.stack)) == partId }) return true
        return false
    }

    private fun findInventorySlot(inventory: Inventory, predicate: (ItemStack) -> Boolean): Int? {
        for (i in 0 until Inventory.INVENTORY_SIZE) {
            val s = inventory.getItem(i)
            if (!s.isEmpty && predicate(s)) return i
        }
        return null
    }
}
