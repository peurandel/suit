package prd.minecraft.suit.storage

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Pure unit verification for Item-Component storage codec & payload/nesting bounds (`INV-STR-003`).
 * Live Minecraft `ItemStack` Shulker/Bundle/Backpack nesting verification also runs in `SuitMixinRegressionGameTest`.
 */
class ItemComponentStorageCodecTest {

    @Test
    fun `INV-STR-003 encode and decode root tag round-trip succeeds for normal items`() {
        val entries = listOf(
            ItemComponentStorageCodec.StoredItemEntry(
                slotIndex = 0,
                resourceKey = "minecraft:iron_ingot",
                quantity = 32,
                payloadBytes = byteArrayOf(1, 2, 3, 4)
            ),
            ItemComponentStorageCodec.StoredItemEntry(
                slotIndex = 5,
                resourceKey = "suit:plasma_cell",
                quantity = 12,
                payloadBytes = byteArrayOf(9, 8, 7)
            )
        )

        val (result, rootTag) = ItemComponentStorageCodec.encodeRootTag(maxSlots = 18, entries = entries)
        assertTrue(result.allowed, result.reason)
        assertNotNull(rootTag)

        val (maxSlots, decoded) = ItemComponentStorageCodec.decodeRootTag(rootTag!!)
        assertEquals(18, maxSlots)
        assertEquals(2, decoded.size)
        assertEquals("minecraft:iron_ingot", decoded[0].resourceKey)
        assertEquals(32, decoded[0].quantity)
        assertEquals(5, decoded[1].slotIndex)
        assertTrue(decoded[1].payloadBytes.contentEquals(byteArrayOf(9, 8, 7)))
    }

    @Test
    fun `INV-STR-003 rejects out-of-range slots, zero quantity, and total payload over 64 KiB`() {
        val badSlot = ItemComponentStorageCodec.encodeRootTag(
            maxSlots = 9,
            entries = listOf(
                ItemComponentStorageCodec.StoredItemEntry(9, "minecraft:stone", 1, byteArrayOf(1))
            )
        )
        assertFalse(badSlot.first.allowed)
        assertNull(badSlot.second)

        val badQty = ItemComponentStorageCodec.encodeRootTag(
            maxSlots = 9,
            entries = listOf(
                ItemComponentStorageCodec.StoredItemEntry(0, "minecraft:stone", 0, byteArrayOf(1))
            )
        )
        assertFalse(badQty.first.allowed)

        val oversized = ByteArray(ItemComponentStorageCodec.MAX_PAYLOAD_BYTES + 1)
        val tooLarge = ItemComponentStorageCodec.encodeRootTag(
            maxSlots = 9,
            entries = listOf(
                ItemComponentStorageCodec.StoredItemEntry(0, "suit:huge", 1, oversized)
            )
        )
        assertFalse(tooLarge.first.allowed)

        // maxSlots outside 1..256 must return ValidationResult.reject instead of throwing
        val zeroSlots = ItemComponentStorageCodec.encodeRootTag(maxSlots = 0, entries = emptyList())
        assertFalse(zeroSlots.first.allowed)
        assertNull(zeroSlots.second)

        val overMaxSlots = ItemComponentStorageCodec.encodeRootTag(maxSlots = 257, entries = emptyList())
        assertFalse(overMaxSlots.first.allowed)
        assertNull(overMaxSlots.second)
    }

    @Test
    fun `INV-STR-003 DB cargo validator rejects payloads over 64 KiB and nesting depth greater than 1`() {
        val oversized = ByteArray(ItemComponentStorageCodec.MAX_PAYLOAD_BYTES + 1)
        assertFalse(ItemComponentStorageCodec.validateDbCargoPayload(oversized, nestingDepth = 0).allowed)
        assertFalse(ItemComponentStorageCodec.validateDbCargoPayload(ByteArray(32), nestingDepth = 2).allowed)
        assertTrue(
            ItemComponentStorageCodec.validateDbCargoPayload(
                ByteArray(ItemComponentStorageCodec.MAX_PAYLOAD_BYTES),
                nestingDepth = 1
            ).allowed
        )
    }
}
