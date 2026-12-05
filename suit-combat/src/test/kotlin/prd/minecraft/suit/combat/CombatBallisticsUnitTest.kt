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

        // Complete tactical reload -> loads up to magazineCapacity + 1 (chamber +1 = 43)
        assertTrue(sm.startReload(3_000L, ammoPort))
        assertEquals(0, sm.tickReload(3_000L + stats.tacticalReloadMs - 1L, ammoPort))
        val loaded = sm.tickReload(3_000L + stats.tacticalReloadMs, ammoPort)
        assertEquals(34, loaded) // 9 + 34 = 43
        assertEquals(43, sm.roundsInMagazine)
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
}
