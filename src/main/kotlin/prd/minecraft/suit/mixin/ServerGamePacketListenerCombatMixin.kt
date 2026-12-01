package prd.minecraft.suit.mixin

import net.minecraft.network.protocol.game.ServerboundContainerClickPacket
import net.minecraft.network.protocol.game.ServerboundPlayerActionPacket
import net.minecraft.network.protocol.game.ServerboundUseItemOnPacket
import net.minecraft.network.protocol.game.ServerboundUseItemPacket
import net.minecraft.server.level.ServerPlayer
import net.minecraft.server.network.ServerGamePacketListenerImpl
import net.minecraft.world.InteractionHand
import org.spongepowered.asm.mixin.Mixin
import org.spongepowered.asm.mixin.Shadow
import org.spongepowered.asm.mixin.injection.At
import org.spongepowered.asm.mixin.injection.Inject
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo
import prd.minecraft.suit.exosuit.SuitCombatModeController

/**
 * Intercepts server-side player action / right-click / container-click packets for
 * Zero-Inventory-Mutation Combat Mode (`INV-COMBAT-HUD-SAFE`, `REQ-3A1-008`).
 *
 * Strictly filters right-click triggers to [InteractionHand.MAIN_HAND] and suppresses
 * secondary [InteractionHand.OFF_HAND] packets while in Combat Mode to prevent double-firing.
 */
@Mixin(ServerGamePacketListenerImpl::class)
abstract class ServerGamePacketListenerCombatMixin {
    @Shadow
    lateinit var player: ServerPlayer

    @Inject(method = ["handlePlayerAction"], at = [At("HEAD")], cancellable = true)
    private fun suitOnPlayerAction(packet: ServerboundPlayerActionPacket, ci: CallbackInfo) {
        if (packet.action == ServerboundPlayerActionPacket.Action.SWAP_ITEM_WITH_OFFHAND && player.isShiftKeyDown) {
            if (SuitCombatModeController.toggleCombatMode(player)) {
                ci.cancel()
            }
        }
    }

    @Inject(method = ["handleUseItem"], at = [At("HEAD")], cancellable = true)
    private fun suitOnUseItem(packet: ServerboundUseItemPacket, ci: CallbackInfo) {
        if (!SuitCombatModeController.isInCombatMode(player.uuid)) return
        if (packet.hand != InteractionHand.MAIN_HAND) {
            ci.cancel()
            return
        }
        if (SuitCombatModeController.handleCombatRightClick(player)) {
            ci.cancel()
        }
    }

    @Inject(method = ["handleUseItemOn"], at = [At("HEAD")], cancellable = true)
    private fun suitOnUseItemOn(packet: ServerboundUseItemOnPacket, ci: CallbackInfo) {
        if (!SuitCombatModeController.isInCombatMode(player.uuid)) return
        if (packet.hand != InteractionHand.MAIN_HAND) {
            ci.cancel()
            return
        }
        if (SuitCombatModeController.handleCombatRightClick(player)) {
            ci.cancel()
        }
    }

    @Inject(method = ["handleContainerClick"], at = [At("HEAD")])
    private fun suitOnContainerClick(packet: ServerboundContainerClickPacket, ci: CallbackInfo) {
        if (SuitCombatModeController.isInCombatMode(player.uuid)) {
            SuitCombatModeController.exitCombatMode(player, notify = false)
        }
    }
}

