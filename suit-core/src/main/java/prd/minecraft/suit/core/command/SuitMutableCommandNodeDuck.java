package prd.minecraft.suit.core.command;

/**
 * Duck interface implemented by {@code BrigadierCommandNodeMixin} on Brigadier's {@code CommandNode}
 * so {@code VanillaCommandManager} can remove root command subtrees in-place without reflection
 * and without replacing the {@code CommandDispatcher} instance (`INV-VCM-001`, `H-05`).
 */
public interface SuitMutableCommandNodeDuck {
    boolean suitRemoveChild(String name);
}
