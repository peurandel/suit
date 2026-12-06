package prd.minecraft.suit.exosuit.mixin

import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.entity.EquipmentSlot
import net.minecraft.world.entity.LivingEntity
import net.minecraft.world.entity.player.Player
import net.minecraft.world.inventory.ArmorSlot
import net.minecraft.world.inventory.Slot
import net.minecraft.world.item.ItemStack
import org.spongepowered.asm.mixin.Final
import org.spongepowered.asm.mixin.Mixin
import org.spongepowered.asm.mixin.Shadow
import org.spongepowered.asm.mixin.injection.At
import org.spongepowered.asm.mixin.injection.Inject
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable
import prd.minecraft.suit.exosuit.ExosuitCarrierItem
import prd.minecraft.suit.exosuit.SuitCarrierCodec
import prd.minecraft.suit.exosuit.SuitDeploymentController
import prd.minecraft.suit.exosuit.SuitFlightController

/**
 * Guards armor slot placement and removal for `ExosuitCarrierItem`:
 * - `mayPlace`: Blocks unauthorized players from dragging or shift-clicking an encrypted carrier
 *   into the armor slot (`INV-CIPHER-KEY`, C-1).
 * - `mayPickup`: Blocks removing an actively worn carrier during combat lock or mid-air flight
 *   (`H-2`, `H-5`).
 */
@Mixin(ArmorSlot::class)
abstract class ArmorSlotCipherMixin {
    @Shadow
    @Final
    private lateinit var owner: LivingEntity

    @Shadow
    @Final
    private lateinit var slot: EquipmentSlot

    @Inject(method = ["mayPlace"], at = [At("HEAD")], cancellable = true)
    private fun suitBlockUnauthorizedEncryptedEquip(
        stack: ItemStack,
        cir: CallbackInfoReturnable<Boolean>
    ) {
        val serverPlayer = owner as? ServerPlayer ?: return
        if (!ExosuitCarrierItem.isActiveSuitStack(stack)) return
        val carrier = SuitCarrierCodec.readActiveFromStack(stack) ?: return
        if (!SuitDeploymentController.checkEquipOrUnequipForPlayer(serverPlayer, carrier, notify = true)) {
            cir.returnValue = false
        }
    }

    @Inject(method = ["mayPickup"], at = [At("HEAD")], cancellable = true)
    private fun suitBlockUnequipDuringCombatOrMidAir(
        player: Player,
        cir: CallbackInfoReturnable<Boolean>
    ) {
        if (slot != EquipmentSlot.CHEST) return
        val serverPlayer = player as? ServerPlayer ?: return
        val currentStack = (this as Any as Slot).item
        if (!ExosuitCarrierItem.isActiveSuitStack(currentStack)) return

        val carrier = SuitCarrierCodec.readActiveFromStack(currentStack)
        if (carrier != null && !SuitDeploymentController.checkEquipOrUnequipForPlayer(serverPlayer, carrier, notify = true)) {
            cir.returnValue = false
            return
        }
        if (!SuitFlightController.checkUnequipAllowed(serverPlayer, notify = true)) {
            cir.returnValue = false
        }
    }

    @org.spongepowered.asm.mixin.injection.Inject(method = ["setByPlayer"], at = [At("TAIL")])
    private fun suitClearAuthorizedWearerOnExplicitUnequip(
        newStack: ItemStack,
        oldStack: ItemStack,
        ci: org.spongepowered.asm.mixin.injection.callback.CallbackInfo
    ) {
        if (slot != EquipmentSlot.CHEST) return
        if (owner !is ServerPlayer) return
        if (!oldStack.isEmpty && oldStack !== newStack && ExosuitCarrierItem.isActiveSuitStack(oldStack)) {
            SuitCarrierCodec.clearAuthorizedWearerUuid(oldStack)
        }
    }
}
