package prd.minecraft.suit.exosuit

import eu.pb4.polymer.core.api.item.SimplePolymerItem
import net.fabricmc.fabric.api.networking.v1.context.PacketContext
import net.minecraft.ChatFormatting
import net.minecraft.core.component.DataComponents
import net.minecraft.nbt.CompoundTag
import net.minecraft.network.chat.Component
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.entity.EquipmentSlot
import net.minecraft.world.entity.player.Inventory
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.Items
import net.minecraft.world.item.component.CustomData
import java.util.UUID

/**
 * Physical server-side Cipher Key item (`suit:cipher_key`, projected as `minecraft:trial_key`).
 * Non-consumable authorization token containing [encryptionUuid] inside `CUSTOM_DATA["cipher_key"]`.
 */
class CipherKeyItem(properties: Properties) : SimplePolymerItem(properties, Items.TRIAL_KEY) {

    override fun modifyClientTooltip(
        tooltip: MutableList<Component>,
        stack: ItemStack,
        context: PacketContext
    ) {
        val keyUuid = readEncryptionUuid(stack)
        val shortId = keyUuid?.toString()?.take(8) ?: "UNBOUND"
        tooltip.add(Component.literal("암호화 키 UUID: $shortId").withStyle(ChatFormatting.LIGHT_PURPLE))
        tooltip.add(Component.literal("동일한 암호 UUID의 슈트 기동 권한을 부여합니다. (비소모)").withStyle(ChatFormatting.GRAY))
    }

    companion object {
        const val KEY_COMPOUND: String = "cipher_key"
        const val KEY_ENCRYPTION_UUID: String = "encryption_uuid"

        fun createKeyStack(
            encryptionUuid: UUID,
            displayName: String = "슈트 암호화 키"
        ): ItemStack {
            val stack = ItemStack(SuitItems.CIPHER_KEY, 1)
            stack.set(
                DataComponents.CUSTOM_NAME,
                Component.literal("$displayName [${encryptionUuid.toString().take(8)}]").withStyle(ChatFormatting.LIGHT_PURPLE)
            )
            CustomData.update(DataComponents.CUSTOM_DATA, stack) { tag ->
                val keyTag = CompoundTag().apply {
                    putString(KEY_ENCRYPTION_UUID, encryptionUuid.toString())
                }
                tag.put(KEY_COMPOUND, keyTag)
            }
            return stack
        }

        fun readEncryptionUuid(stack: ItemStack): UUID? {
            if (stack.isEmpty || stack.item !is CipherKeyItem) return null
            val customData = stack.get(DataComponents.CUSTOM_DATA) ?: return null
            val keyTag = customData.copyTag().getCompound(KEY_COMPOUND).orElse(null) ?: return null
            val raw = keyTag.getString(KEY_ENCRYPTION_UUID).orElse("")
            if (raw.isBlank()) return null
            return runCatching { UUID.fromString(raw) }.getOrNull()
        }
    }
}

/**
 * Pure and Minecraft-inventory helpers for cipher key authorization (`INV-CIPHER-KEY`).
 */
object CipherKeyAuthorization {
    fun canOperateSuit(cipher: SuitCipherSlot, heldKeyUuids: Set<UUID>): Boolean {
        val required = cipher.encryptionUuid ?: return true
        return required in heldKeyUuids
    }

    /**
     * Zero-allocation early-exit cipher key check (`O-07`): stops immediately on the first matching
     * `CipherKeyItem` stack without allocating a `HashSet` or scanning remaining inventory slots.
     */
    fun hasMatchingKey(player: ServerPlayer, requiredKeyUuid: UUID): Boolean {
        if (CipherKeyItem.readEncryptionUuid(player.getItemBySlot(EquipmentSlot.OFFHAND)) == requiredKeyUuid) {
            return true
        }
        val carried = player.containerMenu.carried
        if (!carried.isEmpty && CipherKeyItem.readEncryptionUuid(carried) == requiredKeyUuid) {
            return true
        }
        val inventory = player.inventory
        for (slot in 0 until Inventory.INVENTORY_SIZE) {
            val stack = inventory.getItem(slot)
            if (!stack.isEmpty && stack.item is CipherKeyItem && CipherKeyItem.readEncryptionUuid(stack) == requiredKeyUuid) {
                return true
            }
        }
        return false
    }

    fun collectHeldKeyUuids(player: ServerPlayer): Set<UUID> {
        val uuids = HashSet<UUID>(4)
        val inventory = player.inventory
        for (slot in 0 until Inventory.INVENTORY_SIZE) {
            CipherKeyItem.readEncryptionUuid(inventory.getItem(slot))?.let { uuids.add(it) }
        }
        CipherKeyItem.readEncryptionUuid(player.getItemBySlot(EquipmentSlot.OFFHAND))?.let { uuids.add(it) }
        CipherKeyItem.readEncryptionUuid(player.containerMenu.carried)?.let { uuids.add(it) }
        return uuids
    }
}
