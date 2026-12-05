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
import java.util.UUID

data class PhysicalSuitCoreData(
    val coreUuid: UUID,
    val bakedDefinition: SuitPartDefinition
)

/**
 * Tradable physical Exosuit Core item (`suit:suit_core`, `stacksTo(1)`).
 *
 * - Carries its unique PostgreSQL `core_uuid` plus the immutable mint-time `baked_part_spec` JSON
 *   (`INV-SPEC-IMMUTABLE`, `REQ-3A1-002`).
 * - Can be traded freely between players; single-use promotion is enforced in PostgreSQL via
 *   `suit_cores` `FOR UPDATE` + `suits.core_uuid` partial unique index (`INV-CORE-ONCE`).
 */
class SuitCoreItem(properties: Properties) : Item(properties), PolymerItem {

    override fun getPolymerItem(itemStack: ItemStack, context: PacketContext): Item {
        val core = readCoreData(itemStack) ?: return Items.HEART_OF_THE_SEA
        val id = runCatching { Identifier.parse(core.bakedDefinition.projectionItemId) }.getOrNull()
            ?: return Items.HEART_OF_THE_SEA
        val resolved = BuiltInRegistries.ITEM.getOptional(id).orElse(Items.HEART_OF_THE_SEA)
        return if (resolved == Items.AIR) Items.HEART_OF_THE_SEA else resolved
    }

    override fun modifyBasePolymerItemStack(
        out: ItemStack,
        stack: ItemStack,
        context: PacketContext,
        lookup: HolderLookup.Provider
    ) {
        val core = readCoreData(stack) ?: return
        out.set(
            DataComponents.CUSTOM_NAME,
            Component.literal(core.bakedDefinition.displayName).withStyle(ChatFormatting.GOLD)
        )
        core.bakedDefinition.tintRgb?.let { rgb ->
            out.set(DataComponents.DYED_COLOR, DyedItemColor(rgb))
        }
    }

    override fun modifyClientTooltip(
        tooltip: MutableList<Component>,
        stack: ItemStack,
        context: PacketContext
    ) {
        val core = readCoreData(stack)
        if (core == null) {
            tooltip.add(Component.literal("미식별 동력 코어").withStyle(ChatFormatting.GRAY))
            return
        }
        val def = core.bakedDefinition
        tooltip.add(
            Component.literal("코어 ID: ${def.partId} (rev.${def.revision}) | UUID: ${core.coreUuid.toString().take(8)}")
                .withStyle(ChatFormatting.GOLD)
        )
        tooltip.add(Component.literal(def.summary).withStyle(ChatFormatting.GRAY))
        tooltip.add(
            Component.literal("전개 모드: ${def.deploymentMode.displayName} | 봉인 정책: ${def.mutabilityPolicy.displayName}")
                .withStyle(ChatFormatting.AQUA)
        )
        tooltip.add(
            Component.literal("가변 슬롯: 전술 ${def.tacticalSlotCount}칸 / 소프트웨어 ${def.softwareSlotCount}칸")
                .withStyle(ChatFormatting.LIGHT_PURPLE)
        )
        if (def.armorConstraint.mode != ArmorConstraintMode.ANY) {
            val detail = when (def.armorConstraint.mode) {
                ArmorConstraintMode.MATERIAL_WHITELIST -> def.armorConstraint.allowedMaterials.joinToString(", ")
                ArmorConstraintMode.ITEM_WHITELIST -> def.armorConstraint.allowedItemIds.joinToString(", ")
                ArmorConstraintMode.NONE_ALLOWED -> "갑옷 장착 불가"
                ArmorConstraintMode.ANY -> "제한 없음"
            }
            tooltip.add(Component.literal("갑옷 제약: $detail").withStyle(ChatFormatting.YELLOW))
        }
        tooltip.add(Component.literal("무기고 설비 블록(Armory Station)에 투입해 조립 가능 (거래 가능)").withStyle(ChatFormatting.DARK_AQUA))
    }

    companion object {
        const val KEY_SUIT_CORE: String = "suit_core"
        const val KEY_CORE_UUID: String = "core_uuid"
        const val KEY_PART_ID: String = "part_id"
        const val KEY_REVISION: String = "revision"
        const val KEY_BAKED_SPEC: String = "baked_part_spec"

        fun createCoreStack(coreUuid: UUID, definition: SuitPartDefinition): ItemStack {
            require(definition.slot == SuitPartSlot.CORE) {
                "Expected CORE definition, got ${definition.slot} (${definition.partId})"
            }
            val stack = ItemStack(SuitItems.coreItemOrTestFallback(), 1)
            stack.set(
                DataComponents.CUSTOM_NAME,
                Component.literal(definition.displayName).withStyle(ChatFormatting.GOLD)
            )
            CustomData.update(DataComponents.CUSTOM_DATA, stack) { root ->
                val tag = CompoundTag().apply {
                    putString(KEY_CORE_UUID, coreUuid.toString())
                    putString(KEY_PART_ID, definition.partId)
                    putInt(KEY_REVISION, definition.revision)
                    putString(KEY_BAKED_SPEC, definition.toFullJson())
                }
                root.put(KEY_SUIT_CORE, tag)
            }
            return stack
        }

        fun createCoreStackFromRecord(record: SuitCoreRecord): ItemStack {
            val baked = SuitPartDefinition.fromFullJson(record.bakedCoreSpecJson)
                ?: SuitPartRegistry.findAnyPartIncludingRetired(record.corePartId)
                ?: error("Cannot resolve core definition for ${record.corePartId}")
            return createCoreStack(record.coreUuid, baked)
        }

        private class CachedCoreEntry(
            val ref: java.lang.ref.WeakReference<CustomData>,
            val data: PhysicalSuitCoreData?
        )

        private const val CACHE_MASK: Int = 127
        private val customDataCache = java.util.concurrent.atomic.AtomicReferenceArray<CachedCoreEntry?>(CACHE_MASK + 1)

        fun readCoreData(stack: ItemStack): PhysicalSuitCoreData? {
            if (stack.isEmpty || !SuitItems.isCoreItemType(stack)) return null
            val customData = stack.get(DataComponents.CUSTOM_DATA) ?: return null
            val slot = System.identityHashCode(customData) and CACHE_MASK
            val existing = customDataCache.get(slot)
            if (existing != null && existing.ref.get() === customData) {
                return existing.data
            }
            val parsed = parseCoreData(customData)
            customDataCache.set(slot, CachedCoreEntry(java.lang.ref.WeakReference(customData), parsed))
            return parsed
        }

        private fun parseCoreData(customData: CustomData): PhysicalSuitCoreData? {
            val tag = customData.copyTag().getCompound(KEY_SUIT_CORE).orElse(null) ?: return null
            val uuid = tag.getString(KEY_CORE_UUID).orElse("")
                .takeIf { it.isNotBlank() }
                ?.let { runCatching { UUID.fromString(it) }.getOrNull() }
                ?: return null
            val bakedJson = tag.getString(KEY_BAKED_SPEC).orElse("")
            val baked = bakedJson.takeIf { it.isNotBlank() }?.let { SuitPartDefinition.fromFullJson(it) }
                ?: tag.getString(KEY_PART_ID).orElse("").takeIf { it.isNotBlank() }
                    ?.let { SuitPartRegistry.findAnyPartIncludingRetired(it) }
                ?: return null
            if (baked.slot != SuitPartSlot.CORE) return null
            return PhysicalSuitCoreData(coreUuid = uuid, bakedDefinition = baked)
        }
    }
}

