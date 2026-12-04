package prd.minecraft.suit.exosuit

import net.minecraft.world.item.ItemStack
import java.util.UUID

/**
 * Compatibility facade for frozen `/suit` command callers (`SuitCommand.kt`).
 * Delegates directly to [ExosuitCarrierItem] (`suit:exosuit_carrier`) and [SuitCarrierCodec].
 */
object StandardSuitMk1Item {
    fun createBoundStack(suitUuid: UUID, modelId: String = SuitMk1Spec.DEFAULT.modelId): ItemStack {
        val blueprint = SuitBlueprintRegistry.resolveOrDefault(modelId)
        return ExosuitCarrierItem.createCarrierStack(
            suitUuid = suitUuid,
            blueprint = blueprint,
            cipher = SuitCipherSlot.UNENCRYPTED,
            nowMs = System.currentTimeMillis()
        )
    }

    fun readSuitUuid(stack: ItemStack): UUID? =
        if (!isSuitStack(stack)) null else SuitCarrierCodec.readSuitUuid(stack)

    fun isSuitStack(stack: ItemStack): Boolean =
        ExosuitCarrierItem.isActiveSuitStack(stack)
}
