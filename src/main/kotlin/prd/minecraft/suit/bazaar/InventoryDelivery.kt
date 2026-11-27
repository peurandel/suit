package prd.minecraft.suit.bazaar

import net.minecraft.world.entity.player.Inventory
import net.minecraft.world.item.ItemStack

/**
 * Pure value representation of an item stack used by [InventoryDelivery] for deterministic
 * unit testing without requiring a booted Minecraft server (INV-INST-001 ~ INV-INST-005).
 */
data class SlotItemSpec(
    val itemKey: String,
    val componentKey: String = "",
    val maxStackSize: Int = 64
) {
    init {
        require(itemKey.isNotBlank()) { "itemKey must not be blank" }
        require(maxStackSize > 0) { "maxStackSize must be positive" }
    }

    fun matches(other: SlotItemSpec): Boolean =
        itemKey == other.itemKey && componentKey == other.componentKey
}

data class SlotStack(
    val spec: SlotItemSpec,
    var count: Int
) {
    init {
        require(count > 0) { "count must be positive" }
        require(count <= spec.maxStackSize) { "count ($count) exceeds maxStackSize (${spec.maxStackSize})" }
    }
}

data class DeliveryInsertResult(
    val requested: Int,
    val inserted: Int,
    val remainder: Int
) {
    init {
        require(requested >= 0 && inserted >= 0 && remainder >= 0) { "Delivery quantities must be non-negative" }
        require(inserted + remainder == requested) {
            "Delivery conservation violated: inserted ($inserted) + remainder ($remainder) != requested ($requested)"
        }
    }
}

/**
 * Main-inventory (36 slots: 0..35) capacity calculation, safe insertion, and exact removal.
 *
 * Invariants:
 * - INV-INST-001: Instant buy checks full-request capacity on main 36 slots before any DB mutation.
 * - INV-INST-002: Never auto-downgrades instant buy to partial buy when capacity is insufficient.
 * - INV-INST-003: Counts matching partial stacks (same item + same components) and empty slots,
 *   respecting each item's maxStackSize (64, 16, 1, etc.).
 * - INV-INST-004: Inserts up to available space without dropping; caller preserves [DeliveryInsertResult.remainder]
 *   as an AVAILABLE settlement.
 * - INV-INST-005: Exact removal checks total available count before mutating any slot.
 * - INV-THR-002: All Minecraft [Inventory] overloads MUST be called on the Minecraft server thread.
 */
object InventoryDelivery {
    const val MAIN_INVENTORY_SIZE: Int = 36

    // --- Pure 36-slot model operations (unit-testable & mirrors Minecraft Inventory logic) ---

    fun calculateCapacity(slots: Array<SlotStack?>, template: SlotItemSpec): Int {
        require(slots.size == MAIN_INVENTORY_SIZE) {
            "Main inventory must have exactly $MAIN_INVENTORY_SIZE slots, got ${slots.size}"
        }
        var capacity = 0L
        for (i in 0 until MAIN_INVENTORY_SIZE) {
            val existing = slots[i]
            if (existing == null) {
                capacity += template.maxStackSize
            } else if (existing.spec.matches(template) && existing.count < template.maxStackSize) {
                capacity += (template.maxStackSize - existing.count)
            }
        }
        return capacity.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    }

    fun canFitAll(slots: Array<SlotStack?>, template: SlotItemSpec, requestedQuantity: Int): Boolean {
        if (requestedQuantity <= 0) return false
        return calculateCapacity(slots, template) >= requestedQuantity
    }

    fun insertUpTo(slots: Array<SlotStack?>, template: SlotItemSpec, requestedQuantity: Int): DeliveryInsertResult {
        require(slots.size == MAIN_INVENTORY_SIZE) {
            "Main inventory must have exactly $MAIN_INVENTORY_SIZE slots, got ${slots.size}"
        }
        require(requestedQuantity >= 0) { "requestedQuantity must be non-negative" }
        if (requestedQuantity == 0) {
            return DeliveryInsertResult(requested = 0, inserted = 0, remainder = 0)
        }

        var remaining = requestedQuantity

        // Pass 1: top up existing matching partial stacks.
        for (i in 0 until MAIN_INVENTORY_SIZE) {
            if (remaining <= 0) break
            val existing = slots[i] ?: continue
            if (existing.spec.matches(template) && existing.count < template.maxStackSize) {
                val space = template.maxStackSize - existing.count
                val toAdd = minOf(remaining, space)
                existing.count += toAdd
                remaining -= toAdd
            }
        }

        // Pass 2: fill empty main slots.
        for (i in 0 until MAIN_INVENTORY_SIZE) {
            if (remaining <= 0) break
            if (slots[i] == null) {
                val toAdd = minOf(remaining, template.maxStackSize)
                slots[i] = SlotStack(template, toAdd)
                remaining -= toAdd
            }
        }

        return DeliveryInsertResult(
            requested = requestedQuantity,
            inserted = requestedQuantity - remaining,
            remainder = remaining
        )
    }

    fun countMatching(slots: Array<SlotStack?>, template: SlotItemSpec): Int {
        require(slots.size == MAIN_INVENTORY_SIZE) {
            "Main inventory must have exactly $MAIN_INVENTORY_SIZE slots, got ${slots.size}"
        }
        var total = 0L
        for (i in 0 until MAIN_INVENTORY_SIZE) {
            val existing = slots[i] ?: continue
            if (existing.spec.matches(template)) {
                total += existing.count
            }
        }
        return total.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    }

    fun removeExact(slots: Array<SlotStack?>, template: SlotItemSpec, requestedQuantity: Int): Boolean {
        require(slots.size == MAIN_INVENTORY_SIZE) {
            "Main inventory must have exactly $MAIN_INVENTORY_SIZE slots, got ${slots.size}"
        }
        require(requestedQuantity > 0) { "requestedQuantity must be positive" }
        if (countMatching(slots, template) < requestedQuantity) {
            return false
        }

        var remaining = requestedQuantity
        for (i in 0 until MAIN_INVENTORY_SIZE) {
            if (remaining <= 0) break
            val existing = slots[i] ?: continue
            if (!existing.spec.matches(template)) continue
            val toRemove = minOf(remaining, existing.count)
            existing.count -= toRemove
            if (existing.count == 0) {
                slots[i] = null
            }
            remaining -= toRemove
        }
        check(remaining == 0) { "removeExact invariant violation: remaining=$remaining" }
        return true
    }

    // --- Minecraft ServerPlayer Inventory operations (MUST run on server thread: INV-THR-002) ---

    fun calculateCapacity(inventory: Inventory, template: ItemStack): Int {
        if (template.isEmpty) return 0
        val maxStack = template.maxStackSize
        if (maxStack <= 0) return 0

        var capacity = 0L
        for (slot in 0 until MAIN_INVENTORY_SIZE) {
            val existing = inventory.getItem(slot)
            if (existing.isEmpty) {
                capacity += maxStack
            } else if (ItemStack.isSameItemSameComponents(existing, template) && existing.count < maxStack) {
                capacity += (maxStack - existing.count)
            }
        }
        return capacity.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    }

    fun canFitAll(inventory: Inventory, template: ItemStack, requestedQuantity: Int): Boolean {
        if (requestedQuantity <= 0 || template.isEmpty) return false
        return calculateCapacity(inventory, template) >= requestedQuantity
    }

    fun insertUpTo(inventory: Inventory, template: ItemStack, requestedQuantity: Int): DeliveryInsertResult {
        require(requestedQuantity >= 0) { "requestedQuantity must be non-negative" }
        if (requestedQuantity == 0 || template.isEmpty) {
            return DeliveryInsertResult(requested = requestedQuantity, inserted = 0, remainder = requestedQuantity)
        }

        val maxStack = template.maxStackSize
        if (maxStack <= 0) {
            return DeliveryInsertResult(requested = requestedQuantity, inserted = 0, remainder = requestedQuantity)
        }

        var remaining = requestedQuantity

        // Pass 1: top up existing partial stacks with identical item & components (INV-INST-003).
        for (slot in 0 until MAIN_INVENTORY_SIZE) {
            if (remaining <= 0) break
            val existing = inventory.getItem(slot)
            if (!existing.isEmpty && ItemStack.isSameItemSameComponents(existing, template) && existing.count < maxStack) {
                val space = maxStack - existing.count
                val toAdd = minOf(remaining, space)
                existing.grow(toAdd)
                remaining -= toAdd
            }
        }

        // Pass 2: place into empty main inventory slots (0..35).
        for (slot in 0 until MAIN_INVENTORY_SIZE) {
            if (remaining <= 0) break
            if (inventory.getItem(slot).isEmpty) {
                val toAdd = minOf(remaining, maxStack)
                inventory.setItem(slot, template.copyWithCount(toAdd))
                remaining -= toAdd
            }
        }

        val inserted = requestedQuantity - remaining
        if (inserted > 0) {
            inventory.setChanged()
        }
        return DeliveryInsertResult(
            requested = requestedQuantity,
            inserted = inserted,
            remainder = remaining
        )
    }

    fun countMatching(inventory: Inventory, template: ItemStack): Int {
        if (template.isEmpty) return 0
        var total = 0L
        for (slot in 0 until MAIN_INVENTORY_SIZE) {
            val existing = inventory.getItem(slot)
            if (!existing.isEmpty && ItemStack.isSameItemSameComponents(existing, template)) {
                total += existing.count
            }
        }
        return total.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    }

    fun removeExact(inventory: Inventory, template: ItemStack, requestedQuantity: Int): Boolean {
        require(requestedQuantity > 0) { "requestedQuantity must be positive" }
        if (template.isEmpty || countMatching(inventory, template) < requestedQuantity) {
            return false
        }

        var remaining = requestedQuantity
        for (slot in 0 until MAIN_INVENTORY_SIZE) {
            if (remaining <= 0) break
            val existing = inventory.getItem(slot)
            if (existing.isEmpty || !ItemStack.isSameItemSameComponents(existing, template)) continue
            val toRemove = minOf(remaining, existing.count)
            existing.shrink(toRemove)
            if (existing.isEmpty) {
                inventory.setItem(slot, ItemStack.EMPTY)
            }
            remaining -= toRemove
        }
        check(remaining == 0) { "removeExact invariant violation: remaining=$remaining" }
        inventory.setChanged()
        return true
    }
}

