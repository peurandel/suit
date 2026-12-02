package prd.minecraft.suit.exosuit

import net.minecraft.core.HolderLookup
import net.minecraft.world.entity.EquipmentSlot
import net.minecraft.world.item.ItemStack
import java.util.UUID

data class WorkbenchCommitPlan(
    val mode: Mode,
    val commitId: UUID = UUID.randomUUID(),
    val coreUuid: UUID?,
    val existingSuitUuid: UUID?,
    val existingCarrier: SuitCarrierData?,
    val assembly: ComposedSuitAssembly,
    val tuningFeeCoins: Long,
    val returnedDetachedParts: List<ItemStack>,
    val recoveredPartDefinitions: List<SuitPartDefinition> = emptyList(),
    val destroyedOnRemovePartIds: List<String>,
    val returnedDetachedArmor: List<ItemStack>,
    val recoveredArmorSnbts: Map<EquipmentSlot, String> = emptyMap()
) {
    enum class Mode { NEW_ASSEMBLY, TUNE_EXISTING }
}

/**
 * Evaluates readiness of [WorkbenchEscrow] and produces an immutable [WorkbenchCommitPlan]
 * with a fresh idempotency [WorkbenchCommitPlan.commitId], delegating composition to
 * [SuitAssemblyComposer] and detach accounting to [WorkbenchDetachAccounting].
 */
class WorkbenchAssembler(
    private val escrow: WorkbenchEscrow,
    private val lookup: HolderLookup.Provider? = null
) {
    fun buildCommitPlan(
        defaultTuningFeeCoins: Long,
        commitId: UUID = UUID.randomUUID()
    ): Result<WorkbenchCommitPlan> {
        val coreDef = escrow.activeCoreDefinition()
            ?: return Result.failure(IllegalStateException("중앙 슬롯에 물리 코어 또는 기존 슈트를 투입하세요."))
        val armorDef = escrow.corePartSlots[SuitPartSlot.ARMOR]?.let { it.partDef ?: SuitPartItem.readPartDefinition(it.stack) }
            ?: return Result.failure(IllegalStateException("장갑 모듈(ARMOR) 부품이 필요합니다."))
        val propDef = escrow.corePartSlots[SuitPartSlot.PROPULSION]?.let { it.partDef ?: SuitPartItem.readPartDefinition(it.stack) }
            ?: return Result.failure(IllegalStateException("추진계(PROPULSION) 부품이 필요합니다."))
        val frameDef = escrow.corePartSlots[SuitPartSlot.FRAME]?.let { it.partDef ?: SuitPartItem.readPartDefinition(it.stack) }
            ?: return Result.failure(IllegalStateException("골격(FRAME) 부품이 필요합니다."))
        val muzzleDef = escrow.corePartSlots[SuitPartSlot.MUZZLE]?.let { it.partDef ?: SuitPartItem.readPartDefinition(it.stack) }
            ?: return Result.failure(IllegalStateException("주무장 포구(MUZZLE) 부품이 필요합니다."))

        val tacticalDefs = escrow.tacticalSlots.entries.sortedBy { it.key }
            .mapNotNull { it.value.partDef ?: SuitPartItem.readPartDefinition(it.value.stack) }
        val softwareDefs = escrow.softwareSlots.entries.sortedBy { it.key }
            .mapNotNull { it.value.partDef ?: SuitPartItem.readPartDefinition(it.value.stack) }
        val armorPieces = escrow.armorSlots.mapValues { it.value.stack }.filterValues { !it.isEmpty }

        if (armorPieces.isNotEmpty() || coreDef.armorConstraint.requiredSlots.isNotEmpty()) {
            val armorCheck = ArmorConstraintValidator.validateAll(coreDef.armorConstraint, armorPieces)
            if (!armorCheck.valid) {
                return Result.failure(IllegalStateException(armorCheck.reason ?: "갑옷 제약 위반"))
            }
        }

        val existing = escrow.existingCarrierData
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
            val coreData = requireNotNull(escrow.primaryCoreData)
            return Result.success(
                WorkbenchCommitPlan(
                    mode = WorkbenchCommitPlan.Mode.NEW_ASSEMBLY,
                    commitId = commitId,
                    coreUuid = coreData.coreUuid,
                    existingSuitUuid = null,
                    existingCarrier = null,
                    assembly = assembly,
                    tuningFeeCoins = 0L,
                    returnedDetachedParts = emptyList(),
                    recoveredPartDefinitions = emptyList(),
                    destroyedOnRemovePartIds = emptyList(),
                    returnedDetachedArmor = emptyList(),
                    recoveredArmorSnbts = emptyMap()
                )
            )
        }

        // Re-tuning existing suit: delegate to pure WorkbenchDetachAccounting
        val retainedOriginalPartDefs = buildList {
            escrow.corePartSlots.values.filter { it.fromExistingSuit }.mapNotNull { it.originalPartDef }.forEach { add(it) }
            escrow.tacticalSlots.values.filter { it.fromExistingSuit }.mapNotNull { it.originalPartDef }.forEach { add(it) }
            escrow.softwareSlots.values.filter { it.fromExistingSuit }.mapNotNull { it.originalPartDef }.forEach { add(it) }
        }
        val retainedArmorSlots = escrow.armorSlots.entries
            .filter { it.value.fromExistingSuit }
            .map { it.key }
            .toSet()

        val originalArmorSlotKeys = escrow.originalArmorBySlot.keys + escrow.originalArmorSnbts.keys
        val accounting = WorkbenchDetachAccounting.compute(
            originalParts = escrow.originalPartInstances,
            retainedOriginalParts = retainedOriginalPartDefs,
            originalArmorSlots = originalArmorSlotKeys,
            retainedOriginalArmorSlots = retainedArmorSlots
        )
        val returnedPartStacks = if (escrow.primaryStack.isEmpty) {
            emptyList()
        } else {
            accounting.recoveredParts.map { SuitPartItem.createPartStack(it, 1) }
        }
        val returnedArmorStacks = ArmorConstraint.ARMOR_SLOTS.mapNotNull { slot ->
            if (slot in accounting.recoveredArmorSlots) escrow.originalArmorBySlot[slot]?.copy() else null
        }
        val recoveredArmorSnbts = buildMap {
            for (slot in accounting.recoveredArmorSlots) {
                val snbt = escrow.originalArmorSnbts[slot]
                    ?: escrow.originalArmorBySlot[slot]?.let { SuitArmorSnapshot.encodeStack(it, lookup) }
                if (snbt != null) put(slot, snbt)
            }
        }

        val fee = coreDef.tuningFeeCoins ?: defaultTuningFeeCoins
        return Result.success(
            WorkbenchCommitPlan(
                mode = WorkbenchCommitPlan.Mode.TUNE_EXISTING,
                commitId = commitId,
                coreUuid = null,
                existingSuitUuid = existing.identity.suitUuid,
                existingCarrier = existing,
                assembly = assembly,
                tuningFeeCoins = fee,
                returnedDetachedParts = returnedPartStacks,
                recoveredPartDefinitions = accounting.recoveredParts,
                destroyedOnRemovePartIds = accounting.destroyedPartIds,
                returnedDetachedArmor = returnedArmorStacks,
                recoveredArmorSnbts = recoveredArmorSnbts
            )
        )
    }
}
