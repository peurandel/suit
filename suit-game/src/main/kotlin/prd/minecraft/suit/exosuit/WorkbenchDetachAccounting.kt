package prd.minecraft.suit.exosuit

import net.minecraft.world.entity.EquipmentSlot
import net.minecraft.world.item.ItemStack

/**
 * Pure deterministic detach accounting result (`INV-PART-CONSERVATION`).
 */
data class DetachAccountingResult(
    val recoveredParts: List<SuitPartDefinition>,
    val destroyedPartIds: List<String>,
    val recoveredArmorSlots: Set<EquipmentSlot>
)

data class DetachItemReturns(
    val accounting: DetachAccountingResult,
    val returnedPartStacks: List<ItemStack>,
    val returnedArmorStacks: List<ItemStack>
)

/**
 * Stateless pure domain function for computing exact `RECOVERABLE` vs `DESTROY_ON_REMOVE`
 * functional parts and detached 4-piece armor returns when re-tuning an existing suit.
 *
 * Completely decoupled from `ArmoryWorkbenchSession`, `Inventory`, and GUI state so detach
 * policy rules can be unit-tested directly without constructing a workbench session.
 */
object WorkbenchDetachAccounting {

    fun compute(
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
        return DetachAccountingResult(
            recoveredParts = recovered,
            destroyedPartIds = destroyed,
            recoveredArmorSlots = recoveredArmor
        )
    }

    fun computeItemReturns(
        originalParts: List<SuitPartDefinition>,
        retainedOriginalParts: List<SuitPartDefinition>,
        originalArmorBySlot: Map<EquipmentSlot, ItemStack>,
        retainedOriginalArmorSlots: Set<EquipmentSlot>
    ): DetachItemReturns {
        val accounting = compute(
            originalParts = originalParts,
            retainedOriginalParts = retainedOriginalParts,
            originalArmorSlots = originalArmorBySlot.keys,
            retainedOriginalArmorSlots = retainedOriginalArmorSlots
        )
        val returnedParts = accounting.recoveredParts.map { def ->
            SuitPartItem.createPartStack(def, 1)
        }
        val returnedArmor = ArmorConstraint.ARMOR_SLOTS.mapNotNull { slot ->
            if (slot in accounting.recoveredArmorSlots) originalArmorBySlot[slot]?.copy() else null
        }
        return DetachItemReturns(
            accounting = accounting,
            returnedPartStacks = returnedParts,
            returnedArmorStacks = returnedArmor
        )
    }
}
