package prd.minecraft.suit.auction

import net.minecraft.core.HolderLookup
import net.minecraft.nbt.NbtOps
import net.minecraft.nbt.TagParser
import net.minecraft.world.item.ItemStack

/**
 * Canonical bounded SNBT serialization codec for non-fungible Auction House items (`INV-AUC-003`).
 * Enforces a hard `16,384` byte cap to prevent NBT bloat / DB DoS.
 */
object AuctionItemCodec {
    const val MAX_PAYLOAD_BYTES: Int = 16_384

    fun encodeStack(stack: ItemStack, lookup: HolderLookup.Provider? = null): ByteArray? {
        if (stack.isEmpty) return null
        val ops = lookup?.createSerializationContext(NbtOps.INSTANCE) ?: NbtOps.INSTANCE
        val tag = ItemStack.CODEC.encodeStart(ops, stack).result().orElse(null) ?: return null
        return tag.toString().toByteArray(Charsets.UTF_8)
    }

    fun decodeStack(bytes: ByteArray, lookup: HolderLookup.Provider? = null): ItemStack {
        if (bytes.isEmpty() || bytes.size > MAX_PAYLOAD_BYTES) return ItemStack.EMPTY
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
}
