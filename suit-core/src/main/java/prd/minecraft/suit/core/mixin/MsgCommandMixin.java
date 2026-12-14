package prd.minecraft.suit.core.mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.network.chat.PlayerChatMessage;
import net.minecraft.server.commands.MsgCommand;
import net.minecraft.server.level.ServerPlayer;
import org.spongepowered.asm.mixin.Mixin;
import prd.minecraft.suit.core.chat.ChatAuditRuntime;

import java.util.Collection;

/**
 * Thin-shell Java Mixin wrapping vanilla {@link MsgCommand#sendMessage} to enforce {@code CHAT_MUTE},
 * filter blocked recipients via {@code SocialWhisperFilterPort}, and emit {@code mc_whisper} JSONL audit records
 * (`M-06`).
 */
@Mixin(MsgCommand.class)
public abstract class MsgCommandMixin {
    @WrapMethod(
        method = "sendMessage(Lnet/minecraft/commands/CommandSourceStack;Ljava/util/Collection;Lnet/minecraft/network/chat/PlayerChatMessage;)V"
    )
    private static void suitFilterAndAuditWhisper(
        CommandSourceStack source,
        Collection<ServerPlayer> targets,
        PlayerChatMessage message,
        Operation<Void> original
    ) {
        Collection<ServerPlayer> allowed = ChatAuditRuntime.prepareVanillaWhisper(source, targets, message);
        if (allowed == null || allowed.isEmpty()) {
            return;
        }
        original.call(source, allowed, message);
    }
}
