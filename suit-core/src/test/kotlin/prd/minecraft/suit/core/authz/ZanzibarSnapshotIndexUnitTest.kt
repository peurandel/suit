package prd.minecraft.suit.core.authz

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.UUID

class ZanzibarSnapshotIndexUnitTest {

    @Test
    fun `indexed snapshot preserves exact semantics for 1000 bans, expired tuples, wildcards, and usersets`() {
        val registry = ZanzibarNamespaceRegistry().apply {
            register {
                namespace("server") {
                    relation("staff_owner") { set(thisUserset()) }
                    relation("staff_admin") {
                        set(union(computed("staff_owner"), exclusion(thisUserset(), computed("banned"))))
                    }
                    relation("staff_moderator") {
                        set(union(computed("staff_admin"), exclusion(thisUserset(), computed("banned"))))
                    }
                    relation("banned") { set(thisUserset()) }
                }
                namespace("group") {
                    relation("member") { set(thisUserset()) }
                }
                namespace("doc") {
                    relation("viewer") { set(thisUserset()) }
                }
            }
        }

        val now = Instant.parse("2026-12-19T00:00:00Z")
        val expiredAdmin = UUID.randomUUID()
        val activeBannedAdmin = UUID.randomUUID()
        val cleanAdmin = UUID.randomUUID()
        val groupUser = UUID.randomUUID()
        val owner = UUID.randomUUID()

        val tuples = ArrayList<AuthzTuple>(1_010)
        repeat(1_000) {
            tuples += AuthzTuple(
                namespace = "server",
                objectId = "global",
                relation = "banned",
                subjectNamespace = "user",
                subjectId = UUID.randomUUID().toString(),
                expiresAt = null
            )
        }
        // Expired ban should NOT block expiredAdmin
        tuples += AuthzTuple("server", "global", "banned", "user", expiredAdmin.toString(), expiresAt = now.minusSeconds(10))
        tuples += AuthzTuple("server", "global", "staff_admin", "user", expiredAdmin.toString())
        // Both expired AND active ban on activeBannedAdmin — must block!
        tuples += AuthzTuple("server", "global", "banned", "user", activeBannedAdmin.toString(), expiresAt = now.minusSeconds(10))
        tuples += AuthzTuple("server", "global", "banned", "user", activeBannedAdmin.toString(), expiresAt = now.plusSeconds(60))
        tuples += AuthzTuple("server", "global", "staff_admin", "user", activeBannedAdmin.toString())
        // Clean admin & owner
        tuples += AuthzTuple("server", "global", "staff_admin", "user", cleanAdmin.toString())
        tuples += AuthzTuple("server", "global", "staff_owner", "user", owner.toString())
        // Userset indirection: group:eng#member -> doc:spec#viewer
        tuples += AuthzTuple("group", "eng", "member", "user", groupUser.toString())
        tuples += AuthzTuple("doc", "spec", "viewer", "group", "eng", subjectRelation = "member")
        // Wildcard user:* -> doc:public#viewer
        tuples += AuthzTuple("doc", "public", "viewer", "user", "*")

        val snap = ZanzibarSnapshot(Zookie(1L), tuples)

        assertTrue(snap.check(AuthzSubject.user(expiredAdmin), "server", "global", "staff_admin", registry, now))
        assertFalse(snap.check(AuthzSubject.user(activeBannedAdmin), "server", "global", "staff_admin", registry, now))
        assertTrue(snap.check(AuthzSubject.user(cleanAdmin), "server", "global", "staff_admin", registry, now))
        assertTrue(snap.check(AuthzSubject.user(owner), "server", "global", "staff_admin", registry, now))
        assertTrue(snap.check(AuthzSubject.user(groupUser), "doc", "spec", "viewer", registry, now))
        assertFalse(snap.check(AuthzSubject.user(cleanAdmin), "doc", "spec", "viewer", registry, now))
        assertTrue(snap.check(AuthzSubject.user(cleanAdmin), "doc", "public", "viewer", registry, now))

        // Direct staff rank ignores ban exclusion (matches NEW-005 contract)
        assertEquals(3, SuitAuthzEngine.rawStaffRankInSnapshot(snap, owner, now))
        assertEquals(2, SuitAuthzEngine.rawStaffRankInSnapshot(snap, activeBannedAdmin, now))
        assertEquals(0, SuitAuthzEngine.rawStaffRankInSnapshot(snap, groupUser, now))
        assertTrue(snap.hasDirectActive("server", "global", "staff_admin", AuthzSubject.user(expiredAdmin), now))
        assertFalse(snap.hasDirectActive("server", "global", "banned", AuthzSubject.user(expiredAdmin), now))
        assertTrue(snap.hasDirectActive("server", "global", "banned", AuthzSubject.user(activeBannedAdmin), now))
    }
}
