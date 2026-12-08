package prd.minecraft.suit.exosuit.mixin

import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.InteractionResult
import net.minecraft.world.entity.EquipmentSlot
import net.minecraft.world.entity.player.Player
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.equipment.Equippable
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
 * Intercepts vanilla right-click equipment swapping (`Equippable.swapWithEquipmentSlot`):
 * 1) H-2 / H-5: Prevents right-clicking a vanilla chestplate (e.g. leather chestplate with `swappable=true`)
 *    to hot-swap an actively worn `ExosuitCarrierItem` during combat lock or mid-air flight.
 * 2) C-1 defense-in-depth: Blocks swapping in an encrypted `ExosuitCarrierItem` without a matching key.
 * 3) BK-031: Clears `authorized_wearer_uuid` on a swapped-out carrier right before vanilla `copyAndClear()`.
 */
@Mixin(Equippable::class)
abstract class EquippableSwapMixin {
    @Shadow
    @Final
    private lateinit var slot: EquipmentSlot

    @Inject(method = ["swapWithEquipmentSlot"], at = [At("HEAD")], cancellable = true)
    private fun suitGuardEquipmentSwap(
        heldStack: ItemStack,
        player: Player,
        cir: CallbackInfoReturnable<InteractionResult>
    ) {
        if (slot != EquipmentSlot.CHEST) return
        val serverPlayer = player as? ServerPlayer ?: return

        val wornChest = serverPlayer.getItemBySlot(EquipmentSlot.CHEST)
        if (ExosuitCarrierItem.isActiveSuitStack(wornChest)) {
            val wornCarrier = SuitCarrierCodec.readActiveFromStack(wornChest)
            if (wornCarrier != null && !SuitDeploymentController.checkEquipOrUnequipForPlayer(serverPlayer, wornCarrier, notify = true)) {
                cir.returnValue = InteractionResult.FAIL
                return
            }
            if (!SuitFlightController.checkUnequipAllowed(serverPlayer, notify = true)) {
                cir.returnValue = InteractionResult.FAIL
                return
            }
        }

        if (ExosuitCarrierItem.isActiveSuitStack(heldStack)) {
            val carrier = SuitCarrierCodec.readActiveFromStack(heldStack)
            if (carrier != null && !SuitDeploymentController.checkEquipOrUnequipForPlayer(serverPlayer, carrier, notify = true)) {
                cir.returnValue = InteractionResult.FAIL
                return
            }
        }
    }

    // Runs only on server after all vanilla & HEAD denial checks pass, and before copyAndClear() empties wornChest (both count <= 1 and > 1).
    @Inject(
        method = ["swapWithEquipmentSlot"],
        at = [At(
            value = "INVOKE",
            target = "Lnet/minecraft/world/entity/player/Player;awardStat(Lnet/minecraft/stats/Stat;)V"
        )]
    )
    private fun suitClearAuthorizedWearerBeforeSwap(
        heldStack: ItemStack,
        player: Player,
        cir: CallbackInfoReturnable<InteractionResult>
    ) {
        if (slot != EquipmentSlot.CHEST) return
        val serverPlayer = player as? ServerPlayer ?: return
        val wornChest = serverPlayer.getItemBySlot(EquipmentSlot.CHEST)
        if (ExosuitCarrierItem.isActiveSuitStack(wornChest)) {
            SuitCarrierCodec.clearAuthorizedWearerUuid(wornChest)
        }
    }
}
