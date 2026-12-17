package prd.minecraft.suit.authz

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import prd.minecraft.suit.IsolatedPostgresSchema
import prd.minecraft.suit.core.CoreModuleBootstrap
import prd.minecraft.suit.core.authz.AuthzObject
import prd.minecraft.suit.core.authz.AuthzSubject
import prd.minecraft.suit.core.authz.SuitAuthzEngine
import prd.minecraft.suit.core.authz.TupleMutation
import prd.minecraft.suit.social.GuildPermission
import prd.minecraft.suit.social.PartyManager
import prd.minecraft.suit.social.SocialIffResolver
import prd.minecraft.suit.social.SocialModule
import prd.minecraft.suit.social.SocialService
import prd.minecraft.suit.social.SocialSnapshotCache
import prd.minecraft.suit.zone.AclEffect
import prd.minecraft.suit.zone.ZoneAclSubjectType
import prd.minecraft.suit.zone.ZoneBounds
import prd.minecraft.suit.zone.ZonePermission
import prd.minecraft.suit.zone.ZonePolicyEvaluator
import prd.minecraft.suit.zone.ZoneProtectionModule
import prd.minecraft.suit.zone.ZoneService
import prd.minecraft.suit.zone.ZoneSnapshotCache
import prd.minecraft.suit.zone.ZoneType
import java.time.Duration
import java.util.UUID
import prd.minecraft.suit.social.acceptGuildInvite
import prd.minecraft.suit.social.assignRole
import prd.minecraft.suit.social.createGuild
import prd.minecraft.suit.social.createRole
import prd.minecraft.suit.social.inviteToGuild
import prd.minecraft.suit.zone.banPlayer
import prd.minecraft.suit.zone.createRootZone
import prd.minecraft.suit.zone.setAcl

class ZanzibarPostgresIntegrationTest {

    @AfterEach
    fun cleanup() {
        SuitAuthzEngine.snapshotCache.clear()
        SuitAuthzEngine.registry.clearForTest()
        SuitAuthzEngine.registerCoreNamespaces()
    }

    @Test
    fun `INV-AUTHZ-001 ExternalRelationResolver evaluates guild and zone SSOT live with zero dual-write and honors global ban exclusion`() = runBlocking {
        val specs = listOf(
            CoreModuleBootstrap.MIGRATION_SPEC,
            SocialModule.MIGRATION_SPEC,
            ZoneProtectionModule.MIGRATION_SPEC
        )
        IsolatedPostgresSchema.openOrSkip("suit_authz_ext", specs).use { iso ->
            val handle = iso.handle
            val leader = UUID.randomUUID()
            val officer = UUID.randomUUID()
            val outsider = UUID.randomUUID()

            handle.dbQuery {
                val conn = connection
                for ((u, name) in listOf(leader to "Leader", officer to "Officer", outsider to "Outsider")) {
                    conn.prepareStatement("INSERT INTO users (uuid, username, balance) VALUES (?, ?, 10000)").use { st ->
                        st.setObject(1, u)
                        st.setString(2, name)
                        st.executeUpdate()
                    }
                }
            }

            val socialCache = SocialSnapshotCache()
            val social = SocialService(handle, socialCache)
            val zoneCache = ZoneSnapshotCache()
            val zoneSvc = ZoneService(handle, zoneCache)
            val zoneEvaluator = ZonePolicyEvaluator(zoneCache, SocialIffResolver(PartyManager(), socialCache))

            SuitAuthzEngine.registerCoreNamespaces()
            SocialModule.registerZanzibarNamespaces { socialCache.snapshot() }
            ZoneProtectionModule.registerZanzibarNamespaces({ zoneCache.snapshot() }, { zoneEvaluator })
            SuitAuthzEngine.validateSchemasFailClosed()

            val guildRes = social.createGuild(leader, "Aegis", "AEG")
            assertTrue(guildRes.success, guildRes.message)
            val guildId = guildRes.data!!.guildId

            assertTrue(social.inviteToGuild(leader, guildId, officer).success)
            assertTrue(social.acceptGuildInvite(officer, guildId).success)

            val roleRes = social.createRole(leader, guildId, "Architect", GuildPermission.maskOf(GuildPermission.ZONE_MANAGE, GuildPermission.ZONE_BUILD), 40)
            assertTrue(roleRes.success, roleRes.message)
            assertTrue(social.assignRole(leader, guildId, officer, roleRes.data!!.roleId).success)

            // Zero dual-write: authz_relation_tuples has 0 guild/zone duplicate rows
            val tupleCount = handle.readOnlyJdbc { conn ->
                conn.prepareStatement("SELECT COUNT(*) FROM authz_relation_tuples WHERE namespace IN ('guild', 'zone')").use { st ->
                    st.executeQuery().use { rs -> rs.next(); rs.getInt(1) }
                }
            }
            assertTrue(tupleCount == 0, "Expected 0 duplicated guild/zone rows in authz_relation_tuples, got $tupleCount")

            // Live read-only delegation through ExternalRelationResolver
            assertTrue(SuitAuthzEngine.check(AuthzSubject.user(leader), "guild", guildId.toString(), "zone_manage"))
            assertTrue(SuitAuthzEngine.check(AuthzSubject.user(officer), "guild", guildId.toString(), "zone_manage"))
            assertFalse(SuitAuthzEngine.check(AuthzSubject.user(outsider), "guild", guildId.toString(), "zone_manage"))

            // Zone creation + ACL + Ban live delegation
            val zoneRes = zoneSvc.createRootZone(
                actorUuid = officer,
                isAdmin = false,
                rawZoneKey = "aegis_dock",
                rawDisplayName = "Aegis Dock",
                zoneType = ZoneType.GUILD_OUTPOST,
                dimensionId = "minecraft:overworld",
                bounds = ZoneBounds.Aabb3D(0, 0, 0, 64, 128, 64),
                ownerGuildId = guildId,
                ownerUserUuid = null
            )
            assertTrue(zoneRes.success, zoneRes.message)
            val zoneId = zoneRes.data!!.zoneId

            // Audit #6: Guild owner (leader + ZONE_MANAGE officer) resolves zone#manage & zone#owner live
            assertTrue(SuitAuthzEngine.check(AuthzSubject.user(leader), "zone", zoneId.toString(), "manage"))
            assertTrue(SuitAuthzEngine.check(AuthzSubject.user(officer), "zone", zoneId.toString(), "manage"))
            assertTrue(SuitAuthzEngine.check(AuthzSubject.user(leader), "zone", zoneId.toString(), "owner"))
            assertFalse(SuitAuthzEngine.check(AuthzSubject.user(outsider), "zone", zoneId.toString(), "manage"))

            assertTrue(
                zoneSvc.setAcl(
                    actorUuid = officer,
                    isAdmin = false,
                    zoneId = zoneId,
                    subjectType = ZoneAclSubjectType.EVERYONE,
                    subjectId = null,
                    subjectSubId = null,
                    permissionsMask = ZonePermission.maskOf(ZonePermission.ENTRY, ZonePermission.BUILD),
                    effect = AclEffect.ALLOW
                ).success
            )
            assertTrue(SuitAuthzEngine.check(AuthzSubject.user(outsider), "zone", zoneId.toString(), "build"))

            // Audit #6: Explicit player DENY ACL overrides EVERYONE ALLOW in ExternalRelationResolver
            assertTrue(
                zoneSvc.setAcl(
                    actorUuid = officer,
                    isAdmin = false,
                    zoneId = zoneId,
                    subjectType = ZoneAclSubjectType.PLAYER,
                    subjectId = outsider,
                    subjectSubId = null,
                    permissionsMask = ZonePermission.maskOf(ZonePermission.BUILD),
                    effect = AclEffect.DENY
                ).success
            )
            assertFalse(SuitAuthzEngine.check(AuthzSubject.user(outsider), "zone", zoneId.toString(), "build"))
            assertTrue(SuitAuthzEngine.check(AuthzSubject.user(outsider), "zone", zoneId.toString(), "entry"))

            // Banning outsider on zone immediately blocks zone#entry via exclusion
            assertTrue(zoneSvc.banPlayer(officer, false, zoneId, outsider, "trespass", Duration.ofMinutes(10)).success)
            assertFalse(SuitAuthzEngine.check(AuthzSubject.user(outsider), "zone", zoneId.toString(), "entry"))

            // Global server:global#banned exclusion overrides guild#zone_manage without touching guild tables!
            handle.dbQuery {
                SuitAuthzEngine.writeTuplesInTx(
                    this,
                    listOf(TupleMutation.Upsert(AuthzObject("server", "global"), "banned", AuthzSubject.user(officer))),
                    null,
                    "system ban test"
                )
            }
            SuitAuthzEngine.snapshotCache.refreshFromDatabase(handle)
            assertFalse(SuitAuthzEngine.check(AuthzSubject.user(officer), "guild", guildId.toString(), "zone_manage"))
        }
    }

    @Test
    fun `INV-AUTHZ-002 concurrent Zookie checkAtLeast prevents New-Enemy stale reads`() = runBlocking {
        SuitAuthzEngine.registerCoreNamespaces()
        val specs = listOf(CoreModuleBootstrap.MIGRATION_SPEC)
        IsolatedPostgresSchema.openOrSkip("suit_zookie", specs).use { iso ->
            val handle = iso.handle
            // Inject DatabaseManager handle via reflection-free test path: write via handle directly and test monotonic zookie
            val target = UUID.randomUUID()
            val obj = AuthzObject("server", "global")
            val subj = AuthzSubject.user(target)

            val z1 = handle.dbQuery {
                SuitAuthzEngine.writeTuplesInTx(
                    this,
                    listOf(TupleMutation.Upsert(obj, "staff_moderator", subj)),
                    null,
                    "grant mod"
                )
            }
            assertTrue(z1.seq >= 1L)
            SuitAuthzEngine.snapshotCache.refreshFromDatabase(handle)
            assertTrue(SuitAuthzEngine.check(subj, "server", "global", "staff_moderator"))

            // Concurrent revocations + stale-snapshot checkAtLeast
            val z2 = handle.dbQuery {
                SuitAuthzEngine.writeTuplesInTx(
                    this,
                    listOf(TupleMutation.Delete(obj, "staff_moderator", subj)),
                    null,
                    "revoke mod"
                )
            }
            assertTrue(z2 > z1)

            // Snapshot is still at z1 (stale!), simulate 8 concurrent callers refreshing and checking
            val results = (1..8).map {
                async(Dispatchers.IO) {
                    val snap = SuitAuthzEngine.snapshotCache.refreshFromDatabase(handle)
                    assertTrue(snap.zookie >= z2)
                    snap.check(subj, "server", "global", "staff_moderator", SuitAuthzEngine.registry)
                }
            }.awaitAll()

            assertTrue(results.all { !it }, "All concurrent readers must observe revocation at >= z2")

            // Audit #1: markDirty() sets requestedVersion > loadedVersion; reconcileIfDirty refreshes cleanly
            SuitAuthzEngine.snapshotCache.markDirty()
            assertTrue(SuitAuthzEngine.snapshotCache.isDirty())
            val reconciled = SuitAuthzEngine.snapshotCache.reconcileIfDirty(handle)
            assertTrue(reconciled != null && reconciled.zookie >= z2)
            assertFalse(SuitAuthzEngine.snapshotCache.isDirty())
        }
    }

    @Test
    fun `INV-AUTHZ-002 C1-03 concurrent writeTuplesInTx serializes via advisory lock so checkFresh never misses committed earlier zookie`() = runBlocking {
        IsolatedPostgresSchema.openOrSkip("suit_c103_adv", listOf(CoreModuleBootstrap.MIGRATION_SPEC)).use { iso ->
            val handle = iso.handle
            SuitAuthzEngine.registerCoreNamespaces()
            SuitAuthzEngine.validateSchemasFailClosed()
            SuitAuthzEngine.snapshotCache.refreshFromDatabase(handle)

            val subjects = (0 until 8).map { UUID.randomUUID() }
            val writer0AcquiredLock = java.util.concurrent.CountDownLatch(1)

            val writer0 = async(Dispatchers.IO) {
                handle.dbQuery {
                    val z = SuitAuthzEngine.writeTuplesInTx(
                        this,
                        listOf(TupleMutation.Upsert(AuthzObject("server", "global"), "staff_moderator", AuthzSubject.user(subjects[0]))),
                        null,
                        "c103 writer 0"
                    )
                    writer0AcquiredLock.countDown()
                    Thread.sleep(25L)
                    z
                }
            }

            writer0AcquiredLock.await()
            val raceGate = java.util.concurrent.CountDownLatch(1)
            val otherWriters = (1 until 8).map { idx ->
                async(Dispatchers.IO) {
                    raceGate.await()
                    handle.dbQuery {
                        SuitAuthzEngine.writeTuplesInTx(
                            this,
                            listOf(TupleMutation.Upsert(AuthzObject("server", "global"), "staff_moderator", AuthzSubject.user(subjects[idx]))),
                            null,
                            "c103 writer $idx"
                        )
                    }
                }
            }
            raceGate.countDown()

            val z0 = writer0.await()
            val restZookies = otherWriters.awaitAll()
            val allZookies = listOf(z0) + restZookies

            org.junit.jupiter.api.Assertions.assertEquals(8, allZookies.map { it.seq }.distinct().size, "Every serialized write must obtain a unique zookie")
            assertTrue(restZookies.all { it > z0 }, "pg_advisory_xact_lock must serialize later writers strictly after writer 0 (z0=${z0.seq}, rest=${restZookies.map { it.seq }})")

            for ((idx, z) in allZookies.withIndex()) {
                assertTrue(
                    SuitAuthzEngine.checkFresh(AuthzSubject.user(subjects[idx]), "server", "global", "staff_moderator", minZookie = z, handle = handle),
                    "checkFresh at minZookie=${z.seq} must observe committed tuple for subject $idx"
                )
            }
        }
    }
}
