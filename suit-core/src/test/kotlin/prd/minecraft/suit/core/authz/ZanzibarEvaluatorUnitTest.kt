package prd.minecraft.suit.core.authz

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.UUID

class ZanzibarEvaluatorUnitTest {

    @AfterEach
    fun tearDown() {
        SuitAuthzEngine.snapshotCache.clearForTest()
        SuitAuthzEngine.registry.clearForTest()
        SuitAuthzEngine.registerCoreNamespaces()
    }

    @Test
    fun `exclusion overrides union and expires_at invalidates immediately at query time`() {
        val registry = ZanzibarNamespaceRegistry().apply {
            register {
                namespace("zone") {
                    relation("parent") { set(thisUserset()) }
                    relation("banned") { set(union(thisUserset(), tupleToUserset("parent", "banned"))) }
                    relation("allow_build") { set(union(thisUserset(), tupleToUserset("parent", "allow_build"))) }
                    relation("deny_build") { set(union(thisUserset(), tupleToUserset("parent", "deny_build"))) }
                    relation("effective_build") {
                        set(
                            exclusion(
                                computed("allow_build"),
                                union(computed("banned"), computed("deny_build"))
                            )
                        )
                    }
                }
            }
        }
        registry.validateNoCyclesAndMissingRefs()

        val parentId = UUID.randomUUID().toString()
        val childId = UUID.randomUUID().toString()
        val userA = UUID.randomUUID()
        val userB = UUID.randomUUID()
        val t0 = Instant.parse("2026-12-06T10:00:00Z")
        val tExpired = t0.plusSeconds(61)

        val snap = ZanzibarSnapshot(
            zookie = Zookie(10L),
            tuples = listOf(
                AuthzTuple("zone", childId, "parent", "zone", parentId),
                AuthzTuple("zone", parentId, "allow_build", "user", "*"),
                // userA is banned on parent for 60s
                AuthzTuple("zone", parentId, "banned", "user", userA.toString(), expiresAt = t0.plusSeconds(60)),
                // userB is explicitly denied on child
                AuthzTuple("zone", childId, "deny_build", "user", userB.toString())
            )
        )

        // At t0: userA is blocked by parent ban, userB is blocked by child deny_build
        assertFalse(snap.check(AuthzSubject.user(userA), "zone", childId, "effective_build", registry, t0))
        assertFalse(snap.check(AuthzSubject.user(userB), "zone", childId, "effective_build", registry, t0))

        // At tExpired (after 60s): userA ban immediately expires without background sweep (INV-AUTHZ-001)
        assertTrue(snap.check(AuthzSubject.user(userA), "zone", childId, "effective_build", registry, tExpired))
        // userB remains denied permanently
        assertFalse(snap.check(AuthzSubject.user(userB), "zone", childId, "effective_build", registry, tExpired))
    }

    @Test
    fun `validateNoCyclesAndMissingRefs fails closed on cyclic or undefined schema`() {
        val cyclic = ZanzibarNamespaceRegistry().apply {
            register {
                namespace("bad") {
                    relation("a") { set(computed("b")) }
                    relation("b") { set(computed("a")) }
                }
            }
        }
        assertThrows(IllegalStateException::class.java) {
            cyclic.validateNoCyclesAndMissingRefs()
        }

        val missing = ZanzibarNamespaceRegistry().apply {
            register {
                namespace("bad2") {
                    relation("a") { set(computed("non_existent")) }
                }
            }
        }
        assertThrows(IllegalStateException::class.java) {
            missing.validateNoCyclesAndMissingRefs()
        }
    }

    @Test
    fun `evaluateCommand resolves bare roots, hierarchical wildcards, deny priority, and removes implicit staff_admin fallback`() {
        SuitAuthzEngine.registry.clearForTest()
        SuitAuthzEngine.registerCoreNamespaces()

        val modUuid = UUID.randomUUID()
        val adminUuid = UUID.randomUUID()
        val ownerUuid = UUID.randomUUID()
        val plainUuid = UUID.randomUUID()

        SuitAuthzEngine.snapshotCache.replaceForTest(
            listOf(
                AuthzTuple("command", "suit.ops.*", "execute", "user", modUuid.toString()),
                AuthzTuple("command", "spark.*", "execute", "server", "global", "staff_admin"),
                AuthzTuple("command", "spark.tickmonitor", "deny", "user", adminUuid.toString()),
                AuthzTuple("command", "suit.ops.*", "execute", "server", "global", "staff_admin"),
                AuthzTuple("server", "global", "staff_admin", "user", adminUuid.toString()),
                AuthzTuple("server", "global", "staff_owner", "user", ownerUuid.toString())
            ),
            Zookie(5L)
        )

        // Direct user grant + hierarchical wildcard
        assertTrue(SuitAuthzEngine.checkCommand(modUuid, "suit.ops.sanction"))
        assertFalse(SuitAuthzEngine.checkCommand(modUuid, "suit.zone.delete"))

        // staff_admin NO LONGER gets implicit access to unseeded nodes like suit.zone.delete, suit.owner, or grim.exempt
        assertTrue(SuitAuthzEngine.checkCommand(adminUuid, "suit.ops.sanction"))
        assertFalse(SuitAuthzEngine.checkCommand(adminUuid, "suit.zone.delete"))
        assertFalse(SuitAuthzEngine.checkCommand(adminUuid, "suit.owner"))
        assertFalse(SuitAuthzEngine.checkCommand(adminUuid, "grim.exempt"))

        // Bare root "spark" matches command:spark.*#execute (case/whitespace normalized)
        org.junit.jupiter.api.Assertions.assertEquals(
            CommandAuthzDecision.ALLOW,
            SuitAuthzEngine.evaluateCommand(adminUuid, "  Spark  ")
        )
        org.junit.jupiter.api.Assertions.assertEquals(
            CommandAuthzDecision.ALLOW,
            SuitAuthzEngine.evaluateCommand(ownerUuid, "spark.profiler")
        )

        // Deny across any candidate overrides wildcard execute
        org.junit.jupiter.api.Assertions.assertEquals(
            CommandAuthzDecision.DENY,
            SuitAuthzEngine.evaluateCommand(adminUuid, "spark.tickmonitor")
        )
        assertFalse(SuitAuthzEngine.checkCommand(adminUuid, "spark.tickmonitor"))

        // Unset when neither deny nor execute matches
        org.junit.jupiter.api.Assertions.assertEquals(
            CommandAuthzDecision.UNSET,
            SuitAuthzEngine.evaluateCommand(plainUuid, "suit.ops.sanction")
        )
        org.junit.jupiter.api.Assertions.assertEquals(
            CommandAuthzDecision.UNSET,
            SuitAuthzEngine.evaluateCommand(plainUuid, "   ")
        )
    }

    @Test
    fun `FabricPermissionsBridge maps ALLOW, DENY, and UNSET privileged vs non-privileged roots while keeping console DEFAULT`() {
        SuitAuthzEngine.registry.clearForTest()
        SuitAuthzEngine.registerCoreNamespaces()

        val adminUuid = UUID.randomUUID()
        val plainUuid = UUID.randomUUID()
        SuitAuthzEngine.snapshotCache.replaceForTest(
            listOf(
                AuthzTuple("command", "spark.*", "execute", "server", "global", "staff_admin"),
                AuthzTuple("command", "spark.heapdump", "deny", "user", adminUuid.toString()),
                AuthzTuple("command", "styledchat.color", "deny", "user", plainUuid.toString()),
                AuthzTuple("server", "global", "staff_admin", "user", adminUuid.toString())
            ),
            Zookie(6L)
        )

        // ALLOW -> TriState.TRUE (bare root and dotted)
        org.junit.jupiter.api.Assertions.assertEquals(
            net.fabricmc.fabric.api.util.TriState.TRUE,
            FabricPermissionsBridge.evaluatePlayerPermission(adminUuid, "spark")
        )
        org.junit.jupiter.api.Assertions.assertEquals(
            net.fabricmc.fabric.api.util.TriState.TRUE,
            FabricPermissionsBridge.evaluatePlayerPermission(adminUuid, "Spark.Profiler")
        )

        // Explicit command#deny -> TriState.FALSE (even on non-privileged node)
        org.junit.jupiter.api.Assertions.assertEquals(
            net.fabricmc.fabric.api.util.TriState.FALSE,
            FabricPermissionsBridge.evaluatePlayerPermission(adminUuid, "spark.heapdump")
        )
        org.junit.jupiter.api.Assertions.assertEquals(
            net.fabricmc.fabric.api.util.TriState.FALSE,
            FabricPermissionsBridge.evaluatePlayerPermission(plainUuid, "styledchat.color")
        )

        // UNSET on privileged roots/prefixes -> TriState.FALSE (blocks vanilla ops.json OP fallback!)
        for (priv in listOf(
            "suit.ops",
            "suit.ops.config",
            "suit.owner",
            "suit.dev",
            "spark",
            "spark.profiler",
            "ledger.commands.inspect",
            "chunky",
            "chunkyborder.bypass.place",
            "servercore.tps",
            "bluemap.admin",
            "grim.exempt",
            "styledchat.reload",
            "styledplayerlist.reload",
            "voicechat.admin"
        )) {
            org.junit.jupiter.api.Assertions.assertEquals(
                net.fabricmc.fabric.api.util.TriState.FALSE,
                FabricPermissionsBridge.evaluatePlayerPermission(plainUuid, priv),
                "Expected TriState.FALSE for ungranted privileged node $priv"
            )
        }

        // UNSET on benign/unprivileged prefix -> TriState.DEFAULT (including 'suit', 'voicechat.speak', and 'sparkle.cosmetic')
        for (nonPriv in listOf("suit", "voicechat.speak", "minecraft.command.list", "sparkle.cosmetic")) {
            org.junit.jupiter.api.Assertions.assertEquals(
                net.fabricmc.fabric.api.util.TriState.DEFAULT,
                FabricPermissionsBridge.evaluatePlayerPermission(plainUuid, nonPriv),
                "Expected TriState.DEFAULT for non-privileged node $nonPriv"
            )
        }

        // Console / non-player CommandSourceStack (source.player == null) -> TriState.DEFAULT
        net.minecraft.SharedConstants.tryDetectVersion()
        net.minecraft.server.Bootstrap.bootStrap()
        val consoleSource = prd.minecraft.suit.core.command.testCommandSourceStack()
        org.junit.jupiter.api.Assertions.assertEquals(
            net.fabricmc.fabric.api.util.TriState.DEFAULT,
            FabricPermissionsBridge.evaluateSource(consoleSource, "suit.owner")
        )
    }

    @Test
    fun `buildCommandCandidates only appends dot-wildcard for bare roots so denying a_b_star does not deny parent a_b`() {
        SuitAuthzEngine.registry.clearForTest()
        SuitAuthzEngine.registerCoreNamespaces()

        val u = UUID.randomUUID()
        SuitAuthzEngine.snapshotCache.replaceForTest(
            listOf(
                AuthzTuple("command", "suit.ops.config", "execute", "user", u.toString()),
                AuthzTuple("command", "suit.ops.config.*", "deny", "user", u.toString())
            ),
            Zookie(7L)
        )

        assertTrue(SuitAuthzEngine.checkCommand(u, "suit.ops.config"))
        assertFalse(SuitAuthzEngine.checkCommand(u, "suit.ops.config.admin"))
    }
}
