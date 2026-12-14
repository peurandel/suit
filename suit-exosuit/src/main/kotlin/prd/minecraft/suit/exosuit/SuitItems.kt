package prd.minecraft.suit.exosuit

import net.minecraft.core.Registry
import net.minecraft.core.component.DataComponents
import net.minecraft.core.registries.BuiltInRegistries
import net.minecraft.core.registries.Registries
import net.minecraft.resources.Identifier
import net.minecraft.resources.ResourceKey
import net.minecraft.world.entity.EquipmentSlot
import net.minecraft.world.item.Item
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.Items
import net.minecraft.world.item.equipment.Equippable
import net.minecraft.world.level.block.state.BlockBehaviour
import net.minecraft.world.level.material.MapColor
import net.minecraft.world.level.material.PushReaction
import prd.minecraft.suit.core.SuitCoreRuntime

object SuitItems {
    val EXOSUIT_CARRIER_ID: Identifier = Identifier.parse("suit:exosuit_carrier")
    val CIPHER_KEY_ID: Identifier = Identifier.parse("suit:cipher_key")
    val SUIT_CORE_ID: Identifier = Identifier.parse("suit:suit_core")
    val SUIT_PART_ID: Identifier = Identifier.parse("suit:suit_part")
    val ARMORY_STATION_ID: Identifier = Identifier.parse("suit:armory_station")
    val STARTER_CORE_TERMINAL_ID: Identifier = Identifier.parse("suit:starter_core_terminal")

    @Volatile
    var isRegistered: Boolean = false
        private set

    lateinit var EXOSUIT_CARRIER: ExosuitCarrierItem
        private set

    lateinit var CIPHER_KEY: CipherKeyItem
        private set

    lateinit var SUIT_CORE: SuitCoreItem
        private set

    lateinit var SUIT_PART: SuitPartItem
        private set

    lateinit var ARMORY_STATION_BLOCK: ArmoryStationBlock
        private set

    lateinit var ARMORY_STATION_BLOCK_ENTITY: net.minecraft.world.level.block.entity.BlockEntityType<ArmoryStationBlockEntity>
        private set

    lateinit var ARMORY_STATION_ITEM: ArmoryStationBlockItem
        private set

    lateinit var STARTER_CORE_TERMINAL_BLOCK: StarterCoreTerminalBlock
        private set

    lateinit var STARTER_CORE_TERMINAL_ITEM: StarterCoreTerminalBlockItem
        private set

    internal fun carrierItemOrTestFallback(): Item =
        if (isRegistered) EXOSUIT_CARRIER else Items.NETHERITE_CHESTPLATE

    internal fun coreItemOrTestFallback(): Item =
        if (isRegistered) SUIT_CORE else Items.HEART_OF_THE_SEA

    internal fun partItemOrTestFallback(): Item =
        if (isRegistered) SUIT_PART else Items.IRON_INGOT

    internal fun armoryItemOrTestFallback(): Item =
        if (isRegistered) ARMORY_STATION_ITEM else Items.ANVIL

    internal fun starterCoreTerminalItemOrTestFallback(): Item =
        if (isRegistered) STARTER_CORE_TERMINAL_ITEM else Items.BEACON

    internal fun isCarrierItemType(stack: ItemStack): Boolean =
        if (isRegistered) stack.item is ExosuitCarrierItem
        else !stack.isEmpty && SuitCarrierCodec.readFromStack(stack) != null

    internal fun isCoreItemType(stack: ItemStack): Boolean =
        if (isRegistered) stack.item is SuitCoreItem
        else !stack.isEmpty && stack.get(DataComponents.CUSTOM_DATA)
            ?.copyTag()?.contains(SuitCoreItem.KEY_SUIT_CORE) == true

    internal fun isPartItemType(stack: ItemStack): Boolean =
        if (isRegistered) stack.item is SuitPartItem
        else !stack.isEmpty && stack.get(DataComponents.CUSTOM_DATA)
            ?.copyTag()?.contains(SuitPartItem.KEY_SUIT_PART) == true

    fun register() {
        val carrierKey = ResourceKey.create(Registries.ITEM, EXOSUIT_CARRIER_ID)
        val carrierEquippable = Equippable.builder(EquipmentSlot.CHEST)
            .setSwappable(false)
            .setDispensable(false)
            .build()
        val carrierProps = Item.Properties()
            .setId(carrierKey)
            .stacksTo(1)
            .component(DataComponents.EQUIPPABLE, carrierEquippable)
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

        val coreKey = ResourceKey.create(Registries.ITEM, SUIT_CORE_ID)
        val coreProps = Item.Properties()
            .setId(coreKey)
            .stacksTo(1)
        SUIT_CORE = Registry.register(
            BuiltInRegistries.ITEM,
            coreKey,
            SuitCoreItem(coreProps)
        )

        val partKey = ResourceKey.create(Registries.ITEM, SUIT_PART_ID)
        val partProps = Item.Properties()
            .setId(partKey)
            .stacksTo(16)
        SUIT_PART = Registry.register(
            BuiltInRegistries.ITEM,
            partKey,
            SuitPartItem(partProps)
        )

        val armoryBlockKey = ResourceKey.create(Registries.BLOCK, ARMORY_STATION_ID)
        val armoryBlockProps = BlockBehaviour.Properties.of()
            .setId(armoryBlockKey)
            .mapColor(MapColor.METAL)
            .pushReaction(PushReaction.IMMOVEABLE)
            .strength(3.5f, 6.0f)
        ARMORY_STATION_BLOCK = Registry.register(
            BuiltInRegistries.BLOCK,
            armoryBlockKey,
            ArmoryStationBlock(armoryBlockProps)
        )

        val armoryBeKey = ResourceKey.create(Registries.BLOCK_ENTITY_TYPE, ARMORY_STATION_ID)
        ARMORY_STATION_BLOCK_ENTITY = Registry.register(
            BuiltInRegistries.BLOCK_ENTITY_TYPE,
            armoryBeKey,
            net.fabricmc.fabric.api.`object`.builder.v1.block.entity.FabricBlockEntityTypeBuilder
                .create(::ArmoryStationBlockEntity, ARMORY_STATION_BLOCK)
                .build()
        )
        eu.pb4.polymer.core.api.block.PolymerBlockUtils.registerBlockEntity(ARMORY_STATION_BLOCK_ENTITY)

        val armoryItemKey = ResourceKey.create(Registries.ITEM, ARMORY_STATION_ID)
        val armoryItemProps = Item.Properties()
            .setId(armoryItemKey)
            .useBlockDescriptionPrefix()
            .stacksTo(16)
        ARMORY_STATION_ITEM = Registry.register(
            BuiltInRegistries.ITEM,
            armoryItemKey,
            ArmoryStationBlockItem(ARMORY_STATION_BLOCK, armoryItemProps)
        )

        val starterTerminalBlockKey = ResourceKey.create(Registries.BLOCK, STARTER_CORE_TERMINAL_ID)
        val starterTerminalBlockProps = BlockBehaviour.Properties.of()
            .setId(starterTerminalBlockKey)
            .mapColor(MapColor.DIAMOND)
            .pushReaction(PushReaction.IMMOVEABLE)
            .strength(4.0f, 12.0f)
        STARTER_CORE_TERMINAL_BLOCK = Registry.register(
            BuiltInRegistries.BLOCK,
            starterTerminalBlockKey,
            StarterCoreTerminalBlock(starterTerminalBlockProps)
        )

        val starterTerminalItemKey = ResourceKey.create(Registries.ITEM, STARTER_CORE_TERMINAL_ID)
        val starterTerminalItemProps = Item.Properties()
            .setId(starterTerminalItemKey)
            .useBlockDescriptionPrefix()
            .stacksTo(16)
        STARTER_CORE_TERMINAL_ITEM = Registry.register(
            BuiltInRegistries.ITEM,
            starterTerminalItemKey,
            StarterCoreTerminalBlockItem(STARTER_CORE_TERMINAL_BLOCK, starterTerminalItemProps)
        )

        isRegistered = true

        SuitCoreRuntime.logger.info(
            "Registered Polymer items & blocks: {}, {}, {}, {}, {}, {}",
            EXOSUIT_CARRIER_ID,
            CIPHER_KEY_ID,
            SUIT_CORE_ID,
            SUIT_PART_ID,
            ARMORY_STATION_ID,
            STARTER_CORE_TERMINAL_ID
        )
    }
}
