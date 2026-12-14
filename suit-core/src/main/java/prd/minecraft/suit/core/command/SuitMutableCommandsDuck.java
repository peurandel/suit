package prd.minecraft.suit.core.command;

import com.mojang.brigadier.CommandDispatcher;
import net.minecraft.commands.CommandBuildContext;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;

/**
 * Duck interface implemented by {@code VanillaCommandRegistryMixin} on {@link Commands}
 * to expose the underlying Brigadier dispatcher and retain construction context for
 * on-demand in-place vanilla command hot-reloading (`INV-VCM-001`, `H-05`).
 */
public interface SuitMutableCommandsDuck {
    CommandDispatcher<CommandSourceStack> suitGetDispatcher();

    CommandBuildContext suitGetBuildContext();

    Commands.CommandSelection suitGetSelection();
}
