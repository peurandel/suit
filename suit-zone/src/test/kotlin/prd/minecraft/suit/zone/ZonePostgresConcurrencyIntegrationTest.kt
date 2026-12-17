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
import prd.minecraft.suit.core.economy.SuitEconomyApi
import prd.minecraft.suit.database.DatabaseConfig
import prd.minecraft.suit.database.DatabaseHandle
import prd.minecraft.suit.database.UserRepository
import prd.minecraft.suit.database.jdbcConnection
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
import prd.minecraft.suit.social.createGuild
import prd.minecraft.suit.social.setDiplomacy

class ZonePostgresConcurrencyIntegrationTest {
    private var db: DatabaseHandle? = null
    private var schemaName: String? = null
    private lateinit var users: UserRepository
    private lateinit var socialCache: SocialSnapshotCache
    private lateinit var socialService: SocialService
    private lateinit var iffResolver: SocialIffResolver
    private lateinit var zoneCache: ZoneSnapshotCache
    private lateinit var shieldEngine: ZoneShieldCombatEngine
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
        shieldEngine = ZoneShieldCombatEngine(zoneCache)
        zoneCache.addPublishListener { shieldEngine.syncFromSnapshot(it) }
        zoneService = ZoneService(handle, zoneCache, shieldEngine)
        evaluator = ZonePolicyEvaluator(zoneCache, iffResolver)
    }

    @AfterEach
    fun tearDown() {
        val handle = db
        val schema = schemaName
        if (handle != null && schema != null) {
            runBlocking {
                runCatching {
                    handle.dbQuery { connection.createStatement().use { it.execute("DROP SCHEMA IF EXISTS $schema CASCADE") } }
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
                    graceDuration = ZoneService.DEFAULT_EVICTION_GRACE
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
    fun `INV-ZONE-004 Protoss Plasma Shield siege lifecycle, collapse lockout, and 8-thread concurrent atomic Shield Battery recharge`() = runBlocking {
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
        assertEquals(ZoneShieldEvaluator.DEFAULT_SHIELD_MAX_HP, shieldEngine.currentHp(outpost.zoneId))

        // Before WAR: Shield Timer schedule update succeeds with 48h pending maturation
        val scheduled = zoneService.scheduleShieldWindow(
            actorUuid = leaderA, isAdmin = false, zoneId = outpost.zoneId,
            dayMask = ZoneShieldEvaluator.ALL_DAYS_MASK, startMinuteUtc = 18 * 60, durationMinutes = 120
        )
        assertTrue(scheduled.success)
        assertNotNull(scheduled.data?.pendingEffectiveAt)

        // Manual BREACHED and Manual SHIELD_ENGAGED forbidden (INV-ZONE-004)
        assertFalse(
            zoneService.transitionOperationalState(
                leaderA, false, outpost.zoneId, ZoneOperationalState.BREACHED, ZoneStateReason.MANUAL
            ).success
        )
        assertFalse(
            zoneService.transitionOperationalState(
                leaderA, false, outpost.zoneId, ZoneOperationalState.SHIELD_ENGAGED, ZoneStateReason.MANUAL
            ).success
        )

        // WAR_SHIELD_TIMER without WAR forbidden
        assertFalse(
            zoneService.transitionOperationalState(
                leaderB, false, outpost.zoneId, ZoneOperationalState.SHIELD_ENGAGED, ZoneStateReason.WAR_SHIELD_TIMER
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

        // Immediately after WAR (before 24h war grace): SHIELD_ENGAGED rejected
        assertFalse(
            zoneService.transitionOperationalState(
                leaderB, false, outpost.zoneId, ZoneOperationalState.SHIELD_ENGAGED, ZoneStateReason.WAR_SHIELD_TIMER,
                evaluationNow = Instant.now().plus(Duration.ofHours(1))
            ).success
        )

        // After 24h war grace: outside window (06:00 UTC) -> rejected
        val futureDate = Instant.now().plus(Duration.ofDays(3)).atZone(java.time.ZoneOffset.UTC).toLocalDate()
        val outsideWindow = futureDate.atTime(6, 0).toInstant(java.time.ZoneOffset.UTC)
        assertFalse(
            zoneService.transitionOperationalState(
                leaderB, false, outpost.zoneId, ZoneOperationalState.SHIELD_ENGAGED, ZoneStateReason.WAR_SHIELD_TIMER,
                evaluationNow = outsideWindow
            ).success
        )

        // Third-party non-warring guild CANNOT trigger WAR_SHIELD_TIMER SHIELD_ENGAGED!
        val leaderC = UUID.randomUUID()
        users.upsertOnJoin(leaderC, "ThirdParty")
        socialService.createGuild(leaderC, "Neutrals", "NEUT")
        val insideWindow = futureDate.atTime(18, 30).toInstant(java.time.ZoneOffset.UTC)
        assertFalse(
            zoneService.transitionOperationalState(
                leaderC, false, outpost.zoneId, ZoneOperationalState.SHIELD_ENGAGED, ZoneStateReason.WAR_SHIELD_TIMER,
                duration = Duration.ofHours(1),
                evaluationNow = insideWindow
            ).success,
            "Non-warring third-party player must not trigger WAR_SHIELD_TIMER siege"
        )

        // Direct jump to BREACHED while Shield HP > 0 MUST be rejected (must break Protoss Shield first!)
        assertFalse(
            zoneService.transitionOperationalState(
                leaderB, false, outpost.zoneId, ZoneOperationalState.BREACHED, ZoneStateReason.WAR_SHIELD_TIMER,
                duration = null,
                evaluationNow = insideWindow
            ).success,
            "Cannot jump directly to BREACHED while Protoss Plasma Shield HP > 0"
        )

        // Engage Protoss Plasma Shield (SHIELD_ENGAGED) -> finite stateExpiresAt bounded to remaining 90m window!
        val engaged = zoneService.transitionOperationalState(
            leaderB, false, outpost.zoneId, ZoneOperationalState.SHIELD_ENGAGED, ZoneStateReason.WAR_SHIELD_TIMER,
            duration = null,
            evaluationNow = insideWindow
        )
        assertTrue(engaged.success)
        val engagedZone = zoneCache.snapshot().zoneByKey("citadel_outpost")!!
        assertEquals(ZoneOperationalState.SHIELD_ENGAGED, engagedZone.operationalState)
        assertNotNull(engagedZone.stateExpiresAt)
        assertEquals(insideWindow.plus(Duration.ofMinutes(90)), engagedZone.stateExpiresAt)

        // Defender CANNOT manually cancel active SHIELD_ENGAGED mid-siege back to SAFE_HARBOR!
        assertFalse(
            zoneService.transitionOperationalState(
                leaderA, false, outpost.zoneId, ZoneOperationalState.SAFE_HARBOR, ZoneStateReason.MANUAL,
                evaluationNow = insideWindow.plus(Duration.ofMinutes(5))
            ).success,
            "Defender must not cancel active SHIELD_ENGAGED siege via MANUAL transition"
        )

        // Drain Protoss Shield to 0 -> collapse to BREACHED with 30s overload reboot lockout
        val hit = shieldEngine.absorbHostileHit(
            engagedZone, 5_000.0, ZoneShieldDamageKind.SIEGE_EXPLOSION, evaluator, insideWindow.plusSeconds(10)
        )
        assertTrue(hit.collapsedToBreached)
        assertEquals(0L, hit.remainingHp)

        val collapseTime = insideWindow.plusSeconds(10)
        val collapsed = zoneService.collapseShieldToBreached(outpost.zoneId, nowOverride = collapseTime)
        assertTrue(collapsed.success)
        assertEquals(ZoneOperationalState.BREACHED, zoneCache.snapshot().zoneByKey("citadel_outpost")!!.operationalState)
        assertEquals(
            collapseTime.plus(ZoneShieldEvaluator.SHIELD_REBOOT_LOCKOUT),
            zoneCache.snapshot().shieldSchedulesByZone[outpost.zoneId]!!.shieldRebootLockedUntil
        )

        // Defender CANNOT manually cancel active BREACHED mid-siege back to SAFE_HARBOR!
        assertFalse(
            zoneService.transitionOperationalState(
                leaderA, false, outpost.zoneId, ZoneOperationalState.SAFE_HARBOR, ZoneStateReason.MANUAL,
                evaluationNow = collapseTime.plusSeconds(15)
            ).success
        )

        // Credit defender with 50,000 coins (enough for ONE 3,000 HP reboot at 10 coins/HP = 30,000 coins, NOT two!)
        db!!.dbQuery {
            val jdbc = connection
            jdbc.prepareStatement("UPDATE users SET balance = 50000 WHERE uuid = ?").use { stmt ->
                stmt.setObject(1, leaderA)
                stmt.executeUpdate()
            }
        }

        // During 30s overload lockout (+10s): Shield Battery recharge MUST be rejected!
        assertFalse(
            zoneService.rechargeShieldBattery(
                actorUuid = leaderA, isAdmin = false, zoneId = outpost.zoneId, requestedHp = 3_000L,
                nowOverride = collapseTime.plusSeconds(10)
            ).success,
            "Shield battery reboot must be blocked during 30s overload lockout"
        )

        // After 30s lockout (+35s), recharging < 25% (1,000 < 2,500 minReboot) MUST be rejected!
        val afterLockout = collapseTime.plusSeconds(35)
        assertFalse(
            zoneService.rechargeShieldBattery(
                actorUuid = leaderA, isAdmin = false, zoneId = outpost.zoneId, requestedHp = 1_000L,
                nowOverride = afterLockout
            ).success,
            "Shield battery reboot from BREACHED requires >= 25% of shield_max_hp"
        )

        // 8-thread concurrent Shield Battery recharge race (each requesting 3,000 HP = 30,000 coins from 50,000 balance):
        // Atomic users FOR UPDATE + zone_shield_schedules FOR UPDATE ensures EXACTLY 1 succeeds (INV-CNC-002)!
        val rechargeResults = (1..8).map {
            async(Dispatchers.IO) {
                zoneService.rechargeShieldBattery(
                    actorUuid = leaderA,
                    isAdmin = false,
                    zoneId = outpost.zoneId,
                    requestedHp = 3_000L,
                    nowOverride = afterLockout
                )
            }
        }.awaitAll()

        assertEquals(1, rechargeResults.count { it.success }, "Exactly 1 concurrent 30k-coin recharge must succeed out of 50k balance")
        assertEquals(7, rechargeResults.count { !it.success })
        val winningRecharge = rechargeResults.first { it.success }.data!!
        assertEquals(3_000L, winningRecharge.currentHp)
        assertEquals(30_000L, winningRecharge.costPaid)
        assertEquals(ZoneOperationalState.SHIELD_ENGAGED, winningRecharge.rebootedState)
        assertEquals(ZoneOperationalState.SHIELD_ENGAGED, zoneCache.snapshot().zoneByKey("citadel_outpost")!!.operationalState)
        assertEquals(3_000L, shieldEngine.currentHp(outpost.zoneId))

        // Verify zero balance overdraft: 50,000 - 30,000 = 20,000 exact!
        val remainingBalance = db!!.dbQuery {
            val jdbc = connection
            jdbc.prepareStatement("SELECT balance FROM users WHERE uuid = ?").use { stmt ->
                stmt.setObject(1, leaderA)
                stmt.executeQuery().use { rs -> rs.next(); rs.getLong("balance") }
            }
        }
        assertEquals(20_000L, remainingBalance)

        // Admin ADMIN_OVERRIDE and configureShieldParams (Mothership Cataclysm readiness) work cleanly
        val admin = UUID.randomUUID()
        users.upsertOnJoin(admin, "SiegeAdmin")
        assertTrue(
            zoneService.transitionOperationalState(
                admin, true, outpost.zoneId, ZoneOperationalState.SAFE_HARBOR, ZoneStateReason.ADMIN_OVERRIDE,
                evaluationNow = afterLockout.plusSeconds(10)
            ).success
        )
        val cfgRes = zoneService.configureShieldParams(admin, true, outpost.zoneId, maxHp = 25_000L, currentHp = 25_000L, invulnerable = true)
        assertTrue(cfgRes.success)
        assertTrue(zoneCache.snapshot().shieldSchedulesByZone[outpost.zoneId]!!.shieldInvulnerable)
        assertEquals(25_000L, shieldEngine.currentHp(outpost.zoneId))
    }

    @Test
    fun `INV-ZONE-005 root-zone creation serializes overlaps, blocks Mothership hijacking, enforces anti-rugpull eviction and ban guards`() = runBlocking {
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

        // 4. Anti-Rugpull Suite (INV-ZONE-005):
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
            duration = Duration.ofMinutes(5), graceDuration = ZoneService.DEFAULT_EVICTION_GRACE
        ).data!!

        // Parent deletion blocked while child lease active
        assertFalse(zoneService.deleteZone(winnerLeader, false, winner.zoneId).success)
        // Landlord banning tenant on cabin OR parent ship blocked while active/grace lease exists!
        assertFalse(zoneService.banPlayer(winnerLeader, false, childCabin.zoneId, tenant, "rugpull").success)
        assertFalse(zoneService.banPlayer(winnerLeader, false, winner.zoneId, tenant, "parent rugpull").success)

        // Landlord revoking ACTIVE exclusive CABIN_LEASE transitions into EVICTION_GRACE (>= 24h), NOT immediate revoke!
        val landlordEarlyEnd = zoneService.revokeLease(winnerLeader, false, lease.leaseId)
        assertTrue(landlordEarlyEnd.success)
        val refreshedLease = zoneCache.snapshot().leasesByZone[childCabin.zoneId]!!.first { it.leaseId == lease.leaseId }
        assertEquals(LeasePhase.EVICTION_GRACE, refreshedLease.phaseAt(Instant.now().plusSeconds(1)))

        // Landlord trying to revoke AGAIN during EVICTION_GRACE is REJECTED!
        assertFalse(
            zoneService.revokeLease(winnerLeader, false, lease.leaseId).success,
            "Landlord must not cut short tenant EVICTION_GRACE window"
        )
        // Parent deletion and tenant ban remain blocked during EVICTION_GRACE!
        assertFalse(zoneService.deleteZone(winnerLeader, false, winner.zoneId).success)
        assertFalse(zoneService.banPlayer(winnerLeader, false, winner.zoneId, tenant, "grace ban").success)

        // Tenant voluntary self-cancellation succeeds immediately -> landlord can now delete parent zone cleanly!
        assertTrue(zoneService.revokeLease(tenant, false, lease.leaseId).success)
        assertTrue(zoneService.deleteZone(winnerLeader, false, winner.zoneId).success)
    }

    @Test
    fun `2nd-pass DB hardening enforces subzone lease role rules, subzone BREACHED block, matured schedule promotion, removeAcl, and guild cap`() = runBlocking {
        val leader = UUID.randomUUID()
        val tenant = UUID.randomUUID()
        users.upsertOnJoin(leader, "HardeningLeader")
        users.upsertOnJoin(tenant, "HardeningTenant")
        val guild = socialService.createGuild(leader, "Bulwark", "BLWK").data!!

        val ship = zoneService.createRootZone(
            actorUuid = leader, isAdmin = false, rawZoneKey = "bulwark_ship_0", rawDisplayName = "Bulwark 0",
            zoneType = ZoneType.GUILD_SHIP, dimensionId = "minecraft:overworld",
            bounds = ZoneBounds.Aabb3D(0, 60, 0, 50, 90, 50), ownerGuildId = guild.guildId
        ).data!!
        val bay = zoneService.createSubzone(
            actorUuid = leader, isAdmin = false, parentZoneId = ship.zoneId,
            rawZoneKey = "bulwark_bay", rawDisplayName = "Engine Bay",
            subzoneRole = SubzoneRole.MODULE_BAY, bounds = ZoneBounds.Aabb3D(5, 65, 5, 15, 75, 15)
        ).data!!
        val cabin = zoneService.createSubzone(
            actorUuid = leader, isAdmin = false, parentZoneId = ship.zoneId,
            rawZoneKey = "bulwark_cabin", rawDisplayName = "Cabin",
            subzoneRole = SubzoneRole.CABIN, bounds = ZoneBounds.Aabb3D(20, 65, 20, 30, 75, 30)
        ).data!!

        // 1. Subzone role lease restrictions (High #6)
        assertFalse(
            zoneService.grantLease(leader, false, bay.zoneId, tenant, LeaseType.CABIN_LEASE, Duration.ofHours(1)).success,
            "CABIN_LEASE must be rejected on MODULE_BAY"
        )
        assertFalse(
            zoneService.grantLease(leader, false, cabin.zoneId, tenant, LeaseType.DOCK_LEASE, Duration.ofHours(1)).success,
            "DOCK_LEASE must be rejected on CABIN"
        )

        // 2. Non-admin GUILD_SUBZONE direct BREACHED / SHIELD_ENGAGED forbidden (Critical #2)
        assertFalse(
            zoneService.transitionOperationalState(leader, false, cabin.zoneId, ZoneOperationalState.BREACHED, ZoneStateReason.MANUAL).success
        )
        assertFalse(
            zoneService.transitionOperationalState(leader, false, cabin.zoneId, ZoneOperationalState.SHIELD_ENGAGED, ZoneStateReason.DUEL).success
        )

        // 3. Matured pending Shield Timer auto-promotes on subsequent scheduleShieldWindow call (Medium #11)
        assertTrue(
            zoneService.scheduleShieldWindow(leader, false, ship.zoneId, dayMask = 64, startMinuteUtc = 600, durationMinutes = 90).success
        )
        // Backdate pending_effective_at into the past so it is matured in PostgreSQL
        db!!.dbQuery {
            val jdbc = connection
            jdbc.prepareStatement("UPDATE zone_shield_schedules SET pending_effective_at = NOW() - INTERVAL '1 hour' WHERE zone_id = ?").use { stmt ->
                stmt.setObject(1, ship.zoneId)
                stmt.executeUpdate()
            }
        }
        val secondSchedule = zoneService.scheduleShieldWindow(leader, false, ship.zoneId, dayMask = 32, startMinuteUtc = 900, durationMinutes = 120)
        assertTrue(secondSchedule.success)
        val promoted = secondSchedule.data!!
        assertEquals(64, promoted.activeDayMask)
        assertEquals(600, promoted.activeStartMinuteUtc)
        assertEquals(90, promoted.activeDurationMinutes)
        assertEquals(32, promoted.pendingDayMask)

        // 4. setAcl + removeAcl cleanly removes ACL from DB & snapshot (Medium #12)
        assertTrue(
            zoneService.setAcl(leader, false, ship.zoneId, ZoneAclSubjectType.PLAYER, tenant, null, ZonePermission.ENTRY.bit, AclEffect.ALLOW).success
        )
        assertEquals(1, zoneCache.snapshot().aclsByZone[ship.zoneId]?.size)
        assertTrue(
            zoneService.removeAcl(leader, false, ship.zoneId, ZoneAclSubjectType.PLAYER, tenant, null).success
        )
        assertTrue(zoneCache.snapshot().aclsByZone[ship.zoneId].isNullOrEmpty())

        // 5. Guild root zone cap (MAX_ROOT_ZONES_PER_GUILD = 8): 7 more succeed (total 8), 9th rejected!
        for (i in 1 until ZoneService.MAX_ROOT_ZONES_PER_GUILD) {
            val ox = i * 100
            assertTrue(
                zoneService.createRootZone(
                    actorUuid = leader, isAdmin = false, rawZoneKey = "bulwark_ship_$i", rawDisplayName = "Bulwark $i",
                    zoneType = ZoneType.GUILD_OUTPOST, dimensionId = "minecraft:overworld",
                    bounds = ZoneBounds.Aabb3D(ox, 60, 0, ox + 20, 80, 20), ownerGuildId = guild.guildId
                ).success,
                "Zone #$i within cap must succeed"
            )
        }
        assertFalse(
            zoneService.createRootZone(
                actorUuid = leader, isAdmin = false, rawZoneKey = "bulwark_ship_overflow", rawDisplayName = "Overflow",
                zoneType = ZoneType.GUILD_OUTPOST, dimensionId = "minecraft:overworld",
                bounds = ZoneBounds.Aabb3D(900, 60, 0, 920, 80, 20), ownerGuildId = guild.guildId
            ).success,
            "9th root zone exceeding MAX_ROOT_ZONES_PER_GUILD must be rejected"
        )
    }

    @Test
    fun `V8 rollback SQL cleanly drops zone tables and forward SQL re-applies without error`() = runBlocking {
        val handle = db!!
        val rollbackV8 = readClasspathResource("db/rollback/zone/V1__rollback_zone_protection_tables.sql")
        val forwardV8 = readClasspathResource("db/migration/zone/V1__create_zone_protection_tables.sql")
        val forwardV83 = readClasspathResource("db/migration/zone/V2__zone_shield_epoch_and_param_seed.sql")

        handle.dbQuery {
            val jdbc = connection
            jdbc.createStatement().use { stmt ->
                stmt.execute(rollbackV8)
                stmt.execute(forwardV8)
                stmt.execute(forwardV83)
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
        // Mothership initializes invulnerable 50,000 HP shield schedule cleanly after V8 re-apply!
        val msShield = zoneCache.snapshot().shieldSchedulesByZone[created.data!!.zoneId]!!
        assertTrue(msShield.shieldInvulnerable)
        assertEquals(ZoneService.MOTHERSHIP_DEFAULT_SHIELD_MAX_HP, msShield.shieldMaxHp)
    }

    @Test
    fun `C-05 INV-ZONE-004 INV-ZONE-005 blocks DUEL BREACHED rugpull, 60s siege abortion, and 7-day DUEL_COMBAT war immunity`() = runBlocking {
        val landlord = UUID.randomUUID()
        val tenant = UUID.randomUUID()
        val attacker = UUID.randomUUID()
        users.upsertOnJoin(landlord, "DuelLandlord")
        users.upsertOnJoin(tenant, "DuelTenant")
        users.upsertOnJoin(attacker, "WarAttacker")

        val defenderGuild = socialService.createGuild(landlord, "DefenderFleet", "DFLT").data!!
        val attackerGuild = socialService.createGuild(attacker, "RaiderFleet", "RFLT").data!!

        val ship = zoneService.createRootZone(
            actorUuid = landlord, isAdmin = false, rawZoneKey = "c05_flagship", rawDisplayName = "C05 Flagship",
            zoneType = ZoneType.GUILD_SHIP, dimensionId = "minecraft:overworld",
            bounds = ZoneBounds.Aabb3D(1200, 50, 1200, 1260, 110, 1260),
            ownerGuildId = defenderGuild.guildId
        ).data!!
        val cabin = zoneService.createSubzone(
            actorUuid = landlord, isAdmin = false, parentZoneId = ship.zoneId,
            rawZoneKey = "c05_cabin", rawDisplayName = "Tenant Cabin",
            subzoneRole = SubzoneRole.CABIN,
            bounds = ZoneBounds.Aabb3D(1210, 55, 1210, 1225, 70, 1225)
        ).data!!

        // Grant exclusive cabin lease and revoke early -> EVICTION_GRACE active
        val lease = zoneService.grantLease(
            actorUuid = landlord, isAdmin = false, zoneId = cabin.zoneId, tenantUuid = tenant,
            leaseType = LeaseType.CABIN_LEASE, duration = Duration.ofDays(3), graceDuration = Duration.ofHours(24)
        ).data!!
        assertTrue(zoneService.revokeLease(landlord, false, lease.leaseId).success)

        // 1. Landlord CANNOT set BREACHED or SHIELD_ENGAGED via DUEL to loot tenant's EVICTION_GRACE chests!
        assertFalse(
            zoneService.transitionOperationalState(
                landlord, false, ship.zoneId, ZoneOperationalState.BREACHED, ZoneStateReason.DUEL, Duration.ofMinutes(1)
            ).success,
            "Non-admin DUEL -> BREACHED must be rejected to prevent tenant-loot rugpull"
        )
        assertFalse(
            zoneService.transitionOperationalState(
                landlord, false, ship.zoneId, ZoneOperationalState.SHIELD_ENGAGED, ZoneStateReason.DUEL, Duration.ofMinutes(1)
            ).success,
            "Non-admin DUEL -> SHIELD_ENGAGED must be rejected"
        )
        // Landlord remains denied on tenant's grace cabin containers
        val landlordContainer = evaluator.evaluateContainerAccess(landlord, "minecraft:overworld", 1215, 60, 1215)
        assertTrue(landlordContainer is ContainerAccessDecision.Deny)

        // 2. Defender CANNOT enter 7-day DUEL_COMBAT via MANUAL or unverified DUEL (blocks permanent war immunity)
        assertFalse(
            zoneService.transitionOperationalState(
                landlord, false, ship.zoneId, ZoneOperationalState.DUEL_COMBAT, ZoneStateReason.MANUAL, Duration.ofDays(7)
            ).success,
            "DUEL_COMBAT via MANUAL must be rejected"
        )
        assertFalse(
            zoneService.transitionOperationalState(
                landlord, false, ship.zoneId, ZoneOperationalState.DUEL_COMBAT, ZoneStateReason.DUEL, Duration.ofMinutes(30)
            ).success,
            "Unverified DUEL_COMBAT must be rejected by default DENY_ALL ZoneDuelVerifier"
        )

        // 3. Verified mutual duel SPI allows bounded peacetime DUEL_COMBAT, rejects > MAX_DUEL_DURATION,
        //    and WAR_SHIELD_TIMER -> SHIELD_ENGAGED preempts active DUEL_COMBAT!
        val authorizedDuelService = ZoneService(
            db = db!!,
            snapshotCache = zoneCache,
            shieldCombatEngine = shieldEngine,
            duelVerifier = ZoneDuelVerifier { zoneId, actor, _ -> zoneId == ship.zoneId && actor == landlord }
        )
        assertFalse(
            authorizedDuelService.transitionOperationalState(
                landlord, false, ship.zoneId, ZoneOperationalState.DUEL_COMBAT, ZoneStateReason.DUEL, Duration.ofHours(3)
            ).success,
            "DUEL_COMBAT exceeding MAX_DUEL_DURATION (2h) must be rejected"
        )

        assertTrue(
            zoneService.scheduleShieldWindow(
                actorUuid = landlord, isAdmin = false, zoneId = ship.zoneId,
                dayMask = ZoneShieldEvaluator.ALL_DAYS_MASK, startMinuteUtc = 14 * 60, durationMinutes = 120
            ).success
        )

        val futureDate = Instant.now().plus(Duration.ofDays(3)).atZone(java.time.ZoneOffset.UTC).toLocalDate()
        val duelStart = futureDate.atTime(14, 10).toInstant(java.time.ZoneOffset.UTC)
        assertTrue(
            authorizedDuelService.transitionOperationalState(
                landlord, false, ship.zoneId, ZoneOperationalState.DUEL_COMBAT, ZoneStateReason.DUEL,
                duration = Duration.ofMinutes(60),
                evaluationNow = duelStart
            ).success,
            "Verified peacetime DUEL_COMBAT within MAX_DUEL_DURATION must succeed"
        )

        // Declare WAR -> cannot start new DUEL_COMBAT while at war, AND attacker's WAR_SHIELD_TIMER preempts active DUEL_COMBAT!
        assertTrue(socialService.setDiplomacy(attacker, attackerGuild.guildId, defenderGuild.guildId, DiplomacyStatus.WAR).success)
        val siegeTime = futureDate.atTime(14, 20).toInstant(java.time.ZoneOffset.UTC)
        val preempted = authorizedDuelService.transitionOperationalState(
            actorUuid = attacker, isAdmin = false, zoneId = ship.zoneId,
            targetState = ZoneOperationalState.SHIELD_ENGAGED, reason = ZoneStateReason.WAR_SHIELD_TIMER,
            duration = null, evaluationNow = siegeTime
        )
        assertTrue(preempted.success, "Valid WAR_SHIELD_TIMER -> SHIELD_ENGAGED must preempt active DUEL_COMBAT")
        val originalExpiresAt = zoneCache.snapshot().zoneByKey("c05_flagship")!!.stateExpiresAt!!
        assertEquals(siegeTime.plus(Duration.ofMinutes(100)), originalExpiresAt)

        // 4. Same-state 60s siege abortion attempt during SHIELD_ENGAGED MUST be rejected; stateExpiresAt unchanged!
        assertFalse(
            authorizedDuelService.transitionOperationalState(
                landlord, false, ship.zoneId, ZoneOperationalState.SHIELD_ENGAGED, ZoneStateReason.DUEL,
                duration = Duration.ofMinutes(1), evaluationNow = siegeTime.plusSeconds(30)
            ).success,
            "Same-state SHIELD_ENGAGED DUEL 1m overwrite must be rejected"
        )
        assertFalse(
            authorizedDuelService.transitionOperationalState(
                landlord, false, ship.zoneId, ZoneOperationalState.SHIELD_ENGAGED, ZoneStateReason.MANUAL,
                duration = Duration.ofMinutes(1), evaluationNow = siegeTime.plusSeconds(30)
            ).success,
            "Same-state SHIELD_ENGAGED MANUAL 1m overwrite must be rejected"
        )
        assertEquals(originalExpiresAt, zoneCache.snapshot().zoneByKey("c05_flagship")!!.stateExpiresAt)

        // 5. Collapse shield to BREACHED -> same-state BREACHED DUEL 1m overwrite MUST also be rejected!
        assertTrue(zoneService.collapseShieldToBreached(ship.zoneId, nowOverride = siegeTime.plusSeconds(40)).success)
        val breachedExpiresAt = zoneCache.snapshot().zoneByKey("c05_flagship")!!.stateExpiresAt
        assertFalse(
            authorizedDuelService.transitionOperationalState(
                landlord, false, ship.zoneId, ZoneOperationalState.BREACHED, ZoneStateReason.DUEL,
                duration = Duration.ofMinutes(1), evaluationNow = siegeTime.plusSeconds(45)
            ).success,
            "Same-state BREACHED DUEL 1m overwrite must be rejected"
        )
        assertEquals(breachedExpiresAt, zoneCache.snapshot().zoneByKey("c05_flagship")!!.stateExpiresAt)

        // 6. After war siege expires, starting DUEL_COMBAT while still at WAR MUST be rejected!
        assertFalse(
            authorizedDuelService.transitionOperationalState(
                landlord, false, ship.zoneId, ZoneOperationalState.DUEL_COMBAT, ZoneStateReason.DUEL,
                duration = Duration.ofMinutes(30), evaluationNow = originalExpiresAt.plusSeconds(60)
            ).success,
            "Starting DUEL_COMBAT while guild has active WAR must be rejected"
        )
    }

    @Test
    fun `INV-ZONE-004 AUD-01 concurrent shield battery recharges never roll back paid HP or lose coins`() = runBlocking {
        val leader = UUID.randomUUID()
        users.upsertOnJoin(leader, "ShieldCaptain")
        db!!.dbQuery {
            val jdbc = connection
            jdbc.prepareStatement("UPDATE users SET balance = 500000 WHERE uuid = ?").use {
                it.setObject(1, leader)
                it.executeUpdate()
            }
        }
        val guild = socialService.createGuild(leader, "Aegis Shield", "SHLD").data!!
        val ship = zoneService.createRootZone(
            actorUuid = leader,
            isAdmin = false,
            rawZoneKey = "aud01_ship",
            rawDisplayName = "AUD01 Ship",
            zoneType = ZoneType.GUILD_SHIP,
            dimensionId = "minecraft:overworld",
            bounds = ZoneBounds.Aabb3D(0, 50, 0, 100, 120, 100),
            ownerGuildId = guild.guildId
        ).data!!
        assertTrue(zoneService.configureShieldParams(leader, true, ship.zoneId, maxHp = 10_000L, currentHp = 2_000L, invulnerable = false).success)
        zoneCache.refreshFromDatabase(db!!)

        // 8 concurrent +1000 HP recharges (max capacity = 10000, missing = 8000) -> all 8 should add exact 8000 HP
        val results = (1..8).map {
            async(Dispatchers.IO) {
                zoneService.rechargeShieldBattery(leader, false, ship.zoneId, requestedHp = 1_000L)
            }
        }.awaitAll()

        val succeeded = results.filter { it.success && it.data != null }
        val totalAdded = succeeded.sumOf { it.data!!.addedHp }
        val totalCoinsPaid = succeeded.sumOf { it.data!!.costPaid }
        assertEquals(8_000L, totalAdded, "Concurrent recharges must add exactly 8,000 HP without rollback")
        assertEquals(totalAdded * 10L, totalCoinsPaid, "Exact coin cost must match added HP")
        assertEquals(500_000L - totalCoinsPaid, users.findByUuid(leader)!!.balance)

        // Flush any dirty checkpoint and verify PostgreSQL shield_hp is never overwritten backwards!
        val dirty = shieldEngine.drainDirtyCheckpointsWithEpoch()
        if (dirty.isNotEmpty()) {
            zoneService.persistShieldHpCheckpointsBatch(dirty)
        }
        zoneCache.refreshFromDatabase(db!!)
        assertEquals(10_000L, zoneCache.snapshot().shieldSchedulesByZone[ship.zoneId]!!.shieldHp)
        assertEquals(10_000L, shieldEngine.currentHp(ship.zoneId))
    }

    @Test
    fun `INV-ZONE-005 AUD-12 AUD-15 AUD-18 landlord exclusive lease guards and BREACHED hull env protection`() = runBlocking {
        val landlord = UUID.randomUUID()
        val tenant = UUID.randomUUID()
        users.upsertOnJoin(landlord, "Landlord")
        users.upsertOnJoin(tenant, "Tenant")
        val guild = socialService.createGuild(landlord, "Lease Guild", "LEAS").data!!
        val ship = zoneService.createRootZone(
            actorUuid = landlord,
            isAdmin = false,
            rawZoneKey = "aud12_ship",
            rawDisplayName = "AUD12 Ship",
            zoneType = ZoneType.GUILD_SHIP,
            dimensionId = "minecraft:overworld",
            bounds = ZoneBounds.Aabb3D(0, 50, 0, 100, 120, 100),
            ownerGuildId = guild.guildId
        ).data!!
        val cabin = zoneService.createSubzone(
            actorUuid = landlord,
            isAdmin = false,
            parentZoneId = ship.zoneId,
            rawZoneKey = "aud12_cabin",
            rawDisplayName = "AUD12 Cabin",
            subzoneRole = SubzoneRole.CABIN,
            bounds = ZoneBounds.Aabb3D(10, 60, 10, 30, 80, 30)
        ).data!!
        // Pre-set parent PVP_DAMAGE=ALLOW and cabin PVP_DAMAGE=DENY before lease to test INHERIT rugpull (AUD-18)
        assertTrue(zoneService.setFlag(landlord, false, ship.zoneId, ZoneFlag.PVP_DAMAGE, FlagValue.ALLOW).success)
        assertTrue(zoneService.setFlag(landlord, false, cabin.zoneId, ZoneFlag.PVP_DAMAGE, FlagValue.DENY).success)

        val lease = zoneService.grantLease(
            actorUuid = landlord,
            isAdmin = false,
            zoneId = cabin.zoneId,
            tenantUuid = tenant,
            leaseType = LeaseType.CABIN_LEASE,
            duration = Duration.ofHours(24)
        ).data!!
        assertNotNull(lease)
        zoneCache.refreshFromDatabase(db!!)

        // AUD-18: Landlord cannot weaken NON_HOSTILE_ENTITY_PROTECT or INHERIT parent PVP_DAMAGE=ALLOW during active lease
        assertFalse(zoneService.setFlag(landlord, false, cabin.zoneId, ZoneFlag.NON_HOSTILE_ENTITY_PROTECT, FlagValue.DENY).success)
        assertFalse(zoneService.setFlag(landlord, false, cabin.zoneId, ZoneFlag.PVP_DAMAGE, FlagValue.INHERIT).success)

        // AUD-12: Landlord blocked from interacting, hurting tenant's non-hostile entities, picking up items, or firing same-zone dispensers/fluids
        assertFalse(evaluator.evaluateInteract(landlord, "minecraft:overworld", 15, 65, 15).allowed)
        assertFalse(
            evaluator.evaluateEntityDamage(
                attackerUuid = landlord, victimUuid = null,
                attackerDim = "minecraft:overworld", attackerX = 14.0, attackerY = 65.0, attackerZ = 14.0,
                victimDim = "minecraft:overworld", victimX = 15.0, victimY = 65.0, victimZ = 15.0,
                isVictimPlayer = false, isVictimNonHostile = true
            ).allowed
        )
        assertFalse(evaluator.evaluateItemPickupDrop(landlord, "minecraft:overworld", 15.5, 65.5, 15.5).allowed)
        assertFalse(evaluator.evaluateBoundaryCross("minecraft:overworld", 14.5, 65.5, 14.5, 15.5, 65.5, 15.5, BoundaryActionKind.DISPENSER).allowed)
        assertFalse(evaluator.evaluateBoundaryCross("minecraft:overworld", 14.5, 65.5, 14.5, 15.5, 65.5, 15.5, BoundaryActionKind.FLUID_FLOW).allowed)
        // Tenant themselves retains interact/pickup rights
        assertTrue(evaluator.evaluateInteract(tenant, "minecraft:overworld", 15, 65, 15).allowed)
        assertTrue(evaluator.evaluateItemPickupDrop(tenant, "minecraft:overworld", 15.5, 65.5, 15.5).allowed)

        // AUD-15: BREACHED hull (non-MODULE_BAY) still blocks environmental/Wither/FallingBlock destruction!
        assertTrue(zoneService.configureShieldParams(landlord, true, ship.zoneId, maxHp = 1_000L, currentHp = 1_000L, invulnerable = false).success)
        assertTrue(zoneService.transitionOperationalState(landlord, true, ship.zoneId, ZoneOperationalState.SHIELD_ENGAGED, ZoneStateReason.ADMIN_OVERRIDE, duration = Duration.ofMinutes(30)).success)
        assertTrue(zoneService.collapseShieldToBreached(ship.zoneId).success)
        zoneCache.refreshFromDatabase(db!!)
        assertFalse(evaluator.evaluateEnvironmentBlockModify("minecraft:overworld", 50.5, 70.5, 50.5).allowed)
    }

    @Test
    fun `INV-ZONE-004 concurrent shield recharges, uncheckpointed combat damage, checkpoint flushes, and snapshot refreshes conserve exact HP`() = runBlocking {
        val leader = UUID.randomUUID()
        users.upsertOnJoin(leader, "ShieldConserve")
        db!!.dbQuery {
            val jdbc = connection
            jdbc.prepareStatement("UPDATE users SET balance = 500000 WHERE uuid = ?").use {
                it.setObject(1, leader)
                it.executeUpdate()
            }
        }
        val guild = socialService.createGuild(leader, "Conserve Fleet", "CNSV").data!!
        val ship = zoneService.createRootZone(
            actorUuid = leader,
            isAdmin = false,
            rawZoneKey = "conserve_ship",
            rawDisplayName = "Conserve Ship",
            zoneType = ZoneType.GUILD_SHIP,
            dimensionId = "minecraft:overworld",
            bounds = ZoneBounds.Aabb3D(0, 50, 0, 100, 120, 100),
            ownerGuildId = guild.guildId
        ).data!!
        assertTrue(zoneService.configureShieldParams(leader, true, ship.zoneId, maxHp = 20_000L, currentHp = 10_000L, invulnerable = false).success)
        assertTrue(
            zoneService.transitionOperationalState(
                leader, true, ship.zoneId,
                ZoneOperationalState.SHIELD_ENGAGED, ZoneStateReason.ADMIN_OVERRIDE,
                duration = Duration.ofMinutes(30)
            ).success
        )
        zoneCache.refreshFromDatabase(db!!)
        val liveShip = zoneCache.snapshot().zonesById[ship.zoneId]!!
        assertEquals(ZoneOperationalState.SHIELD_ENGAGED, liveShip.operationalState)

        // Deal 6,000 uncheckpointed combat damage (live HP = 4,000 while DB still holds 10,000)
        val initialHit = shieldEngine.absorbHostileHit(liveShip, rawDamage = 2_400.0, kind = ZoneShieldDamageKind.SIEGE_EXPLOSION, evaluator = evaluator)
        assertEquals(6_000L, initialHit.damageDealt)
        assertEquals(4_000L, shieldEngine.currentHp(ship.zoneId))

        // Race 4x +1,000 HP recharges, concurrent snapshot refreshes, extra combat hits (10 x 100 = 1,000 dmg), and dirty checkpoint flushes
        val rechargeJobs = (1..4).map {
            async(Dispatchers.IO) {
                zoneService.rechargeShieldBattery(leader, false, ship.zoneId, requestedHp = 1_000L)
            }
        }
        val refreshJobs = (1..4).map {
            async(Dispatchers.IO) {
                zoneCache.refreshFromDatabase(db!!)
            }
        }
        val hitJob = async(Dispatchers.IO) {
            var dealt = 0L
            repeat(10) {
                dealt += shieldEngine.absorbHostileHit(liveShip, rawDamage = 40.0, kind = ZoneShieldDamageKind.SIEGE_EXPLOSION, evaluator = evaluator).damageDealt
            }
            dealt
        }
        val flushJob = async(Dispatchers.IO) {
            repeat(3) {
                val dirty = shieldEngine.drainDirtyCheckpointsWithEpoch()
                if (dirty.isNotEmpty()) {
                    zoneService.persistShieldHpCheckpointsBatch(dirty)
                    shieldEngine.markCheckpointsPersisted(dirty)
                }
            }
        }

        val rechargeResults = rechargeJobs.awaitAll()
        refreshJobs.awaitAll()
        val extraDamageDealt = hitJob.await()
        flushJob.await()

        // Final flush of any remaining dirty checkpoints
        val finalDirty = shieldEngine.drainDirtyCheckpointsWithEpoch()
        if (finalDirty.isNotEmpty()) {
            zoneService.persistShieldHpCheckpointsBatch(finalDirty)
            shieldEngine.markCheckpointsPersisted(finalDirty)
        }
        zoneCache.refreshFromDatabase(db!!)

        val totalAdded = rechargeResults.filter { it.success && it.data != null }.sumOf { it.data!!.addedHp }
        val totalCoinsPaid = rechargeResults.filter { it.success && it.data != null }.sumOf { it.data!!.costPaid }
        val totalCombatDamage = initialHit.damageDealt + extraDamageDealt
        val expectedHp = 10_000L - totalCombatDamage + totalAdded

        assertEquals(4_000L, totalAdded, "All 4 concurrent recharges must succeed cleanly")
        assertEquals(1_000L, extraDamageDealt, "All 10 concurrent combat hits must register without premature collapse")
        assertEquals(expectedHp, zoneCache.snapshot().shieldSchedulesByZone[ship.zoneId]!!.shieldHp, "DB HP must equal exact conservation balance")
        assertEquals(expectedHp, shieldEngine.currentHp(ship.zoneId), "Live HP must match exact conservation balance")
        assertEquals(ZoneOperationalState.SHIELD_ENGAGED, zoneCache.snapshot().zonesById[ship.zoneId]!!.operationalState)
        assertTrue(shieldEngine.claimStuckZeroHpCollapseZones(evaluator).isEmpty(), "Paid recharge must never leave shield stuck at 0 HP")
        assertEquals(500_000L - totalCoinsPaid, users.findByUuid(leader)!!.balance)
    }

    @Test
    fun `INV-ZONE-005 DUEL-collapsed BREACHED keeps exclusive tenant lease protected and reboots back to DUEL_COMBAT`() = runBlocking {
        val landlord = UUID.randomUUID()
        val tenant = UUID.randomUUID()
        users.upsertOnJoin(landlord, "DuelLandlord")
        users.upsertOnJoin(tenant, "DuelTenant")
        db!!.dbQuery {
            val jdbc = connection
            jdbc.prepareStatement("UPDATE users SET balance = 500000 WHERE uuid = ?").use {
                it.setObject(1, landlord)
                it.executeUpdate()
            }
        }
        val guild = socialService.createGuild(landlord, "Duel Guild", "DUEL").data!!
        val duelZoneService = ZoneService(db!!, zoneCache, shieldEngine, ZoneDuelVerifier { _, _, _ -> true })
        val ship = duelZoneService.createRootZone(
            actorUuid = landlord,
            isAdmin = false,
            rawZoneKey = "duel_reboot_ship",
            rawDisplayName = "Duel Reboot Ship",
            zoneType = ZoneType.GUILD_SHIP,
            dimensionId = "minecraft:overworld",
            bounds = ZoneBounds.Aabb3D(0, 50, 0, 100, 120, 100),
            ownerGuildId = guild.guildId
        ).data!!
        val cabin = duelZoneService.createSubzone(
            actorUuid = landlord,
            isAdmin = false,
            parentZoneId = ship.zoneId,
            rawZoneKey = "duel_reboot_cabin",
            rawDisplayName = "Duel Reboot Cabin",
            subzoneRole = SubzoneRole.CABIN,
            bounds = ZoneBounds.Aabb3D(10, 60, 10, 30, 80, 30)
        ).data!!
        assertTrue(
            duelZoneService.grantLease(
                actorUuid = landlord, isAdmin = false, zoneId = cabin.zoneId,
                tenantUuid = tenant, leaseType = LeaseType.CABIN_LEASE, duration = Duration.ofHours(24)
            ).success
        )
        assertTrue(duelZoneService.configureShieldParams(landlord, true, ship.zoneId, maxHp = 4_000L, currentHp = 4_000L, invulnerable = false).success)

        // Enter verified DUEL_COMBAT, then collapse shield to BREACHED (preserving state_reason = DUEL)
        val duelStart = Instant.now()
        assertTrue(
            duelZoneService.transitionOperationalState(
                actorUuid = landlord, isAdmin = false, zoneId = ship.zoneId,
                targetState = ZoneOperationalState.DUEL_COMBAT, reason = ZoneStateReason.DUEL,
                duration = Duration.ofMinutes(30), evaluationNow = duelStart
            ).success
        )
        assertTrue(duelZoneService.collapseShieldToBreached(ship.zoneId, nowOverride = duelStart.plusSeconds(10)).success)
        zoneCache.refreshFromDatabase(db!!)
        assertEquals(ZoneOperationalState.BREACHED, zoneCache.snapshot().zonesById[ship.zoneId]!!.operationalState)
        assertEquals(ZoneStateReason.DUEL, zoneCache.snapshot().zonesById[ship.zoneId]!!.stateReason)

        // Exclusive tenant cabin MUST stay protected from landlord break, hoppers, and minecart hoppers during DUEL-collapsed BREACHED
        assertFalse(evaluator.evaluateBlockBreak(landlord, "minecraft:overworld", 15, 65, 15, isBreachableBlock = true).allowed)
        assertFalse(evaluator.evaluateBoundaryCross("minecraft:overworld", 14.5, 65.5, 14.5, 15.5, 65.5, 15.5, BoundaryActionKind.HOPPER_TRANSFER).allowed)
        assertFalse(evaluator.evaluateHopperMinecartSuck("minecraft:overworld", 14.0, 64.0, 14.0, 16.0, 66.0, 16.0, 15.0, 65.0, 15.0).allowed)

        // Rebooting after 30s lockout with >=25% HP (1,000 HP) must return ship to DUEL_COMBAT (NOT SHIELD_ENGAGED)
        val reboot = duelZoneService.rechargeShieldBattery(
            actorUuid = landlord, isAdmin = false, zoneId = ship.zoneId,
            requestedHp = 1_000L, nowOverride = duelStart.plusSeconds(45)
        )
        assertTrue(reboot.success, "Expected DUEL shield reboot to succeed: ${reboot.message}")
        assertEquals(ZoneOperationalState.DUEL_COMBAT, reboot.data!!.rebootedState)
        zoneCache.refreshFromDatabase(db!!)
        assertEquals(ZoneOperationalState.DUEL_COMBAT, zoneCache.snapshot().zonesById[ship.zoneId]!!.operationalState)
    }

    @Test
    fun `S3-01 stale collapseShieldToBreached with old expectedEpoch cannot overwrite newer battery recharge`() = runBlocking {
        val socialCache = SocialSnapshotCache()
        val socialService = SocialService(db!!, socialCache)
        val partyManager = PartyManager()
        val iff = SocialIffResolver(partyManager, socialCache)
        val zoneCache = ZoneSnapshotCache()
        val evaluator = ZonePolicyEvaluator(zoneCache, iff)
        val shieldEngine = ZoneShieldCombatEngine(zoneCache)
        val wiredZoneService = ZoneService(db!!, zoneCache, shieldEngine)

        val leader = UUID.randomUUID()
        db!!.dbQuery {
            val jdbc = jdbcConnection()
            SuitEconomyApi.ensureUserRow(jdbc, leader)
            jdbc.prepareStatement("UPDATE users SET balance = 5000000 WHERE uuid = ?").use {
                it.setObject(1, leader)
                it.executeUpdate()
            }
            Unit
        }
        val guild = socialService.createGuild(leader, "Epoch Shield Guild", "EPCH").data!!
        val ship = wiredZoneService.createRootZone(
            actorUuid = leader,
            isAdmin = false,
            rawZoneKey = "epoch_guard_ship",
            rawDisplayName = "Epoch Guard Ship",
            zoneType = ZoneType.GUILD_SHIP,
            dimensionId = "minecraft:overworld",
            bounds = ZoneBounds.Aabb3D(200, 50, 200, 260, 120, 260),
            ownerGuildId = guild.guildId
        ).data!!

        assertTrue(wiredZoneService.configureShieldParams(leader, true, ship.zoneId, maxHp = 5_000L, currentHp = 100L, invulnerable = false).success)
        assertTrue(
            wiredZoneService.transitionOperationalState(
                leader, true, ship.zoneId,
                ZoneOperationalState.SHIELD_ENGAGED, ZoneStateReason.ADMIN_OVERRIDE,
                duration = Duration.ofMinutes(30)
            ).success
        )
        zoneCache.refreshFromDatabase(db!!)
        shieldEngine.syncFromSnapshot(zoneCache.snapshot())

        val liveShip = zoneCache.snapshot().zonesById[ship.zoneId]!!
        val killHit = shieldEngine.absorbHostileHit(liveShip, rawDamage = 200.0, kind = ZoneShieldDamageKind.SIEGE_EXPLOSION, evaluator = evaluator)
        assertTrue(killHit.absorbed)
        assertTrue(killHit.collapsedToBreached)
        assertEquals(0L, killHit.remainingHp)

        // Defender recharges shield in PostgreSQL BEFORE the async collapse task commits, advancing shield_epoch.
        val recharge = wiredZoneService.rechargeShieldBattery(
            actorUuid = leader,
            isAdmin = false,
            zoneId = ship.zoneId,
            requestedHp = 2_000L
        )
        assertTrue(recharge.success, "Expected recharge before stale collapse to succeed: ${recharge.message}")
        val newEpoch = recharge.data!!.shieldEpoch
        assertTrue(newEpoch > killHit.shieldEpoch)

        // Late async collapse carrying stale killHit.shieldEpoch must fail and leave SHIELD_ENGAGED + paid HP intact.
        val staleCollapse = wiredZoneService.collapseShieldToBreached(
            ship.zoneId,
            expectedEpoch = killHit.shieldEpoch
        )
        assertFalse(staleCollapse.success, "Stale collapse must be rejected when shield_epoch advanced")

        // Stale markCollapseFailed must not disturb newer epoch state either.
        shieldEngine.markCollapseFailed(ship.zoneId, expectedEpoch = killHit.shieldEpoch)
        zoneCache.refreshFromDatabase(db!!)
        val reloaded = zoneCache.snapshot().zonesById[ship.zoneId]!!
        val reloadedSchedule = zoneCache.snapshot().shieldSchedulesByZone[ship.zoneId]!!
        assertEquals(ZoneOperationalState.SHIELD_ENGAGED, reloaded.operationalState)
        assertEquals(newEpoch, reloadedSchedule.shieldEpoch)
        assertTrue(reloadedSchedule.shieldHp >= 2_000L)
    }

    @Test
    fun `INV-ZONE-004 S3-01 concurrent collapseShieldToBreached vs rechargeShieldBattery preserves paid recharge without deadlocks`() = runBlocking {
        val leader = UUID.randomUUID()
        users.upsertOnJoin(leader, "ShieldRaceLeader")
        val initialBalance = 1_000_000L
        db!!.dbQuery {
            val jdbc = connection
            jdbc.prepareStatement("UPDATE users SET balance = ? WHERE uuid = ?").use {
                it.setLong(1, initialBalance)
                it.setObject(2, leader)
                it.executeUpdate()
            }
        }
        val guild = socialService.createGuild(leader, "Shield Race Guild", "SHRD").data!!
        val duelZoneService = ZoneService(db!!, zoneCache, shieldEngine, ZoneDuelVerifier { _, _, _ -> true })
        val ship = duelZoneService.createRootZone(
            actorUuid = leader,
            isAdmin = false,
            rawZoneKey = "shield_race_ship",
            rawDisplayName = "Shield Race Ship",
            zoneType = ZoneType.GUILD_SHIP,
            dimensionId = "minecraft:overworld",
            bounds = ZoneBounds.Aabb3D(0, 50, 0, 100, 120, 100),
            ownerGuildId = guild.guildId
        ).data!!
        assertTrue(duelZoneService.configureShieldParams(leader, true, ship.zoneId, maxHp = 10_000L, currentHp = 2_000L, invulnerable = false).success)
        val baseNow = Instant.now()
        assertTrue(
            duelZoneService.transitionOperationalState(
                actorUuid = leader,
                isAdmin = false,
                zoneId = ship.zoneId,
                targetState = ZoneOperationalState.DUEL_COMBAT,
                reason = ZoneStateReason.DUEL,
                duration = Duration.ofHours(2),
                evaluationNow = baseNow
            ).success
        )

        var expectedTotalCostPaid = 0L
        for (round in 0 until 6) {
            assertTrue(duelZoneService.configureShieldParams(leader, true, ship.zoneId, maxHp = 10_000L, currentHp = 2_000L, invulnerable = false).success)
            zoneCache.refreshFromDatabase(db!!)
            val preEpoch = zoneCache.snapshot().shieldSchedulesByZone[ship.zoneId]!!.shieldEpoch
            val roundNow = baseNow.plusSeconds(round * 120L + 10L)

            val barrier = java.util.concurrent.CountDownLatch(1)
            val rechargeDeferred = async(Dispatchers.IO) {
                barrier.await()
                duelZoneService.rechargeShieldBattery(
                    actorUuid = leader,
                    isAdmin = false,
                    zoneId = ship.zoneId,
                    requestedHp = 3_000L,
                    nowOverride = roundNow.plusSeconds(35)
                )
            }
            val collapseDeferred = async(Dispatchers.IO) {
                barrier.await()
                duelZoneService.collapseShieldToBreached(
                    zoneId = ship.zoneId,
                    nowOverride = roundNow,
                    expectedEpoch = preEpoch
                )
            }
            barrier.countDown()

            val rechargeRes = rechargeDeferred.await()
            val collapseRes = collapseDeferred.await()

            assertTrue(rechargeRes.success, "Round $round recharge must succeed (post-lockout reboot if collapsed): ${rechargeRes.message}")
            expectedTotalCostPaid += rechargeRes.data!!.costPaid

            zoneCache.refreshFromDatabase(db!!)
            val afterZone = zoneCache.snapshot().zonesById[ship.zoneId]!!
            val afterSchedule = zoneCache.snapshot().shieldSchedulesByZone[ship.zoneId]!!

            if (!collapseRes.success) {
                assertEquals(5_000L, afterSchedule.shieldHp, "Round $round paid recharge must not be overwritten by stale collapse")
                assertEquals(rechargeRes.data.shieldEpoch, afterSchedule.shieldEpoch)
            } else {
                assertEquals(3_000L, afterSchedule.shieldHp)
                assertTrue(afterSchedule.shieldEpoch > preEpoch + 1L)
            }
            assertEquals(ZoneOperationalState.DUEL_COMBAT, afterZone.operationalState)
            assertEquals(rechargeRes.data.currentHp, afterSchedule.shieldHp)
        }

        val finalBalance = db!!.dbQuery {
            connection.prepareStatement("SELECT balance FROM users WHERE uuid = ?").use { st ->
                st.setObject(1, leader)
                st.executeQuery().use { rs ->
                    assertTrue(rs.next())
                    rs.getLong("balance")
                }
            }
        }
        assertEquals(initialBalance - expectedTotalCostPaid, finalBalance, "Coins debited must strictly match paid shield recharges")
    }
}
