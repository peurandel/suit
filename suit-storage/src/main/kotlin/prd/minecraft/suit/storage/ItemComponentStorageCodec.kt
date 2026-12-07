package prd.minecraft.suit.storage

import net.minecraft.core.component.DataComponents
import net.minecraft.core.registries.BuiltInRegistries
import net.minecraft.nbt.CompoundTag
import net.minecraft.nbt.ListTag
import net.minecraft.world.item.BundleItem
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.component.ItemContainerContents
import prd.minecraft.suit.core.persistence.SuitDataCodec

/**
 * Item-Component internal storage codec and nesting/payload guard (`ADR-018`, `INV-STR-003`).
 *
 * Enforces strict depth-1 nesting:
 * - No item containing `CUSTOM_DATA["suit_storage"]`, non-empty vanilla `CONTAINER` / `BUNDLE_CONTENTS`,
 *   `CONTAINER_LOOT`, non-empty `BLOCK_ENTITY_DATA["Items"]`, Shulker Boxes, or Bundles may be inserted into
 *   an Item-Component storage container.
 * - Serialized payloads deposited into PostgreSQL Cargo must obey [MAX_PAYLOAD_BYTES] (64 KiB)
 *   and must not contain nested storage containers beyond depth 1.
 */
object ItemComponentStorageCodec {
    const val ROOT_KEY: String = "suit_storage"
    const val ENTRIES_KEY: String = "entries"
    const val MAX_SLOTS_KEY: String = "max_slots"
    const val MAX_NESTING_DEPTH: Int = 1
    const val MAX_PAYLOAD_BYTES: Int = 65_536
    const val MIN_SLOTS: Int = 1
    const val MAX_SLOTS: Int = 256

    data class StoredItemEntry(
        val slotIndex: Int,
        val resourceKey: String,
        val quantity: Int,
        val payloadBytes: ByteArray
    )

    data class ValidationResult(
        val allowed: Boolean,
        val reason: String = ""
    ) {
        companion object {
            val OK = ValidationResult(true)
            fun reject(reason: String) = ValidationResult(false, reason)
        }
    }

    const val ENTRY_OVERHEAD_BYTES: Long = 32L

    private fun entrySerializedBytes(resourceKey: String, payloadByteLength: Int): Long =
        payloadByteLength.toLong() + resourceKey.toByteArray(Charsets.UTF_8).size.toLong() + ENTRY_OVERHEAD_BYTES

    private fun validateMaxSlots(maxSlots: Int): ValidationResult =
        if (maxSlots in MIN_SLOTS..MAX_SLOTS) {
            ValidationResult.OK
        } else {
            ValidationResult.reject("유효하지 않은 최대 슬롯 수($maxSlots)입니다 (허용: $MIN_SLOTS..$MAX_SLOTS).")
        }

    /**
     * Returns `true` if [stack] itself carries non-empty internal storage (`CUSTOM_DATA["suit_storage"]`,
     * non-empty `CONTAINER` / `BUNDLE_CONTENTS`, `CONTAINER_LOOT`, or `BLOCK_ENTITY_DATA` with non-empty `Items`).
     * Empty prototype-default vanilla containers (`CHEST`, `BARREL`, `HOPPER`, `FURNACE`, `BUNDLE`, etc.) return `false`.
     */
    fun isNestedStorageItem(stack: ItemStack): Boolean {
        if (stack.isEmpty) return false
        if (SuitDataCodec.readSubCompound(stack, ROOT_KEY) != null) return true
        val container = stack.get(DataComponents.CONTAINER)
        if (container != null &&
            container != ItemContainerContents.EMPTY &&
            container.nonEmptyItems().iterator().hasNext()
        ) {
            return true
        }
        val bundle = stack.get(DataComponents.BUNDLE_CONTENTS)
        if (bundle != null && !bundle.isEmpty) return true
        if (stack.has(DataComponents.CONTAINER_LOOT)) return true
        val blockEntityData = stack.get(DataComponents.BLOCK_ENTITY_DATA)
        if (blockEntityData != null) {
            val tag = blockEntityData.copyTagWithoutId()
            val items = tag.getList("Items").orElse(null)
            if (items != null && !items.isEmpty()) return true
            val suitItems = tag.getList(NbtStorageCodec.BE_ITEMS_KEY).orElse(null)
            if (suitItems != null && !suitItems.isEmpty()) return true
        }
        return false
    }

    /**
     * Validates inserting [candidate] into a depth-1 Item-Component storage container (`INV-STR-003`).
     */
    fun validateInsertIntoItemStorage(
        containerStack: ItemStack,
        candidate: ItemStack,
        targetSlot: Int,
        maxSlots: Int,
        serializedCandidateBytes: Int = 0
    ): ValidationResult {
        if (containerStack.isEmpty) return ValidationResult.reject("대상 보관 아이템이 비어 있습니다.")
        if (candidate.isEmpty) return ValidationResult.reject("비어 있는 아이템은 수납할 수 없습니다.")
        val slotsCheck = validateMaxSlots(maxSlots)
        if (!slotsCheck.allowed) return slotsCheck
        if (targetSlot !in 0 until maxSlots) return ValidationResult.reject("유효하지 않은 슬롯 범위입니다.")
        if (!candidate.item.canFitInsideContainerItems() ||
            candidate.item is BundleItem ||
            isNestedStorageItem(candidate)
        ) {
            return ValidationResult.reject("보관함 내부에 다른 가방·슈트 창고·셜커 상자를 중첩 수납할 수 없습니다 (INV-STR-003).")
        }
        if (serializedCandidateBytes < 0 || serializedCandidateBytes > MAX_PAYLOAD_BYTES) {
            return ValidationResult.reject("아이템 페이로드 크기가 허용 상한(${MAX_PAYLOAD_BYTES}B)을 초과합니다 (INV-STR-003).")
        }
        val candidateResourceKey = BuiltInRegistries.ITEM.getKey(candidate.item).toString()
        val existingBytes = readEntries(containerStack)?.second
            ?.filter { it.slotIndex != targetSlot }
            ?.fold(0L) { acc, e -> acc + entrySerializedBytes(e.resourceKey, e.payloadBytes.size) }
            ?: 0L
        val candidateTotal = existingBytes + entrySerializedBytes(candidateResourceKey, serializedCandidateBytes)
        if (candidateTotal > MAX_PAYLOAD_BYTES.toLong()) {
            return ValidationResult.reject("내부 저장소 총 페이로드가 상한(${MAX_PAYLOAD_BYTES}B)을 초과합니다 (INV-STR-003).")
        }
        return ValidationResult.OK
    }

    /**
     * Validates a serialized entry payload before depositing into PostgreSQL Cargo (`INV-STR-003`).
     */
    fun validateDbCargoPayload(
        payloadBytes: ByteArray,
        nestingDepth: Int
    ): ValidationResult {
        if (payloadBytes.size > MAX_PAYLOAD_BYTES) {
            return ValidationResult.reject("Cargo 페이로드 크기가 허용 상한(${MAX_PAYLOAD_BYTES}B)을 초과합니다 (INV-STR-003).")
        }
        if (nestingDepth !in 0..MAX_NESTING_DEPTH) {
            return ValidationResult.reject("중첩 깊이(${nestingDepth})가 허용 범위(0..${MAX_NESTING_DEPTH})를 벗어났습니다 (INV-STR-003).")
        }
        return ValidationResult.OK
    }

    fun encodeRootTag(maxSlots: Int, entries: List<StoredItemEntry>): Pair<ValidationResult, CompoundTag?> {
        val slotsCheck = validateMaxSlots(maxSlots)
        if (!slotsCheck.allowed) return slotsCheck to null
        var totalBytes = 0L
        val seenSlots = HashSet<Int>(entries.size)
        val list = ListTag()
        for (entry in entries) {
            if (entry.slotIndex !in 0 until maxSlots) {
                return ValidationResult.reject("슬롯 인덱스(${entry.slotIndex})가 용량($maxSlots)을 초과합니다.") to null
            }
            if (!seenSlots.add(entry.slotIndex)) {
                return ValidationResult.reject("중복된 슬롯 인덱스(${entry.slotIndex})는 허용되지 않습니다.") to null
            }
            if (entry.quantity <= 0) {
                return ValidationResult.reject("수량은 1 이상이어야 합니다.") to null
            }
            if (entry.resourceKey.isBlank() || entry.resourceKey.length > 128) {
                return ValidationResult.reject("유효하지 않은 리소스 키입니다.") to null
            }
            totalBytes += entrySerializedBytes(entry.resourceKey, entry.payloadBytes.size)
            if (totalBytes > MAX_PAYLOAD_BYTES.toLong()) {
                return ValidationResult.reject("내부 저장소 총 페이로드가 상한(${MAX_PAYLOAD_BYTES}B)을 초과합니다 (INV-STR-003).") to null
            }
            val tag = CompoundTag()
            tag.putInt("slot", entry.slotIndex)
            tag.putString("key", entry.resourceKey)
            tag.putInt("qty", entry.quantity)
            tag.putByteArray("payload", entry.payloadBytes.copyOf())
            list.add(tag)
        }
        val root = CompoundTag()
        root.putInt(MAX_SLOTS_KEY, maxSlots)
        root.put(ENTRIES_KEY, list)
        return ValidationResult.OK to root
    }

    fun decodeRootTag(root: CompoundTag): Pair<Int, List<StoredItemEntry>> {
        val maxSlots = root.getInt(MAX_SLOTS_KEY).orElse(0)
        val list = root.getList(ENTRIES_KEY).orElse(ListTag())
        val entries = buildList {
            for (i in 0 until list.size) {
                val tag = list.getCompound(i).orElse(null) ?: continue
                add(
                    StoredItemEntry(
                        slotIndex = tag.getInt("slot").orElse(0),
                        resourceKey = tag.getString("key").orElse(""),
                        quantity = tag.getInt("qty").orElse(0),
                        payloadBytes = tag.getByteArray("payload").orElse(ByteArray(0))
                    )
                )
            }
        }
        return maxSlots to entries
    }

    fun writeEntries(stack: ItemStack, maxSlots: Int, entries: List<StoredItemEntry>): ValidationResult {
        val (result, root) = encodeRootTag(maxSlots, entries)
        if (!result.allowed || root == null) return result
        SuitDataCodec.writeSubCompound(stack, ROOT_KEY, root)
        return ValidationResult.OK
    }

    fun readEntries(stack: ItemStack): Pair<Int, List<StoredItemEntry>>? {
        val root = SuitDataCodec.readSubCompound(stack, ROOT_KEY) ?: return null
        return decodeRootTag(root)
    }
}
