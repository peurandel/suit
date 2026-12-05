package prd.minecraft.suit.exosuit

import net.minecraft.core.HolderLookup
import net.minecraft.world.entity.EquipmentSlot
import net.minecraft.world.entity.player.Inventory
import net.minecraft.world.item.ItemStack
import java.util.UUID

/**
 * Slim per-player transactional Armory Workbench facade (`INV-PART-CONSERVATION`, `REQ-3A1-005`, `REQ-3A1-006`).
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

    fun activeFrameDefinition(): SuitPartDefinition? = escrow.activeFrameDefinition()

    fun primaryItemStack(): ItemStack = escrow.primaryItemStack()

    fun armorStack(slot: EquipmentSlot): ItemStack = escrow.armorStack(slot)

    fun partStack(slot: SuitPartSlot): ItemStack = escrow.partStack(slot)

    fun hotbarStack(index: Int): ItemStack = escrow.hotbarStack(index)

    fun hotbarPartDef(index: Int): SuitPartDefinition? = escrow.hotbarPartDef(index)

    fun softwareStack(index: Int): ItemStack = escrow.softwareStack(index)

    fun softwarePartDef(index: Int): SuitPartDefinition? = escrow.softwarePartDef(index)

    fun muzzleCapacity(): Int = escrow.muzzleCapacity()

    fun mountedMuzzleCount(): Int = escrow.mountedMuzzleCount()

    fun tacticalCapacity(): Int = escrow.tacticalCapacity()

    fun mountedTacticalCount(): Int = escrow.mountedTacticalCount()

    fun softwareCapacity(): Int = escrow.softwareCapacity()

    fun mountedSoftwareCount(): Int = escrow.softwareSlots.size

    fun insertPrimary(rawStack: ItemStack, heldKeyUuids: Set<UUID> = emptySet()): WorkbenchInsertResult =
        inventory.insertPrimary(rawStack, heldKeyUuids)

    fun insertPhysicalCoreData(coreData: PhysicalSuitCoreData): WorkbenchInsertResult =
        inventory.insertPhysicalCoreData(coreData)

    fun insertExistingCarrierData(carrier: SuitCarrierData, heldKeyUuids: Set<UUID> = emptySet()): WorkbenchInsertResult =
        inventory.insertExistingCarrierData(carrier, heldKeyUuids)

    fun insertPartDefinition(def: SuitPartDefinition, preferredHotbarIndex: Int? = null): WorkbenchInsertResult =
        inventory.insertPartDefinition(def, preferredHotbarIndex)

    fun removePrimary(): List<ItemStack> = inventory.removePrimary()

    fun insertArmorPiece(slot: EquipmentSlot, rawStack: ItemStack): WorkbenchInsertResult =
        inventory.insertArmorPiece(slot, rawStack)

    fun peekPlayerRemovableArmor(slot: EquipmentSlot): ItemStack? =
        inventory.peekPlayerRemovableArmor(slot)

    fun removeArmorPiece(slot: EquipmentSlot): ItemStack = inventory.removeArmorPiece(slot)

    fun insertFunctionalPart(rawStack: ItemStack, preferredHotbarIndex: Int? = null): WorkbenchInsertResult =
        inventory.insertFunctionalPart(rawStack, preferredHotbarIndex)

    fun peekPlayerRemovableFunctionalPart(slot: SuitPartSlot): ItemStack? =
        inventory.peekPlayerRemovableFunctionalPart(slot)

    fun removeFunctionalPart(slot: SuitPartSlot): ItemStack = inventory.removeFunctionalPart(slot)

    fun peekPlayerRemovableHotbar(index: Int): ItemStack? =
        inventory.peekPlayerRemovableHotbar(index)

    fun removeHotbar(index: Int): ItemStack = inventory.removeHotbar(index)

    fun moveOrSwapHotbarSlot(fromIndex: Int, toIndex: Int): Boolean =
        inventory.moveOrSwapHotbarSlot(fromIndex, toIndex)

    fun peekPlayerRemovableSoftware(index: Int): ItemStack? =
        inventory.peekPlayerRemovableSoftware(index)

    fun removeSoftware(index: Int): ItemStack = inventory.removeSoftware(index)

    fun autoInsertFromPlayerItem(stack: ItemStack, heldKeyUuids: Set<UUID> = emptySet()): WorkbenchInsertResult =
        inventory.autoInsertFromPlayerItem(stack, heldKeyUuids)

    fun snapshotRecipe(): Result<SuitLoadoutRecipe> = inventory.snapshotRecipe()

    fun applyRecipeFromInventory(recipe: SuitLoadoutRecipe, playerInventory: Inventory): PresetAutoPlaceReport =
        inventory.applyRecipeFromInventory(recipe, playerInventory)

    fun applyPresetFromInventory(preset: SuitArmoryPreset, playerInventory: Inventory): PresetAutoPlaceReport =
        inventory.applyPresetFromInventory(preset, playerInventory)

    fun hasPartLoaded(partId: String): Boolean = inventory.hasPartLoaded(partId)

    fun buildCommitPlan(defaultTuningFeeCoins: Long, commitId: UUID = UUID.randomUUID()): Result<WorkbenchCommitPlan> =
        assembler.buildCommitPlan(defaultTuningFeeCoins, commitId)

    fun beginCommit(commitId: UUID): Boolean = escrow.beginCommit(commitId)

    fun onGuiRemoved(): List<ItemStack> = escrow.onGuiRemoved()

    fun onGuiRemovedDetailed(): EscrowDrainResult = escrow.onGuiRemovedDetailed()

    fun markCommitted() = escrow.confirmCommitted()

    fun rollbackCommitToEditing(): Boolean = escrow.rollbackCommitToEditing()

    fun rollbackCommitAndDrain(): List<ItemStack> = escrow.rollbackCommitAndDrain()

    fun rollbackCommitAndDrainDetailed(): EscrowDrainResult = escrow.rollbackCommitAndDrainDetailed()

    fun drainAllEscrowedItems(): List<ItemStack> = escrow.drainAllEscrowedItems()

    companion object {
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
