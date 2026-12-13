package prd.minecraft.suit.combat

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import prd.minecraft.suit.core.CoreModuleBootstrap
import prd.minecraft.suit.database.DatabaseConfig
import prd.minecraft.suit.database.DatabaseHandle
import prd.minecraft.suit.social.GuildMemberSnapshot
import prd.minecraft.suit.social.PartyManager
import prd.minecraft.suit.social.SocialIffResolver
import prd.minecraft.suit.social.SocialSnapshot
import prd.minecraft.suit.social.SocialSnapshotCache
import prd.minecraft.suit.zone.FlagValue
import prd.minecraft.suit.zone.TrespassPolicy
import prd.minecraft.suit.zone.ZoneBounds
import prd.minecraft.suit.zone.ZoneFlag
import prd.minecraft.suit.zone.ZoneOperationalState
import prd.minecraft.suit.zone.ZonePolicyEvaluator
import prd.minecraft.suit.zone.ZoneRecord
import prd.minecraft.suit.zone.ZoneShieldCombatEngine
import prd.minecraft.suit.zone.ZoneShieldScheduleRecord
import prd.minecraft.suit.zone.ZoneSnapshot
import prd.minecraft.suit.zone.ZoneSnapshotCache
import prd.minecraft.suit.zone.ZoneType
import java.sql.DriverManager
import java.util.UUID

/**
 * End-to-end integration tests for [CombatResolutionPipeline] (`INV-CMB-001`, `INV-CMB-005`)
 * and PostgreSQL `combat V1` Flyway schema / [CombatDefinitionRegistry] preload.
 */
class CombatPipelineIntegrationTest {

    private val schemasToDrop = mutableListOf<String>()

    private fun testDbConfig(): DatabaseConfig? {
        val cfg = DatabaseConfig.fromTestEnv() ?: return null
        val schema = "suit_cmb_${UUID.randomUUID().toString().replace("-", "").take(12)}"
        schemasToDrop.add(schema)
        return cfg.copy(schema = schema, maxPoolSize = 8)
    }

    @AfterEach
    fun cleanupSchemas() {
        val base = DatabaseConfig.fromTestEnv() ?: return
        if (schemasToDrop.isEmpty()) return
        DriverManager.getConnection(base.jdbcUrl, base.username, base.password).use { conn ->
            conn.createStatement().use { stmt ->
                for (schema in schemasToDrop) {
                    stmt.execute("DROP SCHEMA IF EXISTS \"$schema\" CASCADE")
                }
            }
        }
        schemasToDrop.clear()
    }

    private fun makeZone(
        zoneId: UUID = UUID.randomUUID(),
        ownerGuildId: UUID? = null,
        state: ZoneOperationalState = ZoneOperationalState.SAFE_HARBOR,
        minX: Int = 0,
        maxX: Int = 20
    ): ZoneRecord = ZoneRecord(
        zoneId = zoneId,
        zoneKey = "z_${zoneId.toString().take(8)}",
        displayName = "Test Zone",
        zoneType = if (ownerGuildId != null) ZoneType.GUILD_OUTPOST else ZoneType.ADMIN_PUBLIC,
        subzoneRole = null,
        parentZoneId = null,
        ownerGuildId = ownerGuildId,
        ownerUserUuid = null,
        dimensionId = "minecraft:overworld",
        bounds = ZoneBounds.Aabb3D(minX, 0, -10, maxX, 20, 10),
        priority = 100,
        operationalState = state,
        stateReason = null,
        stateExpiresAt = null,
        trespassPolicy = TrespassPolicy.ALLOW_PASS,
        trespassGraceSeconds = 0,
        evictionPoint = null
    )

    @Test
    fun `INV-CMB-001 pipeline blocks IFF friendly fire and bidirectional SAFE_HARBOR shots`() {
        val guildId = UUID.randomUUID()
        val roleId = UUID.randomUUID()
        val shooter = UUID.randomUUID()
        val guildMate = UUID.randomUUID()
        val outsider = UUID.randomUUID()

        val partyManager = PartyManager()
        val socialCache = SocialSnapshotCache().apply {
            publish(
                SocialSnapshot(
                    guildMemberByUser = mapOf(
                        shooter to GuildMemberSnapshot(shooter, guildId, roleId, 0L, isLeader = false),
                        guildMate to GuildMemberSnapshot(guildMate, guildId, roleId, 0L, isLeader = false)
                    )
                )
            )
        }
        val iff = SocialIffResolver(partyManager, socialCache)

        val safeZone = makeZone(state = ZoneOperationalState.SAFE_HARBOR, minX = 10, maxX = 30)
        val zoneCache = ZoneSnapshotCache().apply {
            publish(
                ZoneSnapshot.buildFromRecords(
                    zones = listOf(safeZone),
                    flagsByZone = mapOf(safeZone.zoneId to mapOf(ZoneFlag.PVP_DAMAGE to FlagValue.DENY))
                )
            )
        }
        val zoneEval = ZonePolicyEvaluator(zoneCache, iff)
        val shieldEngine = ZoneShieldCombatEngine(zoneCache)
        val pipeline = CombatResolutionPipeline(iff, zoneCache, zoneEval, shieldEngine)
        val registry = CombatDefinitionRegistry()
        val ammo = registry.ammo("pulse_cell_std")!!
        val weapon = registry.weapon("pulse_carbine_mk1")!!

        // 1. Friendly fire in wilderness blocked by IFF
        val friendlyShot = VirtualProjectileEngine.VirtualProjectile(
            projectileId = UUID.randomUUID(),
            shooterUuid = shooter,
            dimensionId = "minecraft:overworld",
            weaponKey = weapon.weaponKey,
            ammo = ammo,
            falloff = weapon.falloff,
            origin = Vec3d(-10.0, 1.2, 0.0),
            position = Vec3d(-10.0, 1.2, 0.0),
            velocity = Vec3d(10.0, 0.0, 0.0)
        )
        val allyTarget = VirtualProjectileEngine.TargetEntity(guildMate, true, false, AabbBox(-5.0, 0.0, -0.4, -4.4, 1.8, 0.4))
        val iffRes = pipeline.resolveStep(friendlyShot, listOf(allyTarget), emptyList(), nowMs = 10_000L)
        assertTrue(iffRes.outcomes.single() is CombatResolutionPipeline.HitOutcome.BlockedByIff)

        // 2. Hostile shot from outside into SAFE_HARBOR blocked by Zone
        val intoSafe = friendlyShot.copy(
            origin = Vec3d(5.0, 1.2, 0.0),
            position = Vec3d(5.0, 1.2, 0.0),
            velocity = Vec3d(15.0, 0.0, 0.0)
        )
        val victimInSafe = VirtualProjectileEngine.TargetEntity(outsider, true, false, AabbBox(15.0, 0.0, -0.4, 15.6, 1.8, 0.4))
        val safeRes = pipeline.resolveStep(intoSafe, listOf(victimInSafe), emptyList(), nowMs = 10_000L)
        assertTrue(safeRes.outcomes.single() is CombatResolutionPipeline.HitOutcome.BlockedByZone)
    }

    @Test
    fun `INV-CMB-005 SHIELD_ENGAGED absorbs hostile shot once with SF multiplier, allows defender shot out and Lock-in CQB, and guards block pierce`() {
        val defenderGuild = UUID.randomUUID()
        val roleId = UUID.randomUUID()
        val defender = UUID.randomUUID()
        val raider = UUID.randomUUID()

        val partyManager = PartyManager()
        val socialCache = SocialSnapshotCache().apply {
            publish(
                SocialSnapshot(
                    guildMemberByUser = mapOf(
                        defender to GuildMemberSnapshot(defender, defenderGuild, roleId, 0L, isLeader = false)
                    )
                )
            )
        }
        val iff = SocialIffResolver(partyManager, socialCache)

        val shieldZone = makeZone(ownerGuildId = defenderGuild, state = ZoneOperationalState.SHIELD_ENGAGED, minX = 10, maxX = 30)
        val schedule = ZoneShieldScheduleRecord(
            zoneId = shieldZone.zoneId,
            activeDayMask = 0b1111111,
            activeStartMinuteUtc = 0,
            activeDurationMinutes = 60,
            pendingDayMask = null,
            pendingStartMinuteUtc = null,
            pendingDurationMinutes = null,
            pendingEffectiveAt = null,
            warGraceHours = 24,
            shieldMaxHp = 1_000L,
            shieldHp = 1_000L,
            shieldEpoch = 1L,
            shieldInvulnerable = false
        )
        val zoneCache = ZoneSnapshotCache().apply {
            publish(
                ZoneSnapshot.buildFromRecords(
                    zones = listOf(shieldZone),
                    flagsByZone = mapOf(
                        shieldZone.zoneId to mapOf(
                            ZoneFlag.BLOCK_BREAK to FlagValue.DENY,
                            ZoneFlag.PROJECTILE_ENTRY to FlagValue.DENY
                        )
                    ),
                    shieldSchedules = mapOf(shieldZone.zoneId to schedule)
                )
            )
        }
        val zoneEval = ZonePolicyEvaluator(zoneCache, iff)
        val shieldEngine = ZoneShieldCombatEngine(zoneCache).apply { syncFromSnapshot(zoneCache.snapshot()) }
        val pipeline = CombatResolutionPipeline(iff, zoneCache, zoneEval, shieldEngine)
        val registry = CombatDefinitionRegistry()
        val heavyRail = registry.ammo("rail_slug_piercing")!! // baseDamage=16.0, BALLISTIC_HEAVY (2.0x -> 32 shield dmg)
        val weapon = registry.weapon("rail_lance_mk1")!!

        // 1. Outside raider fires into SHIELD_ENGAGED dome -> absorbed ONCE by shield (32 HP deducted), 0 player damage
        val hostileIn = VirtualProjectileEngine.VirtualProjectile(
            projectileId = UUID.randomUUID(),
            shooterUuid = raider,
            dimensionId = "minecraft:overworld",
            weaponKey = weapon.weaponKey,
            ammo = heavyRail,
            falloff = weapon.falloff,
            origin = Vec3d(2.0, 1.2, 0.0),
            position = Vec3d(2.0, 1.2, 0.0),
            velocity = Vec3d(20.0, 0.0, 0.0)
        )
        val defenderTarget = VirtualProjectileEngine.TargetEntity(defender, true, false, AabbBox(15.0, 0.0, -0.4, 15.6, 1.8, 0.4))
        val glassInsideZone = VirtualProjectileEngine.BlockObstacle(12, 1, 0, MaterialClass.GLASS_OR_FOLIAGE, mutableOnPierce = true)
        val resIn = pipeline.resolveStep(hostileIn, listOf(defenderTarget), listOf(glassInsideZone), nowMs = 20_000L)
        val shieldOut = resIn.outcomes.single() as CombatResolutionPipeline.HitOutcome.AbsorbedByShield
        assertEquals(32L, shieldOut.impact.damageDealt)
        assertEquals(968L, shieldEngine.currentHp(shieldZone.zoneId))
        assertFalse(resIn.trace.nextProjectile.active)
        assertTrue(resIn.brokenBlocks.isEmpty(), "Block-mutating pierce must not bypass ZonePolicyEvaluator.evaluateBlockBreak")

        // 2. Asymmetric bunker defense: authorized defender inside shoots OUTWARD at raider -> DamageApplied!
        val defenderOut = hostileIn.copy(
            projectileId = UUID.randomUUID(),
            shooterUuid = defender,
            origin = Vec3d(15.0, 1.2, 0.0),
            position = Vec3d(15.0, 1.2, 0.0),
            velocity = Vec3d(-20.0, 0.0, 0.0)
        )
        val raiderOutside = VirtualProjectileEngine.TargetEntity(raider, true, false, AabbBox(2.0, 0.0, -0.4, 2.6, 1.8, 0.4))
        val resOut = pipeline.resolveStep(defenderOut, listOf(raiderOutside), emptyList(), nowMs = 20_000L)
        assertTrue(resOut.outcomes.single() is CombatResolutionPipeline.HitOutcome.DamageApplied)

        // 3. Lock-in CQB: raider trapped inside dome vs defender inside same dome -> DamageApplied!
        val cqbShot = hostileIn.copy(
            projectileId = UUID.randomUUID(),
            shooterUuid = raider,
            origin = Vec3d(12.0, 1.2, 0.0),
            position = Vec3d(12.0, 1.2, 0.0),
            velocity = Vec3d(10.0, 0.0, 0.0)
        )
        val resCqb = pipeline.resolveStep(cqbShot, listOf(defenderTarget), emptyList(), nowMs = 20_000L)
        assertTrue(resCqb.outcomes.single() is CombatResolutionPipeline.HitOutcome.DamageApplied)

        // 4. AUD-28: High-speed projectile tunneling completely THROUGH the dome [10..30] (from x=2 to x=52 in 1 tick)
        // must still be absorbed by the dome, hit a pre-shield enemy at x=5, and NOT hit a post-shield enemy at x=40 or break post-shield glass.
        val hpBeforeTunnel = shieldEngine.currentHp(shieldZone.zoneId)
        val tunnelShot = hostileIn.copy(
            projectileId = UUID.randomUUID(),
            shooterUuid = raider,
            origin = Vec3d(2.0, 1.2, 0.0),
            position = Vec3d(2.0, 1.2, 0.0),
            velocity = Vec3d(50.0, 0.0, 0.0)
        )
        val preShieldTarget = VirtualProjectileEngine.TargetEntity(UUID.randomUUID(), true, false, AabbBox(5.0, 0.0, -0.4, 5.6, 1.8, 0.4))
        val postShieldTarget = VirtualProjectileEngine.TargetEntity(UUID.randomUUID(), true, false, AabbBox(40.0, 0.0, -0.4, 40.6, 1.8, 0.4))
        val postShieldGlass = VirtualProjectileEngine.BlockObstacle(35, 1, 0, MaterialClass.GLASS_OR_FOLIAGE, mutableOnPierce = true)

        val tunnelRes = pipeline.resolveStep(
            tunnelShot,
            listOf(preShieldTarget, postShieldTarget),
            listOf(postShieldGlass),
            nowMs = 20_000L
        )
        assertEquals(2, tunnelRes.outcomes.size, "Expected pre-shield DamageApplied + dome AbsorbedByShield")
        val preHit = tunnelRes.outcomes[0] as CombatResolutionPipeline.HitOutcome.DamageApplied
        assertEquals(preShieldTarget.entityId, preHit.targetId)
        val domeAbsorb = tunnelRes.outcomes[1] as CombatResolutionPipeline.HitOutcome.AbsorbedByShield
        assertEquals(shieldZone.zoneId, domeAbsorb.zone.zoneId)
        assertTrue(shieldEngine.currentHp(shieldZone.zoneId) < hpBeforeTunnel, "Shield must absorb tunneling projectile")
        assertFalse(tunnelRes.trace.nextProjectile.active, "Tunneling projectile must stop at shield surface")
        assertTrue(tunnelRes.brokenBlocks.isEmpty(), "Post-shield glass must not break after dome absorption")
    }

    @Test
    fun `INV-CMB-005 early-stopped hitscan and ballistic shots rescale shield cutoff to full segment and never bypass dome`() {
        val defenderGuild = UUID.randomUUID()
        val raider = UUID.randomUUID()

        val partyManager = PartyManager()
        val socialCache = SocialSnapshotCache()
        val iff = SocialIffResolver(partyManager, socialCache)

        val shieldZone = makeZone(ownerGuildId = defenderGuild, state = ZoneOperationalState.SHIELD_ENGAGED, minX = 10, maxX = 30)
        val thinShieldZone = makeZone(ownerGuildId = defenderGuild, state = ZoneOperationalState.SHIELD_ENGAGED, minX = 5, maxX = 5)
        fun makeSchedule(zoneId: UUID) = ZoneShieldScheduleRecord(
            zoneId = zoneId,
            activeDayMask = 0b1111111,
            activeStartMinuteUtc = 0,
            activeDurationMinutes = 60,
            pendingDayMask = null,
            pendingStartMinuteUtc = null,
            pendingDurationMinutes = null,
            pendingEffectiveAt = null,
            warGraceHours = 24,
            shieldMaxHp = 1_000L,
            shieldHp = 1_000L,
            shieldEpoch = 1L,
            shieldInvulnerable = false
        )
        val zoneCache = ZoneSnapshotCache().apply {
            publish(
                ZoneSnapshot.buildFromRecords(
                    zones = listOf(shieldZone),
                    flagsByZone = mapOf(
                        shieldZone.zoneId to mapOf(
                            ZoneFlag.BLOCK_BREAK to FlagValue.DENY,
                            ZoneFlag.PROJECTILE_ENTRY to FlagValue.DENY
                        )
                    ),
                    shieldSchedules = mapOf(shieldZone.zoneId to makeSchedule(shieldZone.zoneId))
                )
            )
        }
        val zoneEval = ZonePolicyEvaluator(zoneCache, iff)
        val shieldEngine = ZoneShieldCombatEngine(zoneCache).apply { syncFromSnapshot(zoneCache.snapshot()) }
        val pipeline = CombatResolutionPipeline(iff, zoneCache, zoneEval, shieldEngine)
        val registry = CombatDefinitionRegistry()

        // 1. 160m hitscan (`sonic_resonator`, maxEntityPierce=1) from x=0 through shield [10..30]
        //    with wilderness glass at x=34, target at x=35, and solid wall stopping at x=40.
        //    Without fullSegmentLength rescaling, glass.t=34/160 and target.t=35/160 were < tShield=10/40!
        val sonicAmmo = registry.ammo("sonic_resonator")!! // baseDamage=7.5, BALLISTIC_LIGHT (1.0x), hitscan=true
        val sonicWeapon = registry.weapon("sonic_projector_mk1")!! // falloff(15.0, 40.0, 0.45)
        val hitscanShot = VirtualProjectileEngine.VirtualProjectile(
            projectileId = UUID.randomUUID(),
            shooterUuid = raider,
            dimensionId = "minecraft:overworld",
            weaponKey = sonicWeapon.weaponKey,
            ammo = sonicAmmo,
            falloff = sonicWeapon.falloff,
            origin = Vec3d(0.0, 1.2, 0.0),
            position = Vec3d(0.0, 1.2, 0.0),
            velocity = Vec3d(1.0, 0.0, 0.0)
        )
        val postShieldGlass = VirtualProjectileEngine.BlockObstacle(34, 1, 0, MaterialClass.GLASS_OR_FOLIAGE, mutableOnPierce = true)
        val postShieldWall = VirtualProjectileEngine.BlockObstacle(40, 1, 0, MaterialClass.ARMORED_SOLID)
        val postShieldTarget = VirtualProjectileEngine.TargetEntity(UUID.randomUUID(), true, false, AabbBox(35.0, 0.0, -0.4, 35.6, 1.8, 0.4))

        val res1 = pipeline.resolveStep(
            projectile = hitscanShot,
            targets = listOf(postShieldTarget),
            blocks = listOf(postShieldGlass, postShieldWall),
            nowMs = 30_000L
        )
        assertEquals(160.0, res1.trace.fullSegmentLength, 1e-6)
        assertTrue(res1.brokenBlocks.isEmpty(), "Post-shield wilderness glass must not break when stopped by dome")
        val shieldHit1 = res1.outcomes.single() as CombatResolutionPipeline.HitOutcome.AbsorbedByShield
        assertEquals(shieldZone.zoneId, shieldHit1.zone.zoneId)
        assertEquals(8L, shieldHit1.impact.damageDealt, "Expected ceil(7.5 * 1.0 * 1.0) = 8 shield dmg at 10m dome entry")
        assertEquals(992L, shieldEngine.currentHp(shieldZone.zoneId))
        assertEquals(10.0, res1.trace.nextProjectile.distanceTraveled, 1e-6)
        assertFalse(res1.trace.nextProjectile.active)

        // 2. Hitscan from x=-15 (25m to dome -> falloff=0.78) piercing pre-shield glass (0.90) + pre-shield enemy (0.80)
        //    before dome [10..30], with post-shield glass (x=34) + post-shield enemy (x=35) stopping ray at x=35.
        val preShieldGlass = VirtualProjectileEngine.BlockObstacle(5, 1, 0, MaterialClass.GLASS_OR_FOLIAGE, mutableOnPierce = true)
        val preShieldTarget = VirtualProjectileEngine.TargetEntity(UUID.randomUUID(), true, false, AabbBox(7.0, 0.0, -0.4, 7.6, 1.8, 0.4))
        val falloffShot = hitscanShot.copy(
            projectileId = UUID.randomUUID(),
            origin = Vec3d(-15.0, 1.2, 0.0),
            position = Vec3d(-15.0, 1.2, 0.0)
        )
        val res2 = pipeline.resolveStep(
            projectile = falloffShot,
            targets = listOf(preShieldTarget, postShieldTarget),
            blocks = listOf(preShieldGlass, postShieldGlass, postShieldWall),
            nowMs = 31_000L
        )
        assertEquals(listOf(preShieldGlass), res2.brokenBlocks, "Only pre-shield glass may break")
        assertEquals(2, res2.outcomes.size, "Expected pre-shield DamageApplied + single AbsorbedByShield")
        val preDamage = res2.outcomes[0] as CombatResolutionPipeline.HitOutcome.DamageApplied
        assertEquals(preShieldTarget.entityId, preDamage.targetId)
        val shieldHit2 = res2.outcomes[1] as CombatResolutionPipeline.HitOutcome.AbsorbedByShield
        // falloff(25m)=0.78, scaleAtShield=0.90*0.80=0.72 -> 7.5*0.78*0.72=4.212 -> ceil=5L
        assertEquals(5L, shieldHit2.impact.damageDealt, "scaleAtShield must exclude post-shield impacts and apply 25m falloff")
        assertEquals(987L, shieldEngine.currentHp(shieldZone.zoneId))

        // 3. Non-hitscan ballistic (`rail_slug_piercing`, 9.5 bpt) stopped early by wall at x=7 behind thin dome [5..6]
        val thinCache = ZoneSnapshotCache().apply {
            publish(
                ZoneSnapshot.buildFromRecords(
                    zones = listOf(thinShieldZone),
                    flagsByZone = mapOf(
                        thinShieldZone.zoneId to mapOf(
                            ZoneFlag.BLOCK_BREAK to FlagValue.DENY,
                            ZoneFlag.PROJECTILE_ENTRY to FlagValue.DENY
                        )
                    ),
                    shieldSchedules = mapOf(thinShieldZone.zoneId to makeSchedule(thinShieldZone.zoneId))
                )
            )
        }
        val thinEval = ZonePolicyEvaluator(thinCache, iff)
        val thinShieldEngine = ZoneShieldCombatEngine(thinCache).apply { syncFromSnapshot(thinCache.snapshot()) }
        val thinPipeline = CombatResolutionPipeline(iff, thinCache, thinEval, thinShieldEngine)
        val railAmmo = registry.ammo("rail_slug_piercing")!! // baseDamage=16.0, BALLISTIC_HEAVY (2.0x)
        val railWeapon = registry.weapon("rail_lance_mk1")!!
        val railShot = VirtualProjectileEngine.VirtualProjectile(
            projectileId = UUID.randomUUID(),
            shooterUuid = raider,
            dimensionId = "minecraft:overworld",
            weaponKey = railWeapon.weaponKey,
            ammo = railAmmo,
            falloff = railWeapon.falloff,
            origin = Vec3d(0.0, 1.2, 0.0),
            position = Vec3d(0.0, 1.2, 0.0),
            velocity = Vec3d(9.5, 0.0, 0.0)
        )
        val behindThinTarget = VirtualProjectileEngine.TargetEntity(UUID.randomUUID(), true, false, AabbBox(6.2, 0.0, -0.4, 6.8, 1.8, 0.4))
        val wallAt7 = VirtualProjectileEngine.BlockObstacle(7, 1, 0, MaterialClass.ARMORED_SOLID)
        val res3 = thinPipeline.resolveStep(railShot, listOf(behindThinTarget), listOf(wallAt7), nowMs = 32_000L)
        val shieldHit3 = res3.outcomes.single() as CombatResolutionPipeline.HitOutcome.AbsorbedByShield
        assertEquals(thinShieldZone.zoneId, shieldHit3.zone.zoneId)
        assertEquals(32L, shieldHit3.impact.damageDealt)
        assertEquals(968L, thinShieldEngine.currentHp(thinShieldZone.zoneId))
    }

    @Test
    fun `combat V1 Flyway migration and CombatDefinitionRegistry preload EULA SF definitions from PostgreSQL`() = runBlocking {
        val cfg = testDbConfig()
        assumeTrue(cfg != null, "SUIT_TEST_DB_* must be set for PostgreSQL verification")

        DatabaseHandle.connect(
            config = cfg!!,
            runMigrations = true,
            migrationSpecs = listOf(CoreModuleBootstrap.MIGRATION_SPEC, CombatBallisticsModule.MIGRATION_SPEC)
        ).use { handle ->
            val registry = CombatDefinitionRegistry()
            val snap = registry.refresh(handle)
            assertTrue(snap.ammoByKey.size >= 7)
            assertTrue(snap.weaponsByKey.size >= 6)
            assertTrue(snap.attachmentsByKey.size >= 5)
            assertEquals("Pulse Carbine Mk.I", snap.weaponsByKey["pulse_carbine_mk1"]?.displayName)
            assertTrue(snap.ammoByKey["sonic_resonator"]!!.hitscan)
        }
    }

    @Test
    fun `AUD-11 and AUD-17 unscheduled SHIELD_ENGAGED cylinder root is indexed and bisected and non-shield boundary blocks do not drain shield`() {
        val iff = SocialIffResolver(PartyManager(), SocialSnapshotCache())
        val guildId = UUID.randomUUID()
        val raider = UUID.randomUUID()
        val registry = CombatDefinitionRegistry()
        // Cylinder SHIELD_ENGAGED root (tests CylinderY [tMin, tAabbMax] bisection + non-shield_absorbed check)
        val cylShieldZone = makeZone(
            ownerGuildId = guildId,
            state = ZoneOperationalState.SHIELD_ENGAGED
        ).copy(
            zoneKey = "cyl-shield",
            bounds = ZoneBounds.CylinderY(centerX = 20.0, centerZ = 0.0, radius = 6.0, minY = 0, maxY = 10),
            stateReason = prd.minecraft.suit.zone.ZoneStateReason.WAR_SHIELD_TIMER,
            stateExpiresAt = java.time.Instant.parse("2099-01-01T00:00:00Z")
        )
        val cylSchedule = ZoneShieldScheduleRecord(
            zoneId = cylShieldZone.zoneId,
            activeDayMask = 0b1111111,
            activeStartMinuteUtc = 0,
            activeDurationMinutes = 60,
            pendingDayMask = null,
            pendingStartMinuteUtc = null,
            pendingDurationMinutes = null,
            pendingEffectiveAt = null,
            warGraceHours = 24,
            shieldMaxHp = 500L,
            shieldHp = 500L,
            shieldEpoch = 1L,
            shieldInvulnerable = false
        )
        // Shooter stands inside SAFE_HARBOR -> boundaryDecision is blocked by SAFE_HARBOR, NOT "shield_absorbed"
        val safeHarborZone = makeZone(
            state = ZoneOperationalState.SAFE_HARBOR,
            minX = -5,
            maxX = 5
        ).copy(zoneKey = "shooter-safe-harbor")

        val cache = ZoneSnapshotCache().apply {
            publish(
                ZoneSnapshot.buildFromRecords(
                    zones = listOf(cylShieldZone, safeHarborZone),
                    flagsByZone = mapOf(
                        cylShieldZone.zoneId to mapOf(ZoneFlag.PROJECTILE_ENTRY to FlagValue.DENY),
                        safeHarborZone.zoneId to mapOf(ZoneFlag.PROJECTILE_ENTRY to FlagValue.DENY)
                    ),
                    shieldSchedules = mapOf(cylShieldZone.zoneId to cylSchedule)
                )
            )
        }
        val eval = ZonePolicyEvaluator(cache, iff)
        val shieldEngine = ZoneShieldCombatEngine(cache).apply { syncFromSnapshot(cache.snapshot()) }
        val pipeline = CombatResolutionPipeline(iff, cache, eval, shieldEngine)
        val ammo = registry.ammo("rail_slug_piercing")!!
        val weapon = registry.weapon("rail_lance_mk1")!!

        // 1. Shot from wilderness (x=8) into unscheduled cylinder shield (center x=20, r=6 -> entry near x=14)
        val wildShot = VirtualProjectileEngine.VirtualProjectile(
            projectileId = UUID.randomUUID(),
            shooterUuid = raider,
            dimensionId = "minecraft:overworld",
            weaponKey = weapon.weaponKey,
            ammo = ammo,
            falloff = weapon.falloff,
            origin = Vec3d(8.0, 2.0, 0.0),
            position = Vec3d(8.0, 2.0, 0.0),
            velocity = Vec3d(20.0, 0.0, 0.0)
        )
        val res1 = pipeline.resolveStep(wildShot, emptyList(), emptyList(), nowMs = 32_000L)
        val shieldHit = res1.outcomes.single() as CombatResolutionPipeline.HitOutcome.AbsorbedByShield
        assertEquals(cylShieldZone.zoneId, shieldHit.zone.zoneId)
        assertTrue(res1.trace.nextProjectile.position.x in 13.9..14.2, "Bisection must stop near cylinder entry x=14, got ${res1.trace.nextProjectile.position.x}")
        val hpAfterWildShot = shieldEngine.currentHp(cylShieldZone.zoneId)
        assertTrue(hpAfterWildShot < 500L)

        // 2. Non-shield_absorbed boundary block must NOT drain shield HP (#11):
        //    When fromPrimary (SAFE_HARBOR, PROJECTILE_ENTRY=DENY) blocks projectile exit and toPrimary has PROJECTILE_ENTRY=ALLOW,
        //    evaluateBoundaryCross returns !allowed with reason != "shield_absorbed" -> shield HP must remain untouched.
        val allowEntryShieldZone = cylShieldZone.copy(
            zoneId = UUID.randomUUID(),
            zoneKey = "allow-entry-shield"
        )
        val allowEntrySchedule = cylSchedule.copy(zoneId = allowEntryShieldZone.zoneId, shieldHp = 500L)
        val cache2 = ZoneSnapshotCache().apply {
            publish(
                ZoneSnapshot.buildFromRecords(
                    zones = listOf(allowEntryShieldZone, safeHarborZone),
                    flagsByZone = mapOf(
                        allowEntryShieldZone.zoneId to mapOf(ZoneFlag.PROJECTILE_ENTRY to FlagValue.ALLOW),
                        safeHarborZone.zoneId to mapOf(ZoneFlag.PROJECTILE_ENTRY to FlagValue.DENY)
                    ),
                    shieldSchedules = mapOf(allowEntryShieldZone.zoneId to allowEntrySchedule)
                )
            )
        }
        val eval2 = ZonePolicyEvaluator(cache2, iff)
        val shieldEngine2 = ZoneShieldCombatEngine(cache2).apply { syncFromSnapshot(cache2.snapshot()) }
        val pipeline2 = CombatResolutionPipeline(iff, cache2, eval2, shieldEngine2)
        val harborShot = wildShot.copy(
            projectileId = UUID.randomUUID(),
            origin = Vec3d(0.0, 2.0, 0.0),
            position = Vec3d(0.0, 2.0, 0.0),
            velocity = Vec3d(25.0, 0.0, 0.0)
        )
        pipeline2.resolveStep(harborShot, emptyList(), emptyList(), nowMs = 32_000L)
        assertEquals(500L, shieldEngine2.currentHp(allowEntryShieldZone.zoneId))
    }

    @Test
    fun `friendly and SAFE_HARBOR origin shots cannot drain SHIELD_ENGAGED HP and DoT queue is capped and deduplicated`() {
        val guildId = UUID.randomUUID()
        val roleId = UUID.randomUUID()
        val defender = UUID.randomUUID()
        val harborShooter = UUID.randomUUID()

        val socialCache = SocialSnapshotCache().apply {
            publish(
                SocialSnapshot(
                    guildMemberByUser = mapOf(
                        defender to GuildMemberSnapshot(defender, guildId, roleId, 0L, isLeader = false)
                    )
                )
            )
        }
        val iff = SocialIffResolver(PartyManager(), socialCache)
        val registry = CombatDefinitionRegistry()
        val shieldZone = makeZone(
            ownerGuildId = guildId,
            state = ZoneOperationalState.SHIELD_ENGAGED,
            minX = 20,
            maxX = 35
        ).copy(
            zoneKey = "friendly-immunity-shield",
            stateReason = prd.minecraft.suit.zone.ZoneStateReason.WAR_SHIELD_TIMER,
            stateExpiresAt = java.time.Instant.parse("2099-01-01T00:00:00Z")
        )
        val safeOriginZone = makeZone(
            state = ZoneOperationalState.SAFE_HARBOR,
            minX = -5,
            maxX = 5
        ).copy(zoneKey = "permissive-proj-safe-harbor")
        val schedule = ZoneShieldScheduleRecord(
            zoneId = shieldZone.zoneId,
            activeDayMask = 0b1111111,
            activeStartMinuteUtc = 0,
            activeDurationMinutes = 60,
            pendingDayMask = null,
            pendingStartMinuteUtc = null,
            pendingDurationMinutes = null,
            pendingEffectiveAt = null,
            warGraceHours = 24,
            shieldMaxHp = 500L,
            shieldHp = 500L,
            shieldEpoch = 1L,
            shieldInvulnerable = false
        )
        val cache = ZoneSnapshotCache().apply {
            publish(
                ZoneSnapshot.buildFromRecords(
                    zones = listOf(shieldZone, safeOriginZone),
                    flagsByZone = mapOf(
                        shieldZone.zoneId to mapOf(ZoneFlag.PROJECTILE_ENTRY to FlagValue.DENY),
                        safeOriginZone.zoneId to mapOf(ZoneFlag.PROJECTILE_ENTRY to FlagValue.ALLOW)
                    ),
                    shieldSchedules = mapOf(shieldZone.zoneId to schedule)
                )
            )
        }
        val eval = ZonePolicyEvaluator(cache, iff)
        val shieldEngine = ZoneShieldCombatEngine(cache).apply { syncFromSnapshot(cache.snapshot()) }
        val pipeline = CombatResolutionPipeline(iff, cache, eval, shieldEngine)
        val ammo = registry.ammo("rail_slug_piercing")!!
        val weapon = registry.weapon("rail_lance_mk1")!!

        // 1. Friendly guild member outside own SHIELD_ENGAGED shooting into own shield does not drain shield HP
        val friendlyShot = VirtualProjectileEngine.VirtualProjectile(
            projectileId = UUID.randomUUID(),
            shooterUuid = defender,
            dimensionId = "minecraft:overworld",
            weaponKey = weapon.weaponKey,
            ammo = ammo,
            falloff = weapon.falloff,
            origin = Vec3d(10.0, 2.0, 0.0),
            position = Vec3d(10.0, 2.0, 0.0),
            velocity = Vec3d(20.0, 0.0, 0.0)
        )
        val friendlyRes = pipeline.resolveStep(friendlyShot, emptyList(), emptyList(), nowMs = 32_000L)
        assertFalse(friendlyRes.trace.nextProjectile.active)
        assertEquals(500L, shieldEngine.currentHp(shieldZone.zoneId))

        // 2. Hostile shooter firing from SAFE_HARBOR (even when exit PROJECTILE_ENTRY=ALLOW) does not drain shield HP
        val harborShot = friendlyShot.copy(
            projectileId = UUID.randomUUID(),
            shooterUuid = harborShooter,
            origin = Vec3d(0.0, 2.0, 0.0),
            position = Vec3d(0.0, 2.0, 0.0),
            velocity = Vec3d(30.0, 0.0, 0.0)
        )
        val harborRes = pipeline.resolveStep(harborShot, emptyList(), emptyList(), nowMs = 32_000L)
        assertFalse(harborRes.trace.nextProjectile.active)
        assertEquals(500L, shieldEngine.currentHp(shieldZone.zoneId))

        // 3. Corrosive DoT queue deduplicates same (shooter, target) and enforces MAX_ACTIVE_DOTS cap
        CombatWorldRuntime.clearAll()
        try {
            val s1 = UUID.randomUUID()
            val t1 = UUID.randomUUID()
            assertTrue(
                CombatWorldRuntime.enqueueOrRefreshCorrosiveDot(
                    s1, t1, "minecraft:overworld", "minecraft:overworld", 0.0, 0.0, 0.0,
                    damagePerTick = 0.5, remainingTicks = 20
                )
            )
            assertTrue(
                CombatWorldRuntime.enqueueOrRefreshCorrosiveDot(
                    s1, t1, "minecraft:overworld", "minecraft:overworld", 1.0, 0.0, 0.0,
                    damagePerTick = 0.8, remainingTicks = 10
                )
            )
            assertEquals(1, CombatWorldRuntime.activeDotCount())
            assertEquals(0.8 to 20, CombatWorldRuntime.activeDotStats(s1, t1))

            for (i in 0 until CombatWorldRuntime.MAX_ACTIVE_DOTS + 25) {
                CombatWorldRuntime.enqueueOrRefreshCorrosiveDot(
                    UUID.randomUUID(), UUID.randomUUID(), "minecraft:overworld", "minecraft:overworld",
                    0.0, 0.0, 0.0, damagePerTick = 0.2, remainingTicks = 15 + i
                )
            }
            assertEquals(CombatWorldRuntime.MAX_ACTIVE_DOTS, CombatWorldRuntime.activeDotCount())
        } finally {
            CombatWorldRuntime.clearAll()
        }
    }
}
