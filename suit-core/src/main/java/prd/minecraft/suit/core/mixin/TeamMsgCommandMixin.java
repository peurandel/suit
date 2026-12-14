package prd.minecraft.suit.core.mixin;

import net.minecraft.commands.CommandSourceStack;
import net.minecraft.network.chat.PlayerChatMessage;
import net.minecraft.server.commands.TeamMsgCommand;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.scores.PlayerTeam;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import prd.minecraft.suit.core.chat.ChatAuditRuntime;

import java.util.List;

/**
 * Thin-shell Java Mixin intercepting vanilla {@link TeamMsgCommand#sendMessage} so hot-reloaded
 * {@code /teammsg} ({@code /tm}) enforces {@code CHAT_MUTE} and records {@code mc_teammsg}
 * JSONL audit entries (`H-07`).
 */
@Mixin(TeamMsgCommand.class)
public abstract class TeamMsgCommandMixin {
    @Inject(
        method = "sendMessage(Lnet/minecraft/commands/CommandSourceStack;Lnet/minecraft/world/entity/Entity;Lnet/minecraft/world/scores/PlayerTeam;Ljava/util/List;Lnet/minecraft/network/chat/PlayerChatMessage;)V",
        at = @At("HEAD"),
        cancellable = true
    )
    private static void suitAuditAndGuardTeamMsg(
        CommandSourceStack source,
        Entity senderEntity,
        PlayerTeam team,
        List<ServerPlayer> targets,
        PlayerChatMessage message,
        CallbackInfo ci
    ) {
        if (!ChatAuditRuntime.onVanillaTeamMsg(source, team, targets, message)) {
            ci.cancel();
        }
    }
}
