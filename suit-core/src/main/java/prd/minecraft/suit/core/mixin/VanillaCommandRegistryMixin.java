package prd.minecraft.suit.core.mixin;

import com.mojang.brigadier.CommandDispatcher;
import net.minecraft.commands.CommandBuildContext;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import prd.minecraft.suit.core.command.SuitMutableCommandsDuck;
import prd.minecraft.suit.core.command.VanillaCommandManager;

@Mixin(Commands.class)
public abstract class VanillaCommandRegistryMixin implements SuitMutableCommandsDuck {
    @Shadow
    @Final
    @Mutable
    private CommandDispatcher<CommandSourceStack> dispatcher;

    @Unique
    private CommandBuildContext suit$buildContext;

    @Unique
    private Commands.CommandSelection suit$selection;

    @Inject(
        method = "<init>(Lnet/minecraft/commands/Commands$CommandSelection;Lnet/minecraft/commands/CommandBuildContext;)V",
        at = @At("RETURN")
    )
    private void suit$onInitCommands(
        Commands.CommandSelection selection,
        CommandBuildContext context,
        CallbackInfo ci
    ) {
        this.suit$selection = selection;
        this.suit$buildContext = context;
        VanillaCommandManager.onCommandsConstructed((Commands) (Object) this);
    }

    @Override
    public CommandDispatcher<CommandSourceStack> suitGetDispatcher() {
        return this.dispatcher;
    }

    @Override
    public void suitSetDispatcher(CommandDispatcher<CommandSourceStack> dispatcher) {
        this.dispatcher = dispatcher;
    }

    @Override
    public CommandBuildContext suitGetBuildContext() {
        return this.suit$buildContext;
    }

    @Override
    public Commands.CommandSelection suitGetSelection() {
        return this.suit$selection;
    }
}
