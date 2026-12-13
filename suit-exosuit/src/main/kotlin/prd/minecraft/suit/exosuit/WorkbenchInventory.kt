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
 * Handles item insertion/removal validation, automatic slot routing, existing-suit unpacking,
 * and player-inventory preset auto-placement on top of [WorkbenchEscrow].
 *
 * Also exposes pure data insertion overloads ([insertPhysicalCoreData], [insertExistingCarrierData],
 * [insertPartDefinition]) so full workbench + PostgreSQL commit workflows can be tested in headless
 * environments where Minecraft 26.3 item component holders are not bound.
 */
class WorkbenchInventory(
    private val escrow: WorkbenchEscrow,
    private val lookup: HolderLookup.Provider? = null
) {
    /**
     * Inserts a physical core (`SuitCoreItem`) or an existing mutable suit (`ExosuitCarrierItem`).
     * Takes a single-item copy; caller must decrement source stack only when [WorkbenchInsertResult.Accepted].
     */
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

    /**
     * Pure-data core insertion for deterministic headless testing without bound `ItemStack` holders.
     */
    fun insertPhysicalCoreData(coreData: PhysicalSuitCoreData): WorkbenchInsertResult {
        if (!escrow.isEditable) return WorkbenchInsertResult.Rejected("트랜잭션 처리 중이거나 이미 종료된 작업 세션입니다.")
        if (escrow.hasPrimaryLoaded()) {
            return WorkbenchInsertResult.Rejected("중앙 슬롯에 이미 코어 또는 슈트가 투입되어 있습니다. 먼저 회수하세요.")
        }
        return acceptPhysicalCore(ItemStack.EMPTY, coreData)
    }

    /**
     * Pure-data existing suit insertion for deterministic headless testing without bound `ItemStack` holders.
     */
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
        val activeCap = coreData.bakedDefinition.effectiveActiveSlotCount()
        if (escrow.activeSlots.size > activeCap) {
            return WorkbenchInsertResult.Rejected(
                "이 코어는 활성 핫바 슬롯 ${activeCap}칸만 지원합니다. 초과 부품을 먼저 빼세요."
            )
        }
        val nextMaxWeapons = escrow.maxWeaponCapacity(activeCapacityOverride = activeCap)
        if (escrow.equippedWeaponCount() > nextMaxWeapons) {
            return WorkbenchInsertResult.Rejected(
                "이 코어 조합은 최대 무장 ${nextMaxWeapons}개만 지원합니다. 초과 무장을 먼저 빼세요."
            )
        }
        if (escrow.softwareSlots.size > coreData.bakedDefinition.softwareSlotCount) {
            return WorkbenchInsertResult.Rejected(
                "이 코어는 소프트웨어 슬롯 ${coreData.bakedDefinition.softwareSlotCount}칸만 지원합니다. 초과 칩을 먼저 빼세요."
            )
        }
        // M-2: Compact sparse slot keys only if any part would be trapped behind locked core slots.
        if (escrow.activeSlots.keys.any { it >= activeCap }) {
            escrow.compactActiveSlots()
        }
        if (escrow.softwareSlots.keys.any { it >= coreData.bakedDefinition.softwareSlotCount }) {
            escrow.compactSoftwareSlots()
        }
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
        // INV-CIPHER-KEY: encrypted suits cannot be unpacked or stripped at an armory without holding the active key.
        if (!CipherKeyAuthorization.canOperateSuit(carrier.cipher, heldKeyUuids)) {
            val shortKey = carrier.cipher.encryptionUuid.toString().take(8)
            return WorkbenchInsertResult.Rejected(
                "암호화된 슈트(키 [$shortKey])는 활성 암호화 키를 소지해야 무기고에서 재튜닝할 수 있습니다."
            )
        }
        val loadout = carrier.loadout
            ?: return WorkbenchInsertResult.Rejected("부품 로드아웃이 없는 레거시 슈트는 재튜닝할 수 없습니다.")
        if (escrow.armorSlots.isNotEmpty() || escrow.corePartSlots.isNotEmpty() ||
            escrow.activeSlots.isNotEmpty() || escrow.softwareSlots.isNotEmpty()
        ) {
            return WorkbenchInsertResult.Rejected("기존 슈트를 올려 재튜닝하려면 먼저 다른 슬롯을 비워야 합니다.")
        }
        val coreDef = loadout.resolvePart(loadout.corePartId)
            ?: return WorkbenchInsertResult.Rejected("슈트의 코어 정의(${loadout.corePartId})를 복원할 수 없습니다.")

        escrow.primaryStack = single
        // M-2 / H-1: Preserve runtimeState, trim, and blueprintRevision on ROLLBACK_ESCROW primaryEntry.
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
            runtimeState = carrier.runtimeState,
            nanoState = carrier.nanoState
        )
        escrow.existingCarrierData = carrier
        escrow.existingCoreDef = coreDef
        escrow.originalPartInstances.clear()
        escrow.originalArmorBySlot.clear()
        escrow.originalArmorSnbts.clear()

        fun loadPart(slot: SuitPartSlot, partId: String) {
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
        loadPart(SuitPartSlot.ARMOR, loadout.armorPartId)
        loadPart(SuitPartSlot.PROPULSION, loadout.propulsionPartId)
        loadPart(SuitPartSlot.FRAME, loadout.framePartId)
        for ((slotIdx, def) in loadout.installedActiveSlotParts()) {
            escrow.originalPartInstances += def
            escrow.activeSlots[slotIdx] = EscrowedSlot(
                stack = if (createVirtualStacks) SuitPartItem.createPartStack(def, 1) else ItemStack.EMPTY,
                fromExistingSuit = true,
                originalPartDef = def,
                partDef = def,
                deliveryEntry = ArmoryDeliveryItemEntry.PhysicalPart(def, 1),
                originalSlotIndex = slotIdx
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
                deliveryEntry = ArmoryDeliveryItemEntry.PhysicalPart(def, 1),
                originalSlotIndex = idx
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

    /**
     * Removes the primary core or existing suit.
     * When removing an existing suit, discards virtual unpacked copies and returns ONLY the original
     * unmodified suit carrier plus any newly player-inserted items (`INV-PART-CONSERVATION`).
     */
    fun removePrimary(): List<ItemStack> {
        if (!escrow.isEditable || !escrow.hasPrimaryLoaded()) return emptyList()
        val returned = mutableListOf<ItemStack>()
        if (!escrow.primaryStack.isEmpty) {
            returned += escrow.primaryStack
        }
        if (escrow.existingCarrierData != null) {
            escrow.armorSlots.values.filter { !it.fromExistingSuit && !it.stack.isEmpty }.forEach { returned += it.stack }
            escrow.corePartSlots.values.filter { !it.fromExistingSuit && !it.stack.isEmpty }.forEach { returned += it.stack }
            escrow.tacticalSlots.values.filter { !it.fromExistingSuit && !it.stack.isEmpty }.forEach { returned += it.stack }
            escrow.softwareSlots.values.filter { !it.fromExistingSuit && !it.stack.isEmpty }.forEach { returned += it.stack }
            escrow.armorSlots.clear()
            escrow.corePartSlots.clear()
            escrow.tacticalSlots.clear()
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

    fun insertFunctionalPart(rawStack: ItemStack, preferredActiveSlot: Int? = null): WorkbenchInsertResult {
        if (!escrow.isEditable) return WorkbenchInsertResult.Rejected("트랜잭션 처리 중이거나 이미 종료된 작업 세션입니다.")
        val single = rawStack.copyWithCount(1)
        val def = SuitPartItem.readPartDefinition(single)
            ?: return WorkbenchInsertResult.Rejected("유효한 물리 슈트 부품이 아닙니다.")
        return insertPartDefinitionInternal(single, def, preferredActiveSlot)
    }

    /**
     * Pure-data functional part insertion for deterministic headless testing without bound `ItemStack` holders.
     */
    fun insertPartDefinition(def: SuitPartDefinition, preferredActiveSlot: Int? = null): WorkbenchInsertResult {
        if (!escrow.isEditable) return WorkbenchInsertResult.Rejected("트랜잭션 처리 중이거나 이미 종료된 작업 세션입니다.")
        return insertPartDefinitionInternal(ItemStack.EMPTY, def, preferredActiveSlot)
    }

    private fun insertPartDefinitionInternal(
        single: ItemStack,
        def: SuitPartDefinition,
        preferredActiveSlot: Int? = null
    ): WorkbenchInsertResult {
        val deliveryEntry = ArmoryDeliveryItemEntry.PhysicalPart(def, 1)
        return when (def.slot) {
            SuitPartSlot.CORE -> WorkbenchInsertResult.Rejected("코어는 중앙 코어 슬롯에 투입하세요.")
            SuitPartSlot.ARMOR, SuitPartSlot.PROPULSION, SuitPartSlot.FRAME -> {
                if (escrow.corePartSlots.containsKey(def.slot)) {
                    WorkbenchInsertResult.Rejected("${def.slot.displayName} 슬롯이 이미 차 있습니다. 먼저 회수하세요.")
                } else {
                    if (def.slot == SuitPartSlot.FRAME || def.slot == SuitPartSlot.ARMOR) {
                        val nextMaxWeapons = escrow.maxWeaponCapacity(
                            frameOverride = if (def.slot == SuitPartSlot.FRAME) def else escrow.corePartSlots[SuitPartSlot.FRAME]?.partDef,
                            armorOverride = if (def.slot == SuitPartSlot.ARMOR) def else escrow.corePartSlots[SuitPartSlot.ARMOR]?.partDef
                        )
                        val mountedWeapons = escrow.equippedWeaponCount()
                        if (mountedWeapons > nextMaxWeapons) {
                            return WorkbenchInsertResult.Rejected(
                                "현재 장착된 무장(${mountedWeapons}개)이 새 ${def.slot.displayName}의 무장 한도(${nextMaxWeapons}개)를 초과합니다."
                            )
                        }
                    }
                    escrow.corePartSlots[def.slot] = EscrowedSlot(
                        stack = single,
                        fromExistingSuit = false,
                        partDef = def,
                        deliveryEntry = deliveryEntry
                    )
                    WorkbenchInsertResult.Accepted("${def.slot.displayName} 투입: ${def.displayName}")
                }
            }
            SuitPartSlot.MUZZLE -> {
                val activeCap = escrow.activeCapacity()
                val maxWeapons = escrow.maxWeaponCapacity()
                val equippedWeapons = escrow.equippedWeaponCount()
                if (equippedWeapons >= maxWeapons) {
                    return WorkbenchInsertResult.Rejected(
                        "무장 하드포인트(${equippedWeapons}/${maxWeapons})가 가득 찼습니다. 프레임 또는 장갑을 업그레이드하세요."
                    )
                }
                val targetIdx = resolveTargetActiveSlot(activeCap, preferredActiveSlot)
                    ?: return WorkbenchInsertResult.Rejected("활성 핫바 슬롯(${activeCap}칸)이 모두 가득 찼습니다.")
                escrow.activeSlots[targetIdx] = EscrowedSlot(
                    stack = single,
                    fromExistingSuit = false,
                    partDef = def,
                    deliveryEntry = deliveryEntry
                )
                WorkbenchInsertResult.Accepted("핫바 #${targetIdx + 1} 무장 투입: ${def.displayName}")
            }
            SuitPartSlot.TACTICAL -> {
                val activeCap = escrow.activeCapacity()
                if (escrow.activeSlots.values.any { slot ->
                        val existingDef = slot.partDef ?: SuitPartItem.readPartDefinition(slot.stack)
                        existingDef?.slot == SuitPartSlot.TACTICAL && existingDef.partId == def.partId
                    }
                ) {
                    return WorkbenchInsertResult.Rejected("동일한 전술 모듈(${def.displayName})은 중복 장착할 수 없습니다.")
                }
                val targetIdx = resolveTargetActiveSlot(activeCap, preferredActiveSlot)
                    ?: return WorkbenchInsertResult.Rejected("활성 핫바 슬롯(${activeCap}칸)이 모두 가득 찼습니다.")
                escrow.activeSlots[targetIdx] = EscrowedSlot(
                    stack = single,
                    fromExistingSuit = false,
                    partDef = def,
                    deliveryEntry = deliveryEntry
                )
                WorkbenchInsertResult.Accepted("핫바 #${targetIdx + 1} 전술 투입: ${def.displayName}")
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

    private fun resolveTargetActiveSlot(activeCap: Int, preferredActiveSlot: Int?): Int? {
        if (preferredActiveSlot != null && preferredActiveSlot in 0 until activeCap && !escrow.activeSlots.containsKey(preferredActiveSlot)) {
            return preferredActiveSlot
        }
        return (0 until activeCap).firstOrNull { !escrow.activeSlots.containsKey(it) }
    }

    fun peekPlayerRemovableFunctionalPart(slot: SuitPartSlot): ItemStack? {
        if (slot == SuitPartSlot.MUZZLE) {
            val firstMuzzleKey = findFirstMuzzleSlotKey() ?: return null
            return peekPlayerRemovableActiveSlot(firstMuzzleKey)
        }
        val entry = escrow.corePartSlots[slot] ?: return null
        return if (entry.fromExistingSuit) null else entry.stack
    }

    fun removeFunctionalPart(slot: SuitPartSlot): ItemStack {
        if (!escrow.isEditable) return ItemStack.EMPTY
        if (slot == SuitPartSlot.MUZZLE) {
            val firstMuzzleKey = findFirstMuzzleSlotKey() ?: return ItemStack.EMPTY
            return removeActiveSlot(firstMuzzleKey)
        }
        val removed = escrow.corePartSlots.remove(slot) ?: return ItemStack.EMPTY
        return if (removed.fromExistingSuit) ItemStack.EMPTY else removed.stack
    }

    private fun findFirstMuzzleSlotKey(): Int? =
        escrow.activeSlots.entries.sortedBy { it.key }.firstOrNull { (_, entry) ->
            (entry.partDef ?: SuitPartItem.readPartDefinition(entry.stack))?.slot == SuitPartSlot.MUZZLE
        }?.key

    fun peekPlayerRemovableActiveSlot(index: Int): ItemStack? {
        val entry = escrow.activeSlots[index] ?: return null
        return if (entry.fromExistingSuit) null else entry.stack
    }

    fun removeActiveSlot(index: Int): ItemStack {
        if (!escrow.isEditable) return ItemStack.EMPTY
        val removed = escrow.activeSlots.remove(index) ?: return ItemStack.EMPTY
        return if (removed.fromExistingSuit) ItemStack.EMPTY else removed.stack
    }

    /**
     * Moves or swaps two unlocked active hotbar slots (`0 until activeCapacity()`), preserving escrow flags.
     */
    fun swapActiveSlots(fromIdx: Int, toIdx: Int): Boolean {
        if (!escrow.isEditable || fromIdx == toIdx) return false
        val cap = escrow.activeCapacity()
        if (fromIdx !in 0 until cap || toIdx !in 0 until cap) return false
        val fromEntry = escrow.activeSlots[fromIdx]
        val toEntry = escrow.activeSlots[toIdx]
        if (fromEntry == null && toEntry == null) return false
        if (toEntry != null) escrow.activeSlots[fromIdx] = toEntry else escrow.activeSlots.remove(fromIdx)
        if (fromEntry != null) escrow.activeSlots[toIdx] = fromEntry else escrow.activeSlots.remove(toIdx)
        return true
    }

    fun peekPlayerRemovableTactical(index: Int): ItemStack? = peekPlayerRemovableActiveSlot(index)

    fun removeTactical(index: Int): ItemStack {
        if (!escrow.isEditable) return ItemStack.EMPTY
        val removed = escrow.activeSlots.remove(index) ?: return ItemStack.EMPTY
        escrow.compactActiveSlots()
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

    fun applyPresetFromInventory(preset: SuitArmoryPreset, inventory: Inventory): PresetAutoPlaceReport =
        applyBlueprintPayloadFromInventory(SuitLoadoutBlueprintPayload.fromPreset(preset), inventory)

    /**
     * Auto-places ONLY owned physical items from [inventory] matching [payload] (`INV-PART-CONSERVATION`, 0% free spawning).
     * Active parts are placed at their exact blueprint hotbar indices when free.
     */
    fun applyBlueprintPayloadFromInventory(
        payload: SuitLoadoutBlueprintPayload,
        inventory: Inventory
    ): PresetAutoPlaceReport {
        if (!escrow.isEditable) {
            return PresetAutoPlaceReport(emptyList(), payload.allRequiredPartIds())
        }
        val placed = mutableListOf<String>()
        val missing = mutableListOf<String>()

        payload.corePartId?.let { reqCoreId ->
            if (!escrow.hasPrimaryLoaded()) {
                val coreSlotIdx = findInventorySlot(inventory) { stack ->
                    SuitCoreItem.readCoreData(stack)?.bakedDefinition?.partId == reqCoreId
                }
                if (coreSlotIdx != null) {
                    val stack = inventory.getItem(coreSlotIdx)
                    if (insertPrimary(stack) is WorkbenchInsertResult.Accepted) {
                        stack.shrink(1)
                        placed += reqCoreId
                    } else {
                        missing += reqCoreId
                    }
                } else {
                    missing += reqCoreId
                }
            } else if (escrow.activeCoreDefinition()?.partId != reqCoreId) {
                missing += reqCoreId
            }
        }

        // Structural skeleton first (FRAME & ARMOR determine weapon hardpoint capacity before MUZZLE insertion!)
        val skeletonTargets = listOfNotNull(
            payload.framePartId?.let { SuitPartSlot.FRAME to it },
            payload.armorPartId?.let { SuitPartSlot.ARMOR to it },
            payload.propulsionPartId?.let { SuitPartSlot.PROPULSION to it }
        )
        for ((slot, reqPartId) in skeletonTargets) {
            val loadedId = escrow.corePartSlots[slot]?.let { it.partDef?.partId ?: SuitPartItem.readPartId(it.stack) }
            if (loadedId == reqPartId) continue
            if (loadedId != null) {
                missing += reqPartId
                continue
            }
            val invIdx = findInventorySlot(inventory) { stack -> SuitPartItem.readPartId(stack) == reqPartId }
            if (invIdx != null) {
                val stack = inventory.getItem(invIdx)
                if (insertFunctionalPart(stack) is WorkbenchInsertResult.Accepted) {
                    stack.shrink(1)
                    placed += reqPartId
                } else {
                    missing += reqPartId
                }
            } else {
                missing += reqPartId
            }
        }

        // Unified active hotbar slots (0..7)
        for ((slotIdx, reqPartId) in payload.activeSlots.entries.sortedBy { it.key }) {
            val alreadyAtSlot = escrow.activeSlots[slotIdx]?.let { it.partDef?.partId ?: SuitPartItem.readPartId(it.stack) }
            if (alreadyAtSlot == reqPartId) continue
            val invIdx = findInventorySlot(inventory) { stack -> SuitPartItem.readPartId(stack) == reqPartId }
            if (invIdx != null) {
                val stack = inventory.getItem(invIdx)
                if (insertFunctionalPart(stack, preferredActiveSlot = slotIdx) is WorkbenchInsertResult.Accepted) {
                    stack.shrink(1)
                    placed += reqPartId
                } else {
                    missing += reqPartId
                }
            } else {
                missing += reqPartId
            }
        }

        // Software bay chips
        for (reqSwId in payload.softwarePartIds) {
            if (escrow.softwareSlots.values.any { (it.partDef?.partId ?: SuitPartItem.readPartId(it.stack)) == reqSwId }) {
                continue
            }
            val invIdx = findInventorySlot(inventory) { stack -> SuitPartItem.readPartId(stack) == reqSwId }
            if (invIdx != null) {
                val stack = inventory.getItem(invIdx)
                if (insertFunctionalPart(stack) is WorkbenchInsertResult.Accepted) {
                    stack.shrink(1)
                    placed += reqSwId
                } else {
                    missing += reqSwId
                }
            } else {
                missing += reqSwId
            }
        }

        inventory.setChanged()
        return PresetAutoPlaceReport(placedPartIds = placed, missingPartIds = missing)
    }

    /**
     * Captures the currently loaded workbench part IDs into a shareable [SuitLoadoutBlueprintPayload].
     */
    fun exportCurrentBlueprintPayload(name: String): SuitLoadoutBlueprintPayload {
        fun corePartIdFor(slot: SuitPartSlot): String? =
            escrow.corePartSlots[slot]?.let { it.partDef?.partId ?: SuitPartItem.readPartId(it.stack) }

        val activeMap = buildMap {
            for ((idx, entry) in escrow.activeSlots.entries.sortedBy { it.key }) {
                val pid = entry.partDef?.partId ?: SuitPartItem.readPartId(entry.stack)
                if (!pid.isNullOrBlank()) put(idx, pid)
            }
        }
        val swList = escrow.softwareSlots.entries.sortedBy { it.key }.mapNotNull { (_, entry) ->
            entry.partDef?.partId ?: SuitPartItem.readPartId(entry.stack)
        }
        return SuitLoadoutBlueprintPayload(
            name = name,
            corePartId = escrow.activeCoreDefinition()?.partId,
            armorPartId = corePartIdFor(SuitPartSlot.ARMOR),
            propulsionPartId = corePartIdFor(SuitPartSlot.PROPULSION),
            framePartId = corePartIdFor(SuitPartSlot.FRAME),
            activeSlots = activeMap,
            softwarePartIds = swList
        )
    }

    fun hasPartLoaded(partId: String): Boolean {
        if (escrow.activeCoreDefinition()?.partId == partId) return true
        if (escrow.corePartSlots.values.any { (it.partDef?.partId ?: SuitPartItem.readPartId(it.stack)) == partId }) return true
        if (escrow.activeSlots.values.any { (it.partDef?.partId ?: SuitPartItem.readPartId(it.stack)) == partId }) return true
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
