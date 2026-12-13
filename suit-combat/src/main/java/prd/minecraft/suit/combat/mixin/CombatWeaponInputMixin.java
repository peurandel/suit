package prd.minecraft.suit.combat.mixin;

import net.minecraft.network.protocol.game.ServerboundAttackPacket;
import net.minecraft.network.protocol.game.ServerboundPlayerActionPacket;
import net.minecraft.network.protocol.game.ServerboundPunchPacket;
import net.minecraft.network.protocol.game.ServerboundUseItemOnPacket;
import net.minecraft.network.protocol.game.ServerboundUseItemPacket;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import prd.minecraft.suit.combat.CombatWorldRuntime;

/**
 * Server-thread packet input interceptor for handheld SF Polymer weapons (`ADR-023` §6.2).
 *
 * Uses priority `1100` so `:suit-exosuit`'s `ServerGamePacketListenerCombatMixin` (default priority `1000`)
 * intercepts and cancels Exosuit Combat Mode packets first (`Shift+F` and virtual hotbar protection intact).
 * Written in Java to avoid Kotlin companion static-field Mixin startup crashes.
 */
@Mixin(value = ServerGamePacketListenerImpl.class, priority = 1100)
public abstract class CombatWeaponInputMixin {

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
    private void suitCombatOnPlayerAction(ServerboundPlayerActionPacket packet, CallbackInfo ci) {
        if (CombatWorldRuntime.handlePlayerActionPacket(this.player, packet.getAction())) {
            if (packet.getAction() == ServerboundPlayerActionPacket.Action.START_DESTROY_BLOCK) {
                this.ackBlockChangesUpTo(packet.getSequence());
            }
            ci.cancel();
        }
    }

    @Inject(
        method = "handlePunch",
        at = @At(
            value = "INVOKE",
            target = "Lnet/minecraft/network/protocol/PacketUtils;ensureRunningOnSameThread(Lnet/minecraft/network/protocol/Packet;Lnet/minecraft/network/PacketListener;Lnet/minecraft/server/level/ServerLevel;)V",
            shift = At.Shift.AFTER
        ),
        cancellable = true
    )
    private void suitCombatOnPunch(ServerboundPunchPacket packet, CallbackInfo ci) {
        if (CombatWorldRuntime.handleLeftClickPacket(this.player)) {
            ci.cancel();
        }
    }

    @Inject(
        method = "handleAttack",
        at = @At(
            value = "INVOKE",
            target = "Lnet/minecraft/network/protocol/PacketUtils;ensureRunningOnSameThread(Lnet/minecraft/network/protocol/Packet;Lnet/minecraft/network/PacketListener;Lnet/minecraft/server/level/ServerLevel;)V",
            shift = At.Shift.AFTER
        ),
        cancellable = true
    )
    private void suitCombatOnAttack(ServerboundAttackPacket packet, CallbackInfo ci) {
        if (CombatWorldRuntime.handleLeftClickPacket(this.player)) {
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
    private void suitCombatOnUseItem(ServerboundUseItemPacket packet, CallbackInfo ci) {
        if (CombatWorldRuntime.handleUseItemPacket(this.player, packet.hand())) {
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
    private void suitCombatOnUseItemOn(ServerboundUseItemOnPacket packet, CallbackInfo ci) {
        if (CombatWorldRuntime.handleUseItemPacket(this.player, packet.hand())) {
            this.ackBlockChangesUpTo(packet.sequence());
            ci.cancel();
        }
    }
}
