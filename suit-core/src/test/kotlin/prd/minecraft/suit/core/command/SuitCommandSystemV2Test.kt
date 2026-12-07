package prd.minecraft.suit.core.command

import com.mojang.brigadier.CommandDispatcher
import com.mojang.brigadier.arguments.StringArgumentType
import net.minecraft.commands.CommandSourceStack
import net.minecraft.commands.Commands
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import prd.minecraft.suit.core.authz.AuthzTuple
import prd.minecraft.suit.core.authz.SuitAuthzEngine
import prd.minecraft.suit.core.authz.Zookie
import java.util.UUID

/**
 * Deterministic verification for `ADR-023` Command System v2 (`SuitCommandAuthz`, `OpsConfirmRegistry`,
 * `PlayerSettingsStore`, and `SuitCommandRegistry` acyclic optional-module composition).
 */
class SuitCommandSystemV2Test {

    @BeforeEach
    fun setup() {
        SuitAuthzEngine.registerCoreNamespaces()
        SuitAuthzEngine.snapshotCache.clearForTest()
        OpsConfirmRegistry.clear()
        PlayerSettingsStore.clear()
    }

    @AfterEach
    fun teardown() {
        SuitAuthzEngine.snapshotCache.clearForTest()
        OpsConfirmRegistry.clear()
        PlayerSettingsStore.clear()
    }

    @Test
    fun `Zanzibar 3-tier TAB visibility separates user, council, mod, admin, owner, and enforces PROD dev lock`() {
        val user = UUID.randomUUID()
        val council = UUID.randomUUID()
        val mod = UUID.randomUUID()
        val admin = UUID.randomUUID()
        val owner = UUID.randomUUID()

        SuitAuthzEngine.snapshotCache.replaceForTest(
            tuples = listOf(
                AuthzTuple("mothership", "main", "council_member", "user", council.toString(), zookieSeq = 1L),
                AuthzTuple("server", "global", "staff_moderator", "user", mod.toString(), zookieSeq = 2L),
                AuthzTuple("server", "global", "staff_admin", "user", admin.toString(), zookieSeq = 3L),
                AuthzTuple("server", "global", "staff_owner", "user", owner.toString(), zookieSeq = 4L)
            ),
            zookie = Zookie(4L)
        )

        val uVis = SuitCommandAuthz.evaluateTierVisibility(user, prodMode = false)
        assertTrue(uVis.canSeePlayer)
        assertFalse(uVis.canSeeCouncil)
        assertFalse(uVis.canSeeOpsMod)
        assertFalse(uVis.canSeeOpsAdmin)
        assertFalse(uVis.canSeeDev)

        val cVis = SuitCommandAuthz.evaluateTierVisibility(council, prodMode = false)
        assertTrue(cVis.canSeeCouncil)
        assertFalse(cVis.canSeeOpsMod)

        val mVis = SuitCommandAuthz.evaluateTierVisibility(mod, prodMode = false)
        assertTrue(mVis.canSeeOpsMod)
        assertFalse(mVis.canSeeOpsAdmin)
        assertFalse(mVis.canSeeDev)

        val aVis = SuitCommandAuthz.evaluateTierVisibility(admin, prodMode = false)
        assertTrue(aVis.canSeeOpsMod)
        assertTrue(aVis.canSeeOpsAdmin)
        assertFalse(aVis.canSeeDev)

        val oDevVis = SuitCommandAuthz.evaluateTierVisibility(owner, prodMode = false)
        assertTrue(oDevVis.canSeeOpsMod)
        assertTrue(oDevVis.canSeeOpsAdmin)
        assertTrue(oDevVis.canSeeDev)

        // PROD locks /suitdev even for staff_owner unless SUIT_DEV_COMMANDS=true
        val oProdLocked = SuitCommandAuthz.evaluateTierVisibility(owner, prodMode = true, devEnvValue = null)
        assertFalse(oProdLocked.canSeeDev)
        val oProdUnlocked = SuitCommandAuthz.evaluateTierVisibility(owner, prodMode = true, devEnvValue = "true")
        assertTrue(oProdUnlocked.canSeeDev)
    }

    @Test
    fun `OpsConfirmRegistry enforces mandatory reason, 15s TTL, actor UUID binding, single-use, 64-bit token, cap, and clearActor`() {
        val alice = UUID.randomUUID()
        val bob = UUID.randomUUID()
        var executions = 0

        // Blank reason rejected
        val blank = OpsConfirmRegistry.request(alice, "trip bazaar", "   ", nowMs = 1_000L) { executions++ }
        assertTrue(blank is OpsConfirmRegistry.RequestResult.Rejected)

        // Valid request — 64-bit hex token (16 hex chars)
        val created = OpsConfirmRegistry.request(alice, "trip bazaar", "exploit mitigation", nowMs = 1_000L) { executions++ }
        assertTrue(created is OpsConfirmRegistry.RequestResult.Created)
        val token = (created as OpsConfirmRegistry.RequestResult.Created).token
        assertEquals(16, token.length)
        assertTrue(token.all { it in '0'..'9' || it in 'a'..'f' })

        // Wrong actor rejected WITHOUT consuming Alice's token
        val wrongActor = OpsConfirmRegistry.confirm(bob, token, nowMs = 5_000L)
        assertTrue(wrongActor is OpsConfirmRegistry.ConfirmResult.Rejected)
        assertEquals(0, executions)

        // Alice confirms within 15s -> executes once
        val ok = OpsConfirmRegistry.confirm(alice, token, nowMs = 15_999L)
        assertTrue(ok is OpsConfirmRegistry.ConfirmResult.Executed)
        assertEquals(1, executions)

        // Replay rejected
        val replay = OpsConfirmRegistry.confirm(alice, token, nowMs = 16_000L)
        assertTrue(replay is OpsConfirmRegistry.ConfirmResult.Rejected)
        assertEquals(1, executions)

        // Expired token (>15_000ms) rejected
        val expReq = OpsConfirmRegistry.request(alice, "delete zone", "cleanup", nowMs = 10_000L) { executions++ }
            as OpsConfirmRegistry.RequestResult.Created
        val expired = OpsConfirmRegistry.confirm(alice, expReq.token, nowMs = 25_001L)
        assertTrue(expired is OpsConfirmRegistry.ConfirmResult.Rejected)
        assertEquals(1, executions)

        // Cancel removes pending token for owner only
        val canReq = OpsConfirmRegistry.request(alice, "sanction", "test", nowMs = 30_000L) { executions++ }
            as OpsConfirmRegistry.RequestResult.Created
        assertFalse(OpsConfirmRegistry.cancel(bob, canReq.token))
        assertTrue(OpsConfirmRegistry.cancel(alice, canReq.token))
        assertTrue(OpsConfirmRegistry.confirm(alice, canReq.token, nowMs = 31_000L) is OpsConfirmRegistry.ConfirmResult.Rejected)

        // Per-actor cap (30-M11): max 5 pending tokens, 6th rejected, clearActor evicts all
        val tokens = (1..5).map { i ->
            val r = OpsConfirmRegistry.request(alice, "op-$i", "reason-$i", nowMs = 50_000L) {}
            assertTrue(r is OpsConfirmRegistry.RequestResult.Created, "Expected token #$i to succeed")
            (r as OpsConfirmRegistry.RequestResult.Created).token
        }
        val sixth = OpsConfirmRegistry.request(alice, "op-6", "reason-6", nowMs = 50_000L) {}
        assertTrue(sixth is OpsConfirmRegistry.RequestResult.Rejected)
        OpsConfirmRegistry.clearActor(alice)
        assertTrue(OpsConfirmRegistry.confirm(alice, tokens.first(), nowMs = 51_000L) is OpsConfirmRegistry.ConfirmResult.Rejected)
    }

    @Test
    fun `SuitCommandRegistry replaces vanilla HelpCommand node and locks suitdev in PROD even with dev branches (30-C2, 30-M17)`() {
        net.minecraft.SharedConstants.tryDetectVersion()
        net.minecraft.server.Bootstrap.bootStrap()
        val dispatcher = CommandDispatcher<CommandSourceStack>()
        // Pre-register vanilla /help <command> to verify SuitCommandRegistry removes it before mounting /help [topic]
        net.minecraft.server.commands.HelpCommand.register(dispatcher)
        assertNotNull(dispatcher.root.getChild("help").getChild("command"))

        SuitCommandRegistry.beginRegistration()
        SuitConfigCommand.register(dispatcher)
        SuitCommandRegistry.registerDevBranch { Commands.literal("probe") }
        SuitCommandRegistry.flushRoots(dispatcher, prodMode = true, devEnvValue = null)

        // Core player roots & aliases exist
        for (name in listOf("menu", "m", "settings", "opt", "help", "ops", "admin")) {
            assertNotNull(dispatcher.root.getChild(name), "Missing root /$name")
        }
        // Vanilla /help <command> replaced by Suit /help [topic] (30-C2)
        assertNull(dispatcher.root.getChild("help").getChild("command"))
        assertNotNull(dispatcher.root.getChild("help").getChild("topic"))
        // Legacy /suitcore removed
        assertNull(dispatcher.root.getChild("suitcore"))
        // /hub (/warp) mounts /hub council config even without :suit-mothership or :suit-research (INV-MOD-001)
        assertNotNull(dispatcher.root.getChild("hub").getChild("council").getChild("config"))
        assertNotNull(dispatcher.root.getChild("warp").getChild("council").getChild("config"))
        assertNull(dispatcher.root.getChild("ship"))
        // /suitdev omitted in PROD even when dev branches were registered (30-M17)
        assertNull(dispatcher.root.getChild("suitdev"))

        // Empty registration omits /hub and /ship cleanly
        val emptyDispatcher = CommandDispatcher<CommandSourceStack>()
        SuitCommandRegistry.beginRegistration()
        SuitCommandRegistry.flushRoots(emptyDispatcher, prodMode = true, devEnvValue = null)
        assertNull(emptyDispatcher.root.getChild("hub"))
        assertNull(emptyDispatcher.root.getChild("ship"))

        // Mounting optional hub + dev branches in non-PROD materializes /hub, /warp, and /suitdev cleanly
        val dispatcher2 = CommandDispatcher<CommandSourceStack>()
        SuitCommandRegistry.beginRegistration()
        SuitCommandRegistry.registerHubBranch { Commands.literal("research") }
        SuitCommandRegistry.registerDevBranch { Commands.literal("probe") }
        SuitCommandRegistry.flushRoots(dispatcher2, prodMode = false)
        assertNotNull(dispatcher2.root.getChild("hub").getChild("research"))
        assertNotNull(dispatcher2.root.getChild("warp").getChild("research"))
        assertNotNull(dispatcher2.root.getChild("suitdev").getChild("probe"))
    }

    @Test
    fun `PlayerSettingsStore defaults miniSidebar to false, returns static DEFAULT, toggles, and removes per UUID`() {
        val p1 = UUID.randomUUID()
        val p2 = UUID.randomUUID()
        val def1 = PlayerSettingsStore.get(p1)
        val def2 = PlayerSettingsStore.get(p2)
        assertTrue(def1 === def2, "Unconfigured players should share static DEFAULT instance")
        assertTrue(def1.recoilKick)
        assertEquals(ShaderStrength.FULL, def1.shaderStrength)
        assertFalse(def1.miniSidebar)

        PlayerSettingsStore.update(p1) { it.copy(recoilKick = false, shaderStrength = ShaderStrength.LOW, miniSidebar = true) }
        val updated = PlayerSettingsStore.get(p1)
        assertFalse(updated.recoilKick)
        assertEquals(ShaderStrength.LOW, updated.shaderStrength)
        assertTrue(updated.miniSidebar)

        PlayerSettingsStore.remove(p1)
        assertTrue(PlayerSettingsStore.get(p1) === def2)
    }

    @Test
    fun `SuitCommandRegistry mounts hub council without mothership, supports bare smart usage, council help topic, node-delegated ops, and redirect help`() {
        net.minecraft.SharedConstants.tryDetectVersion()
        net.minecraft.server.Bootstrap.bootStrap()
        val dispatcher = CommandDispatcher<CommandSourceStack>()
        val capturedMessages = mutableListOf<String>()
        val recordingSource = object : net.minecraft.commands.CommandSource {
            override fun sendSystemMessage(component: net.minecraft.network.chat.Component) {
                capturedMessages.add(component.string)
            }
            override fun acceptsSuccess(): Boolean = true
            override fun acceptsFailure(): Boolean = true
            override fun shouldInformAdmins(): Boolean = false
        }
        val consoleSrc = testCommandSourceStack(
            source = recordingSource,
            permissions = net.minecraft.server.permissions.PermissionSet.ALL_PERMISSIONS,
            textName = "Server"
        )
        val plainSrc = testCommandSourceStack(
            source = recordingSource,
            permissions = net.minecraft.server.permissions.PermissionSet.NO_PERMISSIONS,
            textName = "Plain"
        )
        val councilUuid = UUID.randomUUID()
        val delegatedPermUuid = UUID.randomUUID()
        SuitAuthzEngine.snapshotCache.replaceForTest(
            listOf(
                AuthzTuple("mothership", "main", "council_member", "user", councilUuid.toString()),
                AuthzTuple("command", "suit.ops.perm", "execute", "user", delegatedPermUuid.toString())
            ),
            Zookie(5L)
        )
        val councilSrc = testPlayerSourceStack(councilUuid, source = recordingSource)
        val delegatedPermSrc = testPlayerSourceStack(delegatedPermUuid, source = recordingSource)

        SuitCommandRegistry.beginRegistration()
        SuitConfigCommand.register(dispatcher)
        var opsDashCalls = 0
        SuitCommandRegistry.setOpsRootExecutor { opsDashCalls++; 1 }
        // External open mod command + restricted mod command + redirect aliases (like /w -> /msg and /tp -> /teleport)
        dispatcher.register(
            Commands.literal("spark")
                .then(Commands.literal("profiler").then(Commands.literal("start").executes { 1 }))
        )
        dispatcher.register(
            Commands.literal("secretmod")
                .requires { SuitCommandAuthz.isAdmin(it) }
                .then(Commands.literal("dump").executes { 1 })
        )
        val msgNode = dispatcher.register(
            Commands.literal("msg")
                .then(Commands.argument("targets", StringArgumentType.word()).executes { 1 })
        )
        dispatcher.register(Commands.literal("w").redirect(msgNode))
        val teleportNode = dispatcher.register(
            Commands.literal("teleport")
                .requires { SuitCommandAuthz.isAdmin(it) }
                .then(Commands.argument("destination", StringArgumentType.word()).executes { 1 })
        )
        dispatcher.register(Commands.literal("tp").redirect(teleportNode))
        SuitCommandRegistry.flushRoots(dispatcher, prodMode = false)

        // Registered WITHOUT setHubCouncilRootExecutor (:suit-mothership unloaded)
        for (root in listOf("hub", "warp")) {
            val councilNode = dispatcher.root.getChild(root).getChild("council")
            assertNotNull(councilNode, "Missing /$root council")
            assertNotNull(councilNode.getChild("confirm"))
            assertNotNull(councilNode.getChild("cancel"))
            assertNotNull(councilNode.getChild("config").getChild("list"))
            assertNotNull(councilNode.getChild("config").getChild("get"))
            assertNotNull(councilNode.getChild("config").getChild("set"))
            assertNotNull(councilNode.getChild("config").getChild("audit"))
            assertNull(councilNode.getChild("config").getChild("reload"))
        }

        // Bare /hub council falls back to smart usage of hub.getChild("council") when hubCouncilRootExecutor == null
        capturedMessages.clear()
        assertEquals(1, dispatcher.execute("hub council", consoleSrc))
        assertTrue(capturedMessages.any { it.contains("/hub council [config]") }, "Expected /hub council smart usage in $capturedMessages")

        // HelpTier.COUNCIL topic "council" is built in and lists all 4 council subcommands
        assertTrue(SuitCommandRegistry.snapshotHelpTopics(councilSrc).any { it.topic == "council" })
        assertFalse(SuitCommandRegistry.snapshotHelpTopics(plainSrc).any { it.topic == "council" })
        capturedMessages.clear()
        assertEquals(1, dispatcher.execute("help council", councilSrc))
        for (cmd in listOf("/hub council config", "/hub council sanction", "/hub council confirm", "/hub council cancel")) {
            assertTrue(capturedMessages.any { it.contains(cmd) }, "Expected $cmd in /help council output: $capturedMessages")
        }

        // Node-delegated suit.ops.perm user can access bare /ops and /help ops without opening moderator dashboard
        assertTrue(SuitCommandRegistry.snapshotHelpTopics(delegatedPermSrc).any { it.topic == "ops" })
        assertEquals(1, dispatcher.execute("ops", delegatedPermSrc))
        assertEquals(0, opsDashCalls)
        assertEquals(1, dispatcher.execute("help ops", delegatedPermSrc))

        // /help spark prints Brigadier smart usage for open command
        capturedMessages.clear()
        val sparkHelpRc = dispatcher.execute("help spark", plainSrc)
        assertEquals(1, sparkHelpRc)
        assertTrue(capturedMessages.any { it.contains("/spark profiler") }, "Expected Brigadier usage in $capturedMessages")

        // /help redirect alias: open /help w prints /w usage; restricted /help tp rejects plainSrc and prints for consoleSrc
        capturedMessages.clear()
        assertEquals(1, dispatcher.execute("help w", plainSrc))
        assertTrue(capturedMessages.any { it.contains("/w <targets>") }, "Expected /w redirect usage in $capturedMessages")
        capturedMessages.clear()
        assertEquals(0, dispatcher.execute("help tp", plainSrc))
        assertEquals(1, dispatcher.execute("help tp", consoleSrc))
        assertTrue(capturedMessages.any { it.contains("/tp <destination>") }, "Expected /tp redirect usage in $capturedMessages")

        // /help secretmod is denied when child.canUse(plainSrc) is false
        capturedMessages.clear()
        val secretDeniedRc = dispatcher.execute("help secretmod", plainSrc)
        assertEquals(0, secretDeniedRc)
        // Console has canUse(consoleSrc) == true
        val secretAllowedRc = dispatcher.execute("help secretmod", consoleSrc)
        assertEquals(1, secretAllowedRc)
        assertTrue(capturedMessages.any { it.contains("/secretmod dump") })

        // Prompt confirmation with /hub council prefix and execute via /hub council confirm <token>
        var confirmedValue = 0
        val promptRc = OpsConfirmRegistry.promptConfirmation(
            source = consoleSrc,
            summary = "의회 테스트",
            reason = "council check",
            authorize = SuitCommandAuthz::isCouncil,
            confirmPrefix = "/hub council"
        ) {
            confirmedValue++
            1
        }
        assertEquals(1, promptRc)
        val promptLine = capturedMessages.last { it.contains("/hub council confirm ") }
        val token = Regex("""/hub council confirm ([0-9a-f]{16})""").find(promptLine)!!.groupValues[1]
        assertEquals(1, dispatcher.execute("hub council confirm $token", consoleSrc))
        assertEquals(1, confirmedValue)
    }

    @Test
    fun `SuitCorePermCommand and SuitCommandAuthz prevent staff_admin and delegated suit_ops_perm escalation or owner DoS`() {
        net.minecraft.SharedConstants.tryDetectVersion()
        net.minecraft.server.Bootstrap.bootStrap()
        val councilUuid = UUID.randomUUID()
        val judiciaryUuid = UUID.randomUUID()
        val adminUuid = UUID.randomUUID()
        val v3AdminUuid = UUID.randomUUID()
        val ownerUuid = UUID.randomUUID()
        val delegatedUuid = UUID.randomUUID()
        SuitAuthzEngine.snapshotCache.replaceForTest(
            listOf(
                AuthzTuple("mothership", "main", "council_member", "user", councilUuid.toString()),
                AuthzTuple("mothership", "main", "judiciary", "user", judiciaryUuid.toString()),
                AuthzTuple("server", "global", "staff_admin", "user", adminUuid.toString()),
                AuthzTuple("server", "global", "staff_admin", "user", v3AdminUuid.toString()),
                AuthzTuple("server", "global", "staff_owner", "user", ownerUuid.toString()),
                AuthzTuple("command", "*", "execute", "user", adminUuid.toString()),
                AuthzTuple("command", "spark.*", "execute", "user", v3AdminUuid.toString()),
                AuthzTuple("command", "ledger.commands.*", "execute", "user", v3AdminUuid.toString()),
                AuthzTuple("command", "grim.alerts", "execute", "user", v3AdminUuid.toString()),
                AuthzTuple("command", "suit.ops.perm", "execute", "user", delegatedUuid.toString()),
                AuthzTuple("command", "suit.ops.config", "execute", "user", delegatedUuid.toString())
            ),
            Zookie(10L)
        )

        val capturedMessages = mutableListOf<String>()
        val recordingSource = object : net.minecraft.commands.CommandSource {
            override fun sendSystemMessage(component: net.minecraft.network.chat.Component) {
                capturedMessages.add(component.string)
            }
            override fun acceptsSuccess(): Boolean = true
            override fun acceptsFailure(): Boolean = true
            override fun shouldInformAdmins(): Boolean = false
        }
        val consoleSrc = testCommandSourceStack(
            source = recordingSource,
            permissions = net.minecraft.server.permissions.PermissionSet.ALL_PERMISSIONS,
            textName = "Server"
        )
        val nonConsoleSrc = testCommandSourceStack(
            source = recordingSource,
            permissions = net.minecraft.server.permissions.PermissionSet.NO_PERMISSIONS,
            textName = "NonConsole"
        )
        val adminPlayerSrc = testPlayerSourceStack(adminUuid, source = recordingSource)
        val v3AdminPlayerSrc = testPlayerSourceStack(v3AdminUuid, source = recordingSource)
        val ownerPlayerSrc = testPlayerSourceStack(ownerUuid, source = recordingSource)
        val delegatedPlayerSrc = testPlayerSourceStack(delegatedUuid, source = recordingSource)
        assertTrue(SuitCommandAuthz.isOwner(consoleSrc))
        assertTrue(SuitCommandAuthz.isOwner(ownerPlayerSrc))
        assertFalse(SuitCommandAuthz.isOwner(nonConsoleSrc))
        assertFalse(SuitCommandAuthz.isOwner(adminPlayerSrc))
        assertFalse(SuitCommandAuthz.canAccessOpsRoot(nonConsoleSrc))
        assertTrue(SuitCommandAuthz.canAccessOpsRoot(delegatedPlayerSrc))

        // evaluateTierVisibility keeps council/judiciary out of opsMod/opsAdmin/dev and sees council tier
        val cVis = SuitCommandAuthz.evaluateTierVisibility(councilUuid)
        assertTrue(cVis.canSeeCouncil)
        assertFalse(cVis.canSeeOpsMod)
        val jVis = SuitCommandAuthz.evaluateTierVisibility(judiciaryUuid)
        assertTrue(jVis.canSeeCouncil)
        assertFalse(jVis.canSeeOpsMod)
        val aVis = SuitCommandAuthz.evaluateTierVisibility(adminUuid)
        assertFalse(aVis.canSeeDev)

        // Core HelpTopic "ops" is visible to ops/delegated, hidden from nonConsoleSrc; "council" is COUNCIL tier
        SuitCommandRegistry.beginRegistration()
        SuitCommandRegistry.flushRoots(CommandDispatcher(), prodMode = false)
        assertTrue(SuitCommandRegistry.snapshotHelpTopics(consoleSrc).any { it.topic == "ops" })
        assertTrue(SuitCommandRegistry.snapshotHelpTopics(consoleSrc).any { it.topic == "council" })
        assertFalse(SuitCommandRegistry.snapshotHelpTopics(nonConsoleSrc).any { it.topic == "ops" })
        assertFalse(SuitCommandRegistry.snapshotHelpTopics(nonConsoleSrc).any { it.topic == "council" })

        // SuitCorePermCommand requiresOwnerForMutation identifies all escalation, wildcard, relation, and owner-only targets
        for (ownerOnlyObj in listOf(
            prd.minecraft.suit.core.authz.AuthzObject("server", "global") to "staff_owner",
            prd.minecraft.suit.core.authz.AuthzObject("server", "global") to "staff_admin",
            prd.minecraft.suit.core.authz.AuthzObject("server", "global") to "staff_moderator",
            prd.minecraft.suit.core.authz.AuthzObject("server", "global") to "banned",
            prd.minecraft.suit.core.authz.AuthzObject("server", "global") to "muted",
            prd.minecraft.suit.core.authz.AuthzObject("server", "global") to "trade_frozen",
            prd.minecraft.suit.core.authz.AuthzObject("server", "custom") to "role",
            prd.minecraft.suit.core.authz.AuthzObject("command", "*") to "execute",
            prd.minecraft.suit.core.authz.AuthzObject("command", "suit.*") to "execute",
            prd.minecraft.suit.core.authz.AuthzObject("command", "suit.ops.*") to "execute",
            prd.minecraft.suit.core.authz.AuthzObject("command", "suit.ops.config.*") to "execute",
            prd.minecraft.suit.core.authz.AuthzObject("command", "spark.*") to "execute",
            prd.minecraft.suit.core.authz.AuthzObject("command", "ledger.*") to "execute",
            prd.minecraft.suit.core.authz.AuthzObject("command", "suit.owner") to "execute",
            prd.minecraft.suit.core.authz.AuthzObject("command", "suit.owner.*") to "execute",
            prd.minecraft.suit.core.authz.AuthzObject("command", "suit.dev") to "execute",
            prd.minecraft.suit.core.authz.AuthzObject("command", "suit.dev.debug") to "execute",
            prd.minecraft.suit.core.authz.AuthzObject("command", "suit.ops.perm") to "execute",
            prd.minecraft.suit.core.authz.AuthzObject("command", "suit.ops.perm.grant") to "execute",
            prd.minecraft.suit.core.authz.AuthzObject("command", "suit.ops.config.admin") to "execute",
            prd.minecraft.suit.core.authz.AuthzObject("command", "suit.ops.config.admin.set") to "execute",
            prd.minecraft.suit.core.authz.AuthzObject("command", "styledchat") to "execute",
            prd.minecraft.suit.core.authz.AuthzObject("command", "styledchat.reload") to "execute",
            prd.minecraft.suit.core.authz.AuthzObject("command", "styledplayerlist") to "execute",
            prd.minecraft.suit.core.authz.AuthzObject("command", "styledplayerlist.reload") to "execute",
            prd.minecraft.suit.core.authz.AuthzObject("command", "voicechat.admin") to "execute",
            prd.minecraft.suit.core.authz.AuthzObject("command", "voicechat.admin.reload") to "execute",
            prd.minecraft.suit.core.authz.AuthzObject("command", "grim") to "execute",
            prd.minecraft.suit.core.authz.AuthzObject("command", "grim.*") to "execute",
            prd.minecraft.suit.core.authz.AuthzObject("command", "grim.reload") to "execute",
            prd.minecraft.suit.core.authz.AuthzObject("command", "grim.exempt") to "execute",
            prd.minecraft.suit.core.authz.AuthzObject("command", "grim.nosetback") to "execute",
            prd.minecraft.suit.core.authz.AuthzObject("command", "grim.nomodifypacket") to "execute",
            prd.minecraft.suit.core.authz.AuthzObject("command", "grim.alerts.extra") to "execute",
            prd.minecraft.suit.core.authz.AuthzObject("command", "chunkyborder") to "execute",
            prd.minecraft.suit.core.authz.AuthzObject("command", "chunkyborder.*") to "execute",
            prd.minecraft.suit.core.authz.AuthzObject("command", "chunkyborder.bypass.place") to "execute",
            prd.minecraft.suit.core.authz.AuthzObject("command", "chunkyborder.command.add") to "execute",
            prd.minecraft.suit.core.authz.AuthzObject("command", "grp.x") to "m"
        )) {
            assertTrue(
                SuitCorePermCommand.requiresOwnerForMutation(ownerOnlyObj.first, ownerOnlyObj.second),
                "Expected requiresOwnerForMutation=true for ${ownerOnlyObj.first}#${ownerOnlyObj.second}"
            )
            assertFalse(
                SuitCorePermCommand.canModifyTuple(adminPlayerSrc, ownerOnlyObj.first, ownerOnlyObj.second),
                "staff_admin must NOT modify ${ownerOnlyObj.first}#${ownerOnlyObj.second}"
            )
            assertTrue(
                SuitCorePermCommand.canModifyTuple(ownerPlayerSrc, ownerOnlyObj.first, ownerOnlyObj.second),
                "staff_owner must be able to modify ${ownerOnlyObj.first}#${ownerOnlyObj.second}"
            )
        }
        for (nonOwnerNode in listOf("spark.profiler", "grim.alerts", "ledger.commands.inspect", "voicechat.speak", "chunky.command.border")) {
            assertFalse(
                SuitCorePermCommand.requiresOwnerForMutation(prd.minecraft.suit.core.authz.AuthzObject("command", nonOwnerNode), "execute"),
                "Expected requiresOwnerForMutation=false for command:$nonOwnerNode#execute"
            )
        }

        // Any userset, wildcard user:*, or staff_owner subject requires owner across ALL namespaces & relations (execute, deny, exiled)
        val otherUuid = UUID.randomUUID()
        val zoneUuid = UUID.randomUUID()
        val guildUuid = UUID.randomUUID()
        for (ownerTargetSubj in listOf(
            prd.minecraft.suit.core.authz.AuthzSubject("server", "global", "staff_owner"),
            prd.minecraft.suit.core.authz.AuthzSubject("server", "global", "staff_admin"),
            prd.minecraft.suit.core.authz.AuthzSubject("server", "global", "event_host"),
            prd.minecraft.suit.core.authz.AuthzSubject("command", "grp.x", "m"),
            prd.minecraft.suit.core.authz.AuthzSubject("user", "*"),
            prd.minecraft.suit.core.authz.AuthzSubject.user(ownerUuid)
        )) {
            for (rel in listOf("execute", "deny")) {
                assertTrue(
                    SuitCorePermCommand.requiresOwnerForMutation(
                        prd.minecraft.suit.core.authz.AuthzObject("command", "spark.profiler"),
                        rel,
                        ownerTargetSubj
                    ),
                    "Mutating $rel for $ownerTargetSubj must require owner"
                )
                assertFalse(
                    SuitCorePermCommand.canModifyTuple(
                        adminPlayerSrc,
                        prd.minecraft.suit.core.authz.AuthzObject("command", "spark.profiler"),
                        rel,
                        ownerTargetSubj
                    )
                )
                assertTrue(
                    SuitCorePermCommand.canModifyTuple(
                        ownerPlayerSrc,
                        prd.minecraft.suit.core.authz.AuthzObject("command", "spark.profiler"),
                        rel,
                        ownerTargetSubj
                    )
                )
            }
        }
        assertTrue(
            SuitCorePermCommand.requiresOwnerForMutation(
                prd.minecraft.suit.core.authz.AuthzObject("mothership", "main"),
                "exiled",
                prd.minecraft.suit.core.authz.AuthzSubject.user(ownerUuid)
            )
        )
        assertFalse(
            SuitCorePermCommand.canModifyTuple(
                adminPlayerSrc,
                prd.minecraft.suit.core.authz.AuthzObject("mothership", "main"),
                "exiled",
                prd.minecraft.suit.core.authz.AuthzSubject.user(ownerUuid)
            )
        )

        // MAC no-escalation for realistic V3 staff_admin (unheld ledger.admin requires owner; held nodes & grim.alerts allowed)
        assertFalse(
            SuitCorePermCommand.canModifyTuple(
                v3AdminPlayerSrc,
                prd.minecraft.suit.core.authz.AuthzObject("command", "ledger.admin"),
                "execute",
                prd.minecraft.suit.core.authz.AuthzSubject.user(otherUuid)
            ),
            "V3 staff_admin must NOT grant unheld privileged ledger.admin"
        )
        assertFalse(
            SuitCorePermCommand.canModifyTuple(
                v3AdminPlayerSrc,
                prd.minecraft.suit.core.authz.AuthzObject("command", "ledger.admin"),
                "deny",
                prd.minecraft.suit.core.authz.AuthzSubject.user(otherUuid)
            ),
            "V3 staff_admin must NOT deny unheld privileged ledger.admin"
        )
        assertTrue(
            SuitCorePermCommand.canModifyTuple(
                ownerPlayerSrc,
                prd.minecraft.suit.core.authz.AuthzObject("command", "ledger.admin"),
                "execute",
                prd.minecraft.suit.core.authz.AuthzSubject.user(otherUuid)
            )
        )
        for ((node, rel) in listOf(
            "spark.heapdump" to "deny",
            "ledger.commands.inspect" to "execute",
            "grim.alerts" to "execute",
            "voicechat.speak" to "execute"
        )) {
            assertTrue(
                SuitCorePermCommand.canModifyTuple(
                    v3AdminPlayerSrc,
                    prd.minecraft.suit.core.authz.AuthzObject("command", node),
                    rel,
                    prd.minecraft.suit.core.authz.AuthzSubject.user(otherUuid)
                ),
                "V3 staff_admin should be allowed to modify held/non-privileged command:$node#$rel"
            )
        }

        // Brigadier grant/revoke checks + denial messages + objectId lowercase normalization
        val permDispatcher = CommandDispatcher<CommandSourceStack>()
        SuitCommandRegistry.beginRegistration()
        SuitConfigCommand.register(permDispatcher)
        SuitCommandRegistry.flushRoots(permDispatcher, prodMode = false)

        // Delegated suit.ops.perm (non-admin) blocked on server:*, mothership:*, zone:*, guild:*, wildcards, and unheld privileged nodes
        assertEquals(
            0,
            permDispatcher.execute("""ops perm grant "server:custom" role "user:$otherUuid" 0 escalate""", delegatedPlayerSrc)
        )
        assertTrue(capturedMessages.last().contains("staff_owner"))
        assertEquals(
            0,
            permDispatcher.execute("""ops perm grant "mothership:main" council_member "user:$otherUuid" 0 escalate""", delegatedPlayerSrc)
        )
        assertTrue(capturedMessages.last().contains("staff_admin"))
        assertEquals(
            0,
            permDispatcher.execute("""ops perm grant "zone:$zoneUuid" manage "user:$otherUuid" 0 escalate""", delegatedPlayerSrc)
        )
        assertTrue(capturedMessages.last().contains("zone 네임스페이스"))
        assertEquals(
            0,
            permDispatcher.execute("""ops perm grant "guild:$guildUuid" officer "user:$otherUuid" 0 escalate""", delegatedPlayerSrc)
        )
        assertTrue(capturedMessages.last().contains("guild 네임스페이스"))
        assertEquals(
            0,
            permDispatcher.execute("""ops perm grant "command:spark.profiler" execute "user:$otherUuid" 0 escalate""", delegatedPlayerSrc)
        )
        assertTrue(capturedMessages.last().contains("보유하지 않은 권한 노드(spark.profiler)"))
        assertEquals(
            0,
            permDispatcher.execute("""ops perm grant "command:suit.ops.*" execute "user:$otherUuid" 0 escalate""", delegatedPlayerSrc)
        )
        assertEquals(
            0,
            permDispatcher.execute("""ops perm grant "command:suit.ops.config.*" execute "user:$otherUuid" 0 escalate""", delegatedPlayerSrc)
        )
        assertEquals(
            0,
            permDispatcher.execute("""ops perm grant "command:grp.x" m "user:$ownerUuid" 0 indirection""", delegatedPlayerSrc)
        )

        // staff_admin blocked on owner-only nodes, wildcards, userset execute revoke, event_host/grp.x#m deny, and unheld ledger.admin
        assertEquals(
            0,
            permDispatcher.execute("""ops perm grant "command:suit.*" execute "user:$otherUuid" 0 escalate""", adminPlayerSrc)
        )
        assertEquals(
            0,
            permDispatcher.execute("""ops perm grant "command:suit.ops.*" execute "user:$otherUuid" 0 escalate""", adminPlayerSrc)
        )
        assertEquals(
            0,
            permDispatcher.execute("""ops perm grant "command:suit.ops.config.*" execute "user:$otherUuid" 0 escalate""", adminPlayerSrc)
        )
        assertEquals(
            0,
            permDispatcher.execute("""ops perm grant "command:styledchat.reload" execute "user:$otherUuid" 0 escalate""", adminPlayerSrc)
        )
        assertEquals(
            0,
            permDispatcher.execute("""ops perm grant "command:grim.reload" execute "user:$otherUuid" 0 bypass""", adminPlayerSrc)
        )
        assertEquals(
            0,
            permDispatcher.execute("""ops perm grant "command:grim.exempt" execute "user:$otherUuid" 0 bypass""", adminPlayerSrc)
        )
        assertEquals(
            0,
            permDispatcher.execute("""ops perm grant "server:global" banned "user:$ownerUuid" 0 dos""", adminPlayerSrc)
        )
        assertEquals(
            0,
            permDispatcher.execute("""ops perm revoke "command:spark.profiler" execute "server:global#staff_admin" dos""", adminPlayerSrc)
        )
        assertTrue(capturedMessages.last().contains("staff_owner"))
        assertEquals(
            0,
            permDispatcher.execute("""ops perm grant "command:spark.profiler" deny "server:global#event_host" 0 dos""", adminPlayerSrc)
        )
        assertTrue(capturedMessages.last().contains("staff_owner"))
        assertEquals(
            0,
            permDispatcher.execute("""ops perm grant "command:spark.profiler" deny "command:grp.x#m" 0 dos""", adminPlayerSrc)
        )
        assertTrue(capturedMessages.last().contains("staff_owner"))
        assertEquals(
            0,
            permDispatcher.execute("""ops perm grant "command:ledger.admin" execute "user:$otherUuid" 0 escalate""", v3AdminPlayerSrc)
        )
        assertTrue(capturedMessages.last().contains("보유하지 않은 권한 노드(ledger.admin)"))

        // Delegated suit.ops.perm succeeds at prompt for non-privileged and held non-wildcard command nodes
        assertEquals(
            1,
            permDispatcher.execute("""ops perm grant "command:voicechat.speak" execute "user:$otherUuid" 0 allowed""", delegatedPlayerSrc)
        )
        assertEquals(
            1,
            permDispatcher.execute("""ops perm grant "command:suit.ops.config" execute "user:$otherUuid" 0 allowed""", delegatedPlayerSrc)
        )
        // normalizeObject lowercases mothership and server objectIds (matching normalizeSubject)
        assertEquals(
            1,
            permDispatcher.execute("""ops perm grant "mothership:MAIN" council_member "user:$otherUuid" 0 norm""", v3AdminPlayerSrc)
        )
        assertTrue(capturedMessages.any { it.contains("mothership:main#council_member") })
        assertEquals(
            1,
            permDispatcher.execute("""ops perm grant "server:GLOBAL" staff_moderator "user:$otherUuid" 0 norm""", ownerPlayerSrc)
        )
        assertTrue(capturedMessages.any { it.contains("server:global#staff_moderator") })
        OpsConfirmRegistry.clear()

        assertEquals(
            0,
            SuitCorePermCommand.executeGrant(
                delegatedPlayerSrc,
                "server:custom",
                "role",
                "user:$otherUuid",
                0L,
                "escalation"
            )
        )
        assertEquals(
            0,
            SuitCorePermCommand.executeGrant(
                delegatedPlayerSrc,
                "zone:$zoneUuid",
                "manage",
                "user:$otherUuid",
                0L,
                "escalation"
            )
        )
        assertEquals(
            0,
            SuitCorePermCommand.executeRevoke(
                delegatedPlayerSrc,
                "mothership:main",
                "council_member",
                "user:$otherUuid",
                "escalation"
            )
        )
        assertEquals(
            0,
            SuitCorePermCommand.executeRevoke(
                adminPlayerSrc,
                "command:spark.profiler",
                "execute",
                "server:global#staff_admin",
                "dos"
            )
        )
        assertEquals(
            0,
            SuitCorePermCommand.executeGrant(
                nonConsoleSrc,
                "server:global",
                "staff_owner",
                "user:$otherUuid",
                0L,
                "escalation"
            )
        )
        assertEquals(
            0,
            SuitCorePermCommand.executeRevoke(
                nonConsoleSrc,
                "command:*",
                "execute",
                "user:$otherUuid",
                "escalation"
            )
        )
        assertTrue(
            SuitCorePermCommand.canModifyTuple(
                consoleSrc,
                prd.minecraft.suit.core.authz.AuthzObject("server", "global"),
                "staff_owner"
            )
        )
    }
}

internal fun testPlayerSourceStack(
    playerUuid: UUID,
    source: net.minecraft.commands.CommandSource = net.minecraft.commands.CommandSource.NULL,
    permissions: net.minecraft.server.permissions.PermissionSet = net.minecraft.server.permissions.PermissionSet.NO_PERMISSIONS
): CommandSourceStack {
    val unsafeField = sun.misc.Unsafe::class.java.getDeclaredField("theUnsafe").apply { isAccessible = true }
    val unsafe = unsafeField.get(null) as sun.misc.Unsafe
    val player = (unsafe.allocateInstance(net.minecraft.server.level.ServerPlayer::class.java) as net.minecraft.server.level.ServerPlayer)
        .apply { setUUID(playerUuid) }
    return CommandSourceStack::class.java
        .getConstructor(
            net.minecraft.commands.CommandSource::class.java,
            net.minecraft.world.phys.Vec3::class.java,
            net.minecraft.world.phys.Vec2::class.java,
            net.minecraft.server.level.ServerLevel::class.java,
            net.minecraft.server.permissions.PermissionSet::class.java,
            net.minecraft.server.MinecraftServer::class.java,
            net.minecraft.world.entity.Entity::class.java
        )
        .newInstance(
            source,
            net.minecraft.world.phys.Vec3.ZERO,
            net.minecraft.world.phys.Vec2.ZERO,
            null,
            permissions,
            null,
            player
        )
}

internal fun testCommandSourceStack(
    source: net.minecraft.commands.CommandSource = net.minecraft.commands.CommandSource.NULL,
    permissions: net.minecraft.server.permissions.PermissionSet = net.minecraft.server.permissions.PermissionSet.ALL_PERMISSIONS,
    textName: String = "Server"
): CommandSourceStack =
    CommandSourceStack::class.java
        .getConstructor(
            net.minecraft.commands.CommandSource::class.java,
            net.minecraft.world.phys.Vec3::class.java,
            net.minecraft.world.phys.Vec2::class.java,
            net.minecraft.server.level.ServerLevel::class.java,
            net.minecraft.server.permissions.PermissionSet::class.java,
            net.minecraft.network.chat.Component::class.java,
            net.minecraft.server.MinecraftServer::class.java
        )
        .newInstance(
            source,
            net.minecraft.world.phys.Vec3.ZERO,
            net.minecraft.world.phys.Vec2.ZERO,
            null,
            permissions,
            net.minecraft.network.chat.Component.literal(textName),
            null
        )
