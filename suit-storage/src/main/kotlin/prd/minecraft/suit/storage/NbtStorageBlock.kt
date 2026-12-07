package prd.minecraft.suit.storage

import eu.pb4.polymer.core.api.block.PolymerBlock
import eu.pb4.polymer.core.api.block.PolymerBlockUtils
import eu.pb4.polymer.core.api.item.PolymerItem
import eu.pb4.sgui.api.ClickType
import eu.pb4.sgui.api.elements.GuiElementBuilder
import eu.pb4.sgui.api.gui.SimpleGui
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents
import net.fabricmc.fabric.api.networking.v1.context.PacketContext
import net.fabricmc.fabric.api.`object`.builder.v1.block.entity.FabricBlockEntityTypeBuilder
import net.minecraft.ChatFormatting
import net.minecraft.core.BlockPos
import net.minecraft.core.Direction
import net.minecraft.core.HolderLookup
import net.minecraft.core.Registry
import net.minecraft.core.component.DataComponents
import net.minecraft.core.registries.BuiltInRegistries
import net.minecraft.core.registries.Registries
import net.minecraft.nbt.CompoundTag
import net.minecraft.nbt.NbtOps
import net.minecraft.nbt.TagParser
import net.minecraft.network.chat.Component
import net.minecraft.resources.Identifier
import net.minecraft.resources.ResourceKey
import net.minecraft.server.level.ServerLevel
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.InteractionResult
import net.minecraft.world.WorldlyContainer
import net.minecraft.world.entity.LivingEntity
import net.minecraft.world.entity.item.ItemEntity
import net.minecraft.world.entity.player.Player
import net.minecraft.world.inventory.ContainerInput
import net.minecraft.world.inventory.MenuType
import net.minecraft.world.item.BlockItem
import net.minecraft.world.item.Item
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.Items
import net.minecraft.world.item.component.CustomData
import net.minecraft.world.level.Level
import net.minecraft.world.level.block.Block
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.block.EntityBlock
import net.minecraft.world.level.block.entity.BlockEntity
import net.minecraft.world.level.block.entity.BlockEntityType
import net.minecraft.world.level.block.state.BlockBehaviour
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.level.material.MapColor
import net.minecraft.world.level.material.PushReaction
import net.minecraft.world.level.storage.ValueInput
import net.minecraft.world.level.storage.ValueOutput
import net.minecraft.world.phys.BlockHitResult
import prd.minecraft.suit.core.SuitCoreRuntime
import prd.minecraft.suit.core.gui.ContainerAccessLevel
import prd.minecraft.suit.core.gui.SingleBlockEditorLock as CoreSingleBlockEditorLock
import prd.minecraft.suit.core.gui.SuitGuiApi
import prd.minecraft.suit.core.persistence.SuitDataCodec
import prd.minecraft.suit.thread.ServerSessionGuard
import java.lang.ref.WeakReference
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReferenceArray

typealias SingleBlockEditorLock = CoreSingleBlockEditorLock

/**
 * Registry holder for `:suit-storage` placeable NBT `Storage` block (`suit:nbt_storage`, `ADR-023`).
 * Complements (without altering) PostgreSQL mothership `Cargo` (`StorageService`, `INV-STR-001 ~ 003`).
 */
object NbtStorageItems {
    val NBT_STORAGE_ID: Identifier = Identifier.parse("suit:nbt_storage")
    const val SLOTS: Int = 27
    const val EMPTY_MAX_STACK: Int = 16

    @Volatile
    var isRegistered: Boolean = false
        private set

    lateinit var NBT_STORAGE_BLOCK: NbtStorageBlock
        private set

    lateinit var NBT_STORAGE_BLOCK_ENTITY: BlockEntityType<NbtStorageBlockEntity>
        private set

    lateinit var NBT_STORAGE_ITEM: NbtStorageBlockItem
        private set

    internal fun itemOrTestFallback(): Item =
        if (isRegistered) NBT_STORAGE_ITEM else Items.BARREL

    fun register() {
        if (isRegistered) return
        val blockKey = ResourceKey.create(Registries.BLOCK, NBT_STORAGE_ID)
        val blockProps = BlockBehaviour.Properties.of()
            .setId(blockKey)
            .mapColor(MapColor.METAL)
            .pushReaction(PushReaction.IMMOVEABLE)
            .strength(2.5f, 4.0f)
            .noLootTable()
        NBT_STORAGE_BLOCK = Registry.register(
            BuiltInRegistries.BLOCK,
            blockKey,
            NbtStorageBlock(blockProps)
        )

        val beKey = ResourceKey.create(Registries.BLOCK_ENTITY_TYPE, NBT_STORAGE_ID)
        NBT_STORAGE_BLOCK_ENTITY = Registry.register(
            BuiltInRegistries.BLOCK_ENTITY_TYPE,
            beKey,
            FabricBlockEntityTypeBuilder.create(::NbtStorageBlockEntity, NBT_STORAGE_BLOCK).build()
        )
        PolymerBlockUtils.registerBlockEntity(NBT_STORAGE_BLOCK_ENTITY)

        val itemKey = ResourceKey.create(Registries.ITEM, NBT_STORAGE_ID)
        val itemProps = Item.Properties()
            .setId(itemKey)
            .useBlockDescriptionPrefix()
            .stacksTo(EMPTY_MAX_STACK)
        NBT_STORAGE_ITEM = Registry.register(
            BuiltInRegistries.ITEM,
            itemKey,
            NbtStorageBlockItem(NBT_STORAGE_BLOCK, itemProps)
        )
        isRegistered = true
        SuitCoreRuntime.logger.info("Registered placeable NBT Storage Polymer block: {}", NBT_STORAGE_ID)
    }
}

/**
 * Pure encoding/decoding & validation helpers for 27-slot NBT `Storage` reusing [ItemComponentStorageCodec] (`INV-STR-003`).
 */
object NbtStorageCodec {
    const val SLOT_COUNT_KEY: String = "suit_storage_slots"
    const val BE_ITEMS_KEY: String = "suit_storage_items"

    fun isDisallowedCandidate(stack: ItemStack): Boolean {
        if (stack.isEmpty) return true
        if (stack.item is NbtStorageBlockItem || !stack.item.canFitInsideContainerItems()) return true
        return ItemComponentStorageCodec.isNestedStorageItem(stack)
    }

    fun encodeStackBytes(stack: ItemStack, lookup: HolderLookup.Provider? = null): ByteArray? {
        if (stack.isEmpty) return null
        val ops = lookup?.createSerializationContext(NbtOps.INSTANCE) ?: NbtOps.INSTANCE
        val tag = ItemStack.CODEC.encodeStart(ops, stack).result().orElse(null) ?: return null
        return tag.toString().toByteArray(Charsets.UTF_8)
    }

    fun decodeStackBytes(bytes: ByteArray, lookup: HolderLookup.Provider? = null): ItemStack {
        if (bytes.isEmpty() || bytes.size > ItemComponentStorageCodec.MAX_PAYLOAD_BYTES) return ItemStack.EMPTY
        return runCatching {
            val snbt = bytes.toString(Charsets.UTF_8)
            val tag = TagParser.parseCompoundFully(snbt)
            val ops = lookup?.createSerializationContext(NbtOps.INSTANCE) ?: NbtOps.INSTANCE
            val stack = ItemStack.CODEC.parse(ops, tag).result().orElse(ItemStack.EMPTY)
            if (stack.isEmpty) return@runCatching ItemStack.EMPTY
            if (stack.count > stack.maxStackSize) {
                stack.count = stack.maxStackSize
            }
            stack
        }.getOrDefault(ItemStack.EMPTY)
    }

    fun encodeSlots(
        slots: Array<ItemStack>,
        lookup: HolderLookup.Provider? = null
    ): Pair<ItemComponentStorageCodec.ValidationResult, CompoundTag?> {
        val entries = ArrayList<ItemComponentStorageCodec.StoredItemEntry>(slots.size)
        for (i in slots.indices) {
            val stack = slots[i]
            if (stack.isEmpty) continue
            if (isDisallowedCandidate(stack)) {
                return ItemComponentStorageCodec.ValidationResult.reject(
                    "보관함 내부에 다른 보관함·가방·셜커 상자를 중첩 수납할 수 없습니다 (INV-STR-003)."
                ) to null
            }
            val bytes = encodeStackBytes(stack, lookup)
                ?: return ItemComponentStorageCodec.ValidationResult.reject("아이템 직렬화에 실패했습니다.") to null
            val key = BuiltInRegistries.ITEM.getKey(stack.item).toString()
            entries.add(ItemComponentStorageCodec.StoredItemEntry(i, key, stack.count, bytes))
        }
        return ItemComponentStorageCodec.encodeRootTag(slots.size, entries)
    }

    fun decodeSlots(
        root: CompoundTag,
        maxSlots: Int = NbtStorageItems.SLOTS,
        lookup: HolderLookup.Provider? = null
    ): Array<ItemStack> {
        val out = Array(maxSlots) { ItemStack.EMPTY }
        val (_, entries) = ItemComponentStorageCodec.decodeRootTag(root)
        val seenSlots = HashSet<Int>(entries.size.coerceAtMost(maxSlots))
        var totalBytes = 0
        for (entry in entries) {
            if (seenSlots.size >= maxSlots) break
            if (entry.slotIndex !in 0 until maxSlots) continue
            if (!seenSlots.add(entry.slotIndex)) continue
            totalBytes += entry.payloadBytes.size
            if (totalBytes > ItemComponentStorageCodec.MAX_PAYLOAD_BYTES) break
            val decoded = decodeStackBytes(entry.payloadBytes, lookup)
            if (!decoded.isEmpty && !isDisallowedCandidate(decoded)) {
                out[entry.slotIndex] = decoded
            }
        }
        return out
    }

    private const val SLOT_COUNT_CACHE_MASK: Int = 127

    private class SlotCountCacheEntry(
        val ref: WeakReference<CustomData>,
        val count: Int
    )

    private val slotCountCache = AtomicReferenceArray<SlotCountCacheEntry?>(SLOT_COUNT_CACHE_MASK + 1)

    internal fun cacheSealedSlotCount(customData: CustomData, count: Int) {
        val idx = System.identityHashCode(customData) and SLOT_COUNT_CACHE_MASK
        slotCountCache.set(idx, SlotCountCacheEntry(WeakReference(customData), count.coerceAtLeast(0)))
    }

    /**
     * Seals [slots] into shulker-style drop item(s):
     * - Empty: returns a single clean stackable `suit:nbt_storage` item without `suit_storage`.
     * - Non-empty & encodable: writes `CUSTOM_DATA["suit_storage"]` + `suit_storage_slots`, caches count,
     *   and sets `MAX_STACK_SIZE = 1`.
     * - Non-empty & encoding fails: logs an error and returns `[emptyBlockItem] + rawPhysicalStacks` (zero silent loss).
     */
    fun sealToDropItems(
        slots: Array<ItemStack>,
        lookup: HolderLookup.Provider? = null
    ): List<ItemStack> {
        val nonEmpty = slots.filter { !it.isEmpty }.map { it.copy() }
        val drop = ItemStack(NbtStorageItems.itemOrTestFallback(), 1)
        if (nonEmpty.isEmpty()) return listOf(drop)
        val (check, root) = encodeSlots(slots, lookup)
        if (check.allowed && root != null) {
            SuitDataCodec.writeSubCompound(drop, ItemComponentStorageCodec.ROOT_KEY, root)
            CustomData.update(DataComponents.CUSTOM_DATA, drop) {
                it.putInt(SLOT_COUNT_KEY, nonEmpty.size)
            }
            drop.get(DataComponents.CUSTOM_DATA)?.let { cacheSealedSlotCount(it, nonEmpty.size) }
            drop.set(DataComponents.MAX_STACK_SIZE, 1)
            return listOf(drop)
        }
        SuitCoreRuntime.logger.error(
            "Failed to seal {} non-empty NbtStorage slots ({}); spilling raw stacks to prevent item loss",
            nonEmpty.size, check.reason
        )
        return buildList(nonEmpty.size + 1) {
            add(drop)
            addAll(nonEmpty)
        }
    }

    fun sealToDropItem(
        slots: Array<ItemStack>,
        lookup: HolderLookup.Provider? = null
    ): ItemStack = sealToDropItems(slots, lookup).first()

    fun readSealedSlotCount(stack: ItemStack): Int {
        val customData = stack.get(DataComponents.CUSTOM_DATA) ?: return 0
        val idx = System.identityHashCode(customData) and SLOT_COUNT_CACHE_MASK
        val cached = slotCountCache.get(idx)
        if (cached != null && cached.ref.get() === customData) {
            return cached.count
        }
        val rootData = customData.copyTag()
        val count = if (rootData.contains(SLOT_COUNT_KEY)) {
            rootData.getInt(SLOT_COUNT_KEY).orElse(0).coerceAtLeast(0)
        } else {
            val storageTag = rootData.getCompound(ItemComponentStorageCodec.ROOT_KEY).orElse(null)
            if (storageTag != null) ItemComponentStorageCodec.decodeRootTag(storageTag).second.size else 0
        }
        slotCountCache.set(idx, SlotCountCacheEntry(WeakReference(customData), count))
        return count
    }
}

/**
 * Placeable Polymer NBT Storage block (`suit:nbt_storage`, projected as `minecraft:barrel`).
 * - Shulker-style drop on break: preserves contents in `CUSTOM_DATA["suit_storage"]`; empty drops stack cleanly.
 * - Zero compile dependency on `:suit-zone` (`INV-MOD-001`): implements [WorldlyContainer] + [SuitGuiApi.SuitSguiBlockContainer]
 *   so `:suit-zone` enforces `CONTAINER_ACCESS`, live revocation, and `WITHDRAW_ONLY` without false `BUILD` denial.
 */
class NbtStorageBlock(properties: Properties) : Block(properties), EntityBlock, PolymerBlock {

    override fun getPolymerBlockState(state: BlockState, context: PacketContext?): BlockState =
        Blocks.BARREL.defaultBlockState()

    override fun newBlockEntity(pos: BlockPos, state: BlockState): BlockEntity =
        NbtStorageBlockEntity(pos, state)

    override fun setPlacedBy(
        level: Level,
        pos: BlockPos,
        state: BlockState,
        placer: LivingEntity?,
        stack: ItemStack
    ) {
        super.setPlacedBy(level, pos, state, placer, stack)
        if (level.isClientSide) return
        val be = level.getBlockEntity(pos) as? NbtStorageBlockEntity ?: return
        val root = SuitDataCodec.readSubCompound(stack, ItemComponentStorageCodec.ROOT_KEY) ?: return
        be.loadFromSealedTag(root, level.registryAccess())
    }

    override fun useWithoutItem(
        state: BlockState,
        level: Level,
        pos: BlockPos,
        player: Player,
        hitResult: BlockHitResult
    ): InteractionResult {
        if (level.isClientSide) return InteractionResult.SUCCESS
        val serverPlayer = player as? ServerPlayer ?: return InteractionResult.PASS
        val be = level.getBlockEntity(pos) as? NbtStorageBlockEntity ?: return InteractionResult.PASS
        NbtStorageGui.open(serverPlayer, be, level.dimension(), pos.immutable())
        return InteractionResult.CONSUME
    }

    override fun playerWillDestroy(
        level: Level,
        pos: BlockPos,
        state: BlockState,
        player: Player
    ): BlockState {
        if (!level.isClientSide && level is ServerLevel) {
            val be = level.getBlockEntity(pos) as? NbtStorageBlockEntity
            if (be != null) {
                NbtStorageGui.forceCloseAt(level.dimension(), pos)
                val shouldDrop = !player.isCreative || !be.isEmpty()
                val drops = be.sealAndClearOnce(level.registryAccess())
                if (shouldDrop) {
                    for (drop in drops) {
                        if (!drop.isEmpty) spawnDrop(level, pos, drop)
                    }
                }
            }
        }
        return super.playerWillDestroy(level, pos, state, player)
    }

    companion object {
        internal fun spawnDrop(level: ServerLevel, pos: BlockPos, stack: ItemStack) {
            val entity = ItemEntity(level, pos.x + 0.5, pos.y + 0.5, pos.z + 0.5, stack)
            entity.setDefaultPickUpDelay()
            level.addFreshEntity(entity)
        }
    }
}

/**
 * 27-slot world-NBT BlockEntity for [NbtStorageBlock] enforcing `INV-STR-003` depth-1 & 64 KiB cap
 * and token-bound single-editor locking. Returns empty slot arrays for all faces so hoppers/droppers cannot bypass checks.
 */
class NbtStorageBlockEntity(
    pos: BlockPos,
    state: BlockState
) : BlockEntity(NbtStorageItems.NBT_STORAGE_BLOCK_ENTITY, pos, state), WorldlyContainer, SuitGuiApi.SuitSguiBlockContainer {

    private val slots: Array<ItemStack> = Array(NbtStorageItems.SLOTS) { ItemStack.EMPTY }
    internal val editorLock = SingleBlockEditorLock()

    @Volatile
    private var dropSealed: Boolean = false

    val isDropSealed: Boolean
        get() = dropSealed

    fun loadFromSealedTag(root: CompoundTag, lookup: HolderLookup.Provider?) {
        val decoded = NbtStorageCodec.decodeSlots(root, slots.size, lookup)
        for (i in slots.indices) slots[i] = decoded[i]
        dropSealed = false
        setChanged()
    }

    fun snapshotSlot(index: Int): ItemStack =
        if (index in slots.indices) slots[index].copy() else ItemStack.EMPTY

    /**
     * Atomically attempts to insert [incoming] (merging partial stacks first, then empty slots),
     * validating `INV-STR-003` depth-1 nesting & 64 KiB payload cap BEFORE mutating live slots.
     */
    fun tryDeposit(incoming: ItemStack, lookup: HolderLookup.Provider?): Pair<ItemComponentStorageCodec.ValidationResult, Int> {
        if (dropSealed) return ItemComponentStorageCodec.ValidationResult.reject("보관함이 철거 중입니다.") to 0
        if (incoming.isEmpty) return ItemComponentStorageCodec.ValidationResult.reject("비어 있는 아이템입니다.") to 0
        if (NbtStorageCodec.isDisallowedCandidate(incoming)) {
            return ItemComponentStorageCodec.ValidationResult.reject(
                "보관함 내부에 다른 보관함·가방·셜커 상자를 중첩 수납할 수 없습니다 (INV-STR-003)."
            ) to 0
        }
        val simulated = Array(slots.size) { slots[it].copy() }
        var remaining = incoming.count
        for (i in simulated.indices) {
            if (remaining <= 0) break
            val cur = simulated[i]
            if (!cur.isEmpty && ItemStack.isSameItemSameComponents(cur, incoming)) {
                val room = (cur.maxStackSize - cur.count).coerceAtLeast(0)
                val add = minOf(room, remaining)
                if (add > 0) {
                    cur.grow(add)
                    remaining -= add
                }
            }
        }
        for (i in simulated.indices) {
            if (remaining <= 0) break
            if (simulated[i].isEmpty) {
                val put = minOf(incoming.maxStackSize, remaining)
                simulated[i] = incoming.copyWithCount(put)
                remaining -= put
            }
        }
        val moved = incoming.count - remaining
        if (moved <= 0) {
            return ItemComponentStorageCodec.ValidationResult.reject("보관함이 가득 찼습니다.") to 0
        }
        val (check, _) = NbtStorageCodec.encodeSlots(simulated, lookup)
        if (!check.allowed) {
            return check to 0
        }
        for (i in slots.indices) slots[i] = simulated[i]
        setChanged()
        return ItemComponentStorageCodec.ValidationResult.OK to moved
    }

    fun takeSlot(index: Int): ItemStack {
        if (dropSealed || index !in slots.indices || slots[index].isEmpty) return ItemStack.EMPTY
        val taken = slots[index]
        slots[index] = ItemStack.EMPTY
        setChanged()
        return taken
    }

    fun putBackSlot(index: Int, remainder: ItemStack) {
        if (dropSealed || index !in slots.indices || remainder.isEmpty) return
        slots[index] = remainder
        setChanged()
    }

    /**
     * Atomically seals contents into shulker-style drop item(s) and clears [slots] BEFORE returning.
     * Idempotent: subsequent calls return `emptyList()` (zero dupe guarantee across `playerWillDestroy` + `preRemoveSideEffects`).
     */
    @Synchronized
    fun sealAndClearOnce(lookup: HolderLookup.Provider?): List<ItemStack> {
        if (dropSealed) return emptyList()
        dropSealed = true
        val drops = NbtStorageCodec.sealToDropItems(slots, lookup)
        for (i in slots.indices) slots[i] = ItemStack.EMPTY
        editorLock.forceClear()
        setChanged()
        return drops
    }

    override fun preRemoveSideEffects(pos: BlockPos, state: BlockState) {
        val lvl = level as? ServerLevel ?: return
        NbtStorageGui.forceCloseAt(lvl.dimension(), pos)
        val drops = sealAndClearOnce(lvl.registryAccess())
        for (drop in drops) {
            if (!drop.isEmpty) {
                NbtStorageBlock.spawnDrop(lvl, pos, drop)
            }
        }
    }

    override fun saveAdditional(output: ValueOutput) {
        super.saveAdditional(output)
        if (isEmpty()) {
            output.discard(NbtStorageCodec.BE_ITEMS_KEY)
            return
        }
        // Uses ValueOutput's bound RegistryOps directly so off-level saves (`level == null`) preserve enchanted/trimmed stacks.
        val list = output.childrenList(NbtStorageCodec.BE_ITEMS_KEY)
        for (i in slots.indices) {
            val stack = slots[i]
            if (stack.isEmpty) continue
            val entry = list.addChild()
            entry.putInt("slot", i)
            entry.store("item", ItemStack.CODEC, stack)
        }
    }

    override fun loadAdditional(input: ValueInput) {
        super.loadAdditional(input)
        for (i in slots.indices) slots[i] = ItemStack.EMPTY
        val listOpt = input.childrenList(NbtStorageCodec.BE_ITEMS_KEY)
        if (listOpt.isPresent) {
            for (child in listOpt.get()) {
                val idx = child.getIntOr("slot", -1)
                if (idx !in slots.indices) continue
                val decoded = child.read("item", ItemStack.CODEC).orElse(ItemStack.EMPTY)
                if (!decoded.isEmpty && !NbtStorageCodec.isDisallowedCandidate(decoded)) {
                    if (decoded.count > decoded.maxStackSize) decoded.count = decoded.maxStackSize
                    slots[idx] = decoded
                }
            }
        }
        dropSealed = false
    }

    // ---- WorldlyContainer (empty faces block hoppers/droppers while exposing `is Container` to :suit-zone) ----

    override fun getContainerSize(): Int = slots.size
    override fun isEmpty(): Boolean = slots.all { it.isEmpty }
    override fun getItem(slot: Int): ItemStack = if (slot in slots.indices) slots[slot].copy() else ItemStack.EMPTY
    override fun removeItem(slot: Int, amount: Int): ItemStack = ItemStack.EMPTY
    override fun removeItemNoUpdate(slot: Int): ItemStack = ItemStack.EMPTY
    override fun setItem(slot: Int, stack: ItemStack) { /* Managed exclusively via validated tryDeposit/takeSlot */ }
    override fun stillValid(player: Player): Boolean = !isRemoved && player.distanceToSqr(worldPosition.x + 0.5, worldPosition.y + 0.5, worldPosition.z + 0.5) <= 64.0
    override fun canPlaceItem(index: Int, stack: ItemStack): Boolean = false
    override fun canTakeItem(target: net.minecraft.world.Container, index: Int, stack: ItemStack): Boolean = false
    override fun clearContent() {
        for (i in slots.indices) slots[i] = ItemStack.EMPTY
        setChanged()
    }
    override fun getSlotsForFace(side: Direction): IntArray = EMPTY_FACE_SLOTS
    override fun canPlaceItemThroughFace(index: Int, stack: ItemStack, direction: Direction?): Boolean = false
    override fun canTakeItemThroughFace(index: Int, stack: ItemStack, direction: Direction): Boolean = false

    companion object {
        private val EMPTY_FACE_SLOTS = IntArray(0)
    }
}

class NbtStorageBlockItem(
    block: Block,
    properties: Properties
) : BlockItem(block, properties), PolymerItem {

    /** Prevents nesting inside vanilla Shulker Boxes & Bundles (`INV-STR-003` NBT bomb guard). */
    override fun canFitInsideContainerItems(): Boolean = false

    override fun getPolymerItem(itemStack: ItemStack, context: PacketContext): Item = Items.BARREL

    override fun modifyBasePolymerItemStack(
        out: ItemStack,
        stack: ItemStack,
        context: PacketContext,
        lookup: HolderLookup.Provider
    ) {
        val existingName = out.get(DataComponents.CUSTOM_NAME) ?: stack.get(DataComponents.CUSTOM_NAME)
        if (existingName != null) {
            out.set(DataComponents.CUSTOM_NAME, existingName)
            return
        }
        val count = if (stack.has(DataComponents.CUSTOM_DATA)) NbtStorageCodec.readSealedSlotCount(stack) else 0
        val label = if (count > 0) "휴대 보관함 Storage ($count/${NbtStorageItems.SLOTS})" else "휴대 보관함 Storage"
        out.set(DataComponents.CUSTOM_NAME, Component.literal(label).withStyle(ChatFormatting.AQUA))
    }

    override fun modifyClientTooltip(
        tooltip: MutableList<Component>,
        stack: ItemStack,
        context: PacketContext
    ) {
        val count = NbtStorageCodec.readSealedSlotCount(stack)
        if (count > 0) {
            tooltip.add(Component.literal("보관 중: $count/${NbtStorageItems.SLOTS} 슬롯 (설치 시 복원)").withStyle(ChatFormatting.GREEN))
        } else {
            tooltip.add(Component.literal("비어 있음 — 설치 후 우클릭으로 27칸 보관함 열기").withStyle(ChatFormatting.GRAY))
        }
        tooltip.add(Component.literal("파괴 시 내용물이 보존된 채 드롭됩니다. (중첩 불가 · 64KiB 상한)").withStyle(ChatFormatting.DARK_GRAY))
    }
}

/**
 * 9x3 `sgui` interface for [NbtStorageBlockEntity] with token-bound single-editor locking,
 * live `WITHDRAW_ONLY` deposit blocking, and idempotent cleanup on close/death/disconnect (`INV-STR-003`).
 */
class NbtStorageGui private constructor(
    private val viewer: ServerPlayer,
    private val blockEntity: NbtStorageBlockEntity,
    private val levelKey: ResourceKey<Level>,
    private val blockPos: BlockPos,
    private val lockToken: Long
) : SimpleGui(MenuType.GENERIC_9x3, viewer, false) {

    private var cleanedUp: Boolean = false

    init {
        title = Component.literal("휴대 보관함 Storage (${blockPos.x}, ${blockPos.y}, ${blockPos.z})")
        renderSlots()
    }

    private fun isSessionCoreValid(): Boolean =
        !cleanedUp &&
            ServerSessionGuard.isLivePlayer(viewer) &&
            !viewer.isSpectator &&
            !blockEntity.isRemoved &&
            !blockEntity.isDropSealed &&
            blockEntity.editorLock.isHeldBy(viewer.uuid, lockToken) &&
            viewer.level().dimension() == levelKey &&
            viewer.distanceToSqr(blockPos.x + 0.5, blockPos.y + 0.5, blockPos.z + 0.5) <= 64.0

    private fun isSessionValid(): Boolean =
        isSessionCoreValid() &&
            SuitGuiApi.evaluateBlockContainerAccess(viewer, viewer.level(), blockPos) != ContainerAccessLevel.DENY

    internal fun cleanup() {
        if (cleanedUp) return
        cleanedUp = true
        val key = levelKey to blockPos
        openByBlock.remove(key, this)
        openByPlayer.remove(viewer.uuid, this)
        blockEntity.editorLock.release(viewer.uuid, lockToken)
        if (!blockEntity.isRemoved) {
            blockEntity.setChanged()
        }
    }

    private fun renderSlots() {
        for (i in 0 until NbtStorageItems.SLOTS) {
            val stack = blockEntity.snapshotSlot(i)
            if (stack.isEmpty) {
                setSlot(
                    i,
                    GuiElementBuilder(Items.GLASS_PANE)
                        .setName(Component.literal("빈 슬롯 (인벤토리 클릭으로 수납)").withStyle(ChatFormatting.DARK_GRAY))
                        .build()
                )
            } else {
                setSlot(
                    i,
                    GuiElementBuilder.from(stack)
                        .setCallback(Runnable {
                            if (!isOpen || !isSessionCoreValid()) {
                                close()
                                return@Runnable
                            }
                            val taken = blockEntity.takeSlot(i)
                            if (taken.isEmpty) {
                                renderSlots()
                                return@Runnable
                            }
                            viewer.inventory.add(taken)
                            if (!taken.isEmpty) {
                                blockEntity.putBackSlot(i, taken)
                                viewer.sendOverlayMessage(
                                    Component.literal("[Storage] 인벤토리가 가득 차 일부만 회수했습니다.").withStyle(ChatFormatting.YELLOW)
                                )
                            }
                            viewer.inventory.setChanged()
                            renderSlots()
                        })
                        .build()
                )
            }
        }
    }

    override fun onAnyClick(index: Int, type: ClickType, action: ContainerInput): Boolean = false

    override fun click(index: Int, type: ClickType, action: ContainerInput): Boolean {
        if (!isOpen) return false
        if (!isSessionCoreValid()) {
            close()
            return false
        }
        val access = SuitGuiApi.evaluateBlockContainerAccess(viewer, viewer.level(), blockPos)
        if (access == ContainerAccessLevel.DENY) {
            viewer.sendOverlayMessage(
                Component.literal("[Zone] 컨테이너 접근 권한이 만료 또는 회수되어 닫혔습니다.")
                    .withStyle(ChatFormatting.RED)
            )
            close()
            return false
        }
        if (action != ContainerInput.PICKUP && action != ContainerInput.QUICK_MOVE) return false
        if (index >= NbtStorageItems.SLOTS) {
            if (access == ContainerAccessLevel.WITHDRAW_ONLY) {
                viewer.sendOverlayMessage(
                    Component.literal("[Zone] 반출 유예(WITHDRAW_ONLY) 기간에는 물품을 수납할 수 없습니다.").withStyle(ChatFormatting.RED)
                )
                return false
            }
            val rel = index - NbtStorageItems.SLOTS
            if (rel !in 0 until 36) return false
            val invSlot = if (rel < 27) rel + 9 else rel - 27
            val stack = viewer.inventory.getItem(invSlot)
            if (stack.isEmpty) return false
            val (res, moved) = blockEntity.tryDeposit(stack, viewer.level().registryAccess())
            if (!res.allowed || moved <= 0) {
                viewer.sendSystemMessage(Component.literal("[Storage] ${res.reason}").withStyle(ChatFormatting.RED))
                return false
            }
            stack.shrink(moved)
            if (stack.isEmpty) viewer.inventory.setItem(invSlot, ItemStack.EMPTY)
            viewer.inventory.setChanged()
            renderSlots()
            return false
        }
        if (index < 0) return false
        return super.click(index, type, action)
    }

    override fun onTick() {
        if (!isSessionValid()) {
            close()
        }
    }

    override fun onManualClose() {
        cleanup()
        super.onManualClose()
    }

    override fun onRemoved() {
        cleanup()
        super.onRemoved()
    }

    companion object {
        private val registered = AtomicBoolean(false)
        private val openByBlock = ConcurrentHashMap<Pair<ResourceKey<Level>, BlockPos>, NbtStorageGui>()
        private val openByPlayer = ConcurrentHashMap<UUID, NbtStorageGui>()

        fun register() {
            if (!registered.compareAndSet(false, true)) return
            // Shutdown flush runs via StorageModuleBootstrap.onServerStoppingBeforeDrain (no duplicate listener).
            ServerPlayConnectionEvents.DISCONNECT.register { handler, _ ->
                openByPlayer.remove(handler.player.uuid)?.let { gui ->
                    gui.cleanup()
                    runCatching { gui.close() }
                }
            }
        }

        fun open(
            player: ServerPlayer,
            be: NbtStorageBlockEntity,
            levelKey: ResourceKey<Level>,
            pos: BlockPos
        ): Boolean {
            if (SuitCoreRuntime.isShuttingDown ||
                !ServerSessionGuard.isLivePlayer(player) ||
                player.isSpectator ||
                be.isDropSealed ||
                player.level().dimension() != levelKey ||
                SuitGuiApi.evaluateBlockContainerAccess(player, player.level(), pos) == ContainerAccessLevel.DENY
            ) {
                return false
            }
            // Close any prior GUI for this player BEFORE acquiring the block lock so old onRemoved() cannot clear the new lock.
            openByPlayer.remove(player.uuid)?.let { prior ->
                prior.cleanup()
                runCatching { prior.close() }
            }
            val blockKey = levelKey to pos
            val lockToken = be.editorLock.tryAcquireToken(player.uuid) { holder ->
                val activeGui = openByBlock[blockKey]
                activeGui != null && activeGui.viewer.uuid == holder && ServerSessionGuard.isLivePlayer(activeGui.viewer)
            }
            if (lockToken == null) {
                player.sendSystemMessage(
                    Component.literal("[Storage] 다른 플레이어가 이 보관함을 사용 중입니다.").withStyle(ChatFormatting.YELLOW)
                )
                return false
            }
            SuitGuiApi.prepareGuiOpen(player, "suit_nbt_storage")
            val gui = NbtStorageGui(player, be, levelKey, pos, lockToken)
            openByBlock[blockKey] = gui
            openByPlayer[player.uuid] = gui
            if (!gui.open()) {
                gui.cleanup()
                return false
            }
            return true
        }

        fun forceCloseAt(levelKey: ResourceKey<Level>, pos: BlockPos) {
            val gui = openByBlock.remove(levelKey to pos) ?: return
            gui.cleanup()
            runCatching { gui.close() }
        }

        fun closeAllOnShutdown() {
            val snapshot = openByPlayer.values.toList()
            openByPlayer.clear()
            openByBlock.clear()
            for (gui in snapshot) {
                gui.cleanup()
                runCatching { gui.close() }
            }
        }
    }
}
