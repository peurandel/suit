package prd.minecraft.suit.storage

import net.minecraft.SharedConstants
import net.minecraft.core.Holder
import net.minecraft.core.component.DataComponentMap
import net.minecraft.core.component.DataComponents
import net.minecraft.core.registries.BuiltInRegistries
import net.minecraft.core.registries.Registries
import net.minecraft.nbt.CompoundTag
import net.minecraft.nbt.ListTag
import net.minecraft.resources.Identifier
import net.minecraft.resources.ResourceKey
import net.minecraft.server.Bootstrap
import net.minecraft.world.item.Item
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.ItemStackTemplate
import net.minecraft.world.item.Items
import net.minecraft.world.item.component.BundleContents
import net.minecraft.world.item.component.CustomData
import net.minecraft.world.item.component.ItemContainerContents
import net.minecraft.world.item.component.SeededContainerLoot
import net.minecraft.world.item.component.TypedEntityData
import net.minecraft.world.level.block.entity.BlockEntityTypes
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.util.UUID

/**
 * Pure unit tests for [SingleBlockEditorLock] contention/recovery, [NbtStorageCodec] sealed drop items &
 * identity-cached slot count reads, and [ItemComponentStorageCodec.isNestedStorageItem] depth-1 nesting rules (`ADR-023`, `INV-STR-003`).
 * Live Minecraft block placement, `INV-STR-003` nesting/64KiB checks, and shulker drop/place roundtrip
 * run in `SuitMixinRegressionGameTest.nbtStorageShulkerDropPlaceAndLockTest`.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class NbtStorageBlockUnitTest {

    @BeforeAll
    fun bootstrapMinecraftComponents() {
        SharedConstants.tryDetectVersion()
        Bootstrap.bootStrap()
        val containerPrototype = DataComponentMap.builder()
            .addAll(DataComponents.COMMON_ITEM_COMPONENTS)
            .set(DataComponents.CONTAINER, ItemContainerContents.EMPTY)
            .build()
        val bundlePrototype = DataComponentMap.builder()
            .addAll(DataComponents.COMMON_ITEM_COMPONENTS)
            .set(DataComponents.BUNDLE_CONTENTS, BundleContents.EMPTY)
            .build()
        for (item in listOf(Items.CHEST, Items.HOPPER, Items.BARREL, Items.FURNACE, Items.SHULKER_BOX)) {
            val holder = BuiltInRegistries.ITEM.wrapAsHolder(item) as? Holder.Reference<Item>
            holder?.bindComponents(containerPrototype)
        }
        for (item in listOf(Items.BUNDLE, Items.DYED_BUNDLE.red())) {
            val holder = BuiltInRegistries.ITEM.wrapAsHolder(item) as? Holder.Reference<Item>
            holder?.bindComponents(bundlePrototype)
        }
        for (item in listOf(Items.DIAMOND, Items.IRON_INGOT)) {
            val holder = BuiltInRegistries.ITEM.wrapAsHolder(item) as? Holder.Reference<Item>
            if (holder != null && !holder.areComponentsBound()) {
                holder.bindComponents(DataComponents.COMMON_ITEM_COMPONENTS)
            }
        }
    }

    @Test
    fun `SingleBlockEditorLock blocks second active player, allows same-player re-entry, and recovers stale locks`() {
        val lock = SingleBlockEditorLock()
        val p1 = UUID.randomUUID()
        val p2 = UUID.randomUUID()

        assertTrue(lock.tryAcquire(p1) { true })
        assertEquals(p1, lock.holderUuid)

        // Same player re-entry allowed
        assertTrue(lock.tryAcquire(p1) { true })

        // Second player rejected while p1 is active
        assertFalse(lock.tryAcquire(p2) { it == p1 })
        assertEquals(p1, lock.holderUuid)

        // Wrong player cannot release p1's lock
        lock.release(p2)
        assertEquals(p1, lock.holderUuid)

        // Stale holder (disconnected/closed) automatically evicted for p2
        assertTrue(lock.tryAcquire(p2) { false })
        assertEquals(p2, lock.holderUuid)

        lock.release(p2)
        assertNull(lock.holderUuid)

        // 29-C1: Token-bound release prevents stale GUI callback from releasing a newer session's lock
        val t1 = lock.tryAcquireToken(p1) { true }!!
        val t2 = lock.tryAcquireToken(p1) { true }!!
        assertTrue(lock.isHeldBy(p1, t2))
        assertFalse(lock.isHeldBy(p1, t1))
        lock.release(p1, t1) // stale callback from prior GUI must be ignored
        assertEquals(p1, lock.holderUuid)
        assertTrue(lock.isHeldBy(p1, t2))
        lock.release(p1, t2)
        assertNull(lock.holderUuid)
    }

    @Test
    fun `isNestedStorageItem allows empty vanilla containers and bundles while blocking non-empty payloads and suit_storage`() {
        assertFalse(ItemComponentStorageCodec.isNestedStorageItem(ItemStack.EMPTY))

        val emptyChest = ItemStack(Items.CHEST)
        val emptyHopper = ItemStack(Items.HOPPER)
        val emptyBarrel = ItemStack(Items.BARREL)
        val emptyFurnace = ItemStack(Items.FURNACE)
        val emptyBundle = ItemStack(Items.BUNDLE)
        val emptyRedBundle = ItemStack(Items.DYED_BUNDLE.red())

        for (emptyContainer in listOf(emptyChest, emptyHopper, emptyBarrel, emptyFurnace, emptyBundle, emptyRedBundle)) {
            assertFalse(
                ItemComponentStorageCodec.isNestedStorageItem(emptyContainer),
                "Fresh empty ${emptyContainer.item} must not be flagged as nested storage"
            )
            assertFalse(
                NbtStorageCodec.isDisallowedCandidate(emptyContainer),
                "Fresh empty ${emptyContainer.item} must remain deposit-eligible in NbtStorageBlock"
            )
        }

        // Empty BLOCK_ENTITY_DATA without container items must also return false
        val emptyBeDataChest = ItemStack(Items.CHEST).apply {
            set(
                DataComponents.BLOCK_ENTITY_DATA,
                TypedEntityData.of(BlockEntityTypes.CHEST, CompoundTag().apply { put("Items", ListTag()) })
            )
        }
        assertFalse(ItemComponentStorageCodec.isNestedStorageItem(emptyBeDataChest))

        // Non-empty vanilla CONTAINER
        val filledChest = ItemStack(Items.CHEST).apply {
            set(DataComponents.CONTAINER, ItemContainerContents.fromItems(listOf(ItemStack(Items.DIAMOND, 2))))
        }
        assertTrue(ItemComponentStorageCodec.isNestedStorageItem(filledChest))
        assertTrue(NbtStorageCodec.isDisallowedCandidate(filledChest))

        // Non-empty vanilla BUNDLE_CONTENTS (both plain and dyed)
        val filledBundle = ItemStack(Items.BUNDLE).apply {
            set(DataComponents.BUNDLE_CONTENTS, BundleContents(listOf(ItemStackTemplate.fromNonEmptyStack(ItemStack(Items.DIAMOND, 1)))))
        }
        val filledRedBundle = ItemStack(Items.DYED_BUNDLE.red()).apply {
            set(DataComponents.BUNDLE_CONTENTS, BundleContents(listOf(ItemStackTemplate.fromNonEmptyStack(ItemStack(Items.IRON_INGOT, 1)))))
        }
        assertTrue(ItemComponentStorageCodec.isNestedStorageItem(filledBundle))
        assertTrue(ItemComponentStorageCodec.isNestedStorageItem(filledRedBundle))
        assertTrue(NbtStorageCodec.isDisallowedCandidate(filledBundle))

        // Suit item-component storage (`suit_storage`)
        val suitBag = ItemStack(Items.CHEST)
        assertTrue(ItemComponentStorageCodec.writeEntries(suitBag, maxSlots = 9, entries = emptyList()).allowed)
        assertTrue(ItemComponentStorageCodec.isNestedStorageItem(suitBag))
        assertTrue(NbtStorageCodec.isDisallowedCandidate(suitBag))

        // CONTAINER_LOOT & BLOCK_ENTITY_DATA with non-empty Items
        val lootChest = ItemStack(Items.CHEST).apply {
            set(
                DataComponents.CONTAINER_LOOT,
                SeededContainerLoot(ResourceKey.create(Registries.LOOT_TABLE, Identifier.parse("minecraft:chests/simple_dungeon")), 0L)
            )
        }
        assertTrue(ItemComponentStorageCodec.isNestedStorageItem(lootChest))

        val beItemsChest = ItemStack(Items.CHEST).apply {
            val items = ListTag().apply {
                add(CompoundTag().apply { putString("id", "minecraft:diamond") })
            }
            set(
                DataComponents.BLOCK_ENTITY_DATA,
                TypedEntityData.of(BlockEntityTypes.CHEST, CompoundTag().apply { put("Items", items) })
            )
        }
        assertTrue(ItemComponentStorageCodec.isNestedStorageItem(beItemsChest))

        // Shulker Box (even empty) and BundleItem stay rejected by validateInsertIntoItemStorage & Shulker by isDisallowedCandidate
        val emptyShulker = ItemStack(Items.SHULKER_BOX)
        assertTrue(NbtStorageCodec.isDisallowedCandidate(emptyShulker))
        assertTrue(ItemComponentStorageCodec.validateInsertIntoItemStorage(suitBag, ItemStack(Items.DIAMOND, 4), 0, 9).allowed)
        assertFalse(ItemComponentStorageCodec.validateInsertIntoItemStorage(suitBag, emptyShulker, 0, 9).allowed)
        assertFalse(ItemComponentStorageCodec.validateInsertIntoItemStorage(suitBag, emptyBundle, 0, 9).allowed)
        assertFalse(ItemComponentStorageCodec.validateInsertIntoItemStorage(suitBag, suitBag.copy(), 0, 9).allowed)
    }

    @Test
    fun `sealToDropItems does not bake CUSTOM_NAME and readSealedSlotCount caches by CustomData identity`() {
        val emptyDrops = NbtStorageCodec.sealToDropItems(Array(NbtStorageItems.SLOTS) { ItemStack.EMPTY })
        assertEquals(1, emptyDrops.size)
        assertNull(emptyDrops.single().get(DataComponents.CUSTOM_NAME))
        assertEquals(0, NbtStorageCodec.readSealedSlotCount(emptyDrops.single()))

        val slots = Array(NbtStorageItems.SLOTS) { ItemStack.EMPTY }
        slots[0] = ItemStack(Items.DIAMOND, 4)
        slots[3] = ItemStack(Items.IRON_INGOT, 12)
        val sealedDrops = NbtStorageCodec.sealToDropItems(slots)
        assertEquals(1, sealedDrops.size)
        val sealed = sealedDrops.single()
        assertEquals(1, sealed.maxStackSize)
        assertNull(sealed.get(DataComponents.CUSTOM_NAME), "sealToDropItems must not bake CUSTOM_NAME onto server ItemStack")
        assertEquals(2, NbtStorageCodec.readSealedSlotCount(sealed))

        // Replacing CustomData reference invalidates the === cache cleanly
        val probe = ItemStack(Items.BARREL, 1)
        probe.set(DataComponents.CUSTOM_DATA, CustomData.of(CompoundTag().apply { putInt(NbtStorageCodec.SLOT_COUNT_KEY, 5) }))
        assertEquals(5, NbtStorageCodec.readSealedSlotCount(probe))
        assertEquals(5, NbtStorageCodec.readSealedSlotCount(probe))

        probe.set(DataComponents.CUSTOM_DATA, CustomData.of(CompoundTag().apply { putInt(NbtStorageCodec.SLOT_COUNT_KEY, 9) }))
        assertEquals(9, NbtStorageCodec.readSealedSlotCount(probe))
    }
}
