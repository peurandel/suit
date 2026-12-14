package prd.minecraft.suit.core.mixin;

import com.mojang.brigadier.tree.ArgumentCommandNode;
import com.mojang.brigadier.tree.CommandNode;
import com.mojang.brigadier.tree.LiteralCommandNode;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import prd.minecraft.suit.core.command.SuitMutableCommandNodeDuck;

import java.util.Map;

/**
 * Exposes non-reflective in-place child node removal on Brigadier {@link CommandNode} so
 * {@code VanillaCommandManager} can unload/hot-reload commands while preserving {@code CommandDispatcher}
 * identity across external mods and root redirects (`INV-VCM-001`, `H-05`).
 */
@Mixin(CommandNode.class)
public abstract class BrigadierCommandNodeMixin<S> implements SuitMutableCommandNodeDuck {
    @Shadow
    @Final
    private Map<String, CommandNode<S>> children;

    @Shadow
    @Final
    private Map<String, LiteralCommandNode<S>> literals;

    @Shadow
    @Final
    private Map<String, ArgumentCommandNode<S, ?>> arguments;

    @Override
    public boolean suitRemoveChild(String name) {
        if (name == null) {
            return false;
        }
        boolean removedChild = this.children.remove(name) != null;
        boolean removedLiteral = this.literals.remove(name) != null;
        boolean removedArg = this.arguments.remove(name) != null;
        return removedChild || removedLiteral || removedArg;
    }
}
