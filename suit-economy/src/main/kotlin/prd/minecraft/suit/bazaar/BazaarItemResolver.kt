package prd.minecraft.suit.bazaar

import net.minecraft.core.registries.BuiltInRegistries
import net.minecraft.resources.Identifier
import net.minecraft.world.item.Item
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.Items

/**
 * Resolves canonical Bazaar item IDs (e.g. "minecraft:iron_ingot") into Minecraft Items/ItemStacks.
 */
object BazaarItemResolver {
    fun normalizeItemId(raw: String): String {
        val trimmed = raw.trim().lowercase()
        return if (':' in trimmed) trimmed else "minecraft:$trimmed"
    }

    private val NON_FUNGIBLE_DENYLIST = setOf(
        "suit:exosuit_carrier",
        "suit:cipher_key",
        "suit:suit_core",
        "suit:suit_part",
        "suit:sf_weapon",
        "suit:sf_ammo",
        "suit:nbt_storage"
    )

    fun isFungibleBazaarItemId(itemId: String): Boolean {
        val normalized = normalizeItemId(itemId)
        if (normalized == "minecraft:air") return false
        if (normalized in NON_FUNGIBLE_DENYLIST) return false
        return true
    }

    fun resolveItem(itemId: String): Item? {
        val normalized = normalizeItemId(itemId)
        if (!isFungibleBazaarItemId(normalized)) return null
        val identifier = Identifier.tryParse(normalized) ?: return null
        val item = BuiltInRegistries.ITEM.getValue(identifier)
        if (item == Items.AIR) {
            return null
        }
        return item
    }

    fun createTemplateStack(itemId: String, count: Int = 1): ItemStack? {
        val item = resolveItem(itemId) ?: return null
        return ItemStack(item, count.coerceAtLeast(1))
    }
}

