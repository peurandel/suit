package prd.minecraft.suit.core.command

import com.mojang.brigadier.CommandDispatcher
import com.mojang.brigadier.StringReader
import com.mojang.brigadier.tree.CommandNode
import com.mojang.brigadier.tree.RootCommandNode
import net.minecraft.SharedConstants
import net.minecraft.commands.CommandSourceStack
import net.minecraft.commands.Commands
import net.minecraft.server.Bootstrap
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test

class VanillaCommandManagerUnitTest {
    private class TestMutableRootCommandNode : RootCommandNode<CommandSourceStack>(), SuitMutableCommandNodeDuck {
        private val managedChildren = LinkedHashMap<String, CommandNode<CommandSourceStack>>()

        override fun addChild(node: CommandNode<CommandSourceStack>) {
            managedChildren[node.name] = node
        }

        override fun getChild(name: String): CommandNode<CommandSourceStack>? = managedChildren[name]

        override fun getChildren(): Collection<CommandNode<CommandSourceStack>> = managedChildren.values

        override fun getRelevantNodes(input: StringReader): Collection<CommandNode<CommandSourceStack>> {
            val cursor = input.cursor
            while (input.canRead() && input.peek() != ' ') {
                input.skip()
            }
            val text = input.string.substring(cursor, input.cursor)
            input.cursor = cursor
            return managedChildren[text]?.let(::listOf) ?: emptyList()
        }

        override fun suitRemoveChild(name: String): Boolean = managedChildren.remove(name) != null
    }

    companion object {
        @JvmStatic
        @BeforeAll
        fun bootstrapMinecraft() {
            SharedConstants.tryDetectVersion()
            Bootstrap.bootStrap()
        }
    }

    @Test
    fun `catalog has 45 managed commands, 27 default disabled, 18 default enabled, zero core overlap, and matches V3 SQL seed`() {
        assertEquals(45, VanillaCommandManager.ALL_COMMANDS.size)
        assertEquals(27, VanillaCommandManager.DEFAULT_DISABLED_NAMES.size)
        assertEquals(18, VanillaCommandManager.ALL_COMMANDS.count { !it.defaultDisabled })

        val seenLiterals = hashSetOf<String>()
        for (cmd in VanillaCommandManager.ALL_COMMANDS) {
            for (lit in cmd.allLiterals) {
                val lower = lit.lowercase()
                assertTrue(seenLiterals.add(lower), "Duplicate literal $lower in managed catalog")
                assertFalse(
                    lower in VanillaCommandManager.PROTECTED_CORE_COMMANDS,
                    "Managed literal $lower overlaps PROTECTED_CORE_COMMANDS"
                )
            }
        }

        val expectedCsv =
            "advancement,bossbar,chase,compute,data,datapack,debug,dialog,execute,function,jfr,loot,me,perf,random,recipe,return,schedule,scoreboard,stopwatch,swing,tag,team,teammsg,tick,trigger,waypoint"
        assertEquals(expectedCsv, VanillaCommandManager.DEFAULT_DISABLED_CSV)
        assertEquals(
            VanillaCommandManager.DEFAULT_DISABLED_NAMES,
            VanillaCommandManager.parseDisabledParam(expectedCsv)
        )
    }

    @Test
    fun `parseDisabledParam, encodeDisabledParam, validateDisabledParamValue, and CommandSelection availability normalize aliases and reject unsafe tokens`() {
        assertEquals(emptySet<String>(), VanillaCommandManager.parseDisabledParam("none"))
        assertEquals(emptySet<String>(), VanillaCommandManager.parseDisabledParam("  NONE "))
        assertEquals(emptySet<String>(), VanillaCommandManager.parseDisabledParam(""))
        assertEquals(
            setOf("teammsg", "experience", "execute", "me"),
            VanillaCommandManager.parseDisabledParam("tm, XP , execute, me")
        )
        assertEquals("none", VanillaCommandManager.encodeDisabledParam(emptyList()))
        assertEquals("execute,me,teammsg", VanillaCommandManager.encodeDisabledParam(listOf("tm", "me", "execute", "teammsg")))
        assertEquals("teammsg", VanillaCommandManager.resolveCommand("tm")?.name)
        assertEquals("experience", VanillaCommandManager.resolveCommand("xp")?.name)

        // CommandSelection availability gate (DEDICATED-only commands unavailable in INTEGRATED)
        val transferCmd = VanillaCommandManager.resolveCommand("transfer")!!
        assertTrue(transferCmd.isAvailable(Commands.CommandSelection.DEDICATED))
        assertFalse(transferCmd.isAvailable(Commands.CommandSelection.INTEGRATED))

        for (protectedCmd in listOf("stop", "help", "msg", "tell", "say", "gamemode", "op", "save-all")) {
            assertThrows(IllegalArgumentException::class.java) {
                VanillaCommandManager.parseDisabledParam(protectedCmd)
            }
        }
        assertThrows(IllegalArgumentException::class.java) {
            VanillaCommandManager.parseDisabledParam("unknown_vanilla_cmd")
        }
        assertThrows(IllegalArgumentException::class.java) {
            VanillaCommandManager.parseDisabledParam("me,,execute")
        }
        assertThrows(IllegalArgumentException::class.java) {
            VanillaCommandManager.validateDisabledParamValue(
                VanillaCommandManager.PARAM_KEY_DISABLED,
                "me," + "execute,".repeat(400)
            )
        }
    }

    @Test
    fun `pruneDispatcher mutates RootCommandNode in place preserving dispatcher identity, aliases, and root redirects (INV-VCM-001, H-05)`() {
        val root = TestMutableRootCommandNode()
        val dispatcher = CommandDispatcher(root)
        dispatcher.register(Commands.literal("stop").executes { 1 })
        dispatcher.register(Commands.literal("help").executes { 1 })
        dispatcher.register(Commands.literal("suit").executes { 1 })
        dispatcher.register(Commands.literal("me").executes { 1 })
        val teamMsgNode = dispatcher.register(Commands.literal("teammsg").executes { 1 })
        dispatcher.register(Commands.literal("tm").redirect(teamMsgNode))
        // Dummy return node pointing to dispatcher root
        dispatcher.register(Commands.literal("return").redirect(dispatcher.root))

        val initialDisabled = setOf("me", "tm", "return")
        val step1 = VanillaCommandManager.pruneDispatcher(
            currentDispatcher = dispatcher,
            buildContext = null,
            selection = Commands.CommandSelection.DEDICATED,
            disabledNames = initialDisabled,
            bindResultConsumer = true
        )
        assertSame(dispatcher, step1.dispatcher)
        assertEquals(4, step1.removedLiterals) // me, teammsg, tm, return
        assertNull(dispatcher.root.getChild("me"))
        assertNull(dispatcher.root.getChild("teammsg"))
        assertNull(dispatcher.root.getChild("tm"))
        assertNull(dispatcher.root.getChild("return"))
        assertNotNull(dispatcher.root.getChild("stop"))
        assertNotNull(dispatcher.root.getChild("help"))
        assertNotNull(dispatcher.root.getChild("suit"))

        // No-op prune preserves dispatcher identity with zero mutations
        val noop = VanillaCommandManager.pruneDispatcher(
            currentDispatcher = dispatcher,
            buildContext = null,
            selection = Commands.CommandSelection.DEDICATED,
            disabledNames = initialDisabled,
            bindResultConsumer = true
        )
        assertSame(dispatcher, noop.dispatcher)
        assertEquals(0, noop.removedLiterals)
        assertEquals(0, noop.registeredCommands)

        // Hot-reload `return` (root-redirecting command) into the SAME dispatcher & root instance
        val step2 = VanillaCommandManager.pruneDispatcher(
            currentDispatcher = dispatcher,
            buildContext = null,
            selection = Commands.CommandSelection.DEDICATED,
            disabledNames = setOf("me", "teammsg"),
            forceLoadNames = setOf("return"),
            bindResultConsumer = true
        )
        assertSame(dispatcher, step2.dispatcher)
        val returnNode2 = dispatcher.root.getChild("return")
        assertNotNull(returnNode2)
        val runChild2 = returnNode2.getChild("run")
        assertNotNull(runChild2)
        assertSame(dispatcher.root, runChild2.redirect)

        // Hot-reload `me` and alias `tm` (-> `teammsg`); existing `return` keeps identical root redirect
        val step3 = VanillaCommandManager.pruneDispatcher(
            currentDispatcher = dispatcher,
            buildContext = null,
            selection = Commands.CommandSelection.DEDICATED,
            disabledNames = emptySet(),
            forceLoadNames = setOf("me", "tm"),
            bindResultConsumer = true
        )
        assertSame(dispatcher, step3.dispatcher)
        assertNotNull(dispatcher.root.getChild("me"))
        assertNotNull(dispatcher.root.getChild("teammsg"))
        assertNotNull(dispatcher.root.getChild("tm"))
        val returnNode3 = dispatcher.root.getChild("return")
        assertNotNull(returnNode3)
        assertSame(dispatcher.root, returnNode3.getChild("run").redirect)

        // Unload `me`, `return`, and `teammsg` again in place
        val step4 = VanillaCommandManager.pruneDispatcher(
            currentDispatcher = dispatcher,
            buildContext = null,
            selection = Commands.CommandSelection.DEDICATED,
            disabledNames = setOf("me", "teammsg", "return"),
            bindResultConsumer = true
        )
        assertSame(dispatcher, step4.dispatcher)
        assertNull(dispatcher.root.getChild("me"))
        assertNull(dispatcher.root.getChild("teammsg"))
        assertNull(dispatcher.root.getChild("tm"))
        assertNull(dispatcher.root.getChild("return"))
        assertNotNull(dispatcher.root.getChild("suit"))
    }
}
