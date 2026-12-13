package prd.minecraft.suit.zone

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import prd.minecraft.suit.database.DatabaseConfig
import prd.minecraft.suit.database.DatabaseHandle
import prd.minecraft.suit.database.UserRepository
import prd.minecraft.suit.social.DiplomacyStatus
import prd.minecraft.suit.social.GuildDisbandGuard
import prd.minecraft.suit.social.GuildDisbandListener
import prd.minecraft.suit.social.PartyManager
import prd.minecraft.suit.social.SocialIffResolver
import prd.minecraft.suit.social.SocialService
import prd.minecraft.suit.social.SocialSnapshotCache
import java.sql.Connection
import java.sql.DriverManager
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import prd.minecraft.suit.social.acceptDiplomacyProposal
import prd.minecraft.suit.social.acceptGuildInvite
import prd.minecraft.suit.social.createGuild
import prd.minecraft.suit.social.disbandGuild
import prd.minecraft.suit.social.inviteToGuild
import prd.minecraft.suit.social.offerMercenaryContract
import prd.minecraft.suit.social.proposeDiplomacy
import prd.minecraft.suit.social.setDiplomacy

class AuditBatch3ZoneSocialPostgresIntegrationTest {
    companion object {
        private var baseConfig: DatabaseConfig? = null
        private var isolatedSchema: String? = null
        private var db: DatabaseHandle? = null
        private lateinit var users: UserRepository
        private lateinit var socialCache: SocialSnapshotCache
        private lateinit var partyManager: PartyManager
        private lateinit var iffResolver: SocialIffResolver
        private lateinit var zoneCache: ZoneSnapshotCache
        private lateinit var shieldEngine: ZoneShieldCombatEngine
        private lateinit var socialService: SocialService
        private lateinit var zoneService: ZoneService

        @JvmStatic
        @BeforeAll
        fun setUp() = runBlocking {
            val cfg = DatabaseConfig.fromTestEnv()
            assumeTrue(cfg != null, "PostgreSQL test env (SUIT_TEST_DB_URL) not configured")
            val schemaName = "suit_batch3_${UUID.randomUUID().toString().replace("-", "").take(12)}"
            baseConfig = cfg
            isolatedSchema = schemaName
            val handle = DatabaseHandle.connect(cfg!!.copy(schema = schemaName), runMigrations = true)
            db = handle
            users = UserRepository(handle)
            socialCache = SocialSnapshotCache()
            partyManager = PartyManager()
            iffResolver = SocialIffResolver(partyManager, socialCache)
            zoneCache = ZoneSnapshotCache()
            shieldEngine = ZoneShieldCombatEngine(zoneCache).also { engine ->
                zoneCache.addPublishListener { snap -> engine.syncFromSnapshot(snap) }
            }
            zoneService = ZoneService(handle, zoneCache, shieldEngine)
            socialService = SocialService(
                db = handle,
                snapshotCache = socialCache,
                disbandGuards = {
                    listOf(GuildDisbandGuard { jdbc, guildId ->
                        ZoneService.validateAndPrepareGuildDisband(jdbc, guildId)
                    })
                },
                disbandListeners = {
                    listOf(GuildDisbandListener { _ ->
                        zoneCache.refreshBestEffort(handle)
                    })
                }
            )
        }

        @JvmStatic
        @AfterAll
        fun tearDown() {
            db?.close()
            val cfg = baseConfig ?: return
            val schema = isolatedSchema ?: return
            runCatching {
                DriverManager.getConnection(cfg.jdbcUrl, cfg.username, cfg.password).use { conn ->
                    conn.createStatement().use { it.execute("DROP SCHEMA IF EXISTS \"$schema\" CASCADE") }
                }
            }
        }
    }

    @Test
    fun `H-01 H-17 cross-service concurrent rechargeShieldBattery vs SocialService and ZoneService writes have zero AB-BA deadlocks and auto-ensure actor user`() { runBlocking {
        val handle = db!!
        val leaderA = UUID.randomUUID()
        val officerA = UUID.randomUUID()
        val leaderB = UUID.randomUUID()
        val merc = UUID.randomUUID()
        val unjoinedAdmin = UUID.randomUUID() // Never inserted into users table -> verifies H-17 ensureUserRow!
        users.upsertOnJoin(leaderA, "H01LeaderA")
        users.upsertOnJoin(officerA, "H01OfficerA")
        users.upsertOnJoin(leaderB, "H01LeaderB")
        users.upsertOnJoin(merc, "H01Merc")

        // Credit large balance to leaderA for repeated shield recharges
        handle.dbQuery {
            val jdbc = connection
            jdbc.prepareStatement("UPDATE users SET balance = 10000000 WHERE uuid = ?").use { stmt ->
                stmt.setObject(1, leaderA)
                stmt.executeUpdate()
            }
        }

        val guildA = socialService.createGuild(leaderA, "DagGuildA", "DGA").data!!
        val guildB = socialService.createGuild(leaderB, "DagGuildB", "DGB").data!!
        assertTrue(socialService.inviteToGuild(leaderA, guildA.guildId, officerA).success)
        assertTrue(socialService.acceptGuildInvite(officerA, guildA.guildId).success)

        // H-17: Admin without pre-existing users row creates zone cleanly without FK 23503!
        val adminZone = zoneService.createRootZone(
            actorUuid = unjoinedAdmin,
            isAdmin = true,
            rawZoneKey = "h17_admin_ensure",
            rawDisplayName = "H17 Admin Ensure",
            zoneType = ZoneType.ADMIN_PUBLIC,
            dimensionId = "minecraft:overworld",
            bounds = ZoneBounds.Aabb3D(5000, 0, 5000, 5020, 100, 5020),
            ownerGuildId = null
        )
        assertTrue(adminZone.success, "H-17: Unjoined admin actor must auto-ensure users row without FK 23503: ${adminZone.message}")

        val ship = zoneService.createRootZone(
            actorUuid = leaderA,
            isAdmin = false,
            rawZoneKey = "h01_dag_ship",
            rawDisplayName = "DAG Ship",
            zoneType = ZoneType.GUILD_SHIP,
            dimensionId = "minecraft:overworld",
            bounds = ZoneBounds.Aabb3D(6000, 0, 6000, 6060, 120, 6060),
            ownerGuildId = guildA.guildId
        ).data!!

        // Lower shield HP so rechargeShieldBattery can repeatedly debit balance + lock guild
        assertTrue(zoneService.configureShieldParams(leaderA, true, ship.zoneId, 10_000L, 100L, false).success)

        // Hammer concurrent rechargeShieldBattery (users -> guilds -> zones) against SocialService & ZoneService writes
        val jobs = (1..12).flatMap { round ->
            listOf(
                async(Dispatchers.IO) {
                    zoneService.rechargeShieldBattery(leaderA, false, ship.zoneId, 10L)
                },
                async(Dispatchers.IO) {
                    socialService.proposeDiplomacy(leaderA, guildA.guildId, guildB.guildId, DiplomacyStatus.ALLY)
                },
                async(Dispatchers.IO) {
                    zoneService.setAcl(
                        actorUuid = leaderA,
                        isAdmin = false,
                        zoneId = ship.zoneId,
                        subjectType = ZoneAclSubjectType.PLAYER,
                        subjectId = officerA,
                        subjectSubId = null,
                        permissionsMask = ZonePermission.ENTRY.bit,
                        effect = AclEffect.ALLOW
                    )
                },
                async(Dispatchers.IO) {
                    zoneService.scheduleShieldWindow(leaderA, false, ship.zoneId, 127, (round * 60) % 1440, 120)
                },
                async(Dispatchers.IO) {
                    if (round == 1) {
                        socialService.offerMercenaryContract(leaderA, guildA.guildId, merc, Duration.ofMinutes(30))
                    } else {
                        zoneService.grantLease(
                            actorUuid = leaderA,
                            isAdmin = false,
                            zoneId = ship.zoneId,
                            tenantUuid = officerA,
                            leaseType = LeaseType.BOARDING_PASS,
                            duration = Duration.ofMinutes(10)
                        )
                    }
                }
            )
        }
        // Any PostgreSQL 40P01 deadlock would throw an exception here!
        jobs.awaitAll()
    } }

    @Test
    fun `H-05 disbandGuild blocks when active lease, siege, or WAR exists and cleans peaceful unleased zones with instant cache and shield sync`() = runBlocking {
        val leaderA = UUID.randomUUID()
        val leaderEnemy = UUID.randomUUID()
        val tenant = UUID.randomUUID()
        users.upsertOnJoin(leaderA, "H05LeaderA")
        users.upsertOnJoin(leaderEnemy, "H05Enemy")
        users.upsertOnJoin(tenant, "H05Tenant")

        val guildA = socialService.createGuild(leaderA, "DisbandGuardA", "DGA5").data!!
        val guildEnemy = socialService.createGuild(leaderEnemy, "DisbandEnemy", "DGE5").data!!

        val ship = zoneService.createRootZone(
            actorUuid = leaderA,
            isAdmin = false,
            rawZoneKey = "h05_ship",
            rawDisplayName = "H05 Ship",
            zoneType = ZoneType.GUILD_SHIP,
            dimensionId = "minecraft:overworld",
            bounds = ZoneBounds.Aabb3D(7000, 0, 7000, 7050, 120, 7050),
            ownerGuildId = guildA.guildId
        ).data!!
        val cabin = zoneService.createSubzone(
            actorUuid = leaderA,
            isAdmin = false,
            parentZoneId = ship.zoneId,
            rawZoneKey = "h05_cabin",
            rawDisplayName = "H05 Cabin",
            subzoneRole = SubzoneRole.CABIN,
            bounds = ZoneBounds.Aabb3D(7010, 10, 7010, 7020, 20, 7020)
        ).data!!

        // 1. Active exclusive lease blocks disbandGuild!
        val lease = zoneService.grantLease(
            actorUuid = leaderA,
            isAdmin = false,
            zoneId = cabin.zoneId,
            tenantUuid = tenant,
            leaseType = LeaseType.CABIN_LEASE,
            duration = Duration.ofHours(1),
            graceDuration = ZoneService.DEFAULT_EVICTION_GRACE
        ).data!!
        val blockedByLease = socialService.disbandGuild(leaderA, guildA.guildId)
        assertFalse(blockedByLease.success, "H-05: Active cabin lease must block guild disband")
        assertNotNull(zoneCache.snapshot().zonesById[ship.zoneId])

        // Tenant voluntarily cancels lease -> now unleased
        assertTrue(zoneService.revokeLease(tenant, false, lease.leaseId).success)

        // 2. Active WAR blocks disbandGuild while guild owns zones!
        assertTrue(socialService.setDiplomacy(leaderEnemy, guildEnemy.guildId, guildA.guildId, DiplomacyStatus.WAR).success)
        val blockedByWar = socialService.disbandGuild(leaderA, guildA.guildId)
        assertFalse(blockedByWar.success, "H-05: Active WAR with owned zones must block guild disband")

        // Mutual peace ends WAR
        assertTrue(socialService.proposeDiplomacy(leaderA, guildA.guildId, guildEnemy.guildId, DiplomacyStatus.NEUTRAL).success)
        assertTrue(socialService.acceptDiplomacyProposal(leaderEnemy, guildEnemy.guildId, guildA.guildId).success)

        // 3. Active SHIELD_ENGAGED siege state blocks disbandGuild!
        assertTrue(
            zoneService.transitionOperationalState(
                actorUuid = leaderA,
                isAdmin = true,
                zoneId = ship.zoneId,
                targetState = ZoneOperationalState.SHIELD_ENGAGED,
                reason = ZoneStateReason.ADMIN_OVERRIDE,
                duration = Duration.ofMinutes(30)
            ).success
        )
        val blockedBySiege = socialService.disbandGuild(leaderA, guildA.guildId)
        assertFalse(blockedBySiege.success, "H-05: Active SHIELD_ENGAGED zone must block guild disband")

        // Return to SAFE_HARBOR -> peaceful unleased empty zones can now be disbanded cleanly!
        assertTrue(
            zoneService.transitionOperationalState(
                actorUuid = leaderA,
                isAdmin = true,
                zoneId = ship.zoneId,
                targetState = ZoneOperationalState.SAFE_HARBOR,
                reason = ZoneStateReason.ADMIN_OVERRIDE,
                duration = null
            ).success
        )
        assertTrue(shieldEngine.currentHp(ship.zoneId) > 0L)

        val disbanded = socialService.disbandGuild(leaderA, guildA.guildId)
        assertTrue(disbanded.success, "H-05: Peaceful unleased guild must disband cleanly: ${disbanded.message}")
        assertNull(zoneCache.snapshot().zonesById[ship.zoneId], "ZoneSnapshotCache must remove disbanded guild zones immediately")
        assertNull(zoneCache.snapshot().zonesById[cabin.zoneId])
        assertEquals(0L, shieldEngine.currentHp(ship.zoneId), "ZoneShieldCombatEngine must evict disbanded guild shield state")
    }

    @Test
    fun `H-14 M-17 concurrent dispatchExpiredLeaseEvictions vs deleteZone and revokeLease have zero deadlocks and dirty ZoneSnapshotCache reconciles`() = runBlocking {
        val handle = db!!
        val leader = UUID.randomUUID()
        val tenant = UUID.randomUUID()
        users.upsertOnJoin(leader, "H14Leader")
        users.upsertOnJoin(tenant, "H14Tenant")

        val guild = socialService.createGuild(leader, "EvictDagGuild", "EDG").data!!
        val dispatchedEvents = CopyOnWriteArrayList<LeaseEvictionEvent>()
        val handler = ZoneEvictionHandler { ev -> dispatchedEvents.add(ev) }

        repeat(6) { idx ->
            val baseX = 8000 + idx * 100
            val ship = zoneService.createRootZone(
                actorUuid = leader,
                isAdmin = false,
                rawZoneKey = "h14_ship_$idx",
                rawDisplayName = "H14 Ship $idx",
                zoneType = ZoneType.GUILD_SHIP,
                dimensionId = "minecraft:overworld",
                bounds = ZoneBounds.Aabb3D(baseX, 0, 8000, baseX + 40, 100, 8040),
                ownerGuildId = guild.guildId
            ).data!!
            val lease = zoneService.grantLease(
                actorUuid = leader,
                isAdmin = false,
                zoneId = ship.zoneId,
                tenantUuid = tenant,
                leaseType = LeaseType.BOARDING_PASS,
                duration = Duration.ofSeconds(1),
                graceDuration = Duration.ZERO
            ).data!!

            val futureNow = Instant.now().plusSeconds(120)
            val evictionJob = async(Dispatchers.IO) {
                zoneService.dispatchExpiredLeaseEvictions(handler, nowOverride = futureNow)
            }
            val revokeJob = async(Dispatchers.IO) {
                zoneService.revokeLease(leader, false, lease.leaseId)
            }
            val deleteJob = async(Dispatchers.IO) {
                zoneService.deleteZone(leader, false, ship.zoneId)
            }
            evictionJob.await()
            revokeJob.await()
            deleteJob.await()
        }

        // M-17: Dirty flag reconciliation restores ZoneSnapshotCache cleanly
        zoneCache.markDirty()
        assertTrue(zoneCache.isDirty())
        assertTrue(zoneCache.reconcileIfDirty(handle))
        assertFalse(zoneCache.isDirty())
    }
}
