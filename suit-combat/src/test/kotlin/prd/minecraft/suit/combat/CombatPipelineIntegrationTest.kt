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
}
