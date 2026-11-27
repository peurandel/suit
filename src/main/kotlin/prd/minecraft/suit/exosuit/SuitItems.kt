package prd.minecraft.suit.exosuit

import net.minecraft.core.Registry
import net.minecraft.core.registries.BuiltInRegistries
import net.minecraft.core.registries.Registries
import net.minecraft.resources.Identifier
import net.minecraft.resources.ResourceKey
import net.minecraft.world.entity.EquipmentSlot
import net.minecraft.world.item.Item
import prd.minecraft.suit.Suit

object SuitItems {
    val STANDARD_SUIT_MK1_ID: Identifier = Identifier.parse("${Suit.MOD_ID}:standard_suit_mk1")

    lateinit var STANDARD_SUIT_MK1: StandardSuitMk1Item
        private set

    fun register() {
        val key = ResourceKey.create(Registries.ITEM, STANDARD_SUIT_MK1_ID)
        val properties = Item.Properties()
            .setId(key)
            .stacksTo(1)
            .equippable(EquipmentSlot.CHEST)

        STANDARD_SUIT_MK1 = Registry.register(
            BuiltInRegistries.ITEM,
            key,
            StandardSuitMk1Item(properties)
        )
        Suit.logger.info("Registered Polymer item: {}", STANDARD_SUIT_MK1_ID)
    }
}
