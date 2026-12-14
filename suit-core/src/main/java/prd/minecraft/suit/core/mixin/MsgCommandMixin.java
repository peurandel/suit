package prd.minecraft.suit.core.mixin;

import net.minecraft.commands.CommandSourceStack;
import net.minecraft.network.chat.PlayerChatMessage;
import net.minecraft.server.commands.MsgCommand;
import net.minecraft.server.level.ServerPlayer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import prd.minecraft.suit.core.chat.ChatAuditRuntime;

import java.util.Collection;

/**
 * Thin-shell Java Mixin intercepting vanilla {@link MsgCommand#sendMessage} to enforce {@code CHAT_MUTE}
 * on whispers ({@code /msg}, {@code /tell}, {@code /w}) and emit {@code mc_whisper} JSONL audit records.
 */
@Mixin(MsgCommand.class)
public abstract class MsgCommandMixin {
    @Inject(
        method = "sendMessage(Lnet/minecraft/commands/CommandSourceStack;Ljava/util/Collection;Lnet/minecraft/network/chat/PlayerChatMessage;)V",
        at = @At("HEAD"),
        cancellable = true
    )
    private static void suitAuditAndGuardWhisper(
        CommandSourceStack source,
        Collection<ServerPlayer> targets,
        PlayerChatMessage message,
        CallbackInfo ci
    ) {
        if (!ChatAuditRuntime.onVanillaWhisper(source, targets, message)) {
            ci.cancel();
        }
    }
}
