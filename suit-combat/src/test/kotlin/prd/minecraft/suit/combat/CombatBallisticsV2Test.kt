package prd.minecraft.suit.combat

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import prd.minecraft.suit.config.AtmosphereProfile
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
import prd.minecraft.suit.zone.ZonePermission
import prd.minecraft.suit.zone.ZonePolicyEvaluator
import prd.minecraft.suit.zone.ZoneRecord
import prd.minecraft.suit.zone.ZoneShieldCombatEngine
import prd.minecraft.suit.zone.ZoneShieldScheduleRecord
import prd.minecraft.suit.zone.ZoneSnapshot
import prd.minecraft.suit.zone.ZoneSnapshotCache
import prd.minecraft.suit.zone.ZoneType
import java.time.Instant
import java.util.UUID
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random

/**
 * Deterministic verification suite for `:suit-combat` V2 (`ADR-023`, `INV-CMB-001 ~ 007`).
 */
class CombatBallisticsV2Test {
    private val registry = CombatDefinitionRegistry()

    private fun evalHit(
        ammo: SfAmmoDefinition,
        remainingPenetration: Double,
        currentSpeedBpt: Double,
        referenceSpeedBpt: Double,
        incomingDir: Vec3d,
        hitFaceCode: Int,
        targetYawDeg: Double,
        armor: SuitArmorProfile,
        ricochetsUsed: Int = 0
    ): VirtualProjectileEngine.ArmorEvaluation {
        val (normal, eraDir) = VirtualProjectileEngine.resolveSurfaceNormalAndEra(
            hitFaceCode = hitFaceCode,
            incomingDir = incomingDir,
            targetYawDeg = targetYawDeg,
            normalMode = armor.normalMode
        )
        val effPen = VirtualProjectileEngine.computeEffectivePenetration(
            remainingPenetration = remainingPenetration,
            currentSpeedBpt = currentSpeedBpt,
            referenceSpeedBpt = referenceSpeedBpt,
            hitscan = ammo.hitscan
        )
        return VirtualProjectileEngine.evaluateArmorImpact(
            ammo = ammo,
            incomingDir = incomingDir,
            surfaceNormal = normal,
            eraDirection = eraDir,
            armor = armor,
            effectivePenetration = effPen,
            ricochetsUsed = ricochetsUsed
        )
    }

    @Test
    fun `INV-CMB-006 3-state angular armor penetration, overmatch, cosTheta floor, and 4-dir ERA`() {
        val snap = registry.snapshot()
        val stdAmmo = snap.ammoByKey["pulse_cell_std"]!!
        val heavyPlate = SuitArmorProfile(
            baseThickness = 0.80,
            ricochetAngleDeg = 65.0,
            overmatchRatio = 2.5,
            normalMode = NormalMode.AABB_FACE,
            isExosuitOrArmored = true
        )
        // Shallow grazing shot (~78 deg incidence from face normal (-1,0,0)) -> RICOCHET
        val grazingRad = Math.toRadians(78.0)
        val grazingDir = Vec3d(cos(grazingRad), 0.0, sin(grazingRad)).normalized()
        val ricEval = evalHit(
            ammo = stdAmmo,
            remainingPenetration = 0.5,
            currentSpeedBpt = stdAmmo.muzzleVelocityBlocksPerTick,
            referenceSpeedBpt = stdAmmo.muzzleVelocityBlocksPerTick,
            incomingDir = grazingDir,
            hitFaceCode = AabbBox.FACE_NEG_X,
            targetYawDeg = 0.0,
            armor = heavyPlate,
            ricochetsUsed = 0
        )
        assertEquals(PenetrationOutcome.RICOCHET, ricEval.outcome)

        // Same shallow angle when penetration >= overmatchRatio * baseThickness (2.5 * 0.8 = 2.0) -> ignores ricochet!
        val overmatchEval = evalHit(
            ammo = stdAmmo,
            remainingPenetration = 2.2,
            currentSpeedBpt = stdAmmo.muzzleVelocityBlocksPerTick,
            referenceSpeedBpt = stdAmmo.muzzleVelocityBlocksPerTick,
            incomingDir = grazingDir,
            hitFaceCode = AabbBox.FACE_NEG_X,
            targetYawDeg = 0.0,
            armor = heavyPlate,
            ricochetsUsed = 0
        )
        assertTrue(overmatchEval.outcome != PenetrationOutcome.RICOCHET, "Overmatch must bypass ricochet check")

        // Verify cosTheta floor (0.25 -> effectiveThickness <= baseThickness / 0.25 = 3.2)
        val extremeAngleDir = Vec3d(0.01, 0.0, 0.9999).normalized()
        val floorEval = evalHit(
            ammo = stdAmmo,
            remainingPenetration = 0.5,
            currentSpeedBpt = stdAmmo.muzzleVelocityBlocksPerTick,
            referenceSpeedBpt = stdAmmo.muzzleVelocityBlocksPerTick,
            incomingDir = extremeAngleDir,
            hitFaceCode = AabbBox.FACE_NEG_X,
            targetYawDeg = 0.0,
            armor = heavyPlate.copy(ricochetAngleDeg = 90.0),
            ricochetsUsed = 0
        )
        assertEquals(PenetrationOutcome.BLUNT, floorEval.outcome)
        assertEquals(0.80 / SuitArmorProfile.MIN_COS_THETA, floorEval.effectiveThickness, 1e-6)

        // Direct perpendicular shot with high penetration -> PENETRATE
        val penEval = evalHit(
            ammo = stdAmmo,
            remainingPenetration = 1.2,
            currentSpeedBpt = stdAmmo.muzzleVelocityBlocksPerTick,
            referenceSpeedBpt = stdAmmo.muzzleVelocityBlocksPerTick,
            incomingDir = Vec3d(1.0, 0.0, 0.0),
            hitFaceCode = AabbBox.FACE_NEG_X,
            targetYawDeg = 0.0,
            armor = heavyPlate,
            ricochetsUsed = 0
        )
        assertEquals(PenetrationOutcome.PENETRATE, penEval.outcome)

        // Velocity-scaled penetration: slowed projectile drops from PENETRATE to BLUNT
        val slowEval = evalHit(
            ammo = stdAmmo,
            remainingPenetration = 1.0,
            currentSpeedBpt = stdAmmo.muzzleVelocityBlocksPerTick * 0.4,
            referenceSpeedBpt = stdAmmo.muzzleVelocityBlocksPerTick,
            incomingDir = Vec3d(1.0, 0.0, 0.0),
            hitFaceCode = AabbBox.FACE_NEG_X,
            targetYawDeg = 0.0,
            armor = heavyPlate,
            ricochetsUsed = 0
        )
        assertEquals(PenetrationOutcome.BLUNT, slowEval.outcome)

        // 4-directional ERA cassette detection using MC yaw convention (yaw=0 -> faces +Z South)
        val eraArmor = heavyPlate.copy(
            normalMode = NormalMode.YAW_4_FACE,
            eraCassettesMask = EraDirection.FRONT.bit
        )
        // Incoming moving toward -Z strikes player's FRONT (+Z face)
        val frontHit = evalHit(
            ammo = stdAmmo,
            remainingPenetration = 1.2,
            currentSpeedBpt = stdAmmo.muzzleVelocityBlocksPerTick,
            referenceSpeedBpt = stdAmmo.muzzleVelocityBlocksPerTick,
            incomingDir = Vec3d(0.0, 0.0, -1.0),
            hitFaceCode = AabbBox.FACE_POS_Z,
            targetYawDeg = 0.0,
            armor = eraArmor,
            ricochetsUsed = 0
        )
        assertEquals(PenetrationOutcome.ERA_INTERCEPTED, frontHit.outcome)
        assertEquals(EraDirection.FRONT, frontHit.eraDirection)

        // Incoming moving toward +Z strikes player's BACK (-Z face, no cassette) -> PENETRATE
        val backHit = evalHit(
            ammo = stdAmmo,
            remainingPenetration = 1.2,
            currentSpeedBpt = stdAmmo.muzzleVelocityBlocksPerTick,
            referenceSpeedBpt = stdAmmo.muzzleVelocityBlocksPerTick,
            incomingDir = Vec3d(0.0, 0.0, 1.0),
            hitFaceCode = AabbBox.FACE_NEG_Z,
            targetYawDeg = 0.0,
            armor = eraArmor,
            ricochetsUsed = 0
        )
        assertEquals(PenetrationOutcome.PENETRATE, backHit.outcome)
        assertEquals(EraDirection.BACK, backHit.eraDirection)
    }

    @Test
    fun `INV-CMB-006 HE detonateOnBlunt vs APHE detonateOnBlunt=false and explosion shield absorption`() {
        val snap = registry.snapshot()
        val heAmmo = snap.ammoByKey["pulse_cell_he"]!!
        val apheAmmo = heAmmo.copy(detonateOnBlunt = false, detonateOnRicochet = false)
        val armor = SuitArmorProfile(baseThickness = 1.5, ricochetAngleDeg = 90.0, isExosuitOrArmored = true)

        val heBlunt = evalHit(
            ammo = heAmmo, remainingPenetration = 0.2,
            currentSpeedBpt = heAmmo.muzzleVelocityBlocksPerTick, referenceSpeedBpt = heAmmo.muzzleVelocityBlocksPerTick,
            incomingDir = Vec3d(1.0, 0.0, 0.0), hitFaceCode = AabbBox.FACE_NEG_X, targetYawDeg = 0.0, armor = armor
        )
        assertEquals(PenetrationOutcome.BLUNT, heBlunt.outcome)
        assertTrue(heBlunt.shouldDetonate, "HE with detonateOnBlunt=true must fuze on armor surface")

        val apheBlunt = evalHit(
            ammo = apheAmmo, remainingPenetration = 0.2,
            currentSpeedBpt = apheAmmo.muzzleVelocityBlocksPerTick, referenceSpeedBpt = apheAmmo.muzzleVelocityBlocksPerTick,
            incomingDir = Vec3d(1.0, 0.0, 0.0), hitFaceCode = AabbBox.FACE_NEG_X, targetYawDeg = 0.0, armor = armor
        )
        assertEquals(PenetrationOutcome.BLUNT, apheBlunt.outcome)
        assertFalse(apheBlunt.shouldDetonate, "APHE with detonateOnBlunt=false must not detonate on non-penetration")

        // Shield absorption: explosion crossing SHIELD_ENGAGED dome absorbs ONCE and protects interior victim
        val iff = SocialIffResolver(PartyManager(), SocialSnapshotCache())
        val guildId = UUID.randomUUID()
        val zoneId = UUID.randomUUID()
        val now = Instant.now()
        val shieldedZone = ZoneRecord(
            zoneId = zoneId,
            zoneKey = "outpost_dome",
            displayName = "Outpost Dome",
            zoneType = ZoneType.GUILD_OUTPOST,
            subzoneRole = null,
            parentZoneId = null,
            ownerGuildId = guildId,
            ownerUserUuid = null,
            dimensionId = "minecraft:overworld",
            bounds = ZoneBounds.Aabb3D(5, 0, -10, 25, 20, 10),
            priority = 100,
            operationalState = ZoneOperationalState.SHIELD_ENGAGED,
            stateReason = null,
            stateExpiresAt = null,
            trespassPolicy = TrespassPolicy.ALLOW_PASS,
            trespassGraceSeconds = 0,
            evictionPoint = null
        )
        val schedule = ZoneShieldScheduleRecord(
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
                    zones = listOf(shieldedZone),
                    flagsByZone = mapOf(zoneId to mapOf(ZoneFlag.PROJECTILE_ENTRY to FlagValue.DENY)),
                    shieldSchedules = mapOf(zoneId to schedule)
                )
            )
        }
        val evaluator = ZonePolicyEvaluator(zoneCache, iff)
        val shieldEngine = ZoneShieldCombatEngine(zoneCache).apply { syncFromSnapshot(zoneCache.snapshot()) }
        val pipeline = CombatResolutionPipeline(iff, zoneCache, evaluator, shieldEngine)

        val shooter = UUID.randomUUID()
        val victim = UUID.randomUUID()
        val siege = snap.ammoByKey["siege_charge_orbital"]!!
        val proj = VirtualProjectileEngine.VirtualProjectile(
            projectileId = UUID.randomUUID(),
            shooterUuid = shooter,
            dimensionId = "minecraft:overworld",
            weaponKey = "siege_lance_mk1",
            ammo = siege,
            falloff = snap.weaponsByKey["pulse_carbine_mk1"]!!.falloff,
            origin = Vec3d(0.0, 5.0, 0.0),
            position = Vec3d(0.0, 5.0, 0.0),
            velocity = Vec3d(10.0, 0.0, 0.0)
        )
        val res = pipeline.resolveStep(
            projectile = proj,
            targets = listOf(
                VirtualProjectileEngine.TargetEntity(victim, isPlayer = true, isNonHostile = false, box = AabbBox(7.0, 4.0, -0.5, 8.0, 5.8, 0.5))
            ),
            blocks = emptyList(),
            nowMs = now.toEpochMilli(),
            now = now
        )
        assertEquals(1, res.outcomes.count { it is CombatResolutionPipeline.HitOutcome.AbsorbedByShield })
        assertTrue(res.outcomes.none { it is CombatResolutionPipeline.HitOutcome.DamageApplied })
    }

    @Test
    fun `INV-CMB-001 IFF passthrough hits enemy behind ally with zero pierce consumed`() {
        val shooter = UUID.randomUUID()
        val ally = UUID.randomUUID()
        val enemy = UUID.randomUUID()
        val guildId = UUID.randomUUID()
        val roleId = UUID.randomUUID()
        val now = Instant.now()
        val socialCache = SocialSnapshotCache().apply {
            publish(
                SocialSnapshot(
                    guildMemberByUser = mapOf(
                        shooter to GuildMemberSnapshot(shooter, guildId, roleId, 0L, isLeader = true),
                        ally to GuildMemberSnapshot(ally, guildId, roleId, 0L, isLeader = false)
                    )
                )
            )
        }
        val iff = SocialIffResolver(PartyManager(), socialCache)
        val zoneCache = ZoneSnapshotCache()
        val evaluator = ZonePolicyEvaluator(zoneCache, iff)
        val shieldEngine = ZoneShieldCombatEngine(zoneCache)
        val pipeline = CombatResolutionPipeline(iff, zoneCache, evaluator, shieldEngine)

        val snap = registry.snapshot()
        // maxEntityPierce = 0: normally stops on very first hit!
        val ammo = snap.ammoByKey["pulse_cell_std"]!!.copy(maxEntityPierce = 0)
        val proj = VirtualProjectileEngine.VirtualProjectile(
            projectileId = UUID.randomUUID(),
            shooterUuid = shooter,
            dimensionId = "minecraft:overworld",
            weaponKey = "pulse_carbine_mk1",
            ammo = ammo,
            falloff = snap.weaponsByKey["pulse_carbine_mk1"]!!.falloff,
            origin = Vec3d(0.0, 1.0, 0.0),
            position = Vec3d(0.0, 1.0, 0.0),
            velocity = Vec3d(15.0, 0.0, 0.0)
        )
        val res = pipeline.resolveStep(
            projectile = proj,
            targets = listOf(
                VirtualProjectileEngine.TargetEntity(ally, isPlayer = true, isNonHostile = false, box = AabbBox(3.0, 0.0, -0.5, 4.0, 1.8, 0.5)),
                VirtualProjectileEngine.TargetEntity(enemy, isPlayer = true, isNonHostile = false, box = AabbBox(8.0, 0.0, -0.5, 9.0, 1.8, 0.5))
            ),
            blocks = emptyList(),
            nowMs = now.toEpochMilli(),
            now = now,
            iffPassthrough = true
        )
        assertTrue(res.outcomes.any { it is CombatResolutionPipeline.HitOutcome.BlockedByIff && it.targetId == ally })
        assertTrue(res.outcomes.any { it is CombatResolutionPipeline.HitOutcome.DamageApplied && it.targetId == enemy })
        assertTrue(res.outcomes.none { it is CombatResolutionPipeline.HitOutcome.DamageApplied && it.targetId == ally })
    }

    @Test
    fun `INV-CMB-007 vacuum zero drag, waterDrag stop, pellet volley split, eyeHeight headshot, and sub-tick RPM cap`() {
        val snap = registry.snapshot()
        val scatterWeapon = snap.weaponsByKey["nano_scatter_mk1"]!!
        val dartAmmo = snap.ammoByKey["nano_dart_pod"]!!
        assertEquals(8, dartAmmo.pelletCount)
        assertEquals(3.5, dartAmmo.baseDamage / dartAmmo.pelletCount, 1e-6)
        val volley = VirtualProjectileEngine.spawnPelletVolley(
            shooterUuid = UUID.randomUUID(),
            dimensionId = "minecraft:overworld",
            stats = ComposedWeaponStats.compose(scatterWeapon, WeaponAttachments.EMPTY),
            ammo = dartAmmo,
            origin = Vec3d(0.0, 64.0, 0.0),
            aimDir = Vec3d(1.0, 0.0, 0.0),
            spreadDeg = 3.0,
            random = Random(42)
        )
        assertEquals(8, volley.size)

        // Vacuum drag == 0 vs Overworld drag > 0
        val stdAmmo = snap.ammoByKey["pulse_cell_std"]!!.copy(gravityDropPerTickSq = 0.0, airDrag = 0.10)
        val baseProj = VirtualProjectileEngine.VirtualProjectile(
            projectileId = UUID.randomUUID(),
            shooterUuid = UUID.randomUUID(),
            dimensionId = "suit:orbit",
            weaponKey = "pulse_carbine_mk1",
            ammo = stdAmmo,
            falloff = snap.weaponsByKey["pulse_carbine_mk1"]!!.falloff,
            origin = Vec3d(0.0, 100.0, 0.0),
            position = Vec3d(0.0, 100.0, 0.0),
            velocity = Vec3d(4.0, 0.0, 0.0)
        )
        val vacStep = VirtualProjectileEngine.simulateStep(baseProj, emptyList(), emptyList(), atmosphere = AtmosphereProfile.VACUUM)
        val airStep = VirtualProjectileEngine.simulateStep(baseProj, emptyList(), emptyList(), atmosphere = AtmosphereProfile.OVERWORLD)
        assertEquals(4.0, vacStep.nextProjectile.velocity.x, 1e-9)
        assertTrue(airStep.nextProjectile.velocity.x < 4.0)

        // Water drag drastically decelerates & eventually deactivates projectile
        val waterBlocks = (0..12).map { VirtualProjectileEngine.BlockObstacle(it, 100, 0, MaterialClass.WATER) }
        var p = baseProj.copy(ammo = stdAmmo.copy(waterDrag = 0.65), velocity = Vec3d(2.0, 0.0, 0.0))
        repeat(5) {
            if (p.active) p = VirtualProjectileEngine.simulateStep(p, emptyList(), waterBlocks, atmosphere = AtmosphereProfile.OVERWORLD).nextProjectile
        }
        assertFalse(p.active, "Projectile traversing dense water should stop below MIN_ACTIVE_SPEED_BPT")

        // eyeHeight-aware headshot + horizontal flight / turret TORSO fallback
        val box = AabbBox(0.0, 0.0, 0.0, 0.6, 1.8, 0.6)
        assertEquals(HitZone.HEAD, box.classifyHitZoneEyeAware(hitY = 1.62, eyeY = 1.62, entityScale = 1.0))
        assertEquals(HitZone.TORSO, box.classifyHitZoneEyeAware(hitY = 1.62, eyeY = 1.62, entityScale = 1.0, isHorizontalFlight = true))
        assertEquals(HitZone.TORSO, box.classifyHitZoneEyeAware(hitY = 1.62, eyeY = 1.62, entityScale = 1.0, isTurret = true))

        // Sub-tick RPM accumulator capped strictly at MAX_SHOTS_PER_TICK (4)
        val tracker = SharedWeaponCooldownTracker()
        val offsets = tracker.consumeSubTickOffsets("p1:rotary", deltaMs = 500.0, shotIntervalMs = 20.0)
        assertEquals(VirtualProjectileEngine.MAX_SHOTS_PER_TICK, offsets.size)
        assertTrue(offsets.all { it in 0.0..1.0 })
    }

    @Test
    fun `INV-CMB-004 2-stage reload anti-swap-cancel, ROUND_BY_ROUND interrupt, BELT_FED_DIRECT, ammo swap refund, charge, heat, bolt, weight, recoil toggle`() {
        val snap = registry.snapshot()
        val carbine = snap.weaponsByKey["pulse_carbine_mk1"]!!
        val cStats = ComposedWeaponStats.compose(carbine, WeaponAttachments.EMPTY)
        val shared = SharedWeaponCooldownTracker()
        val port = InMemoryAmmoPort(mapOf("pulse_cell_std" to 60, "pulse_cell_ap" to 20))
        val sm = WeaponStateMachine(cStats, initialRounds = 5, sharedCooldowns = shared, cooldownGroupKey = "u1:carbine")

        // 2-stage reload: swap AFTER feedMs preserves remaining cooldown end (anti-swap-cancel!)
        assertTrue(sm.startReload(1_000L, port))
        val fed = sm.tickReload(1_000L + cStats.tacticalFeedMs, port)
        assertTrue(fed > 0)
        val cooldownEnd = 1_000L + cStats.tacticalReloadMs
        sm.onEquip(1_000L + cStats.tacticalFeedMs + 10L)
        assertTrue(sm.readyAtMs >= cooldownEnd, "Swap after feedMs must preserve reload cooldown end")

        // Compatible ammo swap: rejects when inventory cannot hold refund rounds
        val fullPort = InMemoryAmmoPort(mapOf("pulse_cell_ap" to 10), maxTotalRounds = 10)
        assertFalse(sm.startAmmoSwap(10_000L, "pulse_cell_ap", fullPort))
        assertEquals(cStats.magazineCapacity + 1, sm.roundsInMagazine)

        // Compatible ammo swap: succeeds with room and atomically refunds old rounds
        val loadedBefore = sm.roundsInMagazine
        val stdBefore = port.countAvailable("pulse_cell_std")
        assertTrue(sm.startAmmoSwap(10_000L, "pulse_cell_ap", port))
        val swapRes = sm.tickReloadDetailed(10_000L + cStats.emptyFeedMs, port)
        assertEquals(loadedBefore, swapRes.roundsReturned)
        assertEquals(stdBefore + loadedBefore, port.countAvailable("pulse_cell_std"))
        assertEquals("pulse_cell_ap", sm.ammoKey)
        assertEquals(20, sm.roundsInMagazine)

        // ROUND_BY_ROUND shotgun: loads 1 shell at a time & interrupts reload immediately on fire
        val scatter = snap.weaponsByKey["nano_scatter_mk1"]!!
        val sStats = ComposedWeaponStats.compose(scatter, WeaponAttachments.EMPTY)
        val shellPort = InMemoryAmmoPort(mapOf("nano_dart_pod" to 10))
        val sg = WeaponStateMachine(sStats, initialRounds = 0)
        assertTrue(sg.startReload(1_000L, shellPort))
        assertEquals(1, sg.tickReload(1_000L + sStats.perRoundFeedMs, shellPort))
        assertEquals(1, sg.roundsInMagazine)
        assertTrue(sg.isReloading(), "Still loading remaining shells")
        assertTrue(sg.tryFire(1_000L + sStats.perRoundFeedMs + 10L).fired, "Firing must interrupt ROUND_BY_ROUND reload")
        assertFalse(sg.isReloading())

        // BELT_FED_DIRECT + shared per-partId cooldown
        val rotary = snap.weaponsByKey["exosuit_rotary_mk1"]!!
        val rStats = ComposedWeaponStats.compose(rotary, WeaponAttachments.EMPTY)
        val beltPort = InMemoryAmmoPort(mapOf("exosuit_rotary_cell" to 5))
        val r1 = WeaponStateMachine(rStats, sharedCooldowns = shared, cooldownGroupKey = "u1:part_rotary")
        val r2 = WeaponStateMachine(rStats, sharedCooldowns = shared, cooldownGroupKey = "u1:part_rotary")
        assertFalse(r1.startReload(20_000L, beltPort))
        assertTrue(r1.tryFire(20_000L, beltAmmoPort = beltPort).fired)
        assertEquals(4, beltPort.countAvailable("exosuit_rotary_cell"))
        assertFalse(r2.tryFire(20_010L, beltAmmoPort = beltPort).fired, "Duplicate slot sharing partId must respect cooldown")

        // Charge-up, lazy heat & overheat hysteresis (resume at 35%), manual bolt unscope
        val testCharge = carbine.copy(
            weaponKey = "test_charge",
            chargeTimeMs = 1_000L,
            chargeMaxDamageMult = 2.0,
            maxHeat = 100.0,
            heatPerShot = 60.0,
            coolPerSec = 50.0,
            boltTimeMs = 500L,
            unscopeOnBolt = true
        )
        val chSm = WeaponStateMachine(ComposedWeaponStats.compose(testCharge, WeaponAttachments.EMPTY), initialRounds = 10)
        assertTrue(chSm.toggleAds())
        assertEquals(0.0, chSm.holdCharge(1_000L), 1e-6)
        assertEquals(1.0, chSm.holdCharge(2_000L), 1e-6)
        val cShot = chSm.tryFire(2_000L)
        assertTrue(cShot.fired)
        assertEquals(2.0, cShot.chargeDamageMult, 1e-6)
        assertFalse(chSm.adsActive, "unscopeOnBolt must drop ADS after shot")
        assertEquals("bolt_cycling", chSm.tryFire(2_200L).reason)
        // Fire again to overheat (heat = 90 + 60 -> 100)
        assertTrue(chSm.tryFire(2_600L).fired)
        assertTrue(chSm.overheated)
        assertEquals("overheated", chSm.tryFire(3_200L).reason) // still > 35 heat
        chSm.advanceHeat(4_600L) // cooled 2.0s * 50 = 100 -> 0
        assertFalse(chSm.overheated)

        // Weight slowdown & Exosuit relief
        assertEquals(0.85, WeaponStateMachine.computeWeightSpeedMultiplier(10.0, wearingAuthorizedExosuit = false), 1e-6)
        assertEquals(0.65, WeaponStateMachine.computeWeightSpeedMultiplier(50.0, wearingAuthorizedExosuit = false), 1e-6)
        assertEquals(1.0, WeaponStateMachine.computeWeightSpeedMultiplier(50.0, wearingAuthorizedExosuit = true), 1e-6)

        // Camera recoil toggle OFF never alters server spray offset; ThrottledRecoilAggregator batches every 100ms
        val smA = WeaponStateMachine(cStats, initialRounds = 10).apply { while (fireMode != FireMode.AUTO) cycleFireMode() }
        val smB = WeaponStateMachine(cStats, initialRounds = 10).apply { while (fireMode != FireMode.AUTO) cycleFireMode() }
        val t2 = 100L + cStats.shotIntervalMs
        assertTrue(smA.tryFire(100L).fired && smB.tryFire(100L).fired)
        val a2 = smA.tryFire(t2, isTriggerHeld = true); val b2 = smB.tryFire(t2, isTriggerHeld = true)
        assertTrue(a2.fired && b2.fired)
        assertEquals(a2.verticalSprayOffsetDeg, b2.verticalSprayOffsetDeg, 1e-9)
        assertTrue(a2.verticalSprayOffsetDeg > 0.0)

        val agg = ThrottledRecoilAggregator(throttleMs = 100L)
        val pid = UUID.randomUUID()
        agg.accumulate(pid, 0.5, 0.1)
        agg.accumulate(pid, 0.5, -0.1)
        val first = agg.pollFlush(pid, 1_000L)
        assertNotNull(first)
        assertEquals(1.0, first!!.first, 1e-9)
        agg.accumulate(pid, 0.3, 0.0)
        assertNull(agg.pollFlush(pid, 1_050L))
        assertEquals(0.3, agg.pollFlush(pid, 1_100L)!!.first, 1e-9)
    }

    @Test
    fun `PR28 review regressions - sub-tick wall stop, YAW_4_FACE ricochet, belt fail-closed, swap lockouts, water exit, and rail keys`() {
        val snap = CombatDefinitionRegistry.defaultSnapshot()

        // 28-C1: Exosuit RAYCAST_RAIL maps to real seeded weapon/ammo keys
        val etcRail = snap.weaponsByKey["exosuit_etc_rail_mk1"]
        val etcSlug = snap.ammoByKey["exosuit_etc_slug"]
        assertNotNull(etcRail, "exosuit_etc_rail_mk1 must exist in default snapshot")
        assertNotNull(etcSlug, "exosuit_etc_slug must exist in default snapshot")
        assertTrue("exosuit_etc_slug" in etcRail!!.effectiveCompatibleAmmo())

        // 28-C4: Sub-tick alpha must sweep from origin so walls inside [origin, origin + vel * alpha] stop the bullet
        val carbine = snap.weaponsByKey["pulse_carbine_mk1"]!!
        val stdAmmo = snap.ammoByKey["pulse_cell_std"]!!
        val volley = VirtualProjectileEngine.spawnPelletVolley(
            shooterUuid = UUID.randomUUID(),
            dimensionId = "minecraft:overworld",
            stats = ComposedWeaponStats.compose(carbine, WeaponAttachments.EMPTY),
            ammo = stdAmmo,
            origin = Vec3d(0.0, 1.5, 0.5),
            aimDir = Vec3d(1.0, 0.0, 0.0),
            spreadDeg = 0.0,
            subTickAlpha = 0.9
        )
        assertEquals(0.0, volley.first().position.x, 1e-9, "Projectile must start at origin")
        val wallAt1 = VirtualProjectileEngine.BlockObstacle(1, 1, 0, MaterialClass.ARMORED_SOLID)
        val victimBehindWall = VirtualProjectileEngine.TargetEntity(
            entityId = UUID.randomUUID(),
            isPlayer = true,
            isNonHostile = false,
            box = AabbBox(2.5, 0.0, 0.0, 3.1, 2.0, 1.0),
            armorProfile = SuitArmorProfile.NONE
        )
        val wallTrace = VirtualProjectileEngine.simulateStep(volley.first(), listOf(victimBehindWall), listOf(wallAt1))
        assertTrue(wallTrace.blockImpacts.isNotEmpty(), "Wall inside [origin, origin + vel*alpha] must be hit")
        assertTrue(wallTrace.entityImpacts.isEmpty(), "Target behind wall must NOT be hit via sub-tick skip")

        // 28-H7: Horizontal grazing shot on YAW_4_FACE Exosuit armor can ricochet (>= 70 deg)
        val exosuitArmor = SuitArmorProfile(
            ballisticMitigation = 0.6,
            baseThickness = 0.84,
            ricochetAngleDeg = 70.0,
            normalMode = NormalMode.YAW_4_FACE,
            isExosuitOrArmored = true
        )
        val suitTarget = VirtualProjectileEngine.TargetEntity(
            entityId = UUID.randomUUID(),
            isPlayer = true,
            isNonHostile = false,
            box = AabbBox(-0.3, 0.0, -0.3, 0.3, 1.8, 0.3),
            armorProfile = exosuitArmor,
            yawDeg = 180.0 // facing -Z (North); front plate is z = -0.3
        )
        // Travel almost parallel to front plate (+X with tiny +Z), grazing z = -0.3 at x = -0.1
        val grazeProj = VirtualProjectileEngine.VirtualProjectile(
            projectileId = UUID.randomUUID(),
            shooterUuid = UUID.randomUUID(),
            dimensionId = "minecraft:overworld",
            weaponKey = carbine.weaponKey,
            ammo = stdAmmo,
            falloff = carbine.falloff,
            origin = Vec3d(-2.0, 1.0, -0.45),
            position = Vec3d(-2.0, 1.0, -0.45),
            velocity = Vec3d(4.0, 0.0, 0.32),
            remainingPenetration = 0.6
        )
        val grazeTrace = VirtualProjectileEngine.simulateStep(grazeProj, listOf(suitTarget), emptyList())
        assertEquals(1, grazeTrace.entityImpacts.size)
        assertEquals(
            PenetrationOutcome.RICOCHET,
            grazeTrace.entityImpacts.first().armorEvaluation?.outcome,
            "Shallow grazing shot on YAW_4_FACE Exosuit must ricochet"
        )

        // 28-H6: BELT_FED_DIRECT fails closed when beltAmmoPort is null
        val rotary = snap.weaponsByKey["exosuit_rotary_mk1"]!!
        val rotarySm = WeaponStateMachine(ComposedWeaponStats.compose(rotary, WeaponAttachments.EMPTY))
        val nullPortOutcome = rotarySm.tryFire(100L, beltAmmoPort = null, requireBeltAmmo = true)
        assertFalse(nullPortOutcome.fired)
        assertEquals("belt_ammo_empty", nullPortOutcome.reason)

        // 28-H5: Overheat & swap lockouts persist across slot swaps
        val overheatedWeapon = carbine.copy(maxHeat = 100.0, heatPerShot = 50.0, coolPerSec = 10.0, boltTimeMs = 600L)
        val heatSm = WeaponStateMachine(ComposedWeaponStats.compose(overheatedWeapon, WeaponAttachments.EMPTY))
        heatSm.restorePersistedState(stdAmmo.ammoKey, 10, FireMode.SEMI, savedHeat = 80.0, savedHeatAtMs = 1_000L, savedOverheated = true)
        heatSm.restoreSwapLockouts(savedCooldownEndMs = 2_500L, boltUntilMs = 2_200L)
        heatSm.onEquip(1_500L)
        assertTrue(heatSm.overheated, "savedOverheated lockout must stay active above resume ratio")
        assertTrue(heatSm.readyAtMs >= 2_500L, "post-feed reload cooldown must survive slot swap")
        assertEquals(2_200L, heatSm.boltUntilMs, "bolt lockout must survive slot swap")

        // 28-H2: High-RPM sub-tick accumulator fires multiple shots in one 50ms tick with bypassRpmCheck
        val fastWeapon = carbine.copy(rpm = 2400, supportedFireModes = listOf(FireMode.AUTO))
        val fastStats = ComposedWeaponStats.compose(fastWeapon, WeaponAttachments.EMPTY)
        val tracker = SharedWeaponCooldownTracker()
        val pid = UUID.randomUUID()
        val key = "$pid:${fastWeapon.weaponKey}"
        val fastSm = WeaponStateMachine(fastStats, initialRounds = 10, sharedCooldowns = tracker, cooldownGroupKey = key)
        val offsets = tracker.consumeSubTickOffsets(key, deltaMs = 50.0, shotIntervalMs = fastStats.shotIntervalMs.toDouble())
        assertEquals(2, offsets.size)
        var firedCount = 0
        for (alpha in offsets) {
            if (fastSm.tryFire(1_000L, isTriggerHeld = true, bypassRpmCheck = true).fired) firedCount += 1
        }
        assertEquals(2, firedCount, "2400 RPM weapon must fire 2 shots in a 50ms tick")
        tracker.clearPlayer(pid)
        assertEquals(Long.MIN_VALUE, tracker.lastShotAt(key))

        // 28-M2: inWater clears when leaving water into open air
        val wetProj = grazeProj.copy(position = Vec3d(0.0, 5.0, 0.0), velocity = Vec3d(4.0, 0.0, 0.0), inWater = true)
        val dryStep = VirtualProjectileEngine.simulateStep(wetProj, emptyList(), emptyList())
        assertFalse(dryStep.nextProjectile.inWater, "Projectile exiting water into air must clear inWater")

        // S3-07: resetAccumulator clears locked-out hold accumulation cleanly
        tracker.consumeSubTickOffsets(key, deltaMs = 45.0, shotIntervalMs = 50.0)
        tracker.resetAccumulator(key)
        assertTrue(
            tracker.consumeSubTickOffsets(key, deltaMs = 10.0, shotIntervalMs = 50.0).isEmpty(),
            "Accumulator reset during lockout must not emit banked shot on next tick"
        )
    }

    @Test
    fun `S3-05 analytical CylinderY and Polygon2DWithY intersection catches thin chord grazing shots`() {
        val snap = registry.snapshot()
        val now = Instant.now()
        val socialCache = SocialSnapshotCache()
        val iff = SocialIffResolver(PartyManager(), socialCache)

        val cylId = UUID.randomUUID()
        val cylZone = ZoneRecord(
            zoneId = cylId,
            zoneKey = "thin_cyl_shield",
            displayName = "Cylinder Shield",
            zoneType = ZoneType.GUILD_OUTPOST,
            subzoneRole = null,
            parentZoneId = null,
            ownerGuildId = UUID.randomUUID(),
            ownerUserUuid = null,
            dimensionId = "minecraft:overworld",
            bounds = ZoneBounds.CylinderY(centerX = 10.0, centerZ = 0.0, radius = 5.0, minY = 0, maxY = 128),
            priority = 10,
            operationalState = ZoneOperationalState.SHIELD_ENGAGED,
            stateReason = null,
            stateExpiresAt = now.plusSeconds(600),
            trespassPolicy = TrespassPolicy.ALLOW_PASS,
            trespassGraceSeconds = 0,
            evictionPoint = null
        )
        val polyId = UUID.randomUUID()
        val polyZone = ZoneRecord(
            zoneId = polyId,
            zoneKey = "thin_poly_shield",
            displayName = "Polygon Shield",
            zoneType = ZoneType.GUILD_OUTPOST,
            subzoneRole = null,
            parentZoneId = null,
            ownerGuildId = UUID.randomUUID(),
            ownerUserUuid = null,
            dimensionId = "minecraft:overworld",
            bounds = ZoneBounds.Polygon2DWithY(
                vertices = listOf(
                    prd.minecraft.suit.zone.Point2D(30.0, -5.0),
                    prd.minecraft.suit.zone.Point2D(40.0, -5.0),
                    prd.minecraft.suit.zone.Point2D(35.0, 5.0)
                ),
                minY = 0,
                maxY = 128
            ),
            priority = 10,
            operationalState = ZoneOperationalState.SHIELD_ENGAGED,
            stateReason = null,
            stateExpiresAt = now.plusSeconds(600),
            trespassPolicy = TrespassPolicy.ALLOW_PASS,
            trespassGraceSeconds = 0,
            evictionPoint = null
        )
        fun mkSchedule(id: UUID) = ZoneShieldScheduleRecord(
            zoneId = id, activeDayMask = 127, activeStartMinuteUtc = 0, activeDurationMinutes = 60,
            pendingDayMask = null, pendingStartMinuteUtc = null, pendingDurationMinutes = null,
            pendingEffectiveAt = null, warGraceHours = 24,
            shieldMaxHp = 1_000L, shieldHp = 1_000L, shieldEpoch = 1L, shieldInvulnerable = false
        )
        val zoneCache = ZoneSnapshotCache().apply {
            publish(
                ZoneSnapshot.buildFromRecords(
                    zones = listOf(cylZone, polyZone),
                    flagsByZone = mapOf(
                        cylId to mapOf(ZoneFlag.PROJECTILE_ENTRY to FlagValue.DENY),
                        polyId to mapOf(ZoneFlag.PROJECTILE_ENTRY to FlagValue.DENY)
                    ),
                    shieldSchedules = mapOf(cylId to mkSchedule(cylId), polyId to mkSchedule(polyId))
                )
            )
        }
        val eval = ZonePolicyEvaluator(zoneCache, iff)
        val shieldEngine = ZoneShieldCombatEngine(zoneCache).apply { syncFromSnapshot(zoneCache.snapshot()) }
        val pipeline = CombatResolutionPipeline(iff, zoneCache, eval, shieldEngine)
        val hitscanAmmo = snap.ammoByKey["railgun_slug_hv"] ?: snap.ammoByKey["siege_charge_orbital"]!!
        val falloff = snap.weaponsByKey["pulse_carbine_mk1"]!!.falloff

        // Thin chord near CylinderY tangent: z = 4.95 over long X ray [-50..+50] -> chord length ~1.41m in 100m span (< 1/16 step!)
        val cylShot = VirtualProjectileEngine.VirtualProjectile(
            projectileId = UUID.randomUUID(),
            shooterUuid = UUID.randomUUID(),
            dimensionId = "minecraft:overworld",
            weaponKey = "siege_lance_mk1",
            ammo = hitscanAmmo.copy(hitscan = true),
            falloff = falloff,
            origin = Vec3d(-50.0, 10.0, 4.95),
            position = Vec3d(-50.0, 10.0, 4.95),
            velocity = Vec3d(1.0, 0.0, 0.0)
        )
        val cylRes = pipeline.resolveStep(cylShot, emptyList(), emptyList(), now.toEpochMilli(), now = now)
        assertTrue(
            cylRes.outcomes.any { it is CombatResolutionPipeline.HitOutcome.AbsorbedByShield && it.zone.zoneId == cylId },
            "Analytical CylinderY intersection must catch thin chord grazing shot"
        )

        // Thin chord near Polygon2DWithY apex at (35, 5): z = 4.9 over long X segment [20..50] -> chord width 0.1m
        val polyShot = VirtualProjectileEngine.VirtualProjectile(
            projectileId = UUID.randomUUID(),
            shooterUuid = UUID.randomUUID(),
            dimensionId = "minecraft:overworld",
            weaponKey = "siege_lance_mk1",
            ammo = hitscanAmmo.copy(hitscan = true),
            falloff = falloff,
            origin = Vec3d(20.0, 10.0, 4.9),
            position = Vec3d(20.0, 10.0, 4.9),
            velocity = Vec3d(1.0, 0.0, 0.0)
        )
        val polyRes = pipeline.resolveStep(polyShot, emptyList(), emptyList(), now.toEpochMilli(), now = now)
        assertTrue(
            polyRes.outcomes.any { it is CombatResolutionPipeline.HitOutcome.AbsorbedByShield && it.zone.zoneId == polyId },
            "Analytical Polygon2DWithY intersection must catch thin tip chord grazing shot"
        )
    }

    @Test
    fun `S3-08 TargetEntity trespassZoneId enables guild defenders to shoot marked trespassers`() {
        val snap = registry.snapshot()
        val now = Instant.now()
        val defender = UUID.randomUUID()
        val trespasser = UUID.randomUUID()
        val bystander = UUID.randomUUID()
        val guildId = UUID.randomUUID()
        val roleId = UUID.randomUUID()

        val socialCache = SocialSnapshotCache().apply {
            publish(
                SocialSnapshot(
                    guildMemberByUser = mapOf(
                        defender to GuildMemberSnapshot(defender, guildId, roleId, 0L, isLeader = true)
                    )
                )
            )
        }
        val iff = SocialIffResolver(PartyManager(), socialCache)
        val zoneId = UUID.randomUUID()
        val base = ZoneRecord(
            zoneId = zoneId,
            zoneKey = "trespass_base",
            displayName = "Trespass Base",
            zoneType = ZoneType.GUILD_OUTPOST,
            subzoneRole = null,
            parentZoneId = null,
            ownerGuildId = guildId,
            ownerUserUuid = null,
            dimensionId = "minecraft:overworld",
            bounds = ZoneBounds.Aabb3D(0, 0, 0, 50, 100, 50),
            priority = 10,
            operationalState = ZoneOperationalState.SAFE_HARBOR,
            stateReason = null,
            stateExpiresAt = null,
            trespassPolicy = TrespassPolicy.MARK_TRESPASSER,
            trespassGraceSeconds = 0,
            evictionPoint = null
        )
        val zoneCache = ZoneSnapshotCache().apply {
            publish(
                ZoneSnapshot.buildFromRecords(
                    zones = listOf(base),
                    flagsByZone = mapOf(zoneId to mapOf(ZoneFlag.PVP_DAMAGE to FlagValue.DENY))
                )
            )
        }
        val eval = ZonePolicyEvaluator(zoneCache, iff)
        val shieldEngine = ZoneShieldCombatEngine(zoneCache)
        val pipeline = CombatResolutionPipeline(iff, zoneCache, eval, shieldEngine)
        val carbine = snap.weaponsByKey["pulse_carbine_mk1"]!!
        val ammo = snap.ammoByKey["carbine_ap_556"] ?: snap.ammoByKey.values.first()

        val projToTrespasser = VirtualProjectileEngine.VirtualProjectile(
            projectileId = UUID.randomUUID(),
            shooterUuid = defender,
            dimensionId = "minecraft:overworld",
            weaponKey = carbine.weaponKey,
            ammo = ammo,
            falloff = carbine.falloff,
            origin = Vec3d(10.0, 10.0, 10.0),
            position = Vec3d(10.0, 10.0, 10.0),
            velocity = Vec3d(10.0, 0.0, 0.0)
        )
        val hitTrespasser = pipeline.resolveStep(
            projectile = projToTrespasser,
            targets = listOf(
                VirtualProjectileEngine.TargetEntity(
                    entityId = trespasser,
                    isPlayer = true,
                    isNonHostile = false,
                    box = AabbBox(14.5, 9.0, 9.5, 15.5, 10.8, 10.5),
                    trespassZoneId = zoneId
                )
            ),
            blocks = emptyList(),
            nowMs = now.toEpochMilli(),
            now = now
        )
        assertTrue(
            hitTrespasser.outcomes.any { it is CombatResolutionPipeline.HitOutcome.DamageApplied && it.targetId == trespasser },
            "Defender must be allowed to shoot marked trespasser inside MARK_TRESPASSER zone"
        )

        val blockedBystander = pipeline.resolveStep(
            projectile = projToTrespasser.copy(projectileId = UUID.randomUUID()),
            targets = listOf(
                VirtualProjectileEngine.TargetEntity(
                    entityId = bystander,
                    isPlayer = true,
                    isNonHostile = false,
                    box = AabbBox(14.5, 9.0, 9.5, 15.5, 10.8, 10.5),
                    trespassZoneId = null
                )
            ),
            blocks = emptyList(),
            nowMs = now.toEpochMilli(),
            now = now
        )
        assertTrue(
            blockedBystander.outcomes.any { it is CombatResolutionPipeline.HitOutcome.BlockedByZone && it.targetId == bystander },
            "Defender shooting non-trespassing player must still be blocked when PVP_DAMAGE=DENY"
        )
    }

    @Test
    fun `INV-CMB-004 overheated AUTO and charge-up weapons cool down and recover through CombatWorldRuntime gates`() {
        val snap = CombatDefinitionRegistry.defaultSnapshot()
        val stdAmmo = snap.ammoByKey["pulse_cell_std"]!!
        val baseAuto = snap.weaponsByKey["pulse_carbine_mk1"]!!.copy(
            supportedFireModes = listOf(FireMode.AUTO),
            maxHeat = 100.0,
            heatPerShot = 60.0,
            coolPerSec = 25.0,
            rpm = 600
        )
        val autoSm = WeaponStateMachine(ComposedWeaponStats.compose(baseAuto, WeaponAttachments.EMPTY))
        val t0 = 10_000L
        autoSm.restorePersistedState(stdAmmo.ammoKey, 20, FireMode.AUTO, savedHeat = 100.0, savedHeatAtMs = t0, savedOverheated = true)
        assertTrue(CombatWorldRuntime.isAutoBurstLockedOut(autoSm, t0 + 100L, blockedBySafezone = false))
        assertTrue(autoSm.overheated)
        // After 3.0s at 25/s (-75 heat -> 25.0 <= 35% resume threshold), heat must cool even while trigger stays held
        assertFalse(CombatWorldRuntime.isAutoBurstLockedOut(autoSm, t0 + 3_000L, blockedBySafezone = false))
        assertFalse(autoSm.overheated)

        val chargeHeatWeapon = baseAuto.copy(
            weaponKey = "rail_heat_test",
            supportedFireModes = listOf(FireMode.SEMI),
            chargeTimeMs = 600L
        )
        val chargeSm = WeaponStateMachine(ComposedWeaponStats.compose(chargeHeatWeapon, WeaponAttachments.EMPTY))
        chargeSm.restorePersistedState(stdAmmo.ammoKey, 10, FireMode.SEMI, savedHeat = 100.0, savedHeatAtMs = t0, savedOverheated = true)
        assertFalse(CombatWorldRuntime.canBeginOrContinueCharge(chargeSm, t0 + 100L))
        assertTrue(chargeSm.overheated)
        assertTrue(CombatWorldRuntime.canBeginOrContinueCharge(chargeSm, t0 + 3_000L, blockedBySafezone = false))
        assertFalse(CombatWorldRuntime.canBeginOrContinueCharge(chargeSm, t0 + 3_000L, blockedBySafezone = true))
        assertFalse(chargeSm.overheated)
    }

    @Test
    fun `MARK_TRESPASSER internal fire and collinear Polygon2DWithY shield ray entry work accurately`() {
        val now = Instant.parse("2026-12-16T10:00:00Z")
        val snap = CombatDefinitionRegistry.defaultSnapshot()
        val defender = UUID.randomUUID()
        val outsider = UUID.randomUUID()
        val guildId = UUID.randomUUID()
        val roleId = UUID.randomUUID()

        val socialCache = SocialSnapshotCache().apply {
            publish(
                SocialSnapshot(
                    guildMemberByUser = mapOf(
                        defender to GuildMemberSnapshot(defender, guildId, roleId, 0L, isLeader = true)
                    )
                )
            )
        }
        val iff = SocialIffResolver(PartyManager(), socialCache)

        val markZoneId = UUID.randomUUID()
        val markZone = ZoneRecord(
            zoneId = markZoneId,
            zoneKey = "mark_trespass_safe",
            displayName = "Mark Safe",
            zoneType = ZoneType.GUILD_OUTPOST,
            subzoneRole = null,
            parentZoneId = null,
            ownerGuildId = guildId,
            ownerUserUuid = null,
            dimensionId = "minecraft:overworld",
            bounds = ZoneBounds.Aabb3D(0, 0, 0, 30, 60, 30),
            priority = 10,
            operationalState = ZoneOperationalState.SAFE_HARBOR,
            stateReason = null,
            stateExpiresAt = null,
            trespassPolicy = TrespassPolicy.MARK_TRESPASSER,
            trespassGraceSeconds = 0,
            evictionPoint = null
        )
        val passZoneId = UUID.randomUUID()
        val passZone = markZone.copy(
            zoneId = passZoneId,
            zoneKey = "pass_safe",
            displayName = "Pass Safe",
            bounds = ZoneBounds.Aabb3D(100, 0, 100, 130, 60, 130),
            trespassPolicy = TrespassPolicy.ALLOW_PASS
        )
        val polyShieldZoneId = UUID.randomUUID()
        val polyShieldZone = ZoneRecord(
            zoneId = polyShieldZoneId,
            zoneKey = "poly_shield_ship",
            displayName = "Poly Shield Ship",
            zoneType = ZoneType.GUILD_SHIP,
            subzoneRole = null,
            parentZoneId = null,
            ownerGuildId = UUID.randomUUID(),
            ownerUserUuid = UUID.randomUUID(),
            dimensionId = "minecraft:overworld",
            bounds = ZoneBounds.Polygon2DWithY(
                vertices = listOf(
                    prd.minecraft.suit.zone.Point2D(200.0, 200.0),
                    prd.minecraft.suit.zone.Point2D(210.0, 200.0),
                    prd.minecraft.suit.zone.Point2D(210.0, 210.0),
                    prd.minecraft.suit.zone.Point2D(200.0, 210.0)
                ),
                minY = 0,
                maxY = 20
            ),
            priority = 20,
            operationalState = ZoneOperationalState.SHIELD_ENGAGED,
            stateReason = null,
            stateExpiresAt = now.plusSeconds(1800),
            trespassPolicy = TrespassPolicy.ALLOW_PASS,
            trespassGraceSeconds = 0,
            evictionPoint = null
        )
        val polySchedule = ZoneShieldScheduleRecord(
            zoneId = polyShieldZoneId,
            activeDayMask = 127,
            activeStartMinuteUtc = 0,
            activeDurationMinutes = 60,
            pendingDayMask = null,
            pendingStartMinuteUtc = null,
            pendingDurationMinutes = null,
            pendingEffectiveAt = null,
            warGraceHours = 24,
            shieldMaxHp = 1_000L,
            shieldHp = 500L,
            shieldEpoch = 1L,
            shieldInvulnerable = false
        )

        val zoneCache = ZoneSnapshotCache().apply {
            publish(
                ZoneSnapshot.buildFromRecords(
                    zones = listOf(markZone, passZone, polyShieldZone),
                    flagsByZone = mapOf(
                        markZoneId to mapOf(ZoneFlag.PVP_DAMAGE to FlagValue.DENY),
                        passZoneId to mapOf(ZoneFlag.PVP_DAMAGE to FlagValue.DENY)
                    ),
                    shieldSchedules = mapOf(polyShieldZoneId to polySchedule)
                )
            )
        }
        val eval = ZonePolicyEvaluator(zoneCache, iff)
        val shieldEngine = ZoneShieldCombatEngine(zoneCache).apply { syncFromSnapshot(zoneCache.snapshot()) }
        val snapShot = zoneCache.snapshot()

        // 1a. No active marked trespasser -> defender & outsider are blocked, admin allowed
        assertTrue(
            CombatWorldRuntime.isShooterBlockedBySafezone(
                defender, "minecraft:overworld", 10.0, 10.0, 10.0,
                isZoneAdmin = false, evaluator = eval, snapshot = snapShot, now = now,
                hasMarkedTrespasser = { false }
            )
        )
        assertFalse(
            CombatWorldRuntime.isShooterBlockedBySafezone(
                outsider, "minecraft:overworld", 10.0, 10.0, 10.0,
                isZoneAdmin = true, evaluator = eval, snapshot = snapShot, now = now,
                hasMarkedTrespasser = { false }
            )
        )

        // 1b. Active marked trespasser -> ENTRY defender is allowed to fire, outsider remains blocked
        assertFalse(
            CombatWorldRuntime.isShooterBlockedBySafezone(
                defender, "minecraft:overworld", 10.0, 10.0, 10.0,
                isZoneAdmin = false, evaluator = eval, snapshot = snapShot, now = now,
                hasMarkedTrespasser = { it == markZoneId }
            )
        )
        assertTrue(
            CombatWorldRuntime.isShooterBlockedBySafezone(
                outsider, "minecraft:overworld", 10.0, 10.0, 10.0,
                isZoneAdmin = false, evaluator = eval, snapshot = snapShot, now = now,
                hasMarkedTrespasser = { it == markZoneId }
            )
        )

        // 1c. Non-MARK_TRESPASSER zone stays blocked even if callback returns true
        assertTrue(
            CombatWorldRuntime.isShooterBlockedBySafezone(
                defender, "minecraft:overworld", 110.0, 10.0, 110.0,
                isZoneAdmin = false, evaluator = eval, snapshot = snapShot, now = now,
                hasMarkedTrespasser = { true }
            )
        )

        // 2. Collinear ray along edge z=200 from (185, 5, 200) to (205, 5, 200): tA=0.75 (entry), tB=1.25 -> must hit shield!
        val pipeline = CombatResolutionPipeline(iff, zoneCache, eval, shieldEngine)
        val carbine = snap.weaponsByKey["pulse_carbine_mk1"]!!
        val ammo = snap.ammoByKey["carbine_ap_556"] ?: snap.ammoByKey.values.first()
        val collinearProj = VirtualProjectileEngine.VirtualProjectile(
            projectileId = UUID.randomUUID(),
            shooterUuid = outsider,
            dimensionId = "minecraft:overworld",
            weaponKey = carbine.weaponKey,
            ammo = ammo,
            falloff = carbine.falloff,
            origin = Vec3d(185.0, 5.0, 200.0),
            position = Vec3d(185.0, 5.0, 200.0),
            velocity = Vec3d(20.0, 0.0, 0.0)
        )
        val res = pipeline.resolveStep(
            projectile = collinearProj,
            targets = emptyList(),
            blocks = emptyList(),
            nowMs = now.toEpochMilli(),
            now = now
        )
        assertTrue(
            res.outcomes.any { it is CombatResolutionPipeline.HitOutcome.AbsorbedByShield },
            "Collinear ray entering Polygon2DWithY at tA=0.75 must intersect shield rather than miss due to sign bug"
        )
    }
}
