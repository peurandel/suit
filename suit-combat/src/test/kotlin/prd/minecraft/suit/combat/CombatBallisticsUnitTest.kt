package prd.minecraft.suit.combat

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import prd.minecraft.suit.zone.ZoneShieldDamageKind
import java.util.UUID

/**
 * Pure deterministic unit tests for `:suit-combat` (`ADR-014`, `ADR-020` M3, `INV-CMB-002`, `INV-CMB-003`, `INV-CMB-004`).
 */
class CombatBallisticsUnitTest {

    private val registry = CombatDefinitionRegistry()

    @Test
    fun `swept segment raycast hits high-speed targets without tunneling and classifies scaled HitZones`() {
        val railAmmo = registry.ammo("rail_slug_piercing")!!
        val railWeapon = registry.weapon("rail_lance_mk1")!!
        val shooter = UUID.randomUUID()
        val targetId = UUID.randomUUID()

        // Normal player box (height 1.8m) at x = 4.0..4.6, y = 0.0..1.8, z = -0.3..0.3
        val target = VirtualProjectileEngine.TargetEntity(
            entityId = targetId,
            isPlayer = true,
            isNonHostile = false,
            box = AabbBox(4.0, 0.0, -0.3, 4.6, 1.8, 0.3)
        )

        // High-speed 9.5 blocks/tick projectile starts at x=0 and ends at x=9.5 in a single tick (would tunnel without swept ray)
        val headShot = VirtualProjectileEngine.VirtualProjectile(
            projectileId = UUID.randomUUID(),
            shooterUuid = shooter,
            dimensionId = "minecraft:overworld",
            weaponKey = railWeapon.weaponKey,
            ammo = railAmmo,
            falloff = railWeapon.falloff,
            origin = Vec3d(0.0, 1.6, 0.0),
            position = Vec3d(0.0, 1.6, 0.0),
            velocity = Vec3d(9.5, 0.0, 0.0)
        )
        val trace = VirtualProjectileEngine.simulateStep(headShot, listOf(target), emptyList())
        assertEquals(1, trace.entityImpacts.size)
        assertEquals(HitZone.HEAD, trace.entityImpacts.single().hitZone)

        // Exosuit scaled box (1.35x -> height 2.43m): hit at y=1.6 is TORSO (ratio ~0.66), y=2.2 is HEAD (ratio ~0.91)
        val scaledBox = AabbBox(4.0, 0.0, -0.4, 4.8, 2.43, 0.4)
        assertEquals(HitZone.TORSO, scaledBox.classifyHitZone(1.6))
        assertEquals(HitZone.HEAD, scaledBox.classifyHitZone(2.2))
        assertEquals(HitZone.LIMB, scaledBox.classifyHitZone(0.4))
    }

    @Test
    fun `hitscan mode resolves immediate ray and respects material penetration and entity pierce`() {
        val sonicAmmo = registry.ammo("sonic_resonator")!!
        val sonicWeapon = registry.weapon("sonic_projector_mk1")!!
        val shooter = UUID.randomUUID()

        val glassBlock = VirtualProjectileEngine.BlockObstacle(5, 1, 0, MaterialClass.GLASS_OR_FOLIAGE)
        val solidWall = VirtualProjectileEngine.BlockObstacle(20, 1, 0, MaterialClass.ARMORED_SOLID)
        val target1 = VirtualProjectileEngine.TargetEntity(UUID.randomUUID(), true, false, AabbBox(10.0, 0.0, -0.4, 10.6, 1.8, 0.4))
        val target2 = VirtualProjectileEngine.TargetEntity(UUID.randomUUID(), true, false, AabbBox(14.0, 0.0, -0.4, 14.6, 1.8, 0.4))
        val targetBehindWall = VirtualProjectileEngine.TargetEntity(UUID.randomUUID(), true, false, AabbBox(25.0, 0.0, -0.4, 25.6, 1.8, 0.4))

        val proj = VirtualProjectileEngine.VirtualProjectile(
            projectileId = UUID.randomUUID(),
            shooterUuid = shooter,
            dimensionId = "minecraft:overworld",
            weaponKey = sonicWeapon.weaponKey,
            ammo = sonicAmmo,
            falloff = sonicWeapon.falloff,
            origin = Vec3d(0.0, 1.2, 0.0),
            position = Vec3d(0.0, 1.2, 0.0),
            velocity = Vec3d(1.0, 0.0, 0.0)
        )

        val trace = VirtualProjectileEngine.simulateStep(
            projectile = proj,
            targets = listOf(targetBehindWall, target2, target1),
            blocks = listOf(solidWall, glassBlock)
        )
        assertFalse(trace.nextProjectile.active)
        // Sonic ammo has penetrationPower=0.40 (pierces glass 0.15) and maxEntityPierce=1 (hits target1 + target2, stops)
        assertEquals(listOf(target1.entityId, target2.entityId), trace.entityImpacts.map { it.target.entityId })
        assertTrue(trace.entityImpacts[0].damageScaleAtImpact < 1.0) // attenuated by glass
        assertTrue(trace.entityImpacts[1].damageScaleAtImpact < trace.entityImpacts[0].damageScaleAtImpact) // attenuated by pierce
        assertTrue(trace.blockImpacts.single().pierced)
    }

    @Test
    fun `unified armor_ignore and velocity-threshold STF suit mitigation formula behaves deterministically`() {
        val falloff = DistanceDamageFalloff(20.0, 60.0, 0.5)
        assertEquals(1.0, falloff.multiplierAt(10.0), 1e-6)
        assertEquals(0.75, falloff.multiplierAt(40.0), 1e-6)
        assertEquals(0.5, falloff.multiplierAt(100.0), 1e-6)

        val ammo = SfAmmoDefinition(
            ammoKey = "test_slug",
            displayName = "Test Slug",
            shieldDamageKind = ZoneShieldDamageKind.BALLISTIC_HEAVY,
            baseDamage = 20.0,
            muzzleVelocityBlocksPerTick = 5.0,
            gravityDropPerTickSq = 0.0,
            airDrag = 0.0,
            armorIgnore = 0.50,
            headshotArmorIgnore = 0.80,
            headshotMultiplier = 2.0,
            penetrationPower = 1.0,
            maxEntityPierce = 0,
            hitscan = false
        )
        val stfArmor = SuitArmorProfile(
            vanillaArmorPoints = 15.0,
            vanillaArmorToughness = 4.0,
            ballisticMitigation = 0.20,
            stfVelocityMitigation = 0.30
        )

        // Velocity 4.0 bpt >= 3.0 triggers STF mitigation; velocity 2.0 bpt does NOT trigger STF
        val fastDmg = VirtualProjectileEngine.computeMitigatedDamage(ammo, falloff, 10.0, HitZone.TORSO, 1.0, stfArmor, 4.0)
        val slowDmg = VirtualProjectileEngine.computeMitigatedDamage(ammo, falloff, 10.0, HitZone.TORSO, 1.0, stfArmor, 2.0)
        assertTrue(fastDmg < slowDmg, "STF must mitigate high-velocity (>=3.0 bpt) rounds more than slow rounds")

        // Headshot uses headshotMultiplier (2.0) and headshotArmorIgnore (0.80)
        val headDmg = VirtualProjectileEngine.computeMitigatedDamage(ammo, falloff, 10.0, HitZone.HEAD, 1.0, stfArmor, 4.0)
        assertTrue(headDmg > fastDmg * 2.0)
    }

    @Test
    fun `INV-CMB-004 WeaponStateMachine enforces drawTime, 5-slot attachments, chamber +1, and zero ammo duplication or loss on cancel`() {
        val carbine = registry.weapon("pulse_carbine_mk1")!!
        val attachments = WeaponAttachments(
            mapOf(
                AttachmentSlot.OPTIC to registry.attachment("optic_holo_2x")!!,
                AttachmentSlot.STABILIZER to registry.attachment("stabilizer_gyro_dampener")!!,
                AttachmentSlot.CELL_PACK to registry.attachment("cell_pack_extended")!!, // +12 mag
                AttachmentSlot.FRAME to registry.attachment("frame_carbon_light")!! // -100ms draw
            )
        )
        val stats = ComposedWeaponStats.compose(carbine, attachments)
        assertEquals(42, stats.magazineCapacity) // 30 + 12

        val ammoPort = InMemoryAmmoPort(mapOf("pulse_cell_std" to 100))
        val sm = WeaponStateMachine(stats, initialRounds = 10)
        val totalInitialAmmo = sm.roundsInMagazine + ammoPort.countAvailable("pulse_cell_std")
        assertEquals(110, totalInitialAmmo)

        // Equip enforces drawTimeMs
        sm.onEquip(nowMs = 1_000L)
        assertFalse(sm.tryFire(nowMs = 1_100L).fired)
        val shot1 = sm.tryFire(nowMs = 1_000L + stats.drawTimeMs)
        assertTrue(shot1.fired)
        assertEquals(9, sm.roundsInMagazine)

        // Start tactical reload, then cancel via swap mid-reload -> ZERO ammo lost or duplicated!
        val reloadStartMs = 2_000L
        assertTrue(sm.startReload(reloadStartMs, ammoPort))
        assertTrue(sm.isReloading())
        sm.onEquip(reloadStartMs + 500L) // cancels reload mid-way
        assertFalse(sm.isReloading())
        assertEquals(9, sm.roundsInMagazine)
        assertEquals(100, ammoPort.countAvailable("pulse_cell_std")) // untouched!

        // Complete 2-stage tactical reload (feedMs -> cooldownMs) -> loads up to magazineCapacity + 1 (chamber +1 = 43)
        assertTrue(sm.startReload(3_000L, ammoPort))
        assertEquals(0, sm.tickReload(3_000L + stats.tacticalFeedMs - 1L, ammoPort))
        val loaded = sm.tickReload(3_000L + stats.tacticalFeedMs, ammoPort)
        assertEquals(34, loaded) // 9 + 34 = 43
        assertEquals(43, sm.roundsInMagazine)
        if (stats.tacticalFeedMs < stats.tacticalReloadMs) {
            assertTrue(sm.isReloading(), "Post-feed cooldown must keep weapon in reloading state until tacticalReloadMs")
            assertEquals(0, sm.tickReload(3_000L + stats.tacticalReloadMs, ammoPort))
        }
        assertFalse(sm.isReloading())
        assertEquals(66, ammoPort.countAvailable("pulse_cell_std"))
        assertEquals(109, sm.roundsInMagazine + ammoPort.countAvailable("pulse_cell_std")) // 110 - 1 fired
    }

    @Test
    fun `INV-CMB-003 LagCompensationBuffer clamps rewind to 150ms and rejects hits occluded by current-world cover`() {
        val buffer = LagCompensationBuffer()
        val targetId = UUID.randomUUID()

        // Target moves +1.0m on X every 50ms tick across 4 ticks (t=1000..1150)
        buffer.recordSample(targetId, 1_000L, AabbBox(0.0, 0.0, 0.0, 1.0, 1.8, 1.0))
        buffer.recordSample(targetId, 1_050L, AabbBox(1.0, 0.0, 0.0, 2.0, 1.8, 1.0))
        buffer.recordSample(targetId, 1_100L, AabbBox(2.0, 0.0, 0.0, 3.0, 1.8, 1.0))
        buffer.recordSample(targetId, 1_150L, AabbBox(3.0, 0.0, 0.0, 4.0, 1.8, 1.0))

        val current = AabbBox(4.0, 0.0, 0.0, 5.0, 1.8, 1.0)
        // Rewind by 100ms from now=1200 -> t=1100 -> x in [2.0, 3.0]
        val rewound100 = buffer.rewindBox(targetId, nowMs = 1_200L, shooterLatencyMs = 100L, currentBox = current)
        assertEquals(2.0, rewound100.minX, 1e-6)

        // Excessive latency 500ms MUST be clamped to 150ms -> t=1050 -> x in [1.0, 2.0] (NOT t=1000!)
        val rewound500 = buffer.rewindBox(targetId, nowMs = 1_200L, shooterLatencyMs = 500L, currentBox = current)
        assertEquals(1.0, rewound500.minX, 1e-6)

        // Current-world solid wall between shooter and rewound hit point MUST occlude shot
        val wall = VirtualProjectileEngine.BlockObstacle(0, 1, 5, MaterialClass.ARMORED_SOLID)
        assertTrue(
            buffer.isOccludedByCurrentWorld(
                shooterEye = Vec3d(0.5, 1.5, 0.0),
                rewoundHitPoint = Vec3d(0.5, 1.5, 10.0),
                currentSolidBlocks = listOf(wall),
                ammoPenetrationPower = 1.5
            )
        )
    }

    @Test
    fun `INV-CMB-002 CombatDamageContext cleanly scopes ballistic flag and resets on exception`() {
        assertFalse(CombatDamageContext.isBallisticDamageActive())
        CombatDamageContext.withBallisticDamage {
            assertTrue(CombatDamageContext.isBallisticDamageActive())
        }
        assertFalse(CombatDamageContext.isBallisticDamageActive())

        try {
            CombatDamageContext.withBallisticDamage {
                assertTrue(CombatDamageContext.isBallisticDamageActive())
                error("boom")
            }
        } catch (_: IllegalStateException) {
            // expected
        }
        assertFalse(CombatDamageContext.isBallisticDamageActive())
    }

    @Test
    fun `AUD-27 CombatDamageContext scopes iframe bypass to exact target, isolates Thorns, and restores on exception`() {
        val target = Any()
        val attackerThorns = Any()
        var restoreCalls = 0

        val caught = runCatching {
            CombatDamageContext.withBallisticDamage(target) {
                assertTrue(CombatDamageContext.isBallisticDamageActive())
                // Wrong entity (e.g. Thorns reflection onto attacker) is rejected before consuming frame
                assertFalse(CombatDamageContext.tryBeginBypassForEntity(attackerThorns) { restoreCalls += 100 })
                // Exact target consumes frame and registers restore callback
                assertTrue(CombatDamageContext.tryBeginBypassForEntity(target) { restoreCalls += 1 })
                // Nested re-entry or Thorns reflection after consumption is rejected
                assertFalse(CombatDamageContext.tryBeginBypassForEntity(target) { restoreCalls += 10 })
                assertFalse(CombatDamageContext.tryBeginBypassForEntity(attackerThorns) { restoreCalls += 100 })
                error("simulated hurtServer exception")
            }
        }
        assertTrue(caught.isFailure)
        assertFalse(CombatDamageContext.isBallisticDamageActive())
        assertEquals(1, restoreCalls, "Restore callback must fire exactly once even when hurtServer throws")

        // Verify normal finishBypassForEntity runs restore once and exit() does not double-run it
        restoreCalls = 0
        CombatDamageContext.withBallisticDamage(target) {
            assertTrue(CombatDamageContext.tryBeginBypassForEntity(target) { restoreCalls += 1 })
            CombatDamageContext.finishBypassForEntity(target)
            assertEquals(1, restoreCalls)
        }
        assertEquals(1, restoreCalls)
    }

    @Test
    fun `AUD-29 LagCompensationBuffer enforces cumulative occlusion, staleness, teleport jump, and dimension isolation`() {
        val buf = LagCompensationBuffer()
        val targetId = UUID.randomUUID()
        val boxAt1000 = AabbBox(0.0, 0.0, 0.0, 0.6, 1.8, 0.6)
        val boxCurrent = AabbBox(5.0, 0.0, 0.0, 5.6, 1.8, 0.6)
        buf.recordSample(targetId, 1_000L, boxAt1000, "minecraft:overworld")

        // Cross-dimension mismatch falls back to currentBox
        assertEquals(boxCurrent, buf.rewindBox(targetId, 1_050L, 50L, boxCurrent, "minecraft:the_nether"))

        // Stale sample (> 250ms old) falls back to currentBox
        assertEquals(boxCurrent, buf.rewindBox(targetId, 1_500L, 50L, boxCurrent, "minecraft:overworld"))

        // Teleport jump (> 16 blocks) falls back to currentBox
        val farBox = AabbBox(100.0, 0.0, 0.0, 100.6, 1.8, 0.6)
        assertEquals(farBox, buf.rewindBox(targetId, 1_050L, 50L, farBox, "minecraft:overworld"))

        // Cumulative multi-block occlusion: two wood blocks (cost 0.45 + 0.45 = 0.90) occlude pen 0.80 even though each < 0.80
        val wood1 = VirtualProjectileEngine.BlockObstacle(0, 1, 3, MaterialClass.WOOD_OR_FENCE, mutableOnPierce = false)
        val wood2 = VirtualProjectileEngine.BlockObstacle(0, 1, 5, MaterialClass.WOOD_OR_FENCE, mutableOnPierce = false)
        assertTrue(
            buf.isOccludedByCurrentWorld(
                shooterEye = Vec3d(0.5, 1.5, 0.0),
                rewoundHitPoint = Vec3d(0.5, 1.5, 10.0),
                currentSolidBlocks = listOf(wood2, wood1), // unsorted order
                ammoPenetrationPower = 0.80
            ),
            "Cumulative penetration across two wood blocks (0.90) must occlude ammoPen=0.80"
        )
        assertFalse(
            buf.isOccludedByCurrentWorld(
                shooterEye = Vec3d(0.5, 1.5, 0.0),
                rewoundHitPoint = Vec3d(0.5, 1.5, 10.0),
                currentSolidBlocks = listOf(wood2, wood1),
                ammoPenetrationPower = 1.00
            ),
            "Ammo with pen 1.00 can pierce two wood blocks (0.90)"
        )
    }

    @Test
    fun `AUD-30 and AUD-67 non-pierce glass never mutates, extreme armor never throws, and zero-alloc slab matches AabbBox`() {
        val lowPenAmmo = registry.ammo("pulse_cell_std")!!.copy(penetrationPower = 0.0)
        val weapon = registry.weapon("pulse_carbine_mk1")!!
        val proj = VirtualProjectileEngine.VirtualProjectile(
            projectileId = UUID.randomUUID(),
            shooterUuid = UUID.randomUUID(),
            dimensionId = "minecraft:overworld",
            weaponKey = weapon.weaponKey,
            ammo = lowPenAmmo,
            falloff = weapon.falloff,
            origin = Vec3d(0.0, 1.5, 0.0),
            position = Vec3d(0.0, 1.5, 0.0),
            velocity = Vec3d(10.0, 0.0, 0.0)
        )
        val glass = VirtualProjectileEngine.BlockObstacle(3, 1, 0, MaterialClass.GLASS_OR_FOLIAGE, mutableOnPierce = true)
        val trace = VirtualProjectileEngine.simulateStep(proj, emptyList(), listOf(glass))
        assertEquals(1, trace.blockImpacts.size)
        assertFalse(trace.blockImpacts.single().pierced, "Zero-penetration ammo must not pierce glass")
        assertFalse(trace.blockImpacts.single().blockMutationAllowed, "Stopped projectile must not mutate block")

        // Extreme modded vanilla armor (>100) and negative toughness must not throw IllegalArgumentException
        val extremeArmorDmg = VirtualProjectileEngine.computeMitigatedDamage(
            ammo = lowPenAmmo,
            falloff = weapon.falloff,
            distanceMeters = 5.0,
            hitZone = HitZone.TORSO,
            damageScale = 1.0,
            armor = SuitArmorProfile(
                vanillaArmorPoints = 150.0,
                vanillaArmorToughness = -5.0,
                ballisticMitigation = 0.0,
                stfVelocityMitigation = 0.0
            ),
            projectileSpeedBpt = 5.0
        )
        assertTrue(extremeArmorDmg > 0.0 && extremeArmorDmg <= lowPenAmmo.baseDamage)

        // Zero-alloc raw slab matches AabbBox.intersectSegment
        val box = AabbBox(2.0, 1.0, -1.0, 3.0, 2.0, 1.0)
        val boxedT = box.intersectSegment(Vec3d(0.0, 1.5, 0.0), Vec3d(10.0, 1.5, 0.0))
        val rawT = AabbBox.intersectAabbRaw(0.0, 1.5, 0.0, 10.0, 0.0, 0.0, 2.0, 1.0, -1.0, 3.0, 2.0, 1.0)
        assertEquals(boxedT!!, rawT, 1e-9)
    }

    @Test
    fun `AUD-53 and AUD-54 fire modes, reload draw delay, wrong-slot attachment, and default registry definitions`() {
        val snap = registry.snapshot()
        assertEquals(7, snap.weaponsByKey.size, "Default snapshot must include all 7 V2 weapons")
        assertTrue(snap.weaponsByKey.containsKey("exosuit_rotary_mk1"))
        assertTrue(snap.weaponsByKey.containsKey("nano_scatter_mk1"))
        assertTrue(snap.weaponsByKey.containsKey("plasma_repeater_mk1"))
        assertEquals(999.0, snap.ammoByKey["sonic_resonator"]!!.muzzleVelocityBlocksPerTick)

        // Wrong-slot attachment rejected
        val optic = snap.attachmentsByKey["optic_holo_2x"]!!
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException::class.java) {
            WeaponAttachments(mapOf(AttachmentSlot.EMITTER to optic))
        }

        // SEMI weapon rejects held trigger until releaseTrigger()
        val semiWeapon = snap.weaponsByKey["rail_lance_mk1"]!!
        val semiStats = ComposedWeaponStats.compose(semiWeapon, WeaponAttachments.EMPTY)
        val sm = WeaponStateMachine(semiStats, initialRounds = 5)
        sm.onEquip(0L)
        assertTrue(sm.tryFire(1_000L, isTriggerHeld = false).fired)
        val heldAttempt = sm.tryFire(2_500L, isTriggerHeld = true)
        assertFalse(heldAttempt.fired)
        assertEquals("semi_trigger_reset_required", heldAttempt.reason)
        sm.releaseTrigger()
        assertTrue(sm.tryFire(2_600L, isTriggerHeld = false).fired)

        // startReload blocked while weapon draw delay has not completed
        val ammoPort = InMemoryAmmoPort(mapOf(semiWeapon.defaultAmmoKey to 10))
        val fresh = WeaponStateMachine(semiStats, initialRounds = 1)
        fresh.onEquip(10_000L)
        assertFalse(fresh.startReload(10_050L, ammoPort), "Cannot reload during draw delay")
        assertTrue(fresh.startReload(10_000L + semiStats.drawTimeMs, ammoPort), "Can reload once draw completes")
    }

    @Test
    fun `LagCompensationBuffer blocks safezone-teleport rewind bypass between interpolated samples and CombatDamageContext tracks nested hurt`() {
        val lagBuffer = LagCompensationBuffer()
        val victim = UUID.randomUUID()
        val dim = "minecraft:overworld"
        // Two close samples at t=1000 and t=1050 outside safezone
        lagBuffer.recordSample(victim, 1_000L, AabbBox(0.0, 0.0, 0.0, 0.6, 1.8, 0.6), dim)
        lagBuffer.recordSample(victim, 1_050L, AabbBox(1.0, 0.0, 0.0, 1.6, 1.8, 0.6), dim)
        // Victim teleports 200 blocks away into a safezone before t=1100
        val safezoneCurrentBox = AabbBox(200.0, 64.0, 200.0, 200.6, 65.8, 200.6)
        val rewound = lagBuffer.rewindBox(victim, nowMs = 1_100L, shooterLatencyMs = 75L, currentBox = safezoneCurrentBox, dimensionId = dim)
        assertEquals(safezoneCurrentBox, rewound, "Rewind > 16 blocks from currentBox must fall back to currentBox")

        // CombatDamageContext fast-path and nested hurtServer tracking
        assertFalse(CombatDamageContext.isBallisticDamageActive())
        val target = Any()
        var restoredCount = 0
        CombatDamageContext.withBallisticDamage(target) {
            assertTrue(CombatDamageContext.isBallisticDamageActive())
            assertTrue(CombatDamageContext.tryBeginBypassForEntity(target) { restoredCount++ })
            // Nested hurtServer on same entity must not consume or prematurely restore
            assertFalse(CombatDamageContext.isBallisticDamageActive())
            CombatDamageContext.trackNestedHurtHead(target)
            CombatDamageContext.finishBypassForEntity(target)
            assertEquals(0, restoredCount, "Inner hurtServer RETURN must not restore outer bypass")
            CombatDamageContext.finishBypassForEntity(target)
            assertEquals(1, restoredCount, "Outer hurtServer RETURN must restore exactly once")
        }
        assertEquals(1, restoredCount)
    }
}
