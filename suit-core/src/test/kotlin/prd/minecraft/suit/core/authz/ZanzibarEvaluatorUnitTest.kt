package prd.minecraft.suit.core.authz

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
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
}
