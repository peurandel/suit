package prd.minecraft.suit.exosuit

import eu.pb4.polymer.core.api.item.SimplePolymerItem
import net.fabricmc.fabric.api.networking.v1.context.PacketContext
import net.minecraft.ChatFormatting
import net.minecraft.core.component.DataComponents
import net.minecraft.network.chat.Component
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.Items
import net.minecraft.world.item.component.CustomData
import java.util.UUID

/**
 * Server-side Polymer item representing Standard Suit Mk.1 (Phase 2 Vertical Slice).
 * Projects as a vanilla Netherite Chestplate to unmodified clients while embedding
 * its PostgreSQL-backed [suitUuid] inside [DataComponents.CUSTOM_DATA].
 */
class StandardSuitMk1Item(properties: Properties) : SimplePolymerItem(properties, Items.NETHERITE_CHESTPLATE) {

    override fun modifyClientTooltip(
        tooltip: MutableList<Component>,
        stack: ItemStack,
        context: PacketContext
    ) {
        val suitUuid = readSuitUuid(stack)
        val shortId = suitUuid?.toString()?.take(8) ?: "UNBOUND"
        tooltip.add(Component.literal("모델: 표준 슈트 Mk.1 (Impulse 추진체)").withStyle(ChatFormatting.AQUA))
        tooltip.add(Component.literal("식별자: $shortId").withStyle(ChatFormatting.GRAY))
        tooltip.add(Component.literal("웅크리기 + 점프 또는 /suit impulse 로 추진 도약").withStyle(ChatFormatting.YELLOW))
        tooltip.add(Component.literal("경고: 착용 사망 시 영구 파괴(Permadeath)").withStyle(ChatFormatting.RED))
    }

    companion object {
        const val TAG_SUIT_UUID: String = "suit_uuid"
        const val TAG_SUIT_MODEL: String = "suit_model"

        fun createBoundStack(suitUuid: UUID, modelId: String = SuitMk1Spec.DEFAULT.modelId): ItemStack {
            val stack = ItemStack(SuitItems.STANDARD_SUIT_MK1, 1)
            stack.set(
                DataComponents.CUSTOM_NAME,
                Component.literal("표준 슈트 Mk.1").withStyle(ChatFormatting.AQUA)
            )
            CustomData.update(DataComponents.CUSTOM_DATA, stack) { tag ->
                tag.putString(TAG_SUIT_UUID, suitUuid.toString())
                tag.putString(TAG_SUIT_MODEL, modelId)
            }
            return stack
        }

        fun readSuitUuid(stack: ItemStack): UUID? {
            if (stack.isEmpty || stack.item !is StandardSuitMk1Item) return null
            val customData = stack.get(DataComponents.CUSTOM_DATA) ?: return null
            val raw = customData.copyTag().getStringOr(TAG_SUIT_UUID, "")
            if (raw.isBlank()) return null
            return runCatching { UUID.fromString(raw) }.getOrNull()
        }

        fun isSuitStack(stack: ItemStack): Boolean =
            !stack.isEmpty && stack.item is StandardSuitMk1Item
    }
}
