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
    val EXOSUIT_CARRIER_ID: Identifier = Identifier.parse("${Suit.MOD_ID}:exosuit_carrier")
    val CIPHER_KEY_ID: Identifier = Identifier.parse("${Suit.MOD_ID}:cipher_key")

    lateinit var EXOSUIT_CARRIER: ExosuitCarrierItem
        private set

    lateinit var CIPHER_KEY: CipherKeyItem
        private set

    fun register() {
        val carrierKey = ResourceKey.create(Registries.ITEM, EXOSUIT_CARRIER_ID)
        val carrierProps = Item.Properties()
            .setId(carrierKey)
            .stacksTo(1)
            .equippable(EquipmentSlot.CHEST)
        EXOSUIT_CARRIER = Registry.register(
            BuiltInRegistries.ITEM,
            carrierKey,
            ExosuitCarrierItem(carrierProps)
        )

        val cipherKey = ResourceKey.create(Registries.ITEM, CIPHER_KEY_ID)
        val cipherProps = Item.Properties()
            .setId(cipherKey)
            .stacksTo(1)
        CIPHER_KEY = Registry.register(
            BuiltInRegistries.ITEM,
            cipherKey,
            CipherKeyItem(cipherProps)
        )

        Suit.logger.info(
            "Registered Polymer items: {}, {}",
            EXOSUIT_CARRIER_ID,
            CIPHER_KEY_ID
        )
    }
}
