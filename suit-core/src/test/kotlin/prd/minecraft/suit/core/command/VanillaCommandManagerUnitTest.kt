package prd.minecraft.suit.core.command

import com.mojang.brigadier.CommandDispatcher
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
    fun `parseDisabledParam, encodeDisabledParam, and validateDisabledParamValue normalize aliases and reject unsafe tokens`() {
        assertEquals(emptySet<String>(), VanillaCommandManager.parseDisabledParam("none"))
        assertEquals(emptySet<String>(), VanillaCommandManager.parseDisabledParam("  NONE "))
        assertEquals(emptySet<String>(), VanillaCommandManager.parseDisabledParam(""))
        assertEquals(
            setOf("teammsg", "experience", "execute", "me"),
            VanillaCommandManager.parseDisabledParam("tm, XP , execute, me")
        )
        assertEquals("none", VanillaCommandManager.encodeDisabledParam(emptyList()))
        assertEquals("execute,me,teammsg", VanillaCommandManager.encodeDisabledParam(listOf("tm", "me", "execute", "teammsg")))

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
    fun `pruneDispatcher removes disabled subtrees and aliases, hot-reloads cleanly, and rebuilds root redirects`() {
        val dispatcher = CommandDispatcher<CommandSourceStack>()
        dispatcher.register(Commands.literal("stop").executes { 1 })
        dispatcher.register(Commands.literal("help").executes { 1 })
        dispatcher.register(Commands.literal("suit").executes { 1 })
        dispatcher.register(Commands.literal("me").executes { 1 })
        val teamMsgNode = dispatcher.register(Commands.literal("teammsg").executes { 1 })
        dispatcher.register(Commands.literal("tm").redirect(teamMsgNode))
        // Dummy return node pointing to initial dispatcher root
        dispatcher.register(Commands.literal("return").redirect(dispatcher.root))

        val initialDisabled = setOf("me", "teammsg", "return")
        val step1 = VanillaCommandManager.pruneDispatcher(
            currentDispatcher = dispatcher,
            buildContext = null,
            selection = Commands.CommandSelection.DEDICATED,
            disabledNames = initialDisabled,
            bindResultConsumer = true
        )
        assertEquals(4, step1.removedLiterals) // me, teammsg, tm, return
        assertNull(step1.dispatcher.root.getChild("me"))
        assertNull(step1.dispatcher.root.getChild("teammsg"))
        assertNull(step1.dispatcher.root.getChild("tm"))
        assertNull(step1.dispatcher.root.getChild("return"))
        assertNotNull(step1.dispatcher.root.getChild("stop"))
        assertNotNull(step1.dispatcher.root.getChild("help"))
        assertNotNull(step1.dispatcher.root.getChild("suit"))

        // No-op prune returns exact same dispatcher reference without allocating a copy
        val noop = VanillaCommandManager.pruneDispatcher(
            currentDispatcher = step1.dispatcher,
            buildContext = null,
            selection = Commands.CommandSelection.DEDICATED,
            disabledNames = initialDisabled,
            bindResultConsumer = true
        )
        assertSame(step1.dispatcher, noop.dispatcher)
        assertEquals(0, noop.removedLiterals)
        assertEquals(0, noop.registeredCommands)

        // Hot-reload `return` (root-redirecting command) into a fresh dispatcher
        val step2 = VanillaCommandManager.pruneDispatcher(
            currentDispatcher = step1.dispatcher,
            buildContext = null,
            selection = Commands.CommandSelection.DEDICATED,
            disabledNames = setOf("me", "teammsg"),
            forceLoadNames = setOf("return"),
            bindResultConsumer = true
        )
        val returnNode2 = step2.dispatcher.root.getChild("return")
        assertNotNull(returnNode2)
        // ReturnCommand's `return run ...` child redirects to dispatcher.getRoot(); verify it points to step2.dispatcher.root
        val runChild2 = returnNode2.getChild("run")
        assertNotNull(runChild2)
        assertSame(step2.dispatcher.root, runChild2.redirect)

        // Hot-reload `me` afterwards; existing `return` MUST rebuild its root redirect to step3.dispatcher.root
        val step3 = VanillaCommandManager.pruneDispatcher(
            currentDispatcher = step2.dispatcher,
            buildContext = null,
            selection = Commands.CommandSelection.DEDICATED,
            disabledNames = setOf("teammsg"),
            forceLoadNames = setOf("me"),
            bindResultConsumer = true
        )
        assertNotNull(step3.dispatcher.root.getChild("me"))
        val returnNode3 = step3.dispatcher.root.getChild("return")
        assertNotNull(returnNode3)
        assertSame(step3.dispatcher.root, returnNode3.getChild("run").redirect)

        // Unload `me` and `return` again
        val step4 = VanillaCommandManager.pruneDispatcher(
            currentDispatcher = step3.dispatcher,
            buildContext = null,
            selection = Commands.CommandSelection.DEDICATED,
            disabledNames = setOf("me", "teammsg", "return"),
            bindResultConsumer = true
        )
        assertNull(step4.dispatcher.root.getChild("me"))
        assertNull(step4.dispatcher.root.getChild("return"))
        assertNotNull(step4.dispatcher.root.getChild("suit"))
    }
}
