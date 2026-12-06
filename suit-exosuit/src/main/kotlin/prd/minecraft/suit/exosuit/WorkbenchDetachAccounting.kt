package prd.minecraft.suit.exosuit

import net.minecraft.world.entity.EquipmentSlot

/**
 * Pure deterministic detach accounting result (`INV-PART-CONSERVATION`).
 */
data class DetachAccountingResult(
    val recoveredParts: List<SuitPartDefinition>,
    val destroyedPartIds: List<String>,
    val recoveredArmorSlots: Set<EquipmentSlot>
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
}
