package prd.minecraft.suit.zone

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import prd.minecraft.suit.social.CanonicalUuidPair
import prd.minecraft.suit.social.DiplomacyStatus
import prd.minecraft.suit.social.GuildMemberSnapshot
import prd.minecraft.suit.social.GuildPermission
import prd.minecraft.suit.social.PartyManager
import prd.minecraft.suit.social.SocialIffResolver
import prd.minecraft.suit.social.SocialSnapshot
import prd.minecraft.suit.social.SocialSnapshotCache
import prd.minecraft.suit.thread.ServerSessionGuard
import java.time.Duration
import java.time.Instant
import java.util.UUID

class ZoneProtectionEngineTest {

    @Test
    fun `INV-ZONE-003 O(1) spatial chunk index resolves AABB, Cylinder, Polygon, Dimension, and virtual Mothership with zero DB IO`() {
        val socialCache = SocialSnapshotCache()
        val partyManager = PartyManager()
        val iff = SocialIffResolver(partyManager, socialCache)
        val zoneCache = ZoneSnapshotCache()
        val evaluator = ZonePolicyEvaluator(zoneCache, iff)

        val dimZone = ZoneRecord(
            zoneId = UUID.randomUUID(),
            zoneKey = "planet_alpha",
            displayName = "Planet Alpha",
            zoneType = ZoneType.DIMENSION,
            subzoneRole = null,
            parentZoneId = null,
            ownerGuildId = null,
            ownerUserUuid = null,
            dimensionId = "minecraft:overworld",
            bounds = ZoneBounds.Dimension,
            priority = 0,
            operationalState = ZoneOperationalState.SAFE_HARBOR,
            stateReason = null,
            stateExpiresAt = null,
            trespassPolicy = TrespassPolicy.ALLOW_PASS,
            trespassGraceSeconds = 0,
            evictionPoint = null
        )
        val guildId = UUID.randomUUID()
        val shipZone = ZoneRecord(
            zoneId = UUID.randomUUID(),
            zoneKey = "orion_ship",
            displayName = "Orion Carrier",
            zoneType = ZoneType.GUILD_SHIP,
            subzoneRole = null,
            parentZoneId = dimZone.zoneId,
            ownerGuildId = guildId,
            ownerUserUuid = null,
            dimensionId = "minecraft:overworld",
            bounds = ZoneBounds.Aabb3D(100, 60, 100, 150, 90, 150),
            priority = 20,
            operationalState = ZoneOperationalState.SAFE_HARBOR,
            stateReason = null,
            stateExpiresAt = null,
            trespassPolicy = TrespassPolicy.MARK_TRESPASSER,
            trespassGraceSeconds = 10,
            evictionPoint = null
        )
        val polyOutpost = ZoneRecord(
            zoneId = UUID.randomUUID(),
            zoneKey = "vega_outpost",
            displayName = "Vega Outpost",
            zoneType = ZoneType.GUILD_OUTPOST,
            subzoneRole = null,
            parentZoneId = dimZone.zoneId,
            ownerGuildId = guildId,
            ownerUserUuid = null,
            dimensionId = "minecraft:overworld",
            bounds = ZoneBounds.Polygon2DWithY(
                vertices = listOf(Point2D(200.0, 200.0), Point2D(240.0, 200.0), Point2D(240.0, 240.0), Point2D(200.0, 240.0)),
                minY = 60,
                maxY = 100
            ),
            priority = 30,
            operationalState = ZoneOperationalState.SAFE_HARBOR,
            stateReason = null,
            stateExpiresAt = null,
            trespassPolicy = TrespassPolicy.EVICT_TO_POINT,
            trespassGraceSeconds = 10,
            evictionPoint = null
        )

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
        zoneCache.publish(ZoneSnapshot.buildFromRecords(listOf(dimZone, shipZone, polyOutpost)))

        // Bind current thread as server thread to guarantee zero DB calls (INV-ZONE-003, INV-THR-001)
        ServerSessionGuard.bindServerThread(Thread.currentThread())
        try {
            // Virtual Mothership fallback active near origin
            val originZone = evaluator.primaryZoneAt("minecraft:overworld", 10.0, 70.0, 10.0)
            assertEquals("mothership_default", originZone?.zoneKey)
            assertTrue(originZone?.isVirtualFallback == true)

            // AABB ship resolves over dimension zone
            val shipHit = evaluator.primaryZoneAt("minecraft:overworld", 120.5, 70.5, 120.5)
            assertEquals("orion_ship", shipHit?.zoneKey)

            // Polygon outpost hit & miss
            assertEquals("vega_outpost", evaluator.primaryZoneAt("minecraft:overworld", 220.0, 75.0, 220.0)?.zoneKey)
            assertEquals("planet_alpha", evaluator.primaryZoneAt("minecraft:overworld", 260.0, 75.0, 220.0)?.zoneKey)

            // Wireframe sampling returns bounded points for /zone view
            assertTrue(shipZone.bounds.sampleWireframePoints(70.0).isNotEmpty())
            assertTrue(polyOutpost.bounds.sampleWireframePoints(75.0).isNotEmpty())
        } finally {
            ServerSessionGuard.clearServerThread()
        }
    }

    @Test
    fun `INV-ZONE-001 bidirectional PvP, combat-tag entry block, non-hostile NPC protection, boundary physics, and Suit policies`() {
        val socialCache = SocialSnapshotCache()
        val partyManager = PartyManager()
        val iff = SocialIffResolver(partyManager, socialCache)
        val zoneCache = ZoneSnapshotCache()
        val evaluator = ZonePolicyEvaluator(zoneCache, iff)

        val alice = UUID.randomUUID()
        val bob = UUID.randomUUID()
        val mothershipId = UUID.randomUUID()
        val mothership = ZoneRecord(
            zoneId = mothershipId,
            zoneKey = "mothership_hub",
            displayName = "Mothership Hub",
            zoneType = ZoneType.MOTHERSHIP,
            subzoneRole = null,
            parentZoneId = null,
            ownerGuildId = null,
            ownerUserUuid = null,
            dimensionId = "minecraft:overworld",
            bounds = ZoneBounds.CylinderY(0.0, 0.0, 64.0, -64, 320),
            priority = 10,
            operationalState = ZoneOperationalState.SAFE_HARBOR,
            stateReason = null,
            stateExpiresAt = null,
            trespassPolicy = TrespassPolicy.EVICT_TO_POINT,
            trespassGraceSeconds = 10,
            evictionPoint = EvictionPoint("minecraft:overworld", 80.0, 64.0, 0.0)
        )
        zoneCache.publish(
            ZoneSnapshot.buildFromRecords(
                zones = listOf(mothership),
                flagsByZone = mapOf(
                    mothershipId to mapOf(
                        ZoneFlag.SUIT_FLIGHT to FlagValue.DENY,
                        ZoneFlag.SUIT_COMBAT_MODE to FlagValue.DENY,
                        ZoneFlag.ARMORY_STATION to FlagValue.ALLOW
                    )
                )
            )
        )

        // Outside -> Inside PvP blocked
        val outToIn = evaluator.evaluateEntityDamage(
            attackerUuid = alice, victimUuid = bob,
            attackerDim = "minecraft:overworld", attackerX = 100.0, attackerY = 64.0, attackerZ = 0.0,
            victimDim = "minecraft:overworld", victimX = 10.0, victimY = 64.0, victimZ = 0.0,
            isVictimPlayer = true, isVictimNonHostile = false
        )
        assertFalse(outToIn.allowed)

        // Inside -> Outside border-camping PvP ALSO blocked!
        val inToOut = evaluator.evaluateEntityDamage(
            attackerUuid = alice, victimUuid = bob,
            attackerDim = "minecraft:overworld", attackerX = 10.0, attackerY = 64.0, attackerZ = 0.0,
            victimDim = "minecraft:overworld", victimX = 100.0, victimY = 64.0, victimZ = 0.0,
            isVictimPlayer = true, isVictimNonHostile = false
        )
        assertFalse(inToOut.allowed)

        // Non-hostile entity (villager/armor stand/pet) inside safezone protected (H-10)
        val npcHit = evaluator.evaluateEntityDamage(
            attackerUuid = alice, victimUuid = null,
            attackerDim = "minecraft:overworld", attackerX = 80.0, attackerY = 64.0, attackerZ = 0.0,
            victimDim = "minecraft:overworld", victimX = 5.0, victimY = 64.0, victimZ = 5.0,
            isVictimPlayer = false, isVictimNonHostile = true
        )
        assertFalse(npcHit.allowed)

        // Combat-tagged player denied entry into safezone
        val combatEntry = evaluator.evaluateEntry(alice, "minecraft:overworld", 10.0, 64.0, 0.0, isCombatTagged = true)
        assertInstanceOf(EntryDecision.DenyCombatTag::class.java, combatEntry)

        // Cross-boundary piston, fluid, fire, explosion, projectile, teleport all blocked (C-2)
        for (kind in listOf(
            BoundaryActionKind.PISTON,
            BoundaryActionKind.FLUID_FLOW,
            BoundaryActionKind.FIRE_SPREAD,
            BoundaryActionKind.EXPLOSION_BLOCK,
            BoundaryActionKind.PROJECTILE_ENTRY,
            BoundaryActionKind.CHORUS_PEARL_TELEPORT
        )) {
            assertFalse(
                evaluator.evaluateBoundaryCross("minecraft:overworld", 70.0, 64.0, 0.0, 60.0, 64.0, 0.0, kind).allowed,
                "Expected boundary cross $kind to be blocked"
            )
        }

        // Suit policy flags evaluated cleanly
        val suitPolicy = evaluator.evaluateSuitPolicy(alice, "minecraft:overworld", 0.0, 64.0, 0.0)
        assertFalse(suitPolicy.flightAllowed)
        assertFalse(suitPolicy.combatModeAllowed)
        assertTrue(suitPolicy.armoryStationAllowed)
    }

    @Test
    fun `INV-ZONE-002 and INV-ZONE-005 query-time lease expiry enforces WITHDRAW_ONLY and mutual landlord protection`() {
        val socialCache = SocialSnapshotCache()
        val partyManager = PartyManager()
        val iff = SocialIffResolver(partyManager, socialCache)
        val zoneCache = ZoneSnapshotCache()
        val evaluator = ZonePolicyEvaluator(zoneCache, iff)

        val guildId = UUID.randomUUID()
        val landlord = UUID.randomUUID()
        val tenant = UUID.randomUUID()
        val outsider = UUID.randomUUID()
        val roleId = UUID.randomUUID()
        val now = Instant.parse("2026-12-02T12:00:00Z")

        socialCache.publish(
            SocialSnapshot(
                guildMemberByUser = mapOf(
                    landlord to GuildMemberSnapshot(landlord, guildId, roleId, GuildPermission.ALL_MASK, isLeader = true)
                ),
                loadedAt = now
            )
        )

        val shipId = UUID.randomUUID()
        val cabinId = UUID.randomUUID()
        val ship = ZoneRecord(
            zoneId = shipId, zoneKey = "ship_a", displayName = "Ship A", zoneType = ZoneType.GUILD_SHIP,
            subzoneRole = null, parentZoneId = null, ownerGuildId = guildId, ownerUserUuid = null,
            dimensionId = "minecraft:overworld", bounds = ZoneBounds.Aabb3D(0, 0, 0, 100, 100, 100),
            priority = 20, operationalState = ZoneOperationalState.SAFE_HARBOR, stateReason = null,
            stateExpiresAt = null, trespassPolicy = TrespassPolicy.MARK_TRESPASSER, trespassGraceSeconds = 10, evictionPoint = null
        )
        val cabin = ZoneRecord(
            zoneId = cabinId, zoneKey = "ship_a_cabin1", displayName = "Cabin #1", zoneType = ZoneType.GUILD_SUBZONE,
            subzoneRole = SubzoneRole.CABIN, parentZoneId = shipId, ownerGuildId = guildId, ownerUserUuid = null,
            dimensionId = "minecraft:overworld", bounds = ZoneBounds.Aabb3D(10, 10, 10, 20, 20, 20),
            priority = 80, operationalState = ZoneOperationalState.SAFE_HARBOR, stateReason = null,
            stateExpiresAt = null, trespassPolicy = TrespassPolicy.EVICT_TO_POINT, trespassGraceSeconds = 10, evictionPoint = null
        )
        val lease = ZoneLeaseRecord(
            leaseId = UUID.randomUUID(),
            zoneId = cabinId,
            tenantUuid = tenant,
            leaseType = LeaseType.CABIN_LEASE,
            permissionsMask = ZonePermission.CABIN_LEASE_DEFAULT_MASK,
            grantedBy = landlord,
            createdAt = now.minusSeconds(3600),
            expiresAt = now.plusSeconds(60),
            graceEndsAt = now.plusSeconds(600),
            revokedAt = null,
            evictionDispatchedAt = null
        )
        zoneCache.publish(
            ZoneSnapshot.buildFromRecords(
                zones = listOf(ship, cabin),
                leasesByZone = mapOf(cabinId to listOf(lease))
            )
        )

        // 1. ACTIVE phase: tenant gets full container access & build
        assertInstanceOf(
            ContainerAccessDecision.AllowFull::class.java,
            evaluator.evaluateContainerAccess(tenant, "minecraft:overworld", 15, 15, 15, now = now)
        )
        assertTrue(evaluator.evaluateBlockPlace(tenant, "minecraft:overworld", 15, 15, 15, now = now).allowed)

        // 2. EVICTION_GRACE phase (query-time instant transition at now >= expiresAt):
        val inGrace = now.plusSeconds(120)
        assertInstanceOf(
            ContainerAccessDecision.AllowWithdrawOnly::class.java,
            evaluator.evaluateContainerAccess(tenant, "minecraft:overworld", 15, 15, 15, now = inGrace)
        )
        assertFalse(evaluator.evaluateBlockPlace(tenant, "minecraft:overworld", 15, 15, 15, now = inGrace).allowed)
        // Landlord is ALSO blocked from looting tenant's container during EVICTION_GRACE!
        assertInstanceOf(
            ContainerAccessDecision.Deny::class.java,
            evaluator.evaluateContainerAccess(landlord, "minecraft:overworld", 15, 15, 15, now = inGrace)
        )
        // Hoppers touching the grace cabin are blocked!
        assertFalse(
            evaluator.evaluateBoundaryCross("minecraft:overworld", 15.5, 15.5, 15.5, 15.5, 14.5, 15.5, BoundaryActionKind.HOPPER_TRANSFER, now = inGrace).allowed
        )

        // 3. EXPIRED phase (now >= graceEndsAt): tenant immediately loses access, landlord regains control
        val afterGrace = now.plusSeconds(600)
        assertInstanceOf(
            ContainerAccessDecision.Deny::class.java,
            evaluator.evaluateContainerAccess(tenant, "minecraft:overworld", 15, 15, 15, now = afterGrace)
        )
        assertInstanceOf(
            ContainerAccessDecision.AllowFull::class.java,
            evaluator.evaluateContainerAccess(landlord, "minecraft:overworld", 15, 15, 15, now = afterGrace)
        )
        assertInstanceOf(
            ContainerAccessDecision.Deny::class.java,
            evaluator.evaluateContainerAccess(outsider, "minecraft:overworld", 15, 15, 15, now = afterGrace)
        )
    }

    @Test
    fun `INV-ZONE-004 Shield Timer handles UTC midnight wrap and 48h pending delay, and BREACHED preserves hull while opening breachables and containers`() {
        val schedule = ZoneShieldScheduleRecord(
            zoneId = UUID.randomUUID(),
            activeDayMask = ZoneShieldEvaluator.dayOfWeekBit(java.time.DayOfWeek.WEDNESDAY),
            activeStartMinuteUtc = 23 * 60, // 23:00 UTC Wednesday
            activeDurationMinutes = 120,    // wraps to 01:00 UTC Thursday!
            pendingDayMask = ZoneShieldEvaluator.dayOfWeekBit(java.time.DayOfWeek.FRIDAY),
            pendingStartMinuteUtc = 12 * 60,
            pendingDurationMinutes = 60,
            pendingEffectiveAt = Instant.parse("2026-12-04T10:00:00Z"),
            warGraceHours = 24
        )

        // 2026-12-02 is Wednesday
        assertFalse(ZoneShieldEvaluator.isInsideVulnerabilityWindow(schedule, Instant.parse("2026-12-02T22:59:00Z")))
        assertTrue(ZoneShieldEvaluator.isInsideVulnerabilityWindow(schedule, Instant.parse("2026-12-02T23:30:00Z")))
        assertTrue(ZoneShieldEvaluator.isInsideVulnerabilityWindow(schedule, Instant.parse("2026-12-03T00:45:00Z")))
        assertFalse(ZoneShieldEvaluator.isInsideVulnerabilityWindow(schedule, Instant.parse("2026-12-03T01:00:00Z")))

        // After 48h pendingEffectiveAt (Friday 2026-12-04T10:00Z), new Friday 12:00..13:00 window activates
        assertTrue(ZoneShieldEvaluator.isInsideVulnerabilityWindow(schedule, Instant.parse("2026-12-04T12:30:00Z")))

        // Hull-preserving BREACHED evaluation
        val socialCache = SocialSnapshotCache()
        val partyManager = PartyManager()
        val iff = SocialIffResolver(partyManager, socialCache)
        val zoneCache = ZoneSnapshotCache()
        val evaluator = ZonePolicyEvaluator(zoneCache, iff)

        val defenderGuild = UUID.randomUUID()
        val raider = UUID.randomUUID()
        val shipId = UUID.randomUUID()
        val moduleBayId = UUID.randomUUID()
        val breachedShip = ZoneRecord(
            zoneId = shipId, zoneKey = "warship", displayName = "Warship", zoneType = ZoneType.GUILD_SHIP,
            subzoneRole = null, parentZoneId = null, ownerGuildId = defenderGuild, ownerUserUuid = null,
            dimensionId = "minecraft:overworld", bounds = ZoneBounds.Aabb3D(0, 0, 0, 60, 40, 60),
            priority = 20, operationalState = ZoneOperationalState.BREACHED, stateReason = ZoneStateReason.WAR_SHIELD_TIMER,
            stateExpiresAt = null, trespassPolicy = TrespassPolicy.MARK_TRESPASSER, trespassGraceSeconds = 10, evictionPoint = null
        )
        val moduleBay = ZoneRecord(
            zoneId = moduleBayId, zoneKey = "warship_bay", displayName = "Engine Bay", zoneType = ZoneType.GUILD_SUBZONE,
            subzoneRole = SubzoneRole.MODULE_BAY, parentZoneId = shipId, ownerGuildId = defenderGuild, ownerUserUuid = null,
            dimensionId = "minecraft:overworld", bounds = ZoneBounds.Aabb3D(20, 5, 20, 30, 15, 30),
            priority = 80, operationalState = ZoneOperationalState.SAFE_HARBOR, stateReason = null,
            stateExpiresAt = null, trespassPolicy = TrespassPolicy.MARK_TRESPASSER, trespassGraceSeconds = 10, evictionPoint = null
        )
        zoneCache.publish(ZoneSnapshot.buildFromRecords(listOf(breachedShip, moduleBay)))

        // Raider CANNOT break structural hull blocks outside MODULE_BAY
        assertFalse(evaluator.evaluateBlockBreak(raider, "minecraft:overworld", 5, 5, 5, isBreachableBlock = false).allowed)
        // Raider CAN break breachable blocks (glass/doors/wood) and ANY block inside MODULE_BAY, and open containers
        assertTrue(evaluator.evaluateBlockBreak(raider, "minecraft:overworld", 5, 5, 5, isBreachableBlock = true).allowed)
        assertTrue(evaluator.evaluateBlockBreak(raider, "minecraft:overworld", 25, 10, 25, isBreachableBlock = false).allowed)
        assertInstanceOf(
            ContainerAccessDecision.AllowFull::class.java,
            evaluator.evaluateContainerAccess(raider, "minecraft:overworld", 5, 5, 5)
        )
    }

    @Test
    fun `ZoneBounds containment and sibling overlap geometry checks are accurate`() {
        val parent = ZoneBounds.Aabb3D(0, 0, 0, 100, 100, 100)
        val inside = ZoneBounds.Aabb3D(10, 10, 10, 30, 30, 30)
        val outside = ZoneBounds.Aabb3D(90, 10, 10, 110, 30, 30)
        val siblingOverlap = ZoneBounds.Aabb3D(25, 10, 10, 45, 30, 30)
        val siblingDisjoint = ZoneBounds.Aabb3D(31, 10, 10, 50, 30, 30)

        assertTrue(parent.fullyContains(inside))
        assertFalse(parent.fullyContains(outside))
        assertTrue(inside.overlaps(siblingOverlap))
        assertFalse(inside.overlaps(siblingDisjoint))

        // Concave U-shaped polygon: all 4 corners of bridgeRect are inside the left/right arms,
        // yet the concave notch cuts strictly through the rectangle interior -> must return false!
        val concaveU = ZoneBounds.Polygon2DWithY(
            vertices = listOf(
                Point2D(0.0, 0.0),
                Point2D(100.0, 0.0),
                Point2D(100.0, 100.0),
                Point2D(70.0, 100.0),
                Point2D(70.0, 30.0),
                Point2D(30.0, 30.0),
                Point2D(30.0, 100.0),
                Point2D(0.0, 100.0)
            ),
            minY = 0,
            maxY = 100
        )
        val bridgeRect = ZoneBounds.Aabb3D(10, 10, 50, 89, 50, 89)
        assertFalse(concaveU.fullyContains(bridgeRect), "Concave polygon notch crossing AABB interior must be rejected")

        val safeArmRect = ZoneBounds.Aabb3D(5, 10, 10, 24, 50, 89)
        assertTrue(concaveU.fullyContains(safeArmRect), "AABB strictly inside one arm of concave polygon must be accepted")
    }

    @Test
    fun `ZoneShieldEvaluator remainingVulnerabilityDuration returns exact bounded duration including UTC midnight wrap`() {
        val schedule = ZoneShieldScheduleRecord(
            zoneId = UUID.randomUUID(),
            activeDayMask = ZoneShieldEvaluator.dayOfWeekBit(java.time.DayOfWeek.WEDNESDAY),
            activeStartMinuteUtc = 23 * 60, // 23:00 UTC Wed
            activeDurationMinutes = 120,    // 23:00 Wed .. 01:00 Thu
            pendingDayMask = null,
            pendingStartMinuteUtc = null,
            pendingDurationMinutes = null,
            pendingEffectiveAt = null,
            warGraceHours = 24
        )
        // 23:30 UTC Wed -> 90 minutes remaining
        assertEquals(
            Duration.ofMinutes(90),
            ZoneShieldEvaluator.remainingVulnerabilityDuration(schedule, Instant.parse("2026-12-02T23:30:00Z"))
        )
        // 00:45 UTC Thu (post-midnight spillover) -> 15 minutes remaining
        assertEquals(
            Duration.ofMinutes(15),
            ZoneShieldEvaluator.remainingVulnerabilityDuration(schedule, Instant.parse("2026-12-03T00:45:00Z"))
        )
        // Outside window -> null
        assertEquals(
            null,
            ZoneShieldEvaluator.remainingVulnerabilityDuration(schedule, Instant.parse("2026-12-03T01:00:00Z"))
        )
    }
}
