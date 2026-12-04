package prd.minecraft.suit.core.inventory

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class InventoryDeliveryTest {
    private val iron = SlotItemSpec("minecraft:iron_ingot", maxStackSize = 64)
    private val namedIron = SlotItemSpec("minecraft:iron_ingot", componentKey = "custom_name=Alloy", maxStackSize = 64)
    private val enderPearl = SlotItemSpec("minecraft:ender_pearl", maxStackSize = 16)
    private val diamondSword = SlotItemSpec("minecraft:diamond_sword", maxStackSize = 1)
    private val stone = SlotItemSpec("minecraft:stone", maxStackSize = 64)

    private fun emptyMainInventory(): Array<SlotStack?> = arrayOfNulls(InventoryDelivery.MAIN_INVENTORY_SIZE)

    @Test
    fun `INV-INST-001 and INV-INST-002 reject instant buy when full request exceeds 36-slot capacity`() {
        val inv = emptyMainInventory()
        for (i in 0 until 35) {
            inv[i] = SlotStack(stone, 64)
        }
        inv[35] = SlotStack(iron, 40)

        assertEquals(24, InventoryDelivery.calculateCapacity(inv, iron))
        assertTrue(InventoryDelivery.canFitAll(inv, iron, 24))
        assertFalse(InventoryDelivery.canFitAll(inv, iron, 25))
    }

    @Test
    fun `INV-INST-003 calculates exact capacity for partial stacks, empty slots, max-1, max-16, and component mismatch`() {
        val inv = emptyMainInventory()
        for (i in 0 until 32) {
            inv[i] = SlotStack(stone, 64)
        }
        inv[32] = SlotStack(iron, 50)
        inv[33] = SlotStack(namedIron, 10)
        inv[34] = null
        inv[35] = SlotStack(enderPearl, 10)

        assertEquals(14 + 64, InventoryDelivery.calculateCapacity(inv, iron))
        assertEquals(54 + 64, InventoryDelivery.calculateCapacity(inv, namedIron))
        assertEquals(16 + 6, InventoryDelivery.calculateCapacity(inv, enderPearl))
        assertEquals(1, InventoryDelivery.calculateCapacity(inv, diamondSword))
    }

    @Test
    fun `INV-INST-004 capacity race inserts available portion and preserves exact remainder without dropping`() {
        val inv = emptyMainInventory()
        for (i in 0 until 34) {
            inv[i] = SlotStack(stone, 64)
        }
        inv[34] = SlotStack(iron, 54)
        inv[35] = null

        val result = InventoryDelivery.insertUpTo(inv, iron, 100)
        assertEquals(100, result.requested)
        assertEquals(74, result.inserted)
        assertEquals(26, result.remainder)
        assertEquals(64, inv[34]?.count)
        assertEquals(64, inv[35]?.count)
        assertEquals(128, InventoryDelivery.countMatching(inv, iron))
    }

    @Test
    fun `INV-INST-005 exact removal does not partially mutate inventory when count is insufficient`() {
        val inv = emptyMainInventory()
        inv[0] = SlotStack(iron, 30)
        inv[1] = SlotStack(namedIron, 30)

        assertEquals(30, InventoryDelivery.countMatching(inv, iron))
        assertFalse(InventoryDelivery.removeExact(inv, iron, 31))
        assertEquals(30, inv[0]?.count)
        assertEquals(30, inv[1]?.count)

        assertTrue(InventoryDelivery.removeExact(inv, iron, 20))
        assertEquals(10, inv[0]?.count)
        assertEquals(30, inv[1]?.count)
    }
}
