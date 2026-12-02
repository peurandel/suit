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

        // Inside matured pending window (18:30 UTC, > 48h after schedule) -> BREACHED succeeds!
        val insideWindow = futureDate.atTime(18, 30).toInstant(java.time.ZoneOffset.UTC)
        val breached = zoneService.transitionOperationalState(
            leaderB, false, outpost.zoneId, ZoneOperationalState.BREACHED, ZoneStateReason.WAR_SHIELD_TIMER,
            duration = Duration.ofHours(2),
            evaluationNow = insideWindow
        )
        assertTrue(breached.success)
        assertEquals(ZoneOperationalState.BREACHED, zoneCache.snapshot().zoneByKey("citadel_outpost")?.operationalState)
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
