package prd.minecraft.suit.exosuit.mixin

import net.minecraft.ChatFormatting
import net.minecraft.network.chat.Component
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
import prd.minecraft.suit.exosuit.CipherKeyAuthorization
import prd.minecraft.suit.exosuit.ExosuitCarrierItem
import prd.minecraft.suit.exosuit.SuitCarrierCodec
import prd.minecraft.suit.exosuit.SuitFlightController

/**
 * Intercepts vanilla right-click equipment swapping (`Equippable.swapWithEquipmentSlot`):
 * 1) H-2 / H-5: Prevents right-clicking a vanilla chestplate (e.g. leather chestplate with `swappable=true`)
 *    to hot-swap an actively worn `ExosuitCarrierItem` during combat lock or mid-air flight.
 * 2) C-1 defense-in-depth: Blocks swapping in an encrypted `ExosuitCarrierItem` without a matching key.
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
            if (!SuitFlightController.checkUnequipAllowed(serverPlayer, notify = true)) {
                cir.returnValue = InteractionResult.FAIL
                return
            }
        }

        if (ExosuitCarrierItem.isActiveSuitStack(heldStack)) {
            val carrier = SuitCarrierCodec.readActiveFromStack(heldStack)
            if (carrier != null && carrier.cipher.isEncrypted) {
                val heldKeys = CipherKeyAuthorization.collectHeldKeyUuids(serverPlayer)
                if (!ExosuitCarrierItem.canPlayerEquipCarrier(carrier, heldKeys)) {
                    val shortKey = carrier.cipher.encryptionUuid.toString().take(8)
                    serverPlayer.sendOverlayMessage(
                        Component.literal("[${carrier.identity.displayName}] 암호 잠금: 키 [$shortKey] 없이는 착용할 수 없습니다.")
                            .withStyle(ChatFormatting.RED)
                    )
                    cir.returnValue = InteractionResult.FAIL
                    return
                }
            }
        }
    }
}
