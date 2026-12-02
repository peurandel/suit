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

        // Combat-tagged player denied crossing border FROM outside into safezone
        val combatEntry = evaluator.evaluateEntry(alice, "minecraft:overworld", 10.0, 64.0, 0.0, isPvpCombatTagged = true)
        assertInstanceOf(EntryDecision.DenyCombatTag::class.java, combatEntry)
        // Player ALREADY inside safezone is NEVER evicted even if PvP combat-tagged (C-3)
        val alreadyInside = evaluator.evaluateEntry(
            alice, "minecraft:overworld", 10.0, 64.0, 0.0,
            isPvpCombatTagged = true,
            wasAlreadyInsideZoneId = mothershipId
        )
        assertInstanceOf(EntryDecision.Allow::class.java, alreadyInside)

        // Cross-boundary piston, dispenser, fluid, fire, explosion, projectile, teleport all blocked (C-2, C-4)
        for (kind in listOf(
            BoundaryActionKind.PISTON,
            BoundaryActionKind.DISPENSER,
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

    @Test
    fun `Protoss Plasma Shield combat engine, asymmetric bunker defense, lock-in CQB, and weapon-tier multipliers`() {
        val socialCache = SocialSnapshotCache()
        val iff = SocialIffResolver(PartyManager(), socialCache)
        val zoneCache = ZoneSnapshotCache()
        val engine = ZoneShieldCombatEngine(zoneCache)
        zoneCache.addPublishListener { engine.syncFromSnapshot(it) }
        val evaluator = ZonePolicyEvaluator(zoneCache, iff)

        val guildId = UUID.randomUUID()
        val defender = UUID.randomUUID()
        val raider = UUID.randomUUID()
        val outsider = UUID.randomUUID()
        val roleId = UUID.randomUUID()
        val now = Instant.parse("2026-12-02T12:00:00Z")

        socialCache.publish(
            SocialSnapshot(
                guildMemberByUser = mapOf(
                    defender to GuildMemberSnapshot(defender, guildId, roleId, GuildPermission.ALL_MASK, isLeader = true)
                ),
                loadedAt = now
            )
        )

        val shipId = UUID.randomUUID()
        val cabinId = UUID.randomUUID()
        val mothershipId = UUID.randomUUID()
        val ship = ZoneRecord(
            zoneId = shipId, zoneKey = "protoss_carrier", displayName = "Protoss Carrier", zoneType = ZoneType.GUILD_SHIP,
            subzoneRole = null, parentZoneId = null, ownerGuildId = guildId, ownerUserUuid = null,
            dimensionId = "minecraft:overworld", bounds = ZoneBounds.Aabb3D(0, 0, 0, 100, 100, 100),
            priority = 20, operationalState = ZoneOperationalState.SHIELD_ENGAGED, stateReason = ZoneStateReason.WAR_SHIELD_TIMER,
            stateExpiresAt = now.plusSeconds(3600), trespassPolicy = TrespassPolicy.MARK_TRESPASSER, trespassGraceSeconds = 10, evictionPoint = null
        )
        val cabin = ZoneRecord(
            zoneId = cabinId, zoneKey = "protoss_cabin", displayName = "Bridge Cabin", zoneType = ZoneType.GUILD_SUBZONE,
            subzoneRole = SubzoneRole.CABIN, parentZoneId = shipId, ownerGuildId = guildId, ownerUserUuid = null,
            dimensionId = "minecraft:overworld", bounds = ZoneBounds.Aabb3D(10, 10, 10, 30, 30, 30),
            priority = 80, operationalState = ZoneOperationalState.SAFE_HARBOR, stateReason = null,
            stateExpiresAt = null, trespassPolicy = TrespassPolicy.MARK_TRESPASSER, trespassGraceSeconds = 10, evictionPoint = null
        )
        val mothership = ZoneRecord(
            zoneId = mothershipId, zoneKey = "invuln_ms", displayName = "Mothership", zoneType = ZoneType.MOTHERSHIP,
            subzoneRole = null, parentZoneId = null, ownerGuildId = null, ownerUserUuid = null,
            dimensionId = "minecraft:overworld", bounds = ZoneBounds.Aabb3D(500, 0, 500, 600, 100, 600),
            priority = 10, operationalState = ZoneOperationalState.SHIELD_ENGAGED, stateReason = ZoneStateReason.ADMIN_OVERRIDE,
            stateExpiresAt = now.plusSeconds(3600), trespassPolicy = TrespassPolicy.EVICT_TO_POINT, trespassGraceSeconds = 10, evictionPoint = null
        )

        val shipSchedule = ZoneShieldScheduleRecord(
            zoneId = shipId, activeDayMask = 127, activeStartMinuteUtc = 720, activeDurationMinutes = 120,
            pendingDayMask = null, pendingStartMinuteUtc = null, pendingDurationMinutes = null, pendingEffectiveAt = null,
            warGraceHours = 24, shieldMaxHp = 100L, shieldHp = 100L, shieldRebootLockedUntil = null, shieldInvulnerable = false
        )
        val msSchedule = ZoneShieldScheduleRecord(
            zoneId = mothershipId, activeDayMask = 127, activeStartMinuteUtc = 720, activeDurationMinutes = 120,
            pendingDayMask = null, pendingStartMinuteUtc = null, pendingDurationMinutes = null, pendingEffectiveAt = null,
            warGraceHours = 24, shieldMaxHp = 50_000L, shieldHp = 50_000L, shieldRebootLockedUntil = null, shieldInvulnerable = true
        )
        zoneCache.publish(
            ZoneSnapshot.buildFromRecords(
                zones = listOf(ship, cabin, mothership),
                shieldSchedules = mapOf(shipId to shipSchedule, mothershipId to msSchedule)
            )
        )

        // 1. Subzone inherits SHIELD_ENGAGED from parent ship
        assertEquals(ZoneOperationalState.SHIELD_ENGAGED, evaluator.effectiveOperationalState(cabin, zoneCache.snapshot(), now))

        // 2. Asymmetric Bunker Defense: authorized defender inside SHIELD_ENGAGED CAN fire outward!
        val bunkerOut = evaluator.evaluateEntityDamage(
            attackerUuid = defender, victimUuid = outsider,
            attackerDim = "minecraft:overworld", attackerX = 15.0, attackerY = 15.0, attackerZ = 15.0,
            victimDim = "minecraft:overworld", victimX = 150.0, victimY = 15.0, victimZ = 15.0,
            isVictimPlayer = true, isVictimNonHostile = false, now = now
        )
        assertTrue(bunkerOut.allowed, "Authorized defender inside SHIELD_ENGAGED must be able to fire outward")

        // 3. Unauthorized trapped raider inside SHIELD_ENGAGED CANNOT fire outward!
        val raiderOut = evaluator.evaluateEntityDamage(
            attackerUuid = raider, victimUuid = outsider,
            attackerDim = "minecraft:overworld", attackerX = 15.0, attackerY = 15.0, attackerZ = 15.0,
            victimDim = "minecraft:overworld", victimX = 150.0, victimY = 15.0, victimZ = 15.0,
            isVictimPlayer = true, isVictimNonHostile = false, now = now
        )
        assertFalse(raiderOut.allowed)

        // 4. Outside -> Inside attack is absorbed by the Protoss Plasma Shield ("shield_absorbed")
        val outToIn = evaluator.evaluateEntityDamage(
            attackerUuid = outsider, victimUuid = defender,
            attackerDim = "minecraft:overworld", attackerX = 150.0, attackerY = 15.0, attackerZ = 15.0,
            victimDim = "minecraft:overworld", victimX = 15.0, victimY = 15.0, victimZ = 15.0,
            isVictimPlayer = true, isVictimNonHostile = false, now = now
        )
        assertFalse(outToIn.allowed)
        assertEquals("shield_absorbed", outToIn.reason)

        // 5. Lock-in CQB: trapped raider & defender BOTH inside same shield dome fight freely!
        val cqbHit = evaluator.evaluateEntityDamage(
            attackerUuid = raider, victimUuid = defender,
            attackerDim = "minecraft:overworld", attackerX = 50.0, attackerY = 15.0, attackerZ = 50.0,
            victimDim = "minecraft:overworld", victimX = 15.0, victimY = 15.0, victimZ = 15.0,
            isVictimPlayer = true, isVictimNonHostile = false, now = now
        )
        assertTrue(cqbHit.allowed, "Inside <-> Inside CQB within same shield dome must be allowed")

        // 6. Lock-in Entry: enemy already inside dome stays inside; outside reinforcement is blocked at the dome!
        assertInstanceOf(
            EntryDecision.Allow::class.java,
            evaluator.evaluateEntry(raider, "minecraft:overworld", 15.0, 15.0, 15.0, isPvpCombatTagged = true, now = now, wasAlreadyInsideZoneId = shipId)
        )
        assertInstanceOf(
            EntryDecision.DenyUnauthorized::class.java,
            evaluator.evaluateEntry(outsider, "minecraft:overworld", 15.0, 15.0, 15.0, isPvpCombatTagged = false, now = now, wasAlreadyInsideZoneId = null)
        )

        // 7. SF Weapon-Tier Multipliers & Single-Shot Collapse
        assertEquals(25L, ZoneShieldEvaluator.effectiveShieldDamage(10.0, ZoneShieldDamageKind.SIEGE_EXPLOSION)) // 2.5x
        assertEquals(20L, ZoneShieldEvaluator.effectiveShieldDamage(10.0, ZoneShieldDamageKind.SUIT_WEAPON))     // 2.0x
        assertEquals(20L, ZoneShieldEvaluator.effectiveShieldDamage(10.0, ZoneShieldDamageKind.BALLISTIC_HEAVY)) // 2.0x
        assertEquals(10L, ZoneShieldEvaluator.effectiveShieldDamage(10.0, ZoneShieldDamageKind.BALLISTIC_LIGHT)) // 1.0x
        assertEquals(4L, ZoneShieldEvaluator.effectiveShieldDamage(10.0, ZoneShieldDamageKind.VANILLA_PROJECTILE)) // 0.35x -> 3.5 -> 4
        assertEquals(2L, ZoneShieldEvaluator.effectiveShieldDamage(10.0, ZoneShieldDamageKind.MELEE_OR_BLOCK))   // 0.2x

        // Strike cabin -> resolves up to ship root dome!
        val hit1 = engine.absorbHostileHit(cabin, 20.0, ZoneShieldDamageKind.SUIT_WEAPON, evaluator, now) // 40 dmg -> 60 HP left
        assertTrue(hit1.absorbed)
        assertEquals(shipId, hit1.zone?.zoneId)
        assertEquals(40L, hit1.damageDealt)
        assertEquals(60L, hit1.remainingHp)
        assertFalse(hit1.collapsedToBreached)

        val dirty = engine.drainDirtyCheckpoints()
        assertEquals(60L, dirty[shipId])
        assertTrue(engine.drainDirtyCheckpoints().isEmpty())

        // Finishing blow -> 0 HP & collapsedToBreached = true ONCE!
        val hit2 = engine.absorbHostileHit(ship, 30.0, ZoneShieldDamageKind.SIEGE_EXPLOSION, evaluator, now) // 75 dmg -> 0 HP
        assertEquals(0L, hit2.remainingHp)
        assertTrue(hit2.collapsedToBreached)
        // Follow-up hit at 0 HP must NOT re-trigger collapse!
        val hit3 = engine.absorbHostileHit(ship, 10.0, ZoneShieldDamageKind.SUIT_WEAPON, evaluator, now)
        assertFalse(hit3.collapsedToBreached)

        // Invulnerable Mothership absorbs with 0 damage dealt and never collapses
        val msHit = engine.absorbHostileHit(mothership, 1000.0, ZoneShieldDamageKind.SIEGE_EXPLOSION, evaluator, now)
        assertTrue(msHit.absorbed)
        assertEquals(0L, msHit.damageDealt)
        assertEquals(50_000L, msHit.remainingHp)
        assertFalse(msHit.collapsedToBreached)
    }

    @Test
    fun `2nd-pass hardening fixes RESTRICTED parent ship transit, MODULE_BAY BREACHED priority over grace lease, and exact trespass zone match`() {
        val socialCache = SocialSnapshotCache()
        val iff = SocialIffResolver(PartyManager(), socialCache)
        val zoneCache = ZoneSnapshotCache()
        val evaluator = ZonePolicyEvaluator(zoneCache, iff)

        val guildId = UUID.randomUUID()
        val tenant = UUID.randomUUID()
        val raider = UUID.randomUUID()
        val victim = UUID.randomUUID()
        val now = Instant.parse("2026-12-02T12:00:00Z")

        val restrictedShipId = UUID.randomUUID()
        val cabinId = UUID.randomUUID()
        val breachedShipId = UUID.randomUUID()
        val moduleBayId = UUID.randomUUID()
        val otherSafezoneId = UUID.randomUUID()

        val restrictedShip = ZoneRecord(
            zoneId = restrictedShipId, zoneKey = "vip_carrier", displayName = "VIP Carrier", zoneType = ZoneType.GUILD_SHIP,
            subzoneRole = null, parentZoneId = null, ownerGuildId = guildId, ownerUserUuid = null,
            dimensionId = "minecraft:overworld", bounds = ZoneBounds.Aabb3D(0, 0, 0, 80, 80, 80),
            priority = 20, operationalState = ZoneOperationalState.RESTRICTED, stateReason = ZoneStateReason.MANUAL,
            stateExpiresAt = null, trespassPolicy = TrespassPolicy.EVICT_TO_POINT, trespassGraceSeconds = 10, evictionPoint = null
        )
        val cabin = ZoneRecord(
            zoneId = cabinId, zoneKey = "vip_cabin", displayName = "VIP Cabin", zoneType = ZoneType.GUILD_SUBZONE,
            subzoneRole = SubzoneRole.CABIN, parentZoneId = restrictedShipId, ownerGuildId = guildId, ownerUserUuid = null,
            dimensionId = "minecraft:overworld", bounds = ZoneBounds.Aabb3D(20, 10, 20, 30, 20, 30),
            priority = 80, operationalState = ZoneOperationalState.SAFE_HARBOR, stateReason = null,
            stateExpiresAt = null, trespassPolicy = TrespassPolicy.EVICT_TO_POINT, trespassGraceSeconds = 10, evictionPoint = null
        )
        val breachedShip = ZoneRecord(
            zoneId = breachedShipId, zoneKey = "siege_ship", displayName = "Siege Ship", zoneType = ZoneType.GUILD_SHIP,
            subzoneRole = null, parentZoneId = null, ownerGuildId = guildId, ownerUserUuid = null,
            dimensionId = "minecraft:overworld", bounds = ZoneBounds.Aabb3D(200, 0, 200, 280, 80, 280),
            priority = 20, operationalState = ZoneOperationalState.BREACHED, stateReason = ZoneStateReason.WAR_SHIELD_TIMER,
            stateExpiresAt = now.plusSeconds(3600), trespassPolicy = TrespassPolicy.MARK_TRESPASSER, trespassGraceSeconds = 10, evictionPoint = null
        )
        val moduleBay = ZoneRecord(
            zoneId = moduleBayId, zoneKey = "siege_bay", displayName = "Engine Bay", zoneType = ZoneType.GUILD_SUBZONE,
            subzoneRole = SubzoneRole.MODULE_BAY, parentZoneId = breachedShipId, ownerGuildId = guildId, ownerUserUuid = null,
            dimensionId = "minecraft:overworld", bounds = ZoneBounds.Aabb3D(220, 10, 220, 240, 30, 240),
            priority = 80, operationalState = ZoneOperationalState.SAFE_HARBOR, stateReason = null,
            stateExpiresAt = null, trespassPolicy = TrespassPolicy.MARK_TRESPASSER, trespassGraceSeconds = 10, evictionPoint = null
        )
        val otherSafezone = ZoneRecord(
            zoneId = otherSafezoneId, zoneKey = "safe_plaza", displayName = "Safe Plaza", zoneType = ZoneType.ADMIN_PUBLIC,
            subzoneRole = null, parentZoneId = null, ownerGuildId = null, ownerUserUuid = null,
            dimensionId = "minecraft:overworld", bounds = ZoneBounds.Aabb3D(400, 0, 400, 460, 80, 460),
            priority = 10, operationalState = ZoneOperationalState.SAFE_HARBOR, stateReason = null,
            stateExpiresAt = null, trespassPolicy = TrespassPolicy.ALLOW_PASS, trespassGraceSeconds = 0, evictionPoint = null
        )

        val cabinGraceLease = ZoneLeaseRecord(
            leaseId = UUID.randomUUID(), zoneId = cabinId, tenantUuid = tenant, leaseType = LeaseType.CABIN_LEASE,
            permissionsMask = ZonePermission.CABIN_LEASE_DEFAULT_MASK, grantedBy = null,
            createdAt = now.minusSeconds(7200), expiresAt = now.minusSeconds(60), graceEndsAt = now.plusSeconds(3600),
            revokedAt = null, evictionDispatchedAt = null
        )
        // Simulated legacy/planted grace lease inside MODULE_BAY must NEVER make MODULE_BAY invulnerable during BREACHED!
        val plantedBayLease = ZoneLeaseRecord(
            leaseId = UUID.randomUUID(), zoneId = moduleBayId, tenantUuid = tenant, leaseType = LeaseType.CABIN_LEASE,
            permissionsMask = ZonePermission.CABIN_LEASE_DEFAULT_MASK, grantedBy = null,
            createdAt = now.minusSeconds(7200), expiresAt = now.minusSeconds(60), graceEndsAt = now.plusSeconds(3600),
            revokedAt = null, evictionDispatchedAt = null
        )

        zoneCache.publish(
            ZoneSnapshot.buildFromRecords(
                zones = listOf(restrictedShip, cabin, breachedShip, moduleBay, otherSafezone),
                leasesByZone = mapOf(cabinId to listOf(cabinGraceLease), moduleBayId to listOf(plantedBayLease))
            )
        )

        // 1. Child cabin tenant in EVICTION_GRACE can walk through RESTRICTED parent ship hallway to reach their cabin!
        assertInstanceOf(
            EntryDecision.Allow::class.java,
            evaluator.evaluateEntry(tenant, "minecraft:overworld", 5.0, 15.0, 5.0, isPvpCombatTagged = false, now = now)
        )
        assertInstanceOf(
            EntryDecision.DenyUnauthorized::class.java,
            evaluator.evaluateEntry(raider, "minecraft:overworld", 5.0, 15.0, 5.0, isPvpCombatTagged = false, now = now)
        )

        // 2. BREACHED MODULE_BAY allows breaking blocks even if a grace lease exists on that subzone (High #6)
        assertTrue(
            evaluator.evaluateBlockBreak(raider, "minecraft:overworld", 225, 15, 225, isBreachableBlock = false, now = now).allowed
        )

        // 3. Trespasser marked in restrictedShip is NOT attackable inside an unrelated SAFE_HARBOR zone (High #9)
        val crossZoneAttack = evaluator.evaluateEntityDamage(
            attackerUuid = raider, victimUuid = victim,
            attackerDim = "minecraft:overworld", attackerX = 420.0, attackerY = 15.0, attackerZ = 420.0,
            victimDim = "minecraft:overworld", victimX = 425.0, victimY = 15.0, victimZ = 425.0,
            isVictimPlayer = true, isVictimNonHostile = false,
            victimTrespassZoneId = restrictedShipId,
            now = now
        )
        assertFalse(crossZoneAttack.allowed, "Trespasser mark from Zone A must never permit PvP inside Zone B")
    }
}
