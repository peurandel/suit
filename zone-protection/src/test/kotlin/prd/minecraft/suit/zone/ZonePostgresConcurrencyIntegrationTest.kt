package prd.minecraft.suit.zone

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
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
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

class ZonePostgresConcurrencyIntegrationTest {
    private var db: DatabaseHandle? = null
    private var schemaName: String? = null
    private lateinit var users: UserRepository
    private lateinit var socialCache: SocialSnapshotCache
    private lateinit var socialService: SocialService
    private lateinit var iffResolver: SocialIffResolver
    private lateinit var zoneCache: ZoneSnapshotCache
    private lateinit var zoneService: ZoneService
    private lateinit var evaluator: ZonePolicyEvaluator

    @BeforeEach
    fun setUp() {
        val baseConfig = DatabaseConfig.fromTestEnv()
        assumeTrue(baseConfig != null, "SUIT_TEST_DB_* is not set; skipping Zone PostgreSQL integration tests (unverified)")

        val schema = "suit_zone_test_${UUID.randomUUID().toString().replace("-", "").take(12)}"
        schemaName = schema
        val handle = DatabaseHandle.connect(baseConfig!!.copy(schema = schema), runMigrations = true)
        db = handle
        users = UserRepository(handle)
        socialCache = SocialSnapshotCache()
        socialService = SocialService(handle, socialCache)
        iffResolver = SocialIffResolver(PartyManager(), socialCache)
        zoneCache = ZoneSnapshotCache()
        zoneService = ZoneService(handle, zoneCache)
        evaluator = ZonePolicyEvaluator(zoneCache, iffResolver)
    }

    @AfterEach
    fun tearDown() {
        val handle = db
        val schema = schemaName
        if (handle != null && schema != null) {
            runBlocking {
                runCatching {
                    handle.dbQuery { exec("DROP SCHEMA IF EXISTS $schema CASCADE") }
                }
            }
            handle.close()
        }
    }

    private fun readClasspathResource(path: String): String =
        requireNotNull(this::class.java.classLoader.getResourceAsStream(path)) {
            "Missing classpath resource: $path"
        }.bufferedReader().use { it.readText() }

    @Test
    fun `INV-ZONE-005 concurrent overlapping subzone subdivisions under same guild ship succeed exactly once`() = runBlocking {
        val leader = UUID.randomUUID()
        users.upsertOnJoin(leader, "ShipCaptain")
        val guild = socialService.createGuild(leader, "Aegis Fleet", "AEGIS").data!!

        val ship = zoneService.createRootZone(
            actorUuid = leader,
            isAdmin = false,
            rawZoneKey = "aegis_flagship",
            rawDisplayName = "Aegis Flagship",
            zoneType = ZoneType.GUILD_SHIP,
            dimensionId = "minecraft:overworld",
            bounds = ZoneBounds.Aabb3D(0, 50, 0, 100, 120, 100),
            ownerGuildId = guild.guildId
        ).data!!

        // Out-of-bounds subzone rejected immediately
        val outOfBounds = zoneService.createSubzone(
            actorUuid = leader,
            isAdmin = false,
            parentZoneId = ship.zoneId,
            rawZoneKey = "illegal_overhang",
            rawDisplayName = "Overhang",
            subzoneRole = SubzoneRole.CABIN,
            bounds = ZoneBounds.Aabb3D(90, 60, 10, 120, 80, 30)
        )
        assertFalse(outOfBounds.success)

        // 8 concurrent overlapping subzone creations -> parent FOR UPDATE serializes so exactly 1 wins!
        val results = (1..8).map { idx ->
            async(Dispatchers.IO) {
                zoneService.createSubzone(
                    actorUuid = leader,
                    isAdmin = false,
                    parentZoneId = ship.zoneId,
                    rawZoneKey = "cabin_race_$idx",
                    rawDisplayName = "Cabin Race $idx",
                    subzoneRole = SubzoneRole.CABIN,
                    bounds = ZoneBounds.Aabb3D(10 + idx, 60, 10, 30 + idx, 80, 30)
                )
            }
        }.awaitAll()

        assertEquals(1, results.count { it.success })
        assertEquals(7, results.count { !it.success })

        // Disjoint sibling subzone succeeds cleanly
        val disjoint = zoneService.createSubzone(
            actorUuid = leader,
            isAdmin = false,
            parentZoneId = ship.zoneId,
            rawZoneKey = "engine_bay_1",
            rawDisplayName = "Engine Bay",
            subzoneRole = SubzoneRole.MODULE_BAY,
            bounds = ZoneBounds.Aabb3D(60, 60, 60, 80, 80, 80)
        )
        assertTrue(disjoint.success)
    }

    @Test
    fun `INV-ZONE-002 and INV-ZONE-005 concurrent exclusive cabin leases succeed once and eviction SPI fires exactly once`() = runBlocking {
        val leader = UUID.randomUUID()
        users.upsertOnJoin(leader, "Landlord")
        val guild = socialService.createGuild(leader, "Horizon Corp", "HRZN").data!!

        val ship = zoneService.createRootZone(
            actorUuid = leader, isAdmin = false, rawZoneKey = "horizon_ship", rawDisplayName = "Horizon Ship",
            zoneType = ZoneType.GUILD_SHIP, dimensionId = "minecraft:overworld",
            bounds = ZoneBounds.Aabb3D(0, 0, 0, 100, 100, 100), ownerGuildId = guild.guildId
        ).data!!
        val cabin = zoneService.createSubzone(
            actorUuid = leader, isAdmin = false, parentZoneId = ship.zoneId,
            rawZoneKey = "horizon_cabin_1", rawDisplayName = "Cabin 1",
            subzoneRole = SubzoneRole.CABIN, bounds = ZoneBounds.Aabb3D(10, 10, 10, 20, 20, 20)
        ).data!!

        val tenants = (1..8).map { idx ->
            UUID.randomUUID().also { users.upsertOnJoin(it, "Tenant$idx") }
        }

        // 8 concurrent exclusive CABIN_LEASE grants -> strictly 1 succeeds!
        val leaseResults = tenants.map { tenant ->
            async(Dispatchers.IO) {
                zoneService.grantLease(
                    actorUuid = leader,
                    isAdmin = false,
                    zoneId = cabin.zoneId,
                    tenantUuid = tenant,
                    leaseType = LeaseType.CABIN_LEASE,
                    duration = Duration.ofSeconds(10),
                    graceDuration = Duration.ofSeconds(10)
                )
            }
        }.awaitAll()

        assertEquals(1, leaseResults.count { it.success })
        assertEquals(7, leaseResults.count { !it.success })
        val winningLease = leaseResults.first { it.success }.data!!

        // Concurrent eviction workers racing after graceEndsAt -> SPI invoked EXACTLY ONCE (FOR UPDATE SKIP LOCKED)
        val firedEvents = CopyOnWriteArrayList<LeaseEvictionEvent>()
        val handler = ZoneEvictionHandler { ev -> firedEvents.add(ev) }
        val afterGrace = winningLease.graceEndsAt.plusSeconds(5)

        val workerResults = (1..8).map {
            async(Dispatchers.IO) {
                zoneService.dispatchExpiredLeaseEvictions(handler, nowOverride = afterGrace)
            }
        }.awaitAll()

        assertEquals(1, workerResults.sumOf { it.size })
        assertEquals(1, firedEvents.size)
        assertEquals(winningLease.leaseId, firedEvents.first().leaseId)
    }

    @Test
    fun `INV-ZONE-004 Shield Timer locks edits during WAR and permits BREACHED only after war grace inside UTC window`() = runBlocking {
        val leaderA = UUID.randomUUID()
        val leaderB = UUID.randomUUID()
        users.upsertOnJoin(leaderA, "Defender")
        users.upsertOnJoin(leaderB, "Attacker")

        val guildA = socialService.createGuild(leaderA, "Citadel", "CTDL").data!!
        val guildB = socialService.createGuild(leaderB, "Raiders", "RAID").data!!

        val outpost = zoneService.createRootZone(
            actorUuid = leaderA, isAdmin = false, rawZoneKey = "citadel_outpost", rawDisplayName = "Citadel Outpost",
            zoneType = ZoneType.GUILD_OUTPOST, dimensionId = "minecraft:overworld",
            bounds = ZoneBounds.Aabb3D(200, 60, 200, 260, 100, 260), ownerGuildId = guildA.guildId
        ).data!!

        // Before WAR: Shield Timer schedule update succeeds with 48h pending maturation
        val scheduled = zoneService.scheduleShieldWindow(
            actorUuid = leaderA, isAdmin = false, zoneId = outpost.zoneId,
            dayMask = ZoneShieldEvaluator.ALL_DAYS_MASK, startMinuteUtc = 18 * 60, durationMinutes = 120
        )
        assertTrue(scheduled.success)
        assertNotNull(scheduled.data?.pendingEffectiveAt)

        // Manual BREACHED forbidden (INV-ZONE-004)
        assertFalse(
            zoneService.transitionOperationalState(
                leaderA, false, outpost.zoneId, ZoneOperationalState.BREACHED, ZoneStateReason.MANUAL
            ).success
        )

        // WAR_SHIELD_TIMER without WAR forbidden
        assertFalse(
            zoneService.transitionOperationalState(
                leaderB, false, outpost.zoneId, ZoneOperationalState.BREACHED, ZoneStateReason.WAR_SHIELD_TIMER
            ).success
        )

        // Declare WAR -> Shield Timer edits are now LOCKED (anti-Timer-Dodge)!
        assertTrue(socialService.setDiplomacy(leaderB, guildB.guildId, guildA.guildId, DiplomacyStatus.WAR).success)
        assertFalse(
            zoneService.scheduleShieldWindow(
                actorUuid = leaderA, isAdmin = false, zoneId = outpost.zoneId,
                dayMask = 1, startMinuteUtc = 0, durationMinutes = 30
            ).success
        )

        // Immediately after WAR (before 24h war grace): BREACHED rejected
        assertFalse(
            zoneService.transitionOperationalState(
                leaderB, false, outpost.zoneId, ZoneOperationalState.BREACHED, ZoneStateReason.WAR_SHIELD_TIMER,
                evaluationNow = Instant.now().plus(Duration.ofHours(1))
            ).success
        )

        // After 24h war grace (default active window is 12:00..14:00 UTC daily):
        // Outside window (06:00 UTC next+2 days) -> rejected
        val futureDate = Instant.now().plus(Duration.ofDays(3)).atZone(java.time.ZoneOffset.UTC).toLocalDate()
        val outsideWindow = futureDate.atTime(6, 0).toInstant(java.time.ZoneOffset.UTC)
        assertFalse(
            zoneService.transitionOperationalState(
                leaderB, false, outpost.zoneId, ZoneOperationalState.BREACHED, ZoneStateReason.WAR_SHIELD_TIMER,
                evaluationNow = outsideWindow
            ).success
        )

        // Third-party non-warring guild CANNOT trigger WAR_SHIELD_TIMER BREACHED!
        val leaderC = UUID.randomUUID()
        users.upsertOnJoin(leaderC, "ThirdParty")
        socialService.createGuild(leaderC, "Neutrals", "NEUT")
        val insideWindow = futureDate.atTime(18, 30).toInstant(java.time.ZoneOffset.UTC)
        assertFalse(
            zoneService.transitionOperationalState(
                leaderC, false, outpost.zoneId, ZoneOperationalState.BREACHED, ZoneStateReason.WAR_SHIELD_TIMER,
                duration = Duration.ofHours(1),
                evaluationNow = insideWindow
            ).success,
            "Non-warring third-party player must not trigger WAR_SHIELD_TIMER BREACHED"
        )

        // Inside matured pending window (18:30 UTC, > 48h after schedule) with duration=null:
        // BREACHED succeeds AND state_expires_at is strictly bounded to remaining window (90m), never permanent NULL!
        val breached = zoneService.transitionOperationalState(
            leaderB, false, outpost.zoneId, ZoneOperationalState.BREACHED, ZoneStateReason.WAR_SHIELD_TIMER,
            duration = null,
            evaluationNow = insideWindow
        )
        assertTrue(breached.success)
        val breachedZone = zoneCache.snapshot().zoneByKey("citadel_outpost")!!
        assertEquals(ZoneOperationalState.BREACHED, breachedZone.operationalState)
        assertNotNull(breachedZone.stateExpiresAt, "WAR_SHIELD_TIMER BREACHED must always have a finite stateExpiresAt")
        assertEquals(insideWindow.plus(Duration.ofMinutes(90)), breachedZone.stateExpiresAt)

        // Defender CANNOT manually cancel active BREACHED mid-siege back to SAFE_HARBOR!
        assertFalse(
            zoneService.transitionOperationalState(
                leaderA, false, outpost.zoneId, ZoneOperationalState.SAFE_HARBOR, ZoneStateReason.MANUAL,
                evaluationNow = insideWindow.plus(Duration.ofMinutes(10))
            ).success,
            "Defender must not cancel active BREACHED siege via MANUAL transition"
        )

        // Admin ADMIN_OVERRIDE can still intervene cleanly
        val admin = UUID.randomUUID()
        users.upsertOnJoin(admin, "SiegeAdmin")
        assertTrue(
            zoneService.transitionOperationalState(
                admin, true, outpost.zoneId, ZoneOperationalState.SAFE_HARBOR, ZoneStateReason.ADMIN_OVERRIDE,
                evaluationNow = insideWindow.plus(Duration.ofMinutes(10))
            ).success
        )
    }

    @Test
    fun `INV-ZONE-005 root-zone creation serializes overlaps, blocks Mothership hijacking, enforces size caps, and blocks parent delete over child leases`() = runBlocking {
        val admin = UUID.randomUUID()
        val leaderA = UUID.randomUUID()
        val leaderB = UUID.randomUUID()
        val tenant = UUID.randomUUID()
        users.upsertOnJoin(admin, "RootAdmin")
        users.upsertOnJoin(leaderA, "GuildAlpha")
        users.upsertOnJoin(leaderB, "GuildBeta")
        users.upsertOnJoin(tenant, "CabinTenant")

        val guildA = socialService.createGuild(leaderA, "Alpha Fleet", "ALPH").data!!
        val guildB = socialService.createGuild(leaderB, "Beta Fleet", "BETA").data!!

        // 1. Virtual Mothership fallback blocks guild overlap even before explicit DB MOTHERSHIP exists
        zoneCache.setVirtualMothershipProvider {
            VirtualMothershipFallback(
                enabled = true,
                dimensionId = "minecraft:overworld",
                centerX = 0.0,
                centerZ = 0.0,
                radius = 64.0,
                protectBlocks = true
            )
        }
        val overlapVirtualMs = zoneService.createRootZone(
            actorUuid = leaderA, isAdmin = false, rawZoneKey = "hijack_ms", rawDisplayName = "Hijack MS",
            zoneType = ZoneType.GUILD_OUTPOST, dimensionId = "minecraft:overworld",
            bounds = ZoneBounds.Aabb3D(-20, 50, -20, 20, 90, 20), ownerGuildId = guildA.guildId, priority = 9999
        )
        assertFalse(overlapVirtualMs.success, "Guild must not create a root zone overlapping virtual Mothership")

        // 2. Oversized guild bounds (DoS prevention) rejected before DB write
        val oversized = zoneService.createRootZone(
            actorUuid = leaderA, isAdmin = false, rawZoneKey = "dos_giant", rawDisplayName = "Giant",
            zoneType = ZoneType.GUILD_OUTPOST, dimensionId = "minecraft:overworld",
            bounds = ZoneBounds.Aabb3D(1000, 0, 1000, 2000, 100, 2000), ownerGuildId = guildA.guildId
        )
        assertFalse(oversized.success, "Oversized non-admin guild zone must be rejected")

        // 3. Concurrent overlapping root-zone creations across guilds -> advisory lock lets strictly 1 win!
        val raceResults = (1..8).map { idx ->
            val isA = idx % 2 == 0
            async(Dispatchers.IO) {
                zoneService.createRootZone(
                    actorUuid = if (isA) leaderA else leaderB,
                    isAdmin = false,
                    rawZoneKey = "contested_sector_$idx",
                    rawDisplayName = "Contested $idx",
                    zoneType = ZoneType.GUILD_OUTPOST,
                    dimensionId = "minecraft:overworld",
                    bounds = ZoneBounds.Aabb3D(500 + idx, 50, 500, 540 + idx, 90, 540),
                    ownerGuildId = if (isA) guildA.guildId else guildB.guildId,
                    priority = 999 // non-admin custom priority must be clamped to default!
                )
            }
        }.awaitAll()

        assertEquals(1, raceResults.count { it.success })
        assertEquals(7, raceResults.count { !it.success })
        val winner = raceResults.first { it.success }.data!!
        assertEquals(ZoneService.defaultPriorityFor(ZoneType.GUILD_OUTPOST), winner.priority)

        // 4. Parent deletion MUST be blocked while a child subzone has an active/grace lease!
        val winnerLeader = if (winner.ownerGuildId == guildA.guildId) leaderA else leaderB
        val childCabin = zoneService.createSubzone(
            actorUuid = winnerLeader, isAdmin = false, parentZoneId = winner.zoneId,
            rawZoneKey = "contested_cabin", rawDisplayName = "Cabin",
            subzoneRole = SubzoneRole.CABIN,
            bounds = ZoneBounds.Aabb3D(winner.bounds.minBlockX + 2, 55, 502, winner.bounds.minBlockX + 10, 65, 510)
        ).data!!
        val lease = zoneService.grantLease(
            actorUuid = winnerLeader, isAdmin = false, zoneId = childCabin.zoneId,
            tenantUuid = tenant, leaseType = LeaseType.CABIN_LEASE,
            duration = Duration.ofMinutes(5), graceDuration = Duration.ofMinutes(5)
        ).data!!

        val deleteBlocked = zoneService.deleteZone(winnerLeader, false, winner.zoneId)
        assertFalse(deleteBlocked.success, "Deleting parent zone while child cabin has active/grace lease must be blocked")

        // After lease is revoked, parent deletion succeeds cleanly
        assertTrue(zoneService.revokeLease(winnerLeader, false, lease.leaseId).success)
        assertTrue(zoneService.deleteZone(winnerLeader, false, winner.zoneId).success)
    }

    @Test
    fun `V8 rollback SQL cleanly drops zone tables and forward SQL re-applies without error`() = runBlocking {
        val handle = db!!
        val rollbackV8 = readClasspathResource("db/rollback/V8__rollback_zone_protection_tables.sql")
        val forwardV8 = readClasspathResource("db/migration/V8__create_zone_protection_tables.sql")

        handle.dbQuery {
            val jdbc = connection.connection as Connection
            jdbc.createStatement().use { stmt ->
                stmt.execute(rollbackV8)
                stmt.execute(forwardV8)
            }
        }

        val admin = UUID.randomUUID()
        users.upsertOnJoin(admin, "ZoneAdmin")
        val created = zoneService.createRootZone(
            actorUuid = admin, isAdmin = true, rawZoneKey = "mothership_reborn", rawDisplayName = "Mothership Reborn",
            zoneType = ZoneType.MOTHERSHIP, dimensionId = "minecraft:overworld",
            bounds = ZoneBounds.CylinderY(0.0, 0.0, 64.0, -64, 320)
        )
        assertTrue(created.success)
        assertEquals("mothership_reborn", evaluator.primaryZoneAt("minecraft:overworld", 0.0, 64.0, 0.0)?.zoneKey)
    }
}
