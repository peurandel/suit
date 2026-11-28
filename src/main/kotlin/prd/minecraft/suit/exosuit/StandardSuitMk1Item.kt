package prd.minecraft.suit.exosuit

import net.minecraft.world.item.ItemStack
import java.util.UUID

/**
 * Compatibility Polymer item and factory for Standard Suit Mk.1 & frozen `/suit` commands.
 * Extends [ExosuitCarrierItem] so every minted stack carries full self-contained `CUSTOM_DATA["suit"]`
 * metadata (`baked_spec`, `runtime_state`, `cipher`, and visual projection fields).
 */
class StandardSuitMk1Item(properties: Properties) : ExosuitCarrierItem(properties) {

    companion object {
        const val TAG_SUIT_UUID: String = "suit_uuid"
        const val TAG_SUIT_MODEL: String = "suit_model"

        fun createBoundStack(suitUuid: UUID, modelId: String = SuitMk1Spec.DEFAULT.modelId): ItemStack {
            val blueprint = SuitBlueprintRegistry.resolveOrDefault(modelId)
            return createCarrierStack(
                suitUuid = suitUuid,
                blueprint = blueprint,
                cipher = SuitCipherSlot.UNENCRYPTED,
                nowMs = System.currentTimeMillis(),
                item = SuitItems.EXOSUIT_CARRIER
            )
        }

        fun readSuitUuid(stack: ItemStack): UUID? =
            if (!isSuitStack(stack)) null else SuitCarrierCodec.readSuitUuid(stack)

        fun isSuitStack(stack: ItemStack): Boolean =
            !stack.isEmpty && (stack.item is ExosuitCarrierItem || SuitCarrierCodec.readSuitUuid(stack) != null)
    }
}
