package prd.minecraft.suit.exosuit.mixin;

import net.minecraft.network.protocol.game.ServerboundContainerClickPacket;
import net.minecraft.network.protocol.game.ServerboundPlayerActionPacket;
import net.minecraft.network.protocol.game.ServerboundUseItemOnPacket;
import net.minecraft.network.protocol.game.ServerboundUseItemPacket;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import prd.minecraft.suit.exosuit.SuitMixinHooks;

/**
 * Intercepts server-side player action / right-click / container-click packets for
 * Zero-Inventory-Mutation Combat Mode (`INV-COMBAT-HUD-SAFE`, `INV-THR-002`, `REQ-3A1-008`).
 *
 * Keeps default priority `1000` so Exosuit Combat Mode runs before `:suit-combat`'s
 * `CombatWeaponInputMixin` (`priority = 1100`). Injects strictly AFTER
 * `PacketUtils.ensureRunningOnSameThread(...)` so all handlers run on the server thread.
 */
@Mixin(ServerGamePacketListenerImpl.class)
public abstract class ServerGamePacketListenerCombatMixin {

    @Shadow
    public ServerPlayer player;

    @Shadow
    public abstract void ackBlockChangesUpTo(int sequence);

    @Inject(
        method = "handlePlayerAction",
        at = @At(
            value = "INVOKE",
            target = "Lnet/minecraft/network/protocol/PacketUtils;ensureRunningOnSameThread(Lnet/minecraft/network/protocol/Packet;Lnet/minecraft/network/PacketListener;Lnet/minecraft/server/level/ServerLevel;)V",
            shift = At.Shift.AFTER
        ),
        cancellable = true
    )
    private void suitOnPlayerAction(ServerboundPlayerActionPacket packet, CallbackInfo ci) {
        ServerboundPlayerActionPacket.Action action = packet.getAction();
        if (SuitMixinHooks.handlePlayerAction(this.player, action)) {
            if (action == ServerboundPlayerActionPacket.Action.START_DESTROY_BLOCK
                || action == ServerboundPlayerActionPacket.Action.ABORT_DESTROY_BLOCK
                || action == ServerboundPlayerActionPacket.Action.STOP_DESTROY_BLOCK) {
                this.ackBlockChangesUpTo(packet.getSequence());
            }
            ci.cancel();
        }
    }

    @Inject(
        method = "handleUseItem",
        at = @At(
            value = "INVOKE",
            target = "Lnet/minecraft/network/protocol/PacketUtils;ensureRunningOnSameThread(Lnet/minecraft/network/protocol/Packet;Lnet/minecraft/network/PacketListener;Lnet/minecraft/server/level/ServerLevel;)V",
            shift = At.Shift.AFTER
        ),
        cancellable = true
    )
    private void suitOnUseItem(ServerboundUseItemPacket packet, CallbackInfo ci) {
        if (SuitMixinHooks.handleUseItem(this.player, packet.hand())) {
            this.ackBlockChangesUpTo(packet.sequence());
            ci.cancel();
        }
    }

    @Inject(
        method = "handleUseItemOn",
        at = @At(
            value = "INVOKE",
            target = "Lnet/minecraft/network/protocol/PacketUtils;ensureRunningOnSameThread(Lnet/minecraft/network/protocol/Packet;Lnet/minecraft/network/PacketListener;Lnet/minecraft/server/level/ServerLevel;)V",
            shift = At.Shift.AFTER
        ),
        cancellable = true
    )
    private void suitOnUseItemOn(ServerboundUseItemOnPacket packet, CallbackInfo ci) {
        if (SuitMixinHooks.handleUseItemOn(this.player, packet.hand())) {
            this.ackBlockChangesUpTo(packet.sequence());
            ci.cancel();
        }
    }

    @Inject(
        method = "handleContainerClick",
        at = @At(
            value = "INVOKE",
            target = "Lnet/minecraft/network/protocol/PacketUtils;ensureRunningOnSameThread(Lnet/minecraft/network/protocol/Packet;Lnet/minecraft/network/PacketListener;Lnet/minecraft/server/level/ServerLevel;)V",
            shift = At.Shift.AFTER
        ),
        cancellable = true
    )
    private void suitOnContainerClick(ServerboundContainerClickPacket packet, CallbackInfo ci) {
        if (SuitMixinHooks.handleContainerClick(this.player)) {
            ci.cancel();
        }
    }
}
