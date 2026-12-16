package prd.minecraft.suit.core.command

import com.mojang.brigadier.CommandDispatcher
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
        SuitAuthzEngine.snapshotCache.clear()
        OpsConfirmRegistry.clear()
        PlayerSettingsStore.clear()
    }

    @AfterEach
    fun teardown() {
        SuitAuthzEngine.snapshotCache.clear()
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

        // Reason max length aligned to VARCHAR(255) (BK-003)
        val tooLong = OpsConfirmRegistry.request(alice, "trip bazaar", "a".repeat(256), nowMs = 1_000L) { executions++ }
        assertTrue(tooLong is OpsConfirmRegistry.RequestResult.Rejected)
        val exactMax = OpsConfirmRegistry.request(alice, "trip bazaar", "a".repeat(255), nowMs = 1_000L) { executions++ }
        assertTrue(exactMax is OpsConfirmRegistry.RequestResult.Created)
        assertTrue(OpsConfirmRegistry.cancel(alice, (exactMax as OpsConfirmRegistry.RequestResult.Created).token))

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
    fun `SuitCommandRegistry mounts help topic on fresh dispatcher and locks suitdev in PROD even with dev branches (30-C2, 30-M17, M-04)`() {
        net.minecraft.SharedConstants.tryDetectVersion()
        net.minecraft.server.Bootstrap.bootStrap()
        // Vanilla HelpCommand.register is suppressed at runtime by HelpCommandMixin (covered by GameTest; JUnit has no Mixin runtime).
        val dispatcher = CommandDispatcher<CommandSourceStack>()

        SuitCommandRegistry.beginRegistration()
        SuitConfigCommand.register(dispatcher)
        SuitCommandRegistry.registerDevBranch { Commands.literal("probe") }
        SuitCommandRegistry.flushRoots(dispatcher, prodMode = true, devEnvValue = null)

        // Core player roots & aliases exist
        for (name in listOf("menu", "m", "settings", "opt", "help", "ops", "admin")) {
            assertNotNull(dispatcher.root.getChild(name), "Missing root /$name")
        }
        // Suit /help [topic] mounted cleanly without vanilla <command> argument (30-C2, M-04)
        assertNull(dispatcher.root.getChild("help").getChild("command"))
        assertNotNull(dispatcher.root.getChild("help").getChild("topic"))
        // Legacy /suitcore removed
        assertNull(dispatcher.root.getChild("suitcore"))
        // Optional /hub and /ship omitted cleanly when those modules are not mounted
        assertNull(dispatcher.root.getChild("hub"))
        assertNull(dispatcher.root.getChild("ship"))
        // /suitdev omitted in PROD even when dev branches were registered (30-M17)
        assertNull(dispatcher.root.getChild("suitdev"))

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
    fun `PlayerSettingsStore defaults, toggles, and disconnect removal work per UUID`() {
        val p = UUID.randomUUID()
        val def = PlayerSettingsStore.get(p)
        assertTrue(def.recoilKick)

        PlayerSettingsStore.onPlayerJoin(p)
        PlayerSettingsStore.update(p) { it.copy(recoilKick = false) }
        val updated = PlayerSettingsStore.get(p)
        assertFalse(updated.recoilKick)

        PlayerSettingsStore.remove(p)
        assertTrue(PlayerSettingsStore.get(p).recoilKick)
        assertEquals(0, PlayerSettingsStore.trackedEntryCountForTest())
    }

    @Test
    fun `SuitCommandAuthz resolvePlayerUuid resolves player names first, trims whitespace, falls back to UUID, and rejects invalid inputs (ADR-023)`() {
        val byName = UUID.randomUUID()
        val byLiteral = UUID.randomUUID()

        assertEquals(
            byName,
            SuitCommandAuthz.resolvePlayerUuid("  Alice  ") { if (it == "Alice") byName else null }
        )
        assertEquals(
            byLiteral,
            SuitCommandAuthz.resolvePlayerUuid("  $byLiteral  ") { null }
        )
        assertNull(SuitCommandAuthz.resolvePlayerUuid("   ") { byName })
        assertNull(SuitCommandAuthz.resolvePlayerUuid("not-a-uuid-and-offline") { null })
    }

    @Test
    fun `SuitConfigCommand sensitiveRedirectCommand blocks direct set for governance, vanilla commands, and orbital security (H-02)`() {
        assertEquals(
            "/ops governance",
            SuitConfigCommand.sensitiveRedirectCommand("mothership.governance.master_mode")
        )
        assertEquals(
            "/ops governance",
            SuitConfigCommand.sensitiveRedirectCommand("mothership.governance.mode.bazaar")
        )
        assertEquals(
            "/ops vanilla",
            SuitConfigCommand.sensitiveRedirectCommand(VanillaCommandManager.PARAM_KEY_DISABLED)
        )
        assertEquals(
            "/ops security",
            SuitConfigCommand.sensitiveRedirectCommand("planets.orbital_security_enabled")
        )
        assertNull(SuitConfigCommand.sensitiveRedirectCommand("bazaar.tax_bps"))
        assertNull(SuitConfigCommand.sensitiveRedirectCommand("suit.starter_core.part_id"))
    }

    @Test
    fun `MothershipGovernanceRegistry resolves OPERATOR, SUPERVISED, COUNCIL, and master override (H-01)`() {
        val supervisedSnap = prd.minecraft.suit.config.SystemParameterSnapshot(
            rawValues = mapOf(
                prd.minecraft.suit.config.MothershipGovernanceRegistry.MASTER_PARAM_KEY to "PER_SERVICE",
                prd.minecraft.suit.config.MothershipGovernanceService.CIVIC_SANCTIONS.paramKey to "SUPERVISED",
                prd.minecraft.suit.config.MothershipGovernanceService.TREASURY_EVENTS.paramKey to "COUNCIL"
            )
        )
        assertEquals(
            prd.minecraft.suit.config.GovernanceMode.SUPERVISED,
            prd.minecraft.suit.config.MothershipGovernanceRegistry.effectiveMode(
                prd.minecraft.suit.config.MothershipGovernanceService.CIVIC_SANCTIONS,
                supervisedSnap
            )
        )
        assertEquals(
            prd.minecraft.suit.config.GovernanceMode.COUNCIL,
            prd.minecraft.suit.config.MothershipGovernanceRegistry.effectiveMode(
                prd.minecraft.suit.config.MothershipGovernanceService.TREASURY_EVENTS,
                supervisedSnap
            )
        )

        val masterLockedSnap = supervisedSnap.copy(
            rawValues = supervisedSnap.rawValues +
                (prd.minecraft.suit.config.MothershipGovernanceRegistry.MASTER_PARAM_KEY to "OPERATOR")
        )
        assertEquals(
            prd.minecraft.suit.config.GovernanceMode.OPERATOR,
            prd.minecraft.suit.config.MothershipGovernanceRegistry.effectiveMode(
                prd.minecraft.suit.config.MothershipGovernanceService.TREASURY_EVENTS,
                masterLockedSnap
            )
        )
        assertFalse(prd.minecraft.suit.config.MothershipGovernanceRegistry.isAnyServiceOpenToCouncil(masterLockedSnap))
    }
}
