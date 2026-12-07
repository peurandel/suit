package prd.minecraft.suit.exosuit.mixin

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
import prd.minecraft.suit.exosuit.SuitFlightController

/**
 * Intercepts server-side player action / right-click / container-click packets for
 * Zero-Inventory-Mutation Combat Mode (`INV-COMBAT-HUD-SAFE`, `INV-THR-002`, `REQ-3A1-008`).
 *
 * Injects strictly AFTER `PacketUtils.ensureRunningOnSameThread(...)` so all combat,
 * weapon raycast, entity damage, and inventory/hotbar operations execute once on the
 * Minecraft server thread rather than on the Netty I/O thread.
 *
 * Strictly filters right-click triggers to [InteractionHand.MAIN_HAND] and suppresses
 * secondary [InteractionHand.OFF_HAND] packets while in Combat Mode to prevent double-firing.
 */
@Mixin(ServerGamePacketListenerImpl::class)
abstract class ServerGamePacketListenerCombatMixin {
    @Shadow
    lateinit var player: ServerPlayer

    @Shadow
    abstract fun ackBlockChangesUpTo(sequence: Int)

    @Inject(
        method = ["handlePlayerAction"],
        at = [
            At(
                value = "INVOKE",
                target = "Lnet/minecraft/network/protocol/PacketUtils;ensureRunningOnSameThread(Lnet/minecraft/network/protocol/Packet;Lnet/minecraft/network/PacketListener;Lnet/minecraft/server/level/ServerLevel;)V",
                shift = At.Shift.AFTER
            )
        ],
        cancellable = true
    )
    private fun suitOnPlayerAction(packet: ServerboundPlayerActionPacket, ci: CallbackInfo) {
        if (!SuitFlightController.canOperateAsPlayer(player.isSpectator, player.isAlive, player.isDeadOrDying)) {
            if (SuitCombatModeController.isInCombatMode(player.uuid)) {
                SuitCombatModeController.exitCombatMode(player, notify = false)
            }
            return
        }
        if (packet.action == ServerboundPlayerActionPacket.Action.SWAP_ITEM_WITH_OFFHAND && player.isShiftKeyDown) {
            if (SuitCombatModeController.toggleCombatMode(player)) {
                ci.cancel()
            }
            return
        }
        // M-6: Prevent accidental drop, offhand swap, or block-breaking with hidden real hotbar items
        // while the virtual Combat Mode HUD is projected.
        if (SuitCombatModeController.isInCombatMode(player.uuid)) {
            when (packet.action) {
                ServerboundPlayerActionPacket.Action.DROP_ITEM,
                ServerboundPlayerActionPacket.Action.DROP_ALL_ITEMS,
                ServerboundPlayerActionPacket.Action.SWAP_ITEM_WITH_OFFHAND -> {
                    SuitCombatModeController.reprojectVirtualHotbar(player)
                    ci.cancel()
                }
                ServerboundPlayerActionPacket.Action.START_DESTROY_BLOCK -> {
                    SuitCombatModeController.reprojectVirtualHotbar(player)
                    ackBlockChangesUpTo(packet.sequence)
                    ci.cancel()
                }
                else -> Unit
            }
        }
    }

    @Inject(
        method = ["handleUseItem"],
        at = [
            At(
                value = "INVOKE",
                target = "Lnet/minecraft/network/protocol/PacketUtils;ensureRunningOnSameThread(Lnet/minecraft/network/protocol/Packet;Lnet/minecraft/network/PacketListener;Lnet/minecraft/server/level/ServerLevel;)V",
                shift = At.Shift.AFTER
            )
        ],
        cancellable = true
    )
    private fun suitOnUseItem(packet: ServerboundUseItemPacket, ci: CallbackInfo) {
        val currentTick = player.level().server.tickCount
        // M-6: Suppress same-tick follow-up UseItem packets after UseItemOn or Slot-9 Combat Mode exit
        // so weapons cannot double-fire and hidden real items in Slot 9 cannot be consumed on unequip.
        if (SuitCombatModeController.shouldSuppressSameTickUseItem(player.uuid, currentTick)) {
            ackBlockChangesUpTo(packet.sequence)
            ci.cancel()
            return
        }
        if (!SuitCombatModeController.isInCombatMode(player.uuid)) return
        if (!SuitFlightController.canOperateAsPlayer(player.isSpectator, player.isAlive, player.isDeadOrDying)) {
            SuitCombatModeController.exitCombatMode(player, notify = false)
            return
        }
        if (packet.hand != InteractionHand.MAIN_HAND) {
            ackBlockChangesUpTo(packet.sequence)
            ci.cancel()
            return
        }
        SuitCombatModeController.recordCombatRightClickTick(player.uuid, currentTick)
        if (SuitCombatModeController.handleCombatRightClick(player) || !SuitCombatModeController.isInCombatMode(player.uuid)) {
            ackBlockChangesUpTo(packet.sequence)
            ci.cancel()
        }
    }

    @Inject(
        method = ["handleUseItemOn"],
        at = [
            At(
                value = "INVOKE",
                target = "Lnet/minecraft/network/protocol/PacketUtils;ensureRunningOnSameThread(Lnet/minecraft/network/protocol/Packet;Lnet/minecraft/network/PacketListener;Lnet/minecraft/server/level/ServerLevel;)V",
                shift = At.Shift.AFTER
            )
        ],
        cancellable = true
    )
    private fun suitOnUseItemOn(packet: ServerboundUseItemOnPacket, ci: CallbackInfo) {
        if (!SuitCombatModeController.isInCombatMode(player.uuid)) return
        if (!SuitFlightController.canOperateAsPlayer(player.isSpectator, player.isAlive, player.isDeadOrDying)) {
            SuitCombatModeController.exitCombatMode(player, notify = false)
            return
        }
        if (packet.hand != InteractionHand.MAIN_HAND) {
            ackBlockChangesUpTo(packet.sequence)
            ci.cancel()
            return
        }
        val currentTick = player.level().server.tickCount
        SuitCombatModeController.recordCombatRightClickTick(player.uuid, currentTick)
        if (SuitCombatModeController.handleCombatRightClick(player) || !SuitCombatModeController.isInCombatMode(player.uuid)) {
            ackBlockChangesUpTo(packet.sequence)
            ci.cancel()
        }
    }

    @Inject(
        method = ["handleContainerClick"],
        at = [
            At(
                value = "INVOKE",
                target = "Lnet/minecraft/network/protocol/PacketUtils;ensureRunningOnSameThread(Lnet/minecraft/network/protocol/Packet;Lnet/minecraft/network/PacketListener;Lnet/minecraft/server/level/ServerLevel;)V",
                shift = At.Shift.AFTER
            )
        ],
        cancellable = true
    )
    private fun suitOnContainerClick(packet: ServerboundContainerClickPacket, ci: CallbackInfo) {
        if (SuitCombatModeController.isInCombatMode(player.uuid)) {
            // M-6: Cancel the blind click made against projected virtual icons and restore real hotbar first.
            SuitCombatModeController.exitCombatMode(player, notify = false)
            ci.cancel()
        }
    }
}

