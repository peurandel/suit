package prd.minecraft.suit.core.mixin;

import com.mojang.brigadier.CommandDispatcher;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.server.commands.HelpCommand;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Suppresses vanilla {@link HelpCommand} registration so Suit's {@code /help [topic]} mounts
 * without Brigadier private-field reflection ({@code M-04}, {@code 30-C2}).
 */
@Mixin(HelpCommand.class)
public abstract class HelpCommandMixin {
    @Inject(
        method = "register(Lcom/mojang/brigadier/CommandDispatcher;)V",
        at = @At("HEAD"),
        cancellable = true
    )
    private static void suitSuppressVanillaHelp(
        CommandDispatcher<CommandSourceStack> dispatcher,
        CallbackInfo ci
    ) {
        ci.cancel();
    }
}
