package prd.minecraft.suit.mixin

import net.minecraft.ChatFormatting
import net.minecraft.network.chat.Component
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.entity.LivingEntity
import net.minecraft.world.inventory.ArmorSlot
import net.minecraft.world.item.ItemStack
import org.spongepowered.asm.mixin.Final
import org.spongepowered.asm.mixin.Mixin
import org.spongepowered.asm.mixin.Shadow
import org.spongepowered.asm.mixin.injection.At
import org.spongepowered.asm.mixin.injection.Inject
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable
import prd.minecraft.suit.exosuit.CipherKeyAuthorization
import prd.minecraft.suit.exosuit.ExosuitCarrierItem
import prd.minecraft.suit.exosuit.SuitCarrierCodec

/**
 * Blocks unauthorized players from dragging or shift-clicking an encrypted `ExosuitCarrierItem`
 * into the armor slot (`INV-CIPHER-KEY`, C-1).
 */
@Mixin(ArmorSlot::class)
abstract class ArmorSlotCipherMixin {
    @Shadow
    @Final
    private lateinit var owner: LivingEntity

    @Inject(method = ["mayPlace"], at = [At("HEAD")], cancellable = true)
    private fun suitBlockUnauthorizedEncryptedEquip(
        stack: ItemStack,
        cir: CallbackInfoReturnable<Boolean>
    ) {
        val serverPlayer = owner as? ServerPlayer ?: return
        if (!ExosuitCarrierItem.isActiveSuitStack(stack)) return
        val carrier = SuitCarrierCodec.readActiveFromStack(stack) ?: return
        if (!carrier.cipher.isEncrypted) return

        val heldKeys = CipherKeyAuthorization.collectHeldKeyUuids(serverPlayer)
        if (!ExosuitCarrierItem.canPlayerEquipCarrier(carrier, heldKeys)) {
            val shortKey = carrier.cipher.encryptionUuid.toString().take(8)
            serverPlayer.sendOverlayMessage(
                Component.literal("[${carrier.identity.displayName}] 암호 잠금: 키 [$shortKey] 없이는 착용할 수 없습니다.")
                    .withStyle(ChatFormatting.RED)
            )
            cir.returnValue = false
        }
    }
}
