package prd.minecraft.suit.exosuit

import net.minecraft.core.HolderLookup
import net.minecraft.world.entity.EquipmentSlot
import net.minecraft.world.entity.player.Inventory
import net.minecraft.world.item.ItemStack
import java.util.UUID

/**
 * Slim per-player transactional Armory Workbench facade (`INV-PART-CONSERVATION`, `REQ-3A1-005`, `REQ-3A1-006`).
 *
 * Delegates responsibilities cleanly to:
 * - [WorkbenchEscrow]: explicit `EDITING -> COMMITTING -> COMMITTED/ABORTED` state machine & slot escrow
 * - [WorkbenchInventory]: item validation, auto-routing, existing-suit unpacking, preset auto-placement
 * - [WorkbenchAssembler]: assembly validation & [WorkbenchCommitPlan] construction
 * - [WorkbenchDetachAccounting]: pure deterministic detach accounting
 */
class ArmoryWorkbenchSession(
    lookup: HolderLookup.Provider? = null
) {
    val escrow: WorkbenchEscrow = WorkbenchEscrow()
    val inventory: WorkbenchInventory = WorkbenchInventory(escrow, lookup)
    val assembler: WorkbenchAssembler = WorkbenchAssembler(escrow, lookup)

    val state: WorkbenchSessionState
        get() = escrow.state

    val committed: Boolean
        get() = escrow.committed

    val isCommitting: Boolean
        get() = escrow.isCommitting

    val guiClosedDuringCommit: Boolean
        get() = escrow.guiClosedDuringCommit

    fun isEditingExistingSuit(): Boolean = escrow.isEditingExistingSuit()

    fun activeCoreDefinition(): SuitPartDefinition? = escrow.activeCoreDefinition()

    fun primaryItemStack(): ItemStack = escrow.primaryItemStack()

    fun armorStack(slot: EquipmentSlot): ItemStack = escrow.armorStack(slot)

    fun partStack(slot: SuitPartSlot): ItemStack = escrow.partStack(slot)

    fun activeSlotStack(index: Int): ItemStack = escrow.activeSlotStack(index)

    fun activeSlotEntry(index: Int): EscrowedSlot? = escrow.activeSlotEntry(index)

    fun tacticalStack(index: Int): ItemStack = escrow.tacticalStack(index)

    fun softwareStack(index: Int): ItemStack = escrow.softwareStack(index)

    fun activeCapacity(): Int = escrow.activeCapacity()

    fun maxWeaponCapacity(): Int = escrow.maxWeaponCapacity()

    fun equippedWeaponCount(): Int = escrow.equippedWeaponCount()

    fun tacticalCapacity(): Int = escrow.tacticalCapacity()

    fun softwareCapacity(): Int = escrow.softwareCapacity()

    fun softwareInstalledCount(): Int = escrow.softwareSlots.size

    fun installedSoftwareDefinitions(): List<SuitPartDefinition> =
        escrow.softwareSlots.entries.sortedBy { it.key }.mapNotNull { (_, slot) ->
            slot.partDef ?: SuitPartItem.readPartDefinition(slot.stack)
        }

    fun beginSubGuiSwitch() = escrow.beginSubGuiSwitch()

    fun finishSubGuiSwitch() = escrow.finishSubGuiSwitch()

    fun insertPrimary(rawStack: ItemStack, heldKeyUuids: Set<UUID> = emptySet()): WorkbenchInsertResult =
        inventory.insertPrimary(rawStack, heldKeyUuids)

    fun insertPhysicalCoreData(coreData: PhysicalSuitCoreData): WorkbenchInsertResult =
        inventory.insertPhysicalCoreData(coreData)

    fun insertExistingCarrierData(carrier: SuitCarrierData, heldKeyUuids: Set<UUID> = emptySet()): WorkbenchInsertResult =
        inventory.insertExistingCarrierData(carrier, heldKeyUuids)

    fun insertPartDefinition(def: SuitPartDefinition, preferredActiveSlot: Int? = null): WorkbenchInsertResult =
        inventory.insertPartDefinition(def, preferredActiveSlot)

    fun removePrimary(): List<ItemStack> = inventory.removePrimary()

    fun insertArmorPiece(slot: EquipmentSlot, rawStack: ItemStack): WorkbenchInsertResult =
        inventory.insertArmorPiece(slot, rawStack)

    fun peekPlayerRemovableArmor(slot: EquipmentSlot): ItemStack? =
        inventory.peekPlayerRemovableArmor(slot)

    fun removeArmorPiece(slot: EquipmentSlot): ItemStack = inventory.removeArmorPiece(slot)

    fun insertFunctionalPart(rawStack: ItemStack, preferredActiveSlot: Int? = null): WorkbenchInsertResult =
        inventory.insertFunctionalPart(rawStack, preferredActiveSlot)

    fun peekPlayerRemovableFunctionalPart(slot: SuitPartSlot): ItemStack? =
        inventory.peekPlayerRemovableFunctionalPart(slot)

    fun removeFunctionalPart(slot: SuitPartSlot): ItemStack = inventory.removeFunctionalPart(slot)

    fun peekPlayerRemovableActiveSlot(index: Int): ItemStack? =
        inventory.peekPlayerRemovableActiveSlot(index)

    fun removeActiveSlot(index: Int): ItemStack = inventory.removeActiveSlot(index)

    fun swapActiveSlots(fromIdx: Int, toIdx: Int): Boolean = inventory.swapActiveSlots(fromIdx, toIdx)

    fun peekPlayerRemovableTactical(index: Int): ItemStack? =
        inventory.peekPlayerRemovableTactical(index)

    fun removeTactical(index: Int): ItemStack = inventory.removeTactical(index)

    fun peekPlayerRemovableSoftware(index: Int): ItemStack? =
        inventory.peekPlayerRemovableSoftware(index)

    fun removeSoftware(index: Int): ItemStack = inventory.removeSoftware(index)

    fun autoInsertFromPlayerItem(stack: ItemStack, heldKeyUuids: Set<UUID> = emptySet()): WorkbenchInsertResult =
        inventory.autoInsertFromPlayerItem(stack, heldKeyUuids)

    fun applyPresetFromInventory(preset: SuitArmoryPreset, playerInventory: Inventory): PresetAutoPlaceReport =
        inventory.applyPresetFromInventory(preset, playerInventory)

    fun applyBlueprintPayloadFromInventory(
        payload: SuitLoadoutBlueprintPayload,
        playerInventory: Inventory
    ): PresetAutoPlaceReport = inventory.applyBlueprintPayloadFromInventory(payload, playerInventory)

    fun exportCurrentBlueprintPayload(name: String): SuitLoadoutBlueprintPayload =
        inventory.exportCurrentBlueprintPayload(name)

    fun hasPartLoaded(partId: String): Boolean = inventory.hasPartLoaded(partId)

    fun buildCommitPlan(defaultTuningFeeCoins: Long, commitId: UUID = UUID.randomUUID()): Result<WorkbenchCommitPlan> =
        assembler.buildCommitPlan(defaultTuningFeeCoins, commitId)

    fun beginCommit(commitId: UUID): Boolean = escrow.beginCommit(commitId)

    fun onGuiRemoved(): List<ItemStack> = escrow.onGuiRemoved()

    fun onGuiRemovedDetailed(forceSettle: Boolean = false): EscrowDrainResult =
        escrow.onGuiRemovedDetailed(forceSettle)

    fun markCommitted() = escrow.confirmCommitted()

    fun snapshotPayloadJson(): String = escrow.snapshotPayloadJson()

    fun markAmbiguousHeld(): String = escrow.markAmbiguousHeld()

    fun rollbackCommitToEditing(): Boolean = escrow.rollbackCommitToEditing()

    fun rollbackCommitAndDrain(): List<ItemStack> = escrow.rollbackCommitAndDrain()

    fun rollbackCommitAndDrainDetailed(): EscrowDrainResult = escrow.rollbackCommitAndDrainDetailed()

    fun drainAllEscrowedItems(): List<ItemStack> = escrow.drainAllEscrowedItems()

    companion object {
        /**
         * Compatibility delegate to [WorkbenchDetachAccounting.compute].
         */
        fun computeDetachAccounting(
            originalParts: List<SuitPartDefinition>,
            retainedOriginalParts: List<SuitPartDefinition>,
            originalArmorSlots: Set<EquipmentSlot>,
            retainedOriginalArmorSlots: Set<EquipmentSlot>
        ): DetachAccountingResult = WorkbenchDetachAccounting.compute(
            originalParts = originalParts,
            retainedOriginalParts = retainedOriginalParts,
            originalArmorSlots = originalArmorSlots,
            retainedOriginalArmorSlots = retainedOriginalArmorSlots
        )
    }
}
