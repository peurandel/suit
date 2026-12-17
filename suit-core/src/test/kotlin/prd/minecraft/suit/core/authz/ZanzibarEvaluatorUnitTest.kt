package prd.minecraft.suit.core.authz

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import prd.minecraft.suit.core.command.SuitCorePermCommand
import java.time.Instant
import java.util.UUID

class ZanzibarEvaluatorUnitTest {

    @AfterEach
    fun tearDown() {
        SuitAuthzEngine.snapshotCache.clear()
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
    fun `checkCommand resolves hierarchical wildcards and staff_admin fallback`() {
        SuitAuthzEngine.registry.clearForTest()
        SuitAuthzEngine.registerCoreNamespaces()

        val modUuid = UUID.randomUUID()
        val adminUuid = UUID.randomUUID()
        val plainUuid = UUID.randomUUID()

        SuitAuthzEngine.snapshotCache.replaceForTest(
            listOf(
                AuthzTuple("command", "suit.ops.*", "execute", "user", modUuid.toString()),
                AuthzTuple("server", "global", "staff_admin", "user", adminUuid.toString())
            ),
            Zookie(5L)
        )

        assertTrue(SuitAuthzEngine.checkCommand(modUuid, "suit.ops.sanction"))
        assertFalse(SuitAuthzEngine.checkCommand(modUuid, "suit.zone.delete"))
        assertTrue(SuitAuthzEngine.checkCommand(adminUuid, "suit.zone.delete"))
        assertFalse(SuitAuthzEngine.checkCommand(plainUuid, "suit.ops.sanction"))
    }

    @Test
    fun `tupleMutationComparator orders DeleteByObject first, then canonical subject keys before Delete vs Upsert (BK-002)`() {
        val delAll = TupleMutation.DeleteByObject("zone", "z1", "")
        val delRel = TupleMutation.DeleteByObject("zone", "z1", "member")
        val delA = TupleMutation.Delete("zone", "z1", "member", "user", "a", null)
        val upsA = TupleMutation.Upsert("zone", "z1", "member", "user", "a", null)
        val upsARel = TupleMutation.Upsert("zone", "z1", "member", "user", "a", "leader")
        val delB = TupleMutation.Delete("zone", "z1", "member", "user", "b", null)
        val upsB = TupleMutation.Upsert("zone", "z1", "member", "guild", "g1", "member")

        val expected = listOf(delAll, delRel, upsB, delA, upsA, upsARel, delB)
        assertEquals(expected, expected.reversed().sortedWith(SuitAuthzEngine.tupleMutationComparator))
        assertEquals(
            listOf(upsA, delB),
            listOf(delB, upsA).sortedWith(SuitAuthzEngine.tupleMutationComparator)
        )
    }

    @Test
    fun `ZanzibarSnapshotCache rejects zookie rollback on same schema but permits schema switch`() {
        val cache = ZanzibarSnapshotCache()
        cache.markDirty()
        assertTrue(cache.publishLoaded(ZanzibarSnapshot(Zookie(10L), emptyList()), versionAtStart = 1L, schemaKey = "schema_a"))
        assertEquals(10L, cache.snapshot().zookie.seq)
        assertFalse(cache.isDirty())

        // Lower zookie on the same schema is rejected and keeps cache dirty for retry.
        cache.markDirty()
        assertFalse(cache.publishLoaded(ZanzibarSnapshot(Zookie(9L), emptyList()), versionAtStart = 2L, schemaKey = "schema_a"))
        assertEquals(10L, cache.snapshot().zookie.seq)
        assertTrue(cache.isDirty())

        // Switching to a different schema permits starting from a lower zookie sequence.
        assertTrue(cache.publishLoaded(ZanzibarSnapshot(Zookie(1L), emptyList()), versionAtStart = 2L, schemaKey = "schema_b"))
        assertEquals(1L, cache.snapshot().zookie.seq)
        assertFalse(cache.isDirty())
    }

    @Test
    fun `BK-004 server_global banned immediately strips subordinate staff, council, judiciary, event_host, and command execute while owner stays immune`() {
        SuitAuthzEngine.registry.clearForTest()
        SuitAuthzEngine.registerCoreNamespaces()
        SuitAuthzEngine.validateSchemasFailClosed()

        val owner = UUID.randomUUID()
        val admin = UUID.randomUUID()
        val mod = UUID.randomUUID()
        val councilJudge = UUID.randomUUID()
        val eventHost = UUID.randomUUID()

        SuitAuthzEngine.snapshotCache.replaceForTest(
            listOf(
                AuthzTuple("server", "global", "staff_owner", "user", owner.toString()),
                AuthzTuple("server", "global", "banned", "user", owner.toString()),
                AuthzTuple("server", "global", "staff_admin", "user", admin.toString()),
                AuthzTuple("server", "global", "banned", "user", admin.toString()),
                AuthzTuple("command", "suit.zone.delete", "execute", "user", admin.toString()),
                AuthzTuple("server", "global", "staff_moderator", "user", mod.toString()),
                AuthzTuple("server", "global", "banned", "user", mod.toString()),
                AuthzTuple("command", "suit.ops.sanction", "execute", "user", mod.toString()),
                AuthzTuple("mothership", "main", "council_member", "user", councilJudge.toString()),
                AuthzTuple("mothership", "main", "judiciary", "user", councilJudge.toString()),
                AuthzTuple("server", "global", "banned", "user", councilJudge.toString()),
                AuthzTuple("server", "global", "event_host", "user", eventHost.toString()),
                AuthzTuple("server", "global", "banned", "user", eventHost.toString())
            ),
            Zookie(20L)
        )

        // staff_owner stays immune against lockout
        assertTrue(SuitAuthzEngine.check(AuthzSubject.user(owner), "server", "global", "staff_owner"))
        assertTrue(SuitAuthzEngine.check(AuthzSubject.user(owner), "server", "global", "staff_admin"))
        assertTrue(SuitAuthzEngine.check(AuthzSubject.user(owner), "server", "global", "staff_moderator"))
        assertTrue(SuitAuthzEngine.checkCommand(owner, "suit.ops.perm"))

        // Subordinate roles & direct command nodes are revoked immediately when server:global#banned is present
        assertFalse(SuitAuthzEngine.check(AuthzSubject.user(admin), "server", "global", "staff_admin"))
        assertFalse(SuitAuthzEngine.check(AuthzSubject.user(admin), "server", "global", "staff_moderator"))
        assertFalse(SuitAuthzEngine.checkCommand(admin, "suit.zone.delete"))
        assertFalse(SuitAuthzEngine.check(AuthzSubject.user(mod), "server", "global", "staff_moderator"))
        assertFalse(SuitAuthzEngine.checkCommand(mod, "suit.ops.sanction"))
        assertFalse(SuitAuthzEngine.check(AuthzSubject.user(councilJudge), "mothership", "main", "council_member"))
        assertFalse(SuitAuthzEngine.check(AuthzSubject.user(councilJudge), "mothership", "main", "judiciary"))
        assertFalse(SuitAuthzEngine.check(AuthzSubject.user(eventHost), "server", "global", "event_host"))
    }

    @Test
    fun `NEW-005 rawStaffRank ignores banned exclusion and SuitCorePermCommand enforces server staff hierarchy`() {
        val t0 = Instant.parse("2026-12-13T01:00:00Z")
        val owner = UUID.randomUUID()
        val admin = UUID.randomUUID()
        val mod = UUID.randomUUID()
        val plain = UUID.randomUUID()

        SuitAuthzEngine.snapshotCache.replaceForTest(
            listOf(
                AuthzTuple("server", "global", "staff_owner", "user", owner.toString()),
                AuthzTuple("server", "global", "staff_admin", "user", admin.toString()),
                AuthzTuple("server", "global", "banned", "user", admin.toString()),
                AuthzTuple("server", "global", "staff_moderator", "user", mod.toString())
            ),
            Zookie(25L)
        )

        assertEquals(3, SuitAuthzEngine.rawStaffRank(owner, t0))
        assertEquals(2, SuitAuthzEngine.rawStaffRank(admin, t0))
        assertEquals(1, SuitAuthzEngine.rawStaffRank(mod, t0))
        assertEquals(0, SuitAuthzEngine.rawStaffRank(plain, t0))

        val global = AuthzObject("server", "global")
        // Moderator cannot mutate staff_moderator / staff_admin / staff_owner or arbitrary command nodes
        assertFalse(SuitCorePermCommand.canMutateTuple(false, 1, global, "staff_moderator"))
        assertFalse(SuitCorePermCommand.canMutateTuple(false, 1, global, "staff_admin"))
        assertFalse(SuitCorePermCommand.canMutateTuple(false, 1, global, "staff_owner"))
        assertFalse(SuitCorePermCommand.canMutateTuple(false, 1, AuthzObject("command", "suit.zone.tp"), "execute"))

        // Admin can mutate staff_moderator and normal command nodes, NOT staff_admin / staff_owner / suit.dev* / other namespaces
        assertTrue(SuitCorePermCommand.canMutateTuple(false, 2, global, "staff_moderator"))
        assertFalse(SuitCorePermCommand.canMutateTuple(false, 2, global, "staff_admin"))
        assertFalse(SuitCorePermCommand.canMutateTuple(false, 2, global, "staff_owner"))
        assertTrue(SuitCorePermCommand.canMutateTuple(false, 2, AuthzObject("command", "suit.zone.tp"), "execute"))
        assertFalse(SuitCorePermCommand.canMutateTuple(false, 2, AuthzObject("command", "suit.dev"), "execute"))
        assertFalse(SuitCorePermCommand.canMutateTuple(false, 2, AuthzObject("command", "suit.dev.probe"), "execute"))
        assertFalse(SuitCorePermCommand.canMutateTuple(false, 2, AuthzObject("zone", "spawn"), "admin"))

        // C1-01: server:global, mothership:main, and command reject user:* wildcards and userset subjects
        assertFalse(
            SuitCorePermCommand.canMutateTuple(
                false, 2, global, "banned", targetRank = 0, subject = AuthzSubject.WILDCARD_USER
            )
        )
        assertFalse(
            SuitCorePermCommand.canMutateTuple(
                false, 2, global, "banned", targetRank = 0,
                subject = AuthzSubject.userset("server", "global", "staff_owner")
            )
        )
        assertFalse(
            SuitCorePermCommand.canMutateTuple(
                false, 2, AuthzObject("mothership", "main"), "council_member", targetRank = 0,
                subject = AuthzSubject.WILDCARD_USER
            )
        )
        assertFalse(
            SuitCorePermCommand.canMutateTuple(
                false, 2, AuthzObject("command", "suit.ops.sanction"), "execute", targetRank = 0,
                subject = AuthzSubject.WILDCARD_USER
            )
        )
        assertFalse(
            SuitCorePermCommand.canMutateTuple(
                false, 3, AuthzObject("command", "suit.ops.sanction"), "execute", targetRank = 0,
                subject = AuthzSubject.userset("server", "global", "staff_moderator")
            )
        )
        assertTrue(
            SuitCorePermCommand.canMutateTuple(
                false, 2, global, "staff_moderator", targetRank = 0, subject = AuthzSubject.user(mod)
            )
        )
        assertTrue(
            SuitCorePermCommand.canMutateTuple(
                false, 2, AuthzObject("command", "suit.ops.sanction"), "execute", targetRank = 1,
                subject = AuthzSubject.user(mod)
            )
        )

        // Break-glass only: admin (rank 2) CANNOT directly mutate banned/muted/trade_frozen/exiled or suit.ops/suit.ops.config*
        assertFalse(SuitCorePermCommand.canMutateTuple(false, 2, global, "banned", targetRank = 3))
        assertFalse(SuitCorePermCommand.canMutateTuple(false, 2, global, "banned", targetRank = 2))
        assertFalse(SuitCorePermCommand.canMutateTuple(false, 2, global, "banned", targetRank = 1))
        assertFalse(SuitCorePermCommand.canMutateTuple(false, 2, global, "muted", targetRank = 1))
        assertFalse(SuitCorePermCommand.canMutateTuple(false, 2, global, "trade_frozen", targetRank = 1))
        assertFalse(SuitCorePermCommand.canMutateTuple(false, 2, AuthzObject("mothership", "main"), "exiled", targetRank = 1))
        assertTrue(SuitCorePermCommand.canMutateTuple(false, 3, global, "banned", targetRank = 1, subject = AuthzSubject.user(mod)))
        assertTrue(SuitCorePermCommand.canMutateTuple(false, 3, global, "muted", targetRank = 0, subject = AuthzSubject.user(plain)))
        assertTrue(SuitCorePermCommand.canMutateTuple(false, 3, global, "trade_frozen", targetRank = 0, subject = AuthzSubject.user(plain)))
        assertTrue(SuitCorePermCommand.canMutateTuple(false, 3, AuthzObject("mothership", "main"), "exiled", targetRank = 1, subject = AuthzSubject.user(mod)))
        assertFalse(SuitCorePermCommand.canMutateTuple(false, 3, global, "banned", targetRank = 3, subject = AuthzSubject.user(owner)))
        assertTrue(SuitCorePermCommand.canMutateTuple(true, 0, global, "banned", targetRank = 3, subject = AuthzSubject.user(owner)))
        assertFalse(SuitCorePermCommand.canMutateTuple(false, 2, AuthzObject("command", "suit.owner"), "execute"))
        assertFalse(SuitCorePermCommand.canMutateTuple(false, 2, AuthzObject("command", "suit.ops"), "execute"))
        assertFalse(SuitCorePermCommand.canMutateTuple(false, 2, AuthzObject("command", "suit.ops.config"), "execute"))
        assertFalse(SuitCorePermCommand.canMutateTuple(false, 2, AuthzObject("command", "suit.ops.config.admin"), "execute"))
        assertFalse(SuitCorePermCommand.canMutateTuple(false, 2, AuthzObject("command", "suit.ops.admin"), "execute"))
        assertFalse(SuitCorePermCommand.canMutateTuple(false, 2, AuthzObject("command", "suit.ops.perm"), "execute"))
        assertFalse(SuitCorePermCommand.canMutateTuple(false, 2, AuthzObject("command", "suit.ops.*"), "execute"))
        assertFalse(SuitCorePermCommand.canMutateTuple(false, 2, AuthzObject("command", "suit.*"), "execute"))
        assertFalse(SuitCorePermCommand.canMutateTuple(false, 2, AuthzObject("command", "*"), "execute"))
        assertTrue(SuitCorePermCommand.canMutateTuple(false, 2, AuthzObject("command", "suit.ops.sanction"), "execute"))
        assertTrue(SuitCorePermCommand.canMutateTuple(false, 3, AuthzObject("command", "suit.ops.perm"), "execute"))
        assertTrue(SuitCorePermCommand.canMutateTuple(false, 3, AuthzObject("command", "suit.ops"), "execute"))
        assertTrue(SuitCorePermCommand.canMutateTuple(false, 3, AuthzObject("command", "suit.ops.config.admin"), "execute"))

        // C1-02: mothership:main#exiled immediately revokes council_member and judiciary privileges
        val exiledCouncil = UUID.randomUUID()
        SuitAuthzEngine.snapshotCache.replaceForTest(
            listOf(
                AuthzTuple("mothership", "main", "council_member", "user", exiledCouncil.toString()),
                AuthzTuple("mothership", "main", "exiled", "user", exiledCouncil.toString())
            ),
            Zookie(26L)
        )
        assertFalse(SuitAuthzEngine.check(AuthzSubject.user(exiledCouncil), "mothership", "main", "council_member", t0))
        assertFalse(SuitAuthzEngine.check(AuthzSubject.user(exiledCouncil), "mothership", "main", "judiciary", t0))

        // Owner & console can mutate all roles
        assertTrue(SuitCorePermCommand.canMutateTuple(false, 3, global, "staff_owner"))
        assertTrue(SuitCorePermCommand.canMutateTuple(true, 0, global, "staff_owner"))
    }

    @Test
    fun `FabricPermissionsBridge maps suit owner nodes strictly to server global staff_owner`() {
        val owner = UUID.randomUUID()
        val impostor = UUID.randomUUID()
        SuitAuthzEngine.snapshotCache.replaceForTest(
            listOf(
                AuthzTuple("server", "global", "staff_owner", "user", owner.toString()),
                AuthzTuple("command", "suit.owner", "execute", "user", impostor.toString())
            ),
            Zookie(30L)
        )

        assertTrue(FabricPermissionsBridge.checkPermission(owner, "suit.owner"))
        assertTrue(FabricPermissionsBridge.checkPermission(owner, "SUIT.OWNER.RELOAD"))
        assertFalse(FabricPermissionsBridge.checkPermission(impostor, "suit.owner"))
        assertFalse(FabricPermissionsBridge.checkPermission(impostor, "suit.owner.bypass"))
    }
}
