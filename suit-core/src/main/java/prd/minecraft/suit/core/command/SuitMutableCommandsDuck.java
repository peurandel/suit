package prd.minecraft.suit.core.command;

import com.mojang.brigadier.CommandDispatcher;
import net.minecraft.commands.CommandBuildContext;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;

/**
 * Duck interface implemented by {@code VanillaCommandRegistryMixin} on {@link Commands}
 * to swap the underlying Brigadier dispatcher without reflective field mutation
 * and retain construction context for on-demand vanilla command hot-reloading.
 */
public interface SuitMutableCommandsDuck {
    CommandDispatcher<CommandSourceStack> suitGetDispatcher();

    void suitSetDispatcher(CommandDispatcher<CommandSourceStack> dispatcher);

    CommandBuildContext suitGetBuildContext();

    Commands.CommandSelection suitGetSelection();
}
