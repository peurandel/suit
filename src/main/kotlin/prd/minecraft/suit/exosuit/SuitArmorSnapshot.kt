package prd.minecraft.suit.exosuit

import com.google.gson.GsonBuilder
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import net.minecraft.core.HolderLookup
import net.minecraft.core.component.DataComponents
import net.minecraft.core.registries.BuiltInRegistries
import net.minecraft.nbt.CompoundTag
import net.minecraft.nbt.NbtOps
import net.minecraft.nbt.TagParser
import net.minecraft.world.entity.EquipmentSlot
import net.minecraft.world.item.ItemStack

enum class ArmorConstraintMode {
    ANY,
    MATERIAL_WHITELIST,
    ITEM_WHITELIST,
    NONE_ALLOWED
}

/**
 * Data-driven per-core armor rule loaded from `suit_part_definitions.spec_json.armor_constraint`.
 * Enforces which physical 4-piece armor items a core accepts in the Armory Workbench (`REQ-3A1-003`).
 */
data class ArmorConstraint(
    val mode: ArmorConstraintMode = ArmorConstraintMode.ANY,
    val allowedMaterials: Set<String> = emptySet(),
    val allowedItemIds: Set<String> = emptySet(),
    val requiredSlots: Set<EquipmentSlot> = emptySet(),
    val forbiddenSlots: Set<EquipmentSlot> = emptySet()
) {
    fun toJsonObject(): JsonObject = JsonObject().apply {
        addProperty("mode", mode.name)
        if (allowedMaterials.isNotEmpty()) {
            add("allowed_materials", JsonArray().apply { allowedMaterials.sorted().forEach { add(it) } })
        }
        if (allowedItemIds.isNotEmpty()) {
            add("allowed_item_ids", JsonArray().apply { allowedItemIds.sorted().forEach { add(it) } })
        }
        if (requiredSlots.isNotEmpty()) {
            add("required_slots", JsonArray().apply { requiredSlots.map { it.name }.sorted().forEach { add(it) } })
        }
        if (forbiddenSlots.isNotEmpty()) {
            add("forbidden_slots", JsonArray().apply { forbiddenSlots.map { it.name }.sorted().forEach { add(it) } })
        }
    }

    companion object {
        val ANY = ArmorConstraint(mode = ArmorConstraintMode.ANY)

        val ARMOR_SLOTS: List<EquipmentSlot> = listOf(
            EquipmentSlot.HEAD,
            EquipmentSlot.CHEST,
            EquipmentSlot.LEGS,
            EquipmentSlot.FEET
        )

        fun fromJsonObject(obj: JsonObject?): ArmorConstraint {
            if (obj == null) return ANY
            val mode = obj.get("mode")?.asString
                ?.let { runCatching { ArmorConstraintMode.valueOf(it.uppercase()) }.getOrNull() }
                ?: ArmorConstraintMode.ANY
            val materials = obj.getAsJsonArray("allowed_materials")
                ?.mapNotNull { it.takeIf { el -> !el.isJsonNull }?.asString?.lowercase()?.trim() }
                ?.filter { it.isNotBlank() }
                ?.toSet()
                ?: emptySet()
            val itemIds = obj.getAsJsonArray("allowed_item_ids")
                ?.mapNotNull { it.takeIf { el -> !el.isJsonNull }?.asString?.lowercase()?.trim() }
                ?.filter { it.isNotBlank() }
                ?.toSet()
                ?: emptySet()
            val required = obj.getAsJsonArray("required_slots")
                ?.mapNotNull { el ->
                    el.takeIf { !it.isJsonNull }?.asString?.uppercase()
                        ?.let { name -> runCatching { EquipmentSlot.valueOf(name) }.getOrNull() }
                }
                ?.filter { it in ARMOR_SLOTS }
                ?.toSet()
                ?: emptySet()
            val forbidden = obj.getAsJsonArray("forbidden_slots")
                ?.mapNotNull { el ->
                    el.takeIf { !it.isJsonNull }?.asString?.uppercase()
                        ?.let { name -> runCatching { EquipmentSlot.valueOf(name) }.getOrNull() }
                }
                ?.filter { it in ARMOR_SLOTS }
                ?.toSet()
                ?: emptySet()
            return ArmorConstraint(
                mode = mode,
                allowedMaterials = materials,
                allowedItemIds = itemIds,
                requiredSlots = required,
                forbiddenSlots = forbidden
            )
        }
    }
}

data class ArmorConstraintValidationResult(
    val valid: Boolean,
    val reason: String? = null
)

object ArmorConstraintValidator {
    const val MAX_ARMOR_SNBT_LENGTH: Int = 16_384

    fun validatePiece(
        constraint: ArmorConstraint,
        slot: EquipmentSlot,
        stack: ItemStack
    ): ArmorConstraintValidationResult {
        if (slot !in ArmorConstraint.ARMOR_SLOTS) {
            return ArmorConstraintValidationResult(false, "갑옷 슬롯이 아닙니다: $slot")
        }
        if (stack.isEmpty) {
            return validateItemId(constraint, slot, itemId = null)
        }
        if (SuitItems.isCarrierItemType(stack) || SuitItems.isPartItemType(stack) || SuitItems.isCoreItemType(stack)) {
            return ArmorConstraintValidationResult(false, "슈트 캐리어/부품/코어는 실물 갑옷 슬롯에 넣을 수 없습니다.")
        }
        val hasNestedContainerPayload =
            stack.get(DataComponents.CONTAINER) != null || stack.get(DataComponents.BUNDLE_CONTENTS) != null
        val equippableSlot = stack.get(DataComponents.EQUIPPABLE)?.slot()
        val itemId = BuiltInRegistries.ITEM.getKey(stack.item).toString().lowercase()
        return validateItemId(
            constraint = constraint,
            slot = slot,
            itemId = itemId,
            equippableSlot = equippableSlot,
            hasNestedContainerPayload = hasNestedContainerPayload
        )
    }

    /**
     * Pure deterministic armor-constraint validator operable without booted ItemStack components.
     */
    fun validateItemId(
        constraint: ArmorConstraint,
        slot: EquipmentSlot,
        itemId: String?,
        equippableSlot: EquipmentSlot? = null,
        hasNestedContainerPayload: Boolean = false,
        snbtLength: Int? = null
    ): ArmorConstraintValidationResult {
        if (slot !in ArmorConstraint.ARMOR_SLOTS) {
            return ArmorConstraintValidationResult(false, "갑옷 슬롯이 아닙니다: $slot")
        }
        if (hasNestedContainerPayload) {
            return ArmorConstraintValidationResult(false, "컨테이너/번들 속성이 포함된 아이템은 실물 갑옷 슬롯에 넣을 수 없습니다.")
        }
        if (snbtLength != null && snbtLength > MAX_ARMOR_SNBT_LENGTH) {
            return ArmorConstraintValidationResult(false, "갑옷 메타데이터 크기가 허용 한도(${MAX_ARMOR_SNBT_LENGTH}B)를 초과했습니다.")
        }
        if (itemId.isNullOrBlank()) {
            return if (slot in constraint.requiredSlots) {
                ArmorConstraintValidationResult(false, "${slotDisplayName(slot)} 슬롯은 이 코어에서 필수입니다.")
            } else {
                ArmorConstraintValidationResult(true)
            }
        }
        if (slot in constraint.forbiddenSlots) {
            return ArmorConstraintValidationResult(false, "이 코어는 ${slotDisplayName(slot)} 슬롯 착용을 금지합니다.")
        }
        val normalizedId = itemId.lowercase()
        val path = normalizedId.substringAfter(':', normalizedId)
        val slotValid = (equippableSlot != null && equippableSlot == slot) || isValidPathForArmorSlot(slot, path)
        if (!slotValid) {
            return ArmorConstraintValidationResult(false, "${slotDisplayName(slot)} 슬롯에 장착할 수 없는 아이템입니다.")
        }

        return when (constraint.mode) {
            ArmorConstraintMode.ANY -> ArmorConstraintValidationResult(true)
            ArmorConstraintMode.NONE_ALLOWED ->
                ArmorConstraintValidationResult(false, "이 코어는 실물 갑옷 장착을 허용하지 않습니다.")
            ArmorConstraintMode.ITEM_WHITELIST -> {
                if (normalizedId in constraint.allowedItemIds) {
                    ArmorConstraintValidationResult(true)
                } else {
                    ArmorConstraintValidationResult(
                        false,
                        "이 코어는 허용 목록(${constraint.allowedItemIds.joinToString(", ")})의 갑옷만 장착할 수 있습니다."
                    )
                }
            }
            ArmorConstraintMode.MATERIAL_WHITELIST -> {
                // Allow player heads / skulls in HEAD slot when material whitelist is active unless explicitly forbidden.
                if (slot == EquipmentSlot.HEAD && (path.endsWith("_head") || path.endsWith("_skull"))) {
                    return ArmorConstraintValidationResult(true)
                }
                val matched = constraint.allowedMaterials.any { mat ->
                    path.startsWith("${mat}_") || path.contains("_${mat}_")
                }
                if (matched) {
                    ArmorConstraintValidationResult(true)
                } else {
                    ArmorConstraintValidationResult(
                        false,
                        "이 코어는 [${constraint.allowedMaterials.joinToString(", ")}] 계열 갑옷만 허용합니다."
                    )
                }
            }
        }
    }

    fun isValidPathForArmorSlot(slot: EquipmentSlot, path: String): Boolean = when (slot) {
        EquipmentSlot.HEAD -> path.endsWith("_helmet") || path.endsWith("_head") || path.endsWith("_skull") || path == "carved_pumpkin" || path == "turtle_helmet"
        EquipmentSlot.CHEST -> path.endsWith("_chestplate") || path == "elytra"
        EquipmentSlot.LEGS -> path.endsWith("_leggings")
        EquipmentSlot.FEET -> path.endsWith("_boots")
        else -> false
    }

    fun validateAll(
        constraint: ArmorConstraint,
        pieces: Map<EquipmentSlot, ItemStack>
    ): ArmorConstraintValidationResult {
        for (slot in ArmorConstraint.ARMOR_SLOTS) {
            val stack = pieces[slot] ?: ItemStack.EMPTY
            val result = validatePiece(constraint, slot, stack)
            if (!result.valid) return result
        }
        return ArmorConstraintValidationResult(true)
    }

    fun isValidItemForArmorSlot(slot: EquipmentSlot, stack: ItemStack): Boolean {
        if (stack.isEmpty) return false
        val equippable = stack.get(DataComponents.EQUIPPABLE)
        if (equippable != null && equippable.slot() == slot) {
            return true
        }
        val path = BuiltInRegistries.ITEM.getKey(stack.item).path.lowercase()
        return when (slot) {
            EquipmentSlot.HEAD -> path.endsWith("_helmet") || path.endsWith("_head") || path.endsWith("_skull") || path == "carved_pumpkin" || path == "turtle_helmet"
            EquipmentSlot.CHEST -> path.endsWith("_chestplate") || path == "elytra"
            EquipmentSlot.LEGS -> path.endsWith("_leggings")
            EquipmentSlot.FEET -> path.endsWith("_boots")
            else -> false
        }
    }

    fun slotDisplayName(slot: EquipmentSlot): String = when (slot) {
        EquipmentSlot.HEAD -> "투구"
        EquipmentSlot.CHEST -> "흉갑"
        EquipmentSlot.LEGS -> "각반"
        EquipmentSlot.FEET -> "부츠"
        else -> slot.name
    }
}

/**
 * Lossless snapshot of the 4 physical armor pieces inserted into a suit at the Armory Workbench
 * (preserves dyes, trims, enchantments, custom names, player heads, damage).
 * Stored in both `CUSTOM_DATA["suit"].armor_snapshot` and PostgreSQL `suits.armor_snapshot_json`.
 */
data class SuitArmorSnapshot(
    val headSnbt: String? = null,
    val chestSnbt: String? = null,
    val legsSnbt: String? = null,
    val feetSnbt: String? = null
) {
    val isEmpty: Boolean
        get() = headSnbt == null && chestSnbt == null && legsSnbt == null && feetSnbt == null

    fun snbtFor(slot: EquipmentSlot): String? = when (slot) {
        EquipmentSlot.HEAD -> headSnbt
        EquipmentSlot.CHEST -> chestSnbt
        EquipmentSlot.LEGS -> legsSnbt
        EquipmentSlot.FEET -> feetSnbt
        else -> null
    }

    fun toArmorStacks(lookup: HolderLookup.Provider? = null): Map<EquipmentSlot, ItemStack> = buildMap {
        headSnbt?.let { decodeStack(it, lookup) }?.takeIf { !it.isEmpty }?.let { put(EquipmentSlot.HEAD, it) }
        chestSnbt?.let { decodeStack(it, lookup) }?.takeIf { !it.isEmpty }?.let { put(EquipmentSlot.CHEST, it) }
        legsSnbt?.let { decodeStack(it, lookup) }?.takeIf { !it.isEmpty }?.let { put(EquipmentSlot.LEGS, it) }
        feetSnbt?.let { decodeStack(it, lookup) }?.takeIf { !it.isEmpty }?.let { put(EquipmentSlot.FEET, it) }
    }

    fun toJson(): String {
        val obj = JsonObject().apply {
            headSnbt?.let { addProperty("head", it) }
            chestSnbt?.let { addProperty("chest", it) }
            legsSnbt?.let { addProperty("legs", it) }
            feetSnbt?.let { addProperty("feet", it) }
        }
        return GSON.toJson(obj)
    }

    fun toCompoundTag(): CompoundTag = CompoundTag().apply {
        headSnbt?.let { putString("head", it) }
        chestSnbt?.let { putString("chest", it) }
        legsSnbt?.let { putString("legs", it) }
        feetSnbt?.let { putString("feet", it) }
    }

    companion object {
        val EMPTY = SuitArmorSnapshot()
        private val GSON = GsonBuilder().disableHtmlEscaping().create()

        fun fromStacks(
            pieces: Map<EquipmentSlot, ItemStack>,
            lookup: HolderLookup.Provider? = null
        ): SuitArmorSnapshot = SuitArmorSnapshot(
            headSnbt = pieces[EquipmentSlot.HEAD]?.takeIf { !it.isEmpty }?.let { encodeStack(it, lookup) },
            chestSnbt = pieces[EquipmentSlot.CHEST]?.takeIf { !it.isEmpty }?.let { encodeStack(it, lookup) },
            legsSnbt = pieces[EquipmentSlot.LEGS]?.takeIf { !it.isEmpty }?.let { encodeStack(it, lookup) },
            feetSnbt = pieces[EquipmentSlot.FEET]?.takeIf { !it.isEmpty }?.let { encodeStack(it, lookup) }
        )

        fun fromJson(json: String?): SuitArmorSnapshot? {
            if (json.isNullOrBlank()) return null
            return runCatching {
                val obj = JsonParser.parseString(json).asJsonObject
                SuitArmorSnapshot(
                    headSnbt = obj.get("head")?.takeIf { !it.isJsonNull }?.asString?.takeIf { it.isNotBlank() },
                    chestSnbt = obj.get("chest")?.takeIf { !it.isJsonNull }?.asString?.takeIf { it.isNotBlank() },
                    legsSnbt = obj.get("legs")?.takeIf { !it.isJsonNull }?.asString?.takeIf { it.isNotBlank() },
                    feetSnbt = obj.get("feet")?.takeIf { !it.isJsonNull }?.asString?.takeIf { it.isNotBlank() }
                )
            }.getOrNull()
        }

        fun fromCompoundTag(tag: CompoundTag?): SuitArmorSnapshot? {
            if (tag == null) return null
            val head = tag.getString("head").orElse("").takeIf { it.isNotBlank() }
            val chest = tag.getString("chest").orElse("").takeIf { it.isNotBlank() }
            val legs = tag.getString("legs").orElse("").takeIf { it.isNotBlank() }
            val feet = tag.getString("feet").orElse("").takeIf { it.isNotBlank() }
            if (head == null && chest == null && legs == null && feet == null) return EMPTY
            return SuitArmorSnapshot(head, chest, legs, feet)
        }

        fun encodeStack(stack: ItemStack, lookup: HolderLookup.Provider? = null): String? {
            if (stack.isEmpty) return null
            val ops = lookup?.createSerializationContext(NbtOps.INSTANCE) ?: NbtOps.INSTANCE
            val encoded = ItemStack.CODEC.encodeStart(ops, stack).result().orElse(null)
            return encoded?.toString()
        }

        fun decodeStack(snbt: String, lookup: HolderLookup.Provider? = null): ItemStack {
            if (snbt.isBlank()) return ItemStack.EMPTY
            return runCatching {
                val tag = TagParser.parseCompoundFully(snbt)
                val ops = lookup?.createSerializationContext(NbtOps.INSTANCE) ?: NbtOps.INSTANCE
                ItemStack.CODEC.parse(ops, tag).result().orElse(ItemStack.EMPTY)
            }.getOrDefault(ItemStack.EMPTY)
        }
    }
}

