package prd.minecraft.suit.exosuit

import net.minecraft.network.protocol.game.ServerboundPlayerActionPacket
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.InteractionHand
import net.minecraft.world.entity.EquipmentSlot
import net.minecraft.world.entity.LivingEntity
import net.minecraft.world.entity.player.Inventory
import net.minecraft.world.entity.player.Player
import net.minecraft.world.item.ItemStack

/**
 * Thin `@JvmStatic` delegation hooks called by `:suit-exosuit` Java Mixins (`M-01`, `M-05`).
 */
object SuitMixinHooks {

    @JvmStatic
    fun allowArmorSlotPlace(owner: LivingEntity, stack: ItemStack): Boolean {
        val serverPlayer = owner as? ServerPlayer ?: return true
        return canEquipSuitStack(serverPlayer, stack)
    }

    @JvmStatic
    fun allowChestUnequip(player: Player, currentStack: ItemStack): Boolean {
        val serverPlayer = player as? ServerPlayer ?: return true
        return canUnequipChestStack(serverPlayer, currentStack)
    }

    @JvmStatic
    fun onArmorSlotSetByPlayer(slot: EquipmentSlot, owner: LivingEntity, newStack: ItemStack, oldStack: ItemStack) {
        if (slot != EquipmentSlot.CHEST || owner !is ServerPlayer) return
        if (!oldStack.isEmpty && oldStack !== newStack) {
            val unequippedSuitUuid = SuitCarrierCodec.readActiveFromStack(oldStack)?.identity?.suitUuid
            clearAuthorizedWearerIfActive(oldStack)
            if (unequippedSuitUuid != null &&
                SuitCarrierCodec.readActiveFromStack(newStack)?.identity?.suitUuid != unequippedSuitUuid
            ) {
                for (i in 0 until Inventory.INVENTORY_SIZE) {
                    val invStack = owner.inventory.getItem(i)
                    if (!invStack.isEmpty &&
                        invStack !== newStack &&
                        invStack !== oldStack &&
                        SuitCarrierCodec.readActiveFromStack(invStack)?.identity?.suitUuid == unequippedSuitUuid
                    ) {
                        SuitCarrierCodec.clearAuthorizedWearerUuid(invStack)
                    }
                }
                val offhand = owner.offhandItem
                if (!offhand.isEmpty &&
                    offhand !== newStack &&
                    offhand !== oldStack &&
                    SuitCarrierCodec.readActiveFromStack(offhand)?.identity?.suitUuid == unequippedSuitUuid
                ) {
                    SuitCarrierCodec.clearAuthorizedWearerUuid(offhand)
                }
                val carried = owner.containerMenu.carried
                if (!carried.isEmpty &&
                    carried !== newStack &&
                    carried !== oldStack &&
                    SuitCarrierCodec.readActiveFromStack(carried)?.identity?.suitUuid == unequippedSuitUuid
                ) {
                    SuitCarrierCodec.clearAuthorizedWearerUuid(carried)
                }
            }
        }
        if (!newStack.isEmpty && newStack !== oldStack && ExosuitCarrierItem.isActiveSuitStack(newStack)) {
            val carrier = SuitCarrierCodec.readActiveFromStack(newStack)
            if (carrier != null &&
                carrier.cipher.isEncrypted &&
                carrier.authorizedWearerUuid != owner.uuid &&
                CipherKeyAuthorization.canOperateSuit(carrier.cipher, CipherKeyAuthorization.collectHeldKeyUuids(owner))
            ) {
                SuitCarrierCodec.setAuthorizedWearerUuid(newStack, owner.uuid)
            }
        }
    }

    @JvmStatic
    fun allowEquipmentSwap(slot: EquipmentSlot, heldStack: ItemStack, player: Player): Boolean {
        if (slot != EquipmentSlot.CHEST) return true
        val serverPlayer = player as? ServerPlayer ?: return true
        val wornChest = serverPlayer.getItemBySlot(EquipmentSlot.CHEST)
        if (!canUnequipChestStack(serverPlayer, wornChest)) return false
        return canEquipSuitStack(serverPlayer, heldStack)
    }

    @JvmStatic
    fun clearAuthorizedWearerBeforeSwap(slot: EquipmentSlot, player: Player) {
        if (slot != EquipmentSlot.CHEST) return
        val serverPlayer = player as? ServerPlayer ?: return
        clearAuthorizedWearerIfActive(serverPlayer.getItemBySlot(EquipmentSlot.CHEST))
    }

    @JvmStatic
    fun handlePlayerAction(player: ServerPlayer, action: ServerboundPlayerActionPacket.Action): Boolean {
        if (!SuitFlightController.canOperateAsPlayer(player.isSpectator, player.isAlive, player.isDeadOrDying)) {
            if (SuitCombatModeController.isInCombatMode(player.uuid)) {
                SuitCombatModeController.exitCombatMode(player, notify = false)
            }
            return false
        }
        if (action == ServerboundPlayerActionPacket.Action.SWAP_ITEM_WITH_OFFHAND && player.isShiftKeyDown) {
            return SuitCombatModeController.toggleCombatMode(player)
        }
        // M-6: Prevent accidental drop, offhand swap, or block-breaking with hidden real hotbar items
        // while the virtual Combat Mode HUD is projected.
        if (SuitCombatModeController.isInCombatMode(player.uuid)) {
            return when (action) {
                ServerboundPlayerActionPacket.Action.DROP_ITEM,
                ServerboundPlayerActionPacket.Action.DROP_ALL_ITEMS,
                ServerboundPlayerActionPacket.Action.SWAP_ITEM_WITH_OFFHAND,
                ServerboundPlayerActionPacket.Action.START_DESTROY_BLOCK,
                ServerboundPlayerActionPacket.Action.STOP_DESTROY_BLOCK,
                ServerboundPlayerActionPacket.Action.RELEASE_USE_ITEM,
                ServerboundPlayerActionPacket.Action.STAB -> {
                    SuitCombatModeController.reprojectVirtualHotbar(player)
                    true
                }
                else -> false
            }
        }
        return false
    }

    @JvmStatic
    fun handleUseItem(player: ServerPlayer, hand: InteractionHand): Boolean {
        val currentTick = player.level().server.tickCount
        // M-6: Suppress same-tick follow-up UseItem packets after UseItemOn or Slot-9 Combat Mode exit
        // so weapons cannot double-fire and hidden real items in Slot 9 cannot be consumed on unequip.
        if (SuitCombatModeController.shouldSuppressSameTickUseItem(player.uuid, currentTick)) {
            return true
        }
        return handleCombatRightClickPacket(player, hand, currentTick)
    }

    @JvmStatic
    fun handleUseItemOn(player: ServerPlayer, hand: InteractionHand): Boolean {
        val currentTick = player.level().server.tickCount
        if (SuitCombatModeController.shouldSuppressSameTickUseItem(player.uuid, currentTick)) {
            return true
        }
        if (!SuitCombatModeController.isInCombatMode(player.uuid)) return false
        return handleCombatRightClickPacket(player, hand, currentTick)
    }

    @JvmStatic
    fun handleContainerClick(player: ServerPlayer): Boolean {
        if (!SuitCombatModeController.isInCombatMode(player.uuid)) return false
        // M-6: Cancel the blind click made against projected virtual icons and restore real hotbar first.
        SuitCombatModeController.exitCombatMode(player, notify = false)
        return true
    }

    private fun canEquipSuitStack(player: ServerPlayer, stack: ItemStack): Boolean {
        if (!ExosuitCarrierItem.isActiveSuitStack(stack)) return true
        val carrier = SuitCarrierCodec.readActiveFromStack(stack) ?: return true
        return SuitDeploymentController.checkEquipOrUnequipForPlayer(player, carrier, notify = true)
    }

    private fun canUnequipChestStack(player: ServerPlayer, stack: ItemStack): Boolean {
        if (!ExosuitCarrierItem.isActiveSuitStack(stack)) return true
        val carrier = SuitCarrierCodec.readActiveFromStack(stack)
        if (carrier != null && !SuitDeploymentController.checkEquipOrUnequipForPlayer(player, carrier, notify = true)) {
            return false
        }
        return SuitFlightController.checkUnequipAllowed(player, notify = true)
    }

    private fun clearAuthorizedWearerIfActive(stack: ItemStack) {
        if (ExosuitCarrierItem.isActiveSuitStack(stack)) {
            SuitCarrierCodec.clearAuthorizedWearerUuid(stack)
        }
    }

    private fun handleCombatRightClickPacket(player: ServerPlayer, hand: InteractionHand, currentTick: Int): Boolean {
        if (!SuitCombatModeController.isInCombatMode(player.uuid)) return false
        if (!SuitFlightController.canOperateAsPlayer(player.isSpectator, player.isAlive, player.isDeadOrDying)) {
            SuitCombatModeController.exitCombatMode(player, notify = false)
            return false
        }
        if (hand != InteractionHand.MAIN_HAND) return true
        SuitCombatModeController.recordCombatRightClickTick(player.uuid, currentTick)
        return SuitCombatModeController.handleCombatRightClick(player) || !SuitCombatModeController.isInCombatMode(player.uuid)
    }
}
