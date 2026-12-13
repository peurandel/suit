package prd.minecraft.suit.zone

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import prd.minecraft.suit.database.DatabaseConfig
import prd.minecraft.suit.database.DatabaseHandle
import prd.minecraft.suit.database.UserRepository
import prd.minecraft.suit.social.DiplomacyStatus
import prd.minecraft.suit.social.PartyManager
import prd.minecraft.suit.social.SocialIffResolver
import prd.minecraft.suit.social.SocialService
import prd.minecraft.suit.social.SocialSnapshotCache
import java.sql.Connection
import java.sql.DriverManager
import java.time.Duration
import java.time.Instant
import java.util.UUID
import prd.minecraft.suit.social.acceptDiplomacyProposal
import prd.minecraft.suit.social.acceptGuildInvite
import prd.minecraft.suit.social.createGuild
import prd.minecraft.suit.social.inviteToGuild
import prd.minecraft.suit.social.proposeDiplomacy
import prd.minecraft.suit.social.setDiplomacy

class AuditCriticalBatch2ZonePostgresIntegrationTest {
    companion object {
        private var baseConfig: DatabaseConfig? = null
        private var isolatedSchema: String? = null
        private var db: DatabaseHandle? = null
        private lateinit var users: UserRepository
        private lateinit var socialCache: SocialSnapshotCache
        private lateinit var partyManager: PartyManager
        private lateinit var iffResolver: SocialIffResolver
        private lateinit var socialService: SocialService
        private lateinit var zoneCache: ZoneSnapshotCache
        private lateinit var shieldEngine: ZoneShieldCombatEngine
        private lateinit var zoneService: ZoneService
        private lateinit var evaluator: ZonePolicyEvaluator

        @JvmStatic
        @BeforeAll
        fun setUp() = runBlocking {
            val cfg = DatabaseConfig.fromTestEnv()
            assumeTrue(cfg != null, "PostgreSQL test env (SUIT_TEST_DB_URL) not configured")
            val schemaName = "suit_batch2_${UUID.randomUUID().toString().replace("-", "").take(12)}"
            baseConfig = cfg
            isolatedSchema = schemaName
            val handle = DatabaseHandle.connect(cfg!!.copy(schema = schemaName), runMigrations = true)
            db = handle
            users = UserRepository(handle)
            socialCache = SocialSnapshotCache()
            partyManager = PartyManager()
            iffResolver = SocialIffResolver(partyManager, socialCache)
            socialService = SocialService(handle, socialCache)
            zoneCache = ZoneSnapshotCache()
            shieldEngine = ZoneShieldCombatEngine(zoneCache).also { engine ->
                zoneCache.addPublishListener { snap -> engine.syncFromSnapshot(snap) }
            }
            zoneService = ZoneService(handle, zoneCache, shieldEngine)
            evaluator = ZonePolicyEvaluator(zoneCache, iffResolver)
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
    fun `C-06 and C-11 INV-ZONE-005 active exclusive lease blocks landlord looting, building, ACL DENY, destructive flags, same-zone pistons, and 0-grace bypass`() = runBlocking {
        val landlord = UUID.randomUUID()
        val tenant = UUID.randomUUID()
        users.upsertOnJoin(landlord, "C06Landlord")
        users.upsertOnJoin(tenant, "C06Tenant")
        val guild = socialService.createGuild(landlord, "C06Guild", "C06").data!!

        val ship = zoneService.createRootZone(
            actorUuid = landlord, isAdmin = false, rawZoneKey = "c06_ship", rawDisplayName = "C06 Ship",
            zoneType = ZoneType.GUILD_SHIP, dimensionId = "minecraft:overworld",
            bounds = ZoneBounds.Aabb3D(2000, 50, 2000, 2060, 110, 2060),
            ownerGuildId = guild.guildId
        ).data!!
        val cabin = zoneService.createSubzone(
            actorUuid = landlord, isAdmin = false, parentZoneId = ship.zoneId,
            rawZoneKey = "c06_cabin", rawDisplayName = "C06 Cabin",
            subzoneRole = SubzoneRole.CABIN,
            bounds = ZoneBounds.Aabb3D(2010, 55, 2010, 2025, 70, 2025)
        ).data!!

        // C-11: graceDuration = 0 or < 24h MUST be rejected for non-admin exclusive CABIN_LEASE
        assertFalse(
            zoneService.grantLease(
                actorUuid = landlord, isAdmin = false, zoneId = cabin.zoneId, tenantUuid = tenant,
                leaseType = LeaseType.CABIN_LEASE, duration = Duration.ofDays(3), graceDuration = Duration.ZERO
            ).success,
            "Zero-grace exclusive CABIN_LEASE must be rejected (C-11)"
        )

        // Grant valid exclusive CABIN_LEASE with 24h grace
        val lease = zoneService.grantLease(
            actorUuid = landlord, isAdmin = false, zoneId = cabin.zoneId, tenantUuid = tenant,
            leaseType = LeaseType.CABIN_LEASE, duration = Duration.ofDays(3), graceDuration = Duration.ofHours(24)
        ).data!!

        // C-06: While ACTIVE, landlord CANNOT open tenant containers, break/place blocks, or add ACL DENY!
        assertTrue(
            evaluator.evaluateContainerAccess(landlord, "minecraft:overworld", 2015, 60, 2015) is ContainerAccessDecision.Deny,
            "Landlord must be blocked from tenant containers during ACTIVE exclusive lease"
        )
        assertTrue(
            evaluator.evaluateContainerAccess(tenant, "minecraft:overworld", 2015, 60, 2015) is ContainerAccessDecision.AllowFull,
            "Tenant must retain full container access during ACTIVE exclusive lease"
        )
        assertFalse(
            evaluator.evaluateBlockBreak(landlord, "minecraft:overworld", 2015, 60, 2015).allowed,
            "Landlord must not break blocks inside ACTIVE exclusive lease"
        )
        assertFalse(
            evaluator.evaluateBlockPlace(landlord, "minecraft:overworld", 2015, 60, 2015).allowed,
            "Landlord must not place blocks inside ACTIVE exclusive lease"
        )
        assertFalse(
            zoneService.setAcl(
                landlord, false, cabin.zoneId, ZoneAclSubjectType.PLAYER, tenant, null,
                ZonePermission.ENTRY.bit or ZonePermission.CONTAINER.bit, AclEffect.DENY
            ).success,
            "Landlord must not set ACL DENY targeting active exclusive tenant"
        )
        assertFalse(
            zoneService.setAcl(
                landlord, false, ship.zoneId, ZoneAclSubjectType.EVERYONE, null, null,
                ZonePermission.ENTRY.bit, AclEffect.DENY
            ).success,
            "Landlord must not set EVERYONE ACL DENY on parent ship with active exclusive tenant"
        )

        // C-11: Landlord cannot enable destructive/PvP flags on cabin OR parent ship while exclusive lease exists
        assertFalse(zoneService.setFlag(landlord, false, cabin.zoneId, ZoneFlag.EXPLOSION_BLOCK_DAMAGE, FlagValue.ALLOW).success)
        assertFalse(zoneService.setFlag(landlord, false, ship.zoneId, ZoneFlag.FIRE_SPREAD, FlagValue.ALLOW).success)
        assertFalse(zoneService.setFlag(landlord, false, cabin.zoneId, ZoneFlag.PVP_DAMAGE, FlagValue.ALLOW).success)

        // C-11: Same-zone pistons, explosions, fire, and hoppers are ALL blocked inside ACTIVE & EVICTION_GRACE exclusive lease!
        assertFalse(
            evaluator.evaluateBoundaryCross("minecraft:overworld", 2014.5, 60.5, 2014.5, 2015.5, 60.5, 2015.5, BoundaryActionKind.PISTON).allowed,
            "Same-zone piston must be blocked inside active exclusive cabin (C-11)"
        )
        assertFalse(
            evaluator.evaluateBoundaryCross("minecraft:overworld", 2014.5, 60.5, 2014.5, 2015.5, 60.5, 2015.5, BoundaryActionKind.HOPPER_TRANSFER).allowed,
            "Same-zone hopper must be blocked inside active exclusive cabin (C-06/C-11)"
        )
        assertFalse(
            evaluator.evaluateBoundaryCross("minecraft:overworld", 2014.5, 60.5, 2014.5, 2015.5, 60.5, 2015.5, BoundaryActionKind.EXPLOSION_BLOCK).allowed
        )
        assertFalse(
            evaluator.evaluateBoundaryCross("minecraft:overworld", 2014.5, 60.5, 2014.5, 2015.5, 60.5, 2015.5, BoundaryActionKind.FIRE_SPREAD).allowed
        )

        // Even after early revoke -> EVICTION_GRACE, all C-11 guards remain active
        assertTrue(zoneService.revokeLease(landlord, false, lease.leaseId).success)
        assertFalse(
            evaluator.evaluateBoundaryCross("minecraft:overworld", 2014.5, 60.5, 2014.5, 2015.5, 60.5, 2015.5, BoundaryActionKind.PISTON).allowed
        )
        assertFalse(zoneService.setFlag(landlord, false, cabin.zoneId, ZoneFlag.EXPLOSION_BLOCK_DAMAGE, FlagValue.ALLOW).success)
    }

    @Test
    fun `C-07 C-08 C-09 C-10 H-18 shield epoch prevents stale checkpoint clobber, deleteZone blocked in war or siege, IFF blocks friendly fire, and interior PvE or explosion never drains shield`() { runBlocking {
        val leaderA = UUID.randomUUID()
        val memberA = UUID.randomUUID()
        val allyLeader = UUID.randomUUID()
        val attacker = UUID.randomUUID()
        users.upsertOnJoin(leaderA, "C08LeaderA")
        users.upsertOnJoin(memberA, "C08MemberA")
        users.upsertOnJoin(allyLeader, "C08Ally")
        users.upsertOnJoin(attacker, "C08Attacker")

        val guildA = socialService.createGuild(leaderA, "AegisGuild", "AEG").data!!
        assertTrue(socialService.inviteToGuild(leaderA, guildA.guildId, memberA).success)
        assertTrue(socialService.acceptGuildInvite(memberA, guildA.guildId).success)
        val guildAlly = socialService.createGuild(allyLeader, "AllyGuild", "ALY").data!!
        val guildEnemy = socialService.createGuild(attacker, "EnemyGuild", "ENM").data!!

        // Mutual ALLY between guildA and guildAlly
        assertTrue(socialService.proposeDiplomacy(leaderA, guildA.guildId, guildAlly.guildId, DiplomacyStatus.ALLY).success)
        assertTrue(socialService.acceptDiplomacyProposal(allyLeader, guildAlly.guildId, guildA.guildId).success)

        // C-10: SocialIffResolver friendly fire is enforced even in wilderness!
        val sameGuildHit = evaluator.evaluateEntityDamage(
            attackerUuid = leaderA, victimUuid = memberA,
            attackerDim = "minecraft:overworld", attackerX = 9999.0, attackerY = 64.0, attackerZ = 9999.0,
            victimDim = "minecraft:overworld", victimX = 10001.0, victimY = 64.0, victimZ = 9999.0,
            isVictimPlayer = true, isVictimNonHostile = false
        )
        assertFalse(sameGuildHit.allowed, "Same-guild friendly fire must be blocked in wilderness (C-10)")

        val allyHit = evaluator.evaluateEntityDamage(
            attackerUuid = leaderA, victimUuid = allyLeader,
            attackerDim = "minecraft:overworld", attackerX = 9999.0, attackerY = 64.0, attackerZ = 9999.0,
            victimDim = "minecraft:overworld", victimX = 10001.0, victimY = 64.0, victimZ = 9999.0,
            isVictimPlayer = true, isVictimNonHostile = false
        )
        assertFalse(allyHit.allowed, "ALLY guild friendly fire must be blocked in wilderness (C-10)")

        val enemyHit = evaluator.evaluateEntityDamage(
            attackerUuid = attacker, victimUuid = leaderA,
            attackerDim = "minecraft:overworld", attackerX = 9999.0, attackerY = 64.0, attackerZ = 9999.0,
            victimDim = "minecraft:overworld", victimX = 10001.0, victimY = 64.0, victimZ = 9999.0,
            isVictimPlayer = true, isVictimNonHostile = false
        )
        assertTrue(enemyHit.allowed, "Hostile/neutral PvP in wilderness must remain allowed")

        // Create guild root outpost & schedule 48h shield change -> C-09 blocks deleteZone while pending!
        val outpost = zoneService.createRootZone(
            actorUuid = leaderA, isAdmin = false, rawZoneKey = "c08_outpost", rawDisplayName = "C08 Outpost",
            zoneType = ZoneType.GUILD_OUTPOST, dimensionId = "minecraft:overworld",
            bounds = ZoneBounds.Aabb3D(3000, 50, 3000, 3060, 110, 3060),
            ownerGuildId = guildA.guildId
        ).data!!
        assertTrue(
            zoneService.scheduleShieldWindow(
                actorUuid = leaderA, isAdmin = false, zoneId = outpost.zoneId,
                dayMask = ZoneShieldEvaluator.ALL_DAYS_MASK, startMinuteUtc = 10 * 60, durationMinutes = 120
            ).success
        )
        assertFalse(
            zoneService.deleteZone(leaderA, false, outpost.zoneId).success,
            "Cannot delete guild root zone while 48h shield schedule change is pending (C-09)"
        )

        // Declare WAR -> C-09 blocks deleteZone during active WAR & SHIELD_ENGAGED!
        assertTrue(socialService.setDiplomacy(attacker, guildEnemy.guildId, guildA.guildId, DiplomacyStatus.WAR).success)
        assertFalse(
            zoneService.deleteZone(leaderA, false, outpost.zoneId).success,
            "Cannot delete guild root zone while guild has active WAR (C-09)"
        )

        val futureDate = Instant.now().plus(Duration.ofDays(3)).atZone(java.time.ZoneOffset.UTC).toLocalDate()
        val siegeTime = futureDate.atTime(10, 15).toInstant(java.time.ZoneOffset.UTC)
        assertTrue(
            zoneService.transitionOperationalState(
                attacker, false, outpost.zoneId, ZoneOperationalState.SHIELD_ENGAGED, ZoneStateReason.WAR_SHIELD_TIMER,
                evaluationNow = siegeTime
            ).success
        )
        assertFalse(
            zoneService.deleteZone(leaderA, false, outpost.zoneId).success,
            "Cannot delete guild root zone during SHIELD_ENGAGED siege (C-09)"
        )

        // C-07: Interior PvE/environmental damage inside SHIELD_ENGAGED must NEVER return "shield_absorbed"!
        val pveDecision = evaluator.evaluateEntityDamage(
            attackerUuid = null, victimUuid = leaderA,
            attackerDim = null, attackerX = null, attackerY = null, attackerZ = null,
            victimDim = "minecraft:overworld", victimX = 3030.0, victimY = 64.0, victimZ = 3030.0,
            isVictimPlayer = true, isVictimNonHostile = false,
            now = siegeTime.plusSeconds(5)
        )
        assertFalse(pveDecision.allowed)
        assertTrue(pveDecision.reason != "shield_absorbed", "Interior PvE/lava must NEVER drain own Plasma Shield (C-07)")

        // H-18: Interior explosion inside SHIELD_ENGAGED must NOT return "shield_absorbed", while exterior explosion MUST!
        val interiorExp = evaluator.evaluateBoundaryCross(
            "minecraft:overworld", 3025.0, 64.0, 3025.0, 3030.0, 64.0, 3030.0,
            BoundaryActionKind.EXPLOSION_BLOCK, now = siegeTime.plusSeconds(5)
        )
        assertFalse(interiorExp.allowed)
        assertTrue(interiorExp.reason != "shield_absorbed", "Interior explosion must not drain own Plasma Shield (H-18)")

        val exteriorExp = evaluator.evaluateBoundaryCross(
            "minecraft:overworld", 2990.0, 64.0, 3030.0, 3010.0, 64.0, 3030.0,
            BoundaryActionKind.EXPLOSION_BLOCK, now = siegeTime.plusSeconds(5)
        )
        assertFalse(exteriorExp.allowed)
        assertEquals("shield_absorbed", exteriorExp.reason, "Exterior explosion must be absorbed by Plasma Shield")

        // C-08: Stale async checkpoint with old epoch CANNOT clobber paid recharge HP!
        val engagedZone = zoneCache.snapshot().zoneByKey("c08_outpost")!!
        val initialEpoch = shieldEngine.currentEpoch(outpost.zoneId)
        val hit1 = shieldEngine.absorbHostileHit(engagedZone, 2_000.0, ZoneShieldDamageKind.SIEGE_EXPLOSION, evaluator, siegeTime.plusSeconds(10))
        assertEquals(5_000L, hit1.remainingHp)
        val drainedBeforeRecharge = shieldEngine.drainDirtyCheckpointsWithEpoch()
        val staleCheckpoint = drainedBeforeRecharge[outpost.zoneId]!!
        assertEquals(5_000L, staleCheckpoint.hp)
        assertEquals(initialEpoch, staleCheckpoint.epoch)

        // Persist the 5,000 HP hit, credit leaderA, and recharge +3,000 HP -> 8,000 HP with epoch+1!
        assertTrue(zoneService.persistShieldHpCheckpoint(outpost.zoneId, 5_000L, expectedEpoch = initialEpoch))
        db!!.dbQuery {
            val jdbc = connection
            jdbc.prepareStatement("UPDATE users SET balance = 100000 WHERE uuid = ?").use { stmt ->
                stmt.setObject(1, leaderA)
                stmt.executeUpdate()
            }
        }
        val recharged = zoneService.rechargeShieldBattery(
            actorUuid = leaderA, isAdmin = false, zoneId = outpost.zoneId, requestedHp = 3_000L,
            nowOverride = siegeTime.plusSeconds(12)
        )
        assertTrue(recharged.success)
        val rechargedData = requireNotNull(recharged.data)
        assertEquals(8_000L, rechargedData.currentHp)
        assertTrue(rechargedData.shieldEpoch > initialEpoch)

        // Now an out-of-order stale checkpoint from old epoch arrives (4,000 HP, initialEpoch) -> MUST BE IGNORED!
        val staleApplied = zoneService.persistShieldHpCheckpoint(outpost.zoneId, 4_000L, expectedEpoch = initialEpoch)
        assertFalse(staleApplied, "Stale async checkpoint from older epoch must NOT overwrite paid recharge (C-08)")
        zoneCache.refreshFromDatabase(db!!)
        assertEquals(8_000L, zoneCache.snapshot().shieldSchedulesByZone[outpost.zoneId]!!.shieldHp)

        // C-08: Collapse failure recovery via markCollapseFailed + claimStuckZeroHpCollapseZones
        val killHit = shieldEngine.absorbHostileHit(engagedZone, 10_000.0, ZoneShieldDamageKind.SIEGE_EXPLOSION, evaluator, siegeTime.plusSeconds(20))
        assertTrue(killHit.collapsedToBreached)
        assertEquals(0L, killHit.remainingHp)
        // Simulate DB collapse failure -> markCollapseFailed releases lock so retry picks it up!
        shieldEngine.markCollapseFailed(outpost.zoneId)
        val retryTargets = shieldEngine.claimStuckZeroHpCollapseZones(evaluator, siegeTime.plusSeconds(25))
        assertEquals(1, retryTargets.size)
        assertEquals(outpost.zoneId, retryTargets.single().zoneId)
        assertTrue(zoneService.collapseShieldToBreached(outpost.zoneId, nowOverride = siegeTime.plusSeconds(26)).success)

        // C-08: V8_3 rollback SQL cleanly drops shield_epoch and forward SQL re-applies cleanly
        val cl = Thread.currentThread().contextClassLoader
        val rollbackV83 = cl.getResourceAsStream("db/rollback/zone/V2__rollback_zone_shield_epoch_and_param_seed.sql")!!.bufferedReader().use { it.readText() }
        val forwardV83 = cl.getResourceAsStream("db/migration/zone/V2__zone_shield_epoch_and_param_seed.sql")!!.bufferedReader().use { it.readText() }
        db!!.dbQuery {
            val jdbc = connection
            jdbc.createStatement().use { stmt ->
                stmt.execute(rollbackV83)
                stmt.execute(forwardV83)
            }
        }
    } }
}
