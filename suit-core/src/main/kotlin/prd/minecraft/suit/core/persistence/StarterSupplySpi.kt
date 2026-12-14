package prd.minecraft.suit.core.persistence

import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.item.Item
import net.minecraft.world.item.ItemStack

/**
 * Capability SPI allowing feature/service modules (`suit-exosuit`, `suit-combat`, `suit-storage`)
 * to register Day-1 Mothership starter equipment offers without reverse dependencies (`ADR-028`).
 */
data class StarterSupplyOffer(
    val id: String,
    val category: String,
    val displayName: String,
    val description: String,
    val priceCoins: Long,
    val icon: () -> Item,
    val createStack: (ServerPlayer) -> ItemStack
)

interface StarterSupplyProviderPort {
    fun listOffers(): List<StarterSupplyOffer>
}
