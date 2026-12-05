package prd.minecraft.suit.exosuit

import eu.pb4.polymer.core.api.item.PolymerItem
import net.fabricmc.fabric.api.networking.v1.context.PacketContext
import net.minecraft.ChatFormatting
import net.minecraft.core.HolderLookup
import net.minecraft.core.component.DataComponents
import net.minecraft.core.registries.BuiltInRegistries
import net.minecraft.nbt.CompoundTag
import net.minecraft.network.chat.Component
import net.minecraft.resources.Identifier
import net.minecraft.world.item.Item
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.Items
import net.minecraft.world.item.component.CustomData
import net.minecraft.world.item.component.DyedItemColor

/**
 * Universal Polymer server-side item for physical Exosuit functional parts
 * (`ARMOR`, `PROPULSION`, `FRAME`, `MUZZLE`, `TACTICAL`, `SOFTWARE`).
 *
 * Bakes the full mint-time [SuitPartDefinition] snapshot into `CUSTOM_DATA["suit_part"].baked_part_spec`
 * so later updates or retirement in `suit_part_definitions` never mutate minted vintage parts
 * (`INV-SPEC-IMMUTABLE`, `REQ-3A1-002`).
 */
class SuitPartItem(properties: Properties) : Item(properties), PolymerItem {

    override fun getPolymerItem(itemStack: ItemStack, context: PacketContext): Item {
        val part = readPartDefinition(itemStack) ?: return Items.IRON_INGOT
        val id = runCatching { Identifier.parse(part.projectionItemId) }.getOrNull()
            ?: return Items.IRON_INGOT
        val resolved = BuiltInRegistries.ITEM.getOptional(id).orElse(Items.IRON_INGOT)
        return if (resolved == Items.AIR) Items.IRON_INGOT else resolved
    }

    override fun modifyBasePolymerItemStack(
        out: ItemStack,
        stack: ItemStack,
        context: PacketContext,
        lookup: HolderLookup.Provider
    ) {
        val part = readPartDefinition(stack) ?: return
        out.set(
            DataComponents.CUSTOM_NAME,
            Component.literal(part.displayName).withStyle(slotColor(part.slot))
        )
        part.tintRgb?.let { rgb ->
            out.set(DataComponents.DYED_COLOR, DyedItemColor(rgb))
        }
    }

    override fun modifyClientTooltip(
        tooltip: MutableList<Component>,
        stack: ItemStack,
        context: PacketContext
    ) {
        val part = readPartDefinition(stack)
        if (part == null) {
            tooltip.add(Component.literal("미식별 슈트 부품").withStyle(ChatFormatting.GRAY))
            return
        }
        tooltip.add(
            Component.literal("슬롯: ${part.slot.displayName} [${part.partId} rev.${part.revision}]")
                .withStyle(slotColor(part.slot))
        )
        tooltip.add(Component.literal(part.summary).withStyle(ChatFormatting.GRAY))
        if (part.scaleModifier != 1.0) {
            tooltip.add(
                Component.literal("체적 배율(Scale): x${String.format("%.2f", part.scaleModifier)}")
                    .withStyle(ChatFormatting.YELLOW)
            )
        }
        if (part.ballisticMitigation > 0.0 || part.explosionMitigation > 0.0) {
            tooltip.add(
                Component.literal(
                    "방호: 실탄 -${(part.ballisticMitigation * 100).toInt()}% / 폭발 -${(part.explosionMitigation * 100).toInt()}%"
                ).withStyle(ChatFormatting.AQUA)
            )
        }
        if (part.weaponRange > 0.0 || part.weaponDamage > 0.0f) {
            tooltip.add(
                Component.literal(
                    "무장: 피해 ${String.format("%.1f", part.weaponDamage)} | 사거리 ${part.weaponRange.toInt()}m | 발열 +${part.weaponHeatGain.toInt()} | 연료 ${part.weaponFuelCost}"
                ).withStyle(ChatFormatting.RED)
            )
        }
        tooltip.add(
            Component.literal("탈착 정책: ${part.detachPolicy.displayName}")
                .withStyle(if (part.detachPolicy == PartDetachPolicy.RECOVERABLE) ChatFormatting.GREEN else ChatFormatting.RED)
        )
        tooltip.add(Component.literal("무기고 설비 블록(Armory Station)에서 조립/튜닝 가능").withStyle(ChatFormatting.DARK_AQUA))
    }

    companion object {
        const val KEY_SUIT_PART: String = "suit_part"
        const val KEY_PART_ID: String = "part_id"
        const val KEY_REVISION: String = "revision"
        const val KEY_SLOT_TYPE: String = "slot_type"
        const val KEY_BAKED_SPEC: String = "baked_part_spec"

        fun createPartStack(partId: String, count: Int = 1): ItemStack {
            val def = requireNotNull(SuitPartRegistry.findPart(partId)) { "Unknown active suit partId: $partId" }
            return createPartStack(def, count)
        }

        /**
         * Creates a physical part stack baking the exact [definition] snapshot into NBT (`INV-SPEC-IMMUTABLE`).
         * Used both when minting new parts and when detaching/dropping vintage parts from an existing suit.
         */
        fun writePartToRootTag(rootTag: CompoundTag, definition: SuitPartDefinition) {
            require(definition.slot != SuitPartSlot.CORE) {
                "Physical cores must be created via SuitCoreItem"
            }
            val partTag = CompoundTag().apply {
                putString(KEY_PART_ID, definition.partId)
                putInt(KEY_REVISION, definition.revision)
                putString(KEY_SLOT_TYPE, definition.slot.name)
                putString(KEY_BAKED_SPEC, definition.toFullJson())
            }
            rootTag.put(KEY_SUIT_PART, partTag)
        }

        fun readPartDefinitionFromRootTag(rootTag: CompoundTag): SuitPartDefinition? {
            val partTag = rootTag.getCompound(KEY_SUIT_PART).orElse(null) ?: return null
            val bakedJson = partTag.getString(KEY_BAKED_SPEC).orElse("")
            if (bakedJson.isNotBlank()) {
                SuitPartDefinition.fromFullJson(bakedJson)?.let { return it }
            }
            val partId = partTag.getString(KEY_PART_ID).orElse("").takeIf { it.isNotBlank() } ?: return null
            return SuitPartRegistry.findAnyPartIncludingRetired(partId)
        }

        fun createPartStack(definition: SuitPartDefinition, count: Int = 1): ItemStack {
            require(count > 0) { "count must be positive" }
            require(definition.slot != SuitPartSlot.CORE) {
                "Physical cores must be created via SuitCoreItem.createCoreStack"
            }
            val stack = ItemStack(SuitItems.partItemOrTestFallback(), count)
            stack.set(
                DataComponents.CUSTOM_NAME,
                Component.literal(definition.displayName).withStyle(slotColor(definition.slot))
            )
            CustomData.update(DataComponents.CUSTOM_DATA, stack) { root ->
                writePartToRootTag(root, definition)
            }
            return stack
        }

        private class CachedPartEntry(
            val ref: java.lang.ref.WeakReference<CustomData>,
            val partId: String?,
            val definition: SuitPartDefinition?
        )

        private const val CACHE_MASK: Int = 127
        private val customDataCache = java.util.concurrent.atomic.AtomicReferenceArray<CachedPartEntry?>(CACHE_MASK + 1)

        private fun readCached(customData: CustomData): CachedPartEntry {
            val slot = System.identityHashCode(customData) and CACHE_MASK
            val existing = customDataCache.get(slot)
            if (existing != null && existing.ref.get() === customData) {
                return existing
            }
            val partTag = customData.copyTag().getCompound(KEY_SUIT_PART).orElse(null)
            val partId = partTag?.getString(KEY_PART_ID)?.orElse("")?.takeIf { it.isNotBlank() }
            val bakedJson = partTag?.getString(KEY_BAKED_SPEC)?.orElse("").orEmpty()
            val definition = when {
                bakedJson.isNotBlank() -> SuitPartDefinition.fromFullJson(bakedJson)
                    ?: partId?.let { SuitPartRegistry.findAnyPartIncludingRetired(it) }
                partId != null -> SuitPartRegistry.findAnyPartIncludingRetired(partId)
                else -> null
            }
            val fresh = CachedPartEntry(java.lang.ref.WeakReference(customData), partId, definition)
            customDataCache.set(slot, fresh)
            return fresh
        }

        fun readPartId(stack: ItemStack): String? {
            if (stack.isEmpty || !SuitItems.isPartItemType(stack)) return null
            val customData = stack.get(DataComponents.CUSTOM_DATA) ?: return null
            return readCached(customData).partId
        }

        /**
         * Reads the immutable vintage [SuitPartDefinition] baked into this stack's NBT first (`INV-SPEC-IMMUTABLE`),
         * falling back to [SuitPartRegistry] only for legacy stacks without `baked_part_spec`.
         * Cached per immutable `CustomData` identity (`AUD-69`) so Polymer packet hooks parse JSON at most once.
         */
        fun readPartDefinition(stack: ItemStack): SuitPartDefinition? {
            if (stack.isEmpty || !SuitItems.isPartItemType(stack)) return null
            val customData = stack.get(DataComponents.CUSTOM_DATA) ?: return null
            return readCached(customData).definition
        }

        private fun slotColor(slot: SuitPartSlot): ChatFormatting = when (slot) {
            SuitPartSlot.CORE -> ChatFormatting.GOLD
            SuitPartSlot.ARMOR -> ChatFormatting.AQUA
            SuitPartSlot.PROPULSION -> ChatFormatting.YELLOW
            SuitPartSlot.FRAME -> ChatFormatting.GREEN
            SuitPartSlot.MUZZLE -> ChatFormatting.RED
            SuitPartSlot.TACTICAL -> ChatFormatting.LIGHT_PURPLE
            SuitPartSlot.SOFTWARE -> ChatFormatting.BLUE
        }
    }
}
