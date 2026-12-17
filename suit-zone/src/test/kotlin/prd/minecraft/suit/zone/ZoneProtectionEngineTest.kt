package prd.minecraft.suit.zone

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import prd.minecraft.suit.social.ActiveMercenaryWindow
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

    @Test
    fun `VirtualMothershipFallback protects non-hostile entities by default`() {
        val iff = SocialIffResolver(PartyManager(), SocialSnapshotCache())
        val zoneCache = ZoneSnapshotCache()
        val evaluator = ZonePolicyEvaluator(zoneCache, iff)
        val fallback = VirtualMothershipFallback(
            enabled = true,
            dimensionId = "minecraft:overworld",
            centerX = 0.0,
            centerZ = 0.0,
            radius = 64.0,
            protectBlocks = true
        )
        zoneCache.setVirtualMothershipProvider { fallback }
        zoneCache.publish(ZoneSnapshot())

        val snap = zoneCache.snapshot()
        val virtualZone = evaluator.primaryZoneAt("minecraft:overworld", 10.0, 70.0, 10.0)!!
        assertTrue(virtualZone.isVirtualFallback)
        assertEquals(FlagValue.ALLOW, snap.flagOf(virtualZone, ZoneFlag.NON_HOSTILE_ENTITY_PROTECT, fallback))
        assertTrue(evaluator.resolveFlag(virtualZone, ZoneFlag.NON_HOSTILE_ENTITY_PROTECT, snap))

        val player = UUID.randomUUID()
        val decision = evaluator.evaluateEntityDamage(
            attackerUuid = player,
            victimUuid = null,
            attackerDim = "minecraft:overworld",
            attackerX = 8.0,
            attackerY = 70.0,
            attackerZ = 8.0,
            victimDim = "minecraft:overworld",
            victimX = 10.0,
            victimY = 70.0,
            victimZ = 10.0,
            isVictimPlayer = false,
            isVictimNonHostile = true,
            isAdminBypass = false
        )
        assertFalse(decision.allowed, "Non-OP player must not kill villagers/pets/armor stands in virtual Mothership")
    }

    @Test
    fun `INV-ZONE-005 DUEL-collapsed BREACHED never unlocks exclusive leases, looting, hoppers, or non-hostile entities`() {
        val now = Instant.parse("2026-12-06T12:00:00Z")
        val guildId = UUID.randomUUID()
        val landlord = UUID.randomUUID()
        val tenantActive = UUID.randomUUID()
        val tenantGrace = UUID.randomUUID()
        val outsider = UUID.randomUUID()

        val socialCache = SocialSnapshotCache()
        socialCache.publish(
            SocialSnapshot(
                guildMemberByUser = mapOf(
                    landlord to GuildMemberSnapshot(landlord, guildId, UUID.randomUUID(), GuildPermission.ALL_MASK, isLeader = true)
                )
            )
        )
        val iff = SocialIffResolver(PartyManager(), socialCache)
        val zoneCache = ZoneSnapshotCache()
        val evaluator = ZonePolicyEvaluator(zoneCache, iff)

        val duelShipId = UUID.randomUUID()
        val activeCabinId = UUID.randomUUID()
        val graceCabinId = UUID.randomUUID()
        val duelModuleBayId = UUID.randomUUID()
        val siegeShipId = UUID.randomUUID()
        val siegeCabinId = UUID.randomUUID()

        val duelShip = ZoneRecord(
            zoneId = duelShipId, zoneKey = "duel_ship", displayName = "Duel Ship",
            zoneType = ZoneType.GUILD_SHIP, subzoneRole = null, parentZoneId = null,
            ownerGuildId = guildId, ownerUserUuid = null, dimensionId = "minecraft:overworld",
            bounds = ZoneBounds.Aabb3D(0, 0, 0, 100, 100, 100), priority = 20,
            operationalState = ZoneOperationalState.BREACHED, stateReason = ZoneStateReason.DUEL,
            stateExpiresAt = now.plusSeconds(1800), trespassPolicy = TrespassPolicy.ALLOW_PASS,
            trespassGraceSeconds = 0, evictionPoint = null
        )
        val activeCabin = ZoneRecord(
            zoneId = activeCabinId, zoneKey = "duel_cabin_active", displayName = "Active Cabin",
            zoneType = ZoneType.GUILD_SUBZONE, subzoneRole = SubzoneRole.CABIN, parentZoneId = duelShipId,
            ownerGuildId = guildId, ownerUserUuid = null, dimensionId = "minecraft:overworld",
            bounds = ZoneBounds.Aabb3D(10, 10, 10, 20, 20, 20), priority = 30,
            operationalState = ZoneOperationalState.SAFE_HARBOR, stateReason = null,
            stateExpiresAt = null, trespassPolicy = TrespassPolicy.ALLOW_PASS,
            trespassGraceSeconds = 0, evictionPoint = null
        )
        val graceCabin = ZoneRecord(
            zoneId = graceCabinId, zoneKey = "duel_cabin_grace", displayName = "Grace Cabin",
            zoneType = ZoneType.GUILD_SUBZONE, subzoneRole = SubzoneRole.CABIN, parentZoneId = duelShipId,
            ownerGuildId = guildId, ownerUserUuid = null, dimensionId = "minecraft:overworld",
            bounds = ZoneBounds.Aabb3D(30, 10, 30, 40, 20, 40), priority = 30,
            operationalState = ZoneOperationalState.SAFE_HARBOR, stateReason = null,
            stateExpiresAt = null, trespassPolicy = TrespassPolicy.ALLOW_PASS,
            trespassGraceSeconds = 0, evictionPoint = null
        )
        val duelModuleBay = ZoneRecord(
            zoneId = duelModuleBayId, zoneKey = "duel_module_bay", displayName = "Duel Module Bay",
            zoneType = ZoneType.GUILD_SUBZONE, subzoneRole = SubzoneRole.MODULE_BAY, parentZoneId = duelShipId,
            ownerGuildId = guildId, ownerUserUuid = null, dimensionId = "minecraft:overworld",
            bounds = ZoneBounds.Aabb3D(60, 10, 60, 70, 20, 70), priority = 30,
            operationalState = ZoneOperationalState.SAFE_HARBOR, stateReason = null,
            stateExpiresAt = null, trespassPolicy = TrespassPolicy.ALLOW_PASS,
            trespassGraceSeconds = 0, evictionPoint = null
        )
        val siegeShip = duelShip.copy(
            zoneId = siegeShipId, zoneKey = "siege_ship", displayName = "Siege Ship",
            bounds = ZoneBounds.Aabb3D(200, 0, 200, 300, 100, 300),
            stateReason = ZoneStateReason.WAR_SHIELD_TIMER
        )
        val siegeCabin = activeCabin.copy(
            zoneId = siegeCabinId, zoneKey = "siege_cabin", parentZoneId = siegeShipId,
            bounds = ZoneBounds.Aabb3D(210, 10, 210, 220, 20, 220)
        )

        val activeLease = ZoneLeaseRecord(
            leaseId = UUID.randomUUID(), zoneId = activeCabinId, tenantUuid = tenantActive,
            leaseType = LeaseType.CABIN_LEASE, permissionsMask = ZonePermission.CABIN_LEASE_DEFAULT_MASK,
            grantedBy = landlord, createdAt = now.minusSeconds(3600), expiresAt = now.plusSeconds(3600),
            graceEndsAt = now.plusSeconds(7200), revokedAt = null, evictionDispatchedAt = null
        )
        val graceLease = ZoneLeaseRecord(
            leaseId = UUID.randomUUID(), zoneId = graceCabinId, tenantUuid = tenantGrace,
            leaseType = LeaseType.CABIN_LEASE, permissionsMask = ZonePermission.CABIN_LEASE_DEFAULT_MASK,
            grantedBy = landlord, createdAt = now.minusSeconds(7200), expiresAt = now.minusSeconds(60),
            graceEndsAt = now.plusSeconds(3600), revokedAt = null, evictionDispatchedAt = null
        )
        val siegeLease = activeLease.copy(leaseId = UUID.randomUUID(), zoneId = siegeCabinId)

        val snap = ZoneSnapshot.buildFromRecords(
            zones = listOf(duelShip, activeCabin, graceCabin, duelModuleBay, siegeShip, siegeCabin),
            leasesByZone = mapOf(
                activeCabinId to listOf(activeLease),
                graceCabinId to listOf(graceLease),
                siegeCabinId to listOf(siegeLease)
            )
        )
        zoneCache.publish(snap)

        assertFalse(evaluator.isTrueSiegeBreached(activeCabin, snap, now))
        assertTrue(evaluator.isTrueSiegeBreached(siegeCabin, snap, now))

        // Landlord & outsider MUST remain blocked across active & grace exclusive cabins during DUEL-collapsed BREACHED
        for (actor in listOf(landlord, outsider)) {
            assertFalse(evaluator.evaluateBlockBreak(actor, "minecraft:overworld", 15, 15, 15, isBreachableBlock = true, now = now).allowed)
            assertFalse(evaluator.evaluateBlockBreak(actor, "minecraft:overworld", 35, 15, 35, isBreachableBlock = true, now = now).allowed)
            assertFalse(evaluator.evaluateBlockPlace(actor, "minecraft:overworld", 15, 15, 15, now = now).allowed)
            assertFalse(evaluator.evaluateInteract(actor, "minecraft:overworld", 15, 15, 15, now = now).allowed)
            assertFalse(evaluator.evaluateInteract(actor, "minecraft:overworld", 35, 15, 35, now = now).allowed)
            assertFalse(evaluator.evaluateItemPickupDrop(actor, "minecraft:overworld", 15.5, 15.5, 15.5, now = now).allowed)
            assertFalse(evaluator.evaluateItemPickupDrop(actor, "minecraft:overworld", 35.5, 15.5, 35.5, now = now).allowed)
            assertInstanceOf(ContainerAccessDecision.Deny::class.java, evaluator.evaluateContainerAccess(actor, "minecraft:overworld", 15, 15, 15, now = now))
            assertInstanceOf(ContainerAccessDecision.Deny::class.java, evaluator.evaluateContainerAccess(actor, "minecraft:overworld", 35, 15, 35, now = now))
            assertFalse(
                evaluator.evaluateEntityDamage(
                    attackerUuid = actor, victimUuid = null,
                    attackerDim = "minecraft:overworld", attackerX = 14.0, attackerY = 15.0, attackerZ = 14.0,
                    victimDim = "minecraft:overworld", victimX = 15.0, victimY = 15.0, victimZ = 15.0,
                    isVictimPlayer = false, isVictimNonHostile = true, now = now
                ).allowed
            )
        }

        // Hoppers, minecart hoppers, pistons, dispensers, fire, fluid, and explosions MUST remain blocked on active & grace cabins
        for (kind in listOf(
            BoundaryActionKind.HOPPER_TRANSFER,
            BoundaryActionKind.PISTON,
            BoundaryActionKind.DISPENSER,
            BoundaryActionKind.EXPLOSION_BLOCK,
            BoundaryActionKind.EXPLOSION_ENTITY,
            BoundaryActionKind.FIRE_SPREAD,
            BoundaryActionKind.FLUID_FLOW
        )) {
            assertFalse(evaluator.evaluateBoundaryCross("minecraft:overworld", 14.5, 15.5, 14.5, 15.5, 15.5, 15.5, kind, now).allowed, "Active cabin must block $kind during DUEL BREACHED")
            assertFalse(evaluator.evaluateBoundaryCross("minecraft:overworld", 34.5, 15.5, 34.5, 35.5, 15.5, 35.5, kind, now).allowed, "Grace cabin must block $kind during DUEL BREACHED")
        }
        assertFalse(evaluator.evaluateHopperMinecartSuck("minecraft:overworld", 14.0, 14.0, 14.0, 16.0, 16.0, 16.0, 15.0, 15.0, 15.0, now).allowed)
        assertFalse(evaluator.evaluateHopperMinecartSuck("minecraft:overworld", 34.0, 14.0, 34.0, 36.0, 16.0, 36.0, 35.0, 15.0, 35.0, now).allowed)

        // MODULE_BAY remains attackable by duelists (block break), while non-siege env/mob grief stays blocked
        assertTrue(evaluator.evaluateBlockBreak(outsider, "minecraft:overworld", 65, 15, 65, now = now).allowed)
        assertFalse(evaluator.evaluateEnvironmentBlockModify("minecraft:overworld", 65.5, 15.5, 65.5, now).allowed)

        // Contrast: genuine WAR_SHIELD_TIMER siege BREACHED still allows container raiding & item pickup
        assertInstanceOf(ContainerAccessDecision.AllowFull::class.java, evaluator.evaluateContainerAccess(outsider, "minecraft:overworld", 215, 15, 215, now = now))
        assertTrue(evaluator.evaluateItemPickupDrop(outsider, "minecraft:overworld", 215.5, 15.5, 215.5, now = now).allowed)
    }

    @Test
    fun `ZoneShieldCombatEngine prevents stale same-epoch heals, recharge double-subtraction, and out-of-order HP loss`() {
        val now = Instant.parse("2026-12-06T12:00:00Z")
        val iff = SocialIffResolver(PartyManager(), SocialSnapshotCache())
        val zoneCache = ZoneSnapshotCache()
        val engine = ZoneShieldCombatEngine(zoneCache)
        val evaluator = ZonePolicyEvaluator(zoneCache, iff)

        val zoneId = UUID.randomUUID()
        val ship = ZoneRecord(
            zoneId = zoneId, zoneKey = "shield_race_ship", displayName = "Shield Race Ship",
            zoneType = ZoneType.GUILD_SHIP, subzoneRole = null, parentZoneId = null,
            ownerGuildId = UUID.randomUUID(), ownerUserUuid = null, dimensionId = "minecraft:overworld",
            bounds = ZoneBounds.Aabb3D(0, 0, 0, 50, 50, 50), priority = 20,
            operationalState = ZoneOperationalState.SHIELD_ENGAGED, stateReason = ZoneStateReason.WAR_SHIELD_TIMER,
            stateExpiresAt = now.plusSeconds(1800), trespassPolicy = TrespassPolicy.ALLOW_PASS,
            trespassGraceSeconds = 0, evictionPoint = null
        )
        fun schedule(hp: Long, epoch: Long, maxHp: Long = 10_000L) = ZoneShieldScheduleRecord(
            zoneId = zoneId, activeDayMask = 127, activeStartMinuteUtc = 0, activeDurationMinutes = 60,
            pendingDayMask = null, pendingStartMinuteUtc = null, pendingDurationMinutes = null,
            pendingEffectiveAt = null, warGraceHours = 24,
            shieldHp = hp, shieldMaxHp = maxHp, shieldInvulnerable = false,
            shieldRebootLockedUntil = null, shieldEpoch = epoch
        )

        val snap1 = ZoneSnapshot.buildFromRecords(listOf(ship), shieldSchedules = mapOf(zoneId to schedule(10_000L, 1L)))
        zoneCache.publish(snap1)
        engine.syncFromSnapshot(snap1)

        // Scenario A: Combat deals 6,000 dmg -> drain starts in-flight checkpoint -> stale same-epoch snapshot MUST NOT heal back to 10,000
        engine.absorbHostileHit(ship, rawDamage = 2_400.0, kind = ZoneShieldDamageKind.SIEGE_EXPLOSION, evaluator = evaluator, now = now)
        assertEquals(4_000L, engine.currentHp(zoneId))
        val drained = engine.drainDirtyCheckpointsWithEpoch()
        assertEquals(4_000L, drained[zoneId]?.hp)

        // Stale same-epoch snapshot while checkpoint is in flight
        engine.syncFromSnapshot(snap1)
        assertEquals(4_000L, engine.currentHp(zoneId), "In-flight checkpoint must block same-epoch snapshot heal")

        // Failed DB checkpoint restores dirty and retries cleanly
        engine.restoreDirtyCheckpoints(drained)
        assertEquals(4_000L, engine.drainDirtyCheckpointsWithEpoch()[zoneId]?.hp)
        engine.markCheckpointsPersisted(drained)
        // Even after markCheckpointsPersisted, stale snapshot with higher DB HP at same epoch must never increase live HP
        engine.syncFromSnapshot(snap1)
        assertEquals(4_000L, engine.currentHp(zoneId), "Same-epoch snapshot must use minOf(live, db) and never heal")

        // Scenario B: Uncheckpointed combat damage + paid recharge -> concurrent syncFromSnapshot before applyRechargeDelta must NOT double-subtract!
        engine.absorbHostileHit(ship, rawDamage = 1_200.0, kind = ZoneShieldDamageKind.SIEGE_EXPLOSION, evaluator = evaluator, now = now) // 3,000 more dmg -> live 1,000, total 9,000
        assertEquals(1_000L, engine.currentHp(zoneId))
        val capturedAtRecharge = engine.readLiveState(zoneId)!!
        assertEquals(9_000L, capturedAtRecharge.totalDamageDealt)

        // Simulate recharge tx committing DB (1,000 + 2,000 = 3,000, epoch = 2) with watermark recorded before commit
        engine.recordEpochDamageWatermark(zoneId, epoch = 2L, totalDamageDealt = capturedAtRecharge.totalDamageDealt)
        // Extra 500 dmg hits while tx is committing (totalDamageDealt = 9,500)
        engine.absorbHostileHit(ship, rawDamage = 200.0, kind = ZoneShieldDamageKind.SIEGE_EXPLOSION, evaluator = evaluator, now = now)
        val snap2 = ZoneSnapshot.buildFromRecords(listOf(ship), shieldSchedules = mapOf(zoneId to schedule(3_000L, 2L)))
        zoneCache.publish(snap2)
        engine.syncFromSnapshot(snap2)

        // Only the 500 dmg accrued AFTER capture is subtracted: 3,000 - 500 = 2,500 (NOT 3,000 - 3,500 = 0!)
        assertEquals(2_500L, engine.currentHp(zoneId))
        assertTrue(engine.claimStuckZeroHpCollapseZones(evaluator, now).isEmpty())

        // Late applyRechargeDelta for epoch=2 is idempotently ignored
        engine.applyRechargeDelta(zoneId, addedHp = 2_000L, maxHp = 10_000L, newEpoch = 2L, committedDbHp = 3_000L, capturedDamage = capturedAtRecharge.totalDamageDealt)
        assertEquals(2_500L, engine.currentHp(zoneId))
        assertEquals(2_500L, engine.drainDirtyCheckpointsWithEpoch()[zoneId]?.hp)

        // Scenario C: Out-of-order concurrent recharges (epoch 4 arrives before epoch 3) under uncheckpointed damage preserve exact paid HP
        engine.absorbHostileHit(ship, rawDamage = 600.0, kind = ZoneShieldDamageKind.SIEGE_EXPLOSION, evaluator = evaluator, now = now) // 1,500 dmg -> live 1,000, total 11,000
        assertEquals(1_000L, engine.currentHp(zoneId))
        val capC = engine.readLiveState(zoneId)!!.totalDamageDealt // 11,000
        engine.recordEpochDamageWatermark(zoneId, epoch = 3L, totalDamageDealt = capC)
        engine.recordEpochDamageWatermark(zoneId, epoch = 4L, totalDamageDealt = capC)
        // Epoch 4 (+1,000 -> DB 3,000) callback runs BEFORE Epoch 3 (+1,000 -> DB 2,000)
        engine.applyRechargeDelta(zoneId, addedHp = 1_000L, maxHp = 10_000L, newEpoch = 4L, committedDbHp = 3_000L, capturedDamage = capC)
        engine.applyRechargeDelta(zoneId, addedHp = 1_000L, maxHp = 10_000L, newEpoch = 3L, committedDbHp = 2_000L, capturedDamage = capC)
        assertEquals(3_000L, engine.currentHp(zoneId))
        assertTrue(engine.drainDirtyCheckpointsWithEpoch().isEmpty(), "No phantom dirty checkpoint should roll back paid epoch=4 HP")
    }

    @Test
    fun `SAFE_HARBOR attacker cannot drain SHIELD_ENGAGED shield and isFriendlyToShieldRoot honors owner and guildless ally-merc`() {
        val now = Instant.parse("2026-12-06T06:00:00Z")
        val socialCache = SocialSnapshotCache()
        val partyManager = PartyManager()
        val iff = SocialIffResolver(partyManager, socialCache)
        val zoneCache = ZoneSnapshotCache()
        val evaluator = ZonePolicyEvaluator(zoneCache, iff)

        val ownerUuid = UUID.randomUUID()
        val defenderUuid = UUID.randomUUID()
        val safeHarborAttacker = UUID.randomUUID()
        val allyMercUuid = UUID.randomUUID()
        val warringPriorMercUuid = UUID.randomUUID()
        val ownerGuildId = UUID.randomUUID()
        val allyGuildId = UUID.randomUUID()
        val enemyGuildId = UUID.randomUUID()
        val roleId = UUID.randomUUID()

        socialCache.publish(
            SocialSnapshot(
                guildMemberByUser = mapOf(
                    defenderUuid to GuildMemberSnapshot(defenderUuid, ownerGuildId, roleId, GuildPermission.DEFAULT_MEMBER_MASK, isLeader = false),
                    warringPriorMercUuid to GuildMemberSnapshot(warringPriorMercUuid, enemyGuildId, roleId, GuildPermission.DEFAULT_MEMBER_MASK, isLeader = false)
                ),
                diplomacyByPair = mapOf(
                    CanonicalUuidPair.of(ownerGuildId, allyGuildId) to DiplomacyStatus.ALLY,
                    CanonicalUuidPair.of(ownerGuildId, enemyGuildId) to DiplomacyStatus.WAR
                ),
                mercenaryByUser = mapOf(
                    allyMercUuid to listOf(ActiveMercenaryWindow(allyGuildId, now.plusSeconds(3600))),
                    warringPriorMercUuid to listOf(ActiveMercenaryWindow(ownerGuildId, now.plusSeconds(3600)))
                ),
                loadedAt = now
            )
        )

        val safeHarbor = ZoneRecord(
            zoneId = UUID.randomUUID(), zoneKey = "safe_harbor_1", displayName = "Safe Harbor",
            zoneType = ZoneType.ADMIN_PUBLIC, subzoneRole = null, parentZoneId = null,
            ownerGuildId = null, ownerUserUuid = null, dimensionId = "minecraft:overworld",
            bounds = ZoneBounds.Aabb3D(0, 0, 0, 20, 100, 20), priority = 10,
            operationalState = ZoneOperationalState.SAFE_HARBOR, stateReason = null,
            stateExpiresAt = null, trespassPolicy = TrespassPolicy.ALLOW_PASS,
            trespassGraceSeconds = 0, evictionPoint = null
        )
        val shieldShip = ZoneRecord(
            zoneId = UUID.randomUUID(), zoneKey = "shield_ship_1", displayName = "Shield Ship",
            zoneType = ZoneType.GUILD_SHIP, subzoneRole = null, parentZoneId = null,
            ownerGuildId = ownerGuildId, ownerUserUuid = ownerUuid, dimensionId = "minecraft:overworld",
            bounds = ZoneBounds.Aabb3D(100, 0, 100, 150, 100, 150), priority = 10,
            operationalState = ZoneOperationalState.SHIELD_ENGAGED, stateReason = ZoneStateReason.WAR_SHIELD_TIMER,
            stateExpiresAt = now.plusSeconds(1800), trespassPolicy = TrespassPolicy.ALLOW_PASS,
            trespassGraceSeconds = 0, evictionPoint = null
        )
        zoneCache.publish(ZoneSnapshot.buildFromRecords(listOf(safeHarbor, shieldShip)))

        val decision = evaluator.evaluateEntityDamage(
            attackerUuid = safeHarborAttacker,
            victimUuid = defenderUuid,
            attackerDim = "minecraft:overworld", attackerX = 10.0, attackerY = 64.0, attackerZ = 10.0,
            victimDim = "minecraft:overworld", victimX = 120.0, victimY = 64.0, victimZ = 120.0,
            isVictimPlayer = true,
            isVictimNonHostile = false,
            now = now
        )
        assertFalse(decision.allowed)
        assertTrue(decision.reason != "shield_absorbed", "SAFE_HARBOR attacker must be denied before shield_absorbed, got: ${decision.reason}")

        assertTrue(evaluator.isFriendlyToShieldRoot(ownerUuid, shieldShip, now))
        assertTrue(evaluator.isFriendlyToShieldRoot(allyMercUuid, shieldShip, now))
        assertFalse(evaluator.isFriendlyToShieldRoot(warringPriorMercUuid, shieldShip, now))
    }

    @Test
    fun `S3-02 SAFE_HARBOR origin never emits shield_absorbed across projectile, block break, explosion, or non-hostile NPC paths`() {
        val now = Instant.parse("2026-12-15T06:00:00Z")
        val socialCache = SocialSnapshotCache()
        val partyManager = PartyManager()
        val iff = SocialIffResolver(partyManager, socialCache)
        val zoneCache = ZoneSnapshotCache()
        val evaluator = ZonePolicyEvaluator(zoneCache, iff)

        val ownerUuid = UUID.randomUUID()
        val safeActorUuid = UUID.randomUUID()
        val guildId = UUID.randomUUID()

        val safeHarbor = ZoneRecord(
            zoneId = UUID.randomUUID(), zoneKey = "safe_harbor_s302", displayName = "Safe Harbor",
            zoneType = ZoneType.ADMIN_PUBLIC, subzoneRole = null, parentZoneId = null,
            ownerGuildId = null, ownerUserUuid = null, dimensionId = "minecraft:overworld",
            bounds = ZoneBounds.Aabb3D(0, 0, 0, 20, 100, 20), priority = 10,
            operationalState = ZoneOperationalState.SAFE_HARBOR, stateReason = null,
            stateExpiresAt = null, trespassPolicy = TrespassPolicy.ALLOW_PASS,
            trespassGraceSeconds = 0, evictionPoint = null
        )
        val shieldShip = ZoneRecord(
            zoneId = UUID.randomUUID(), zoneKey = "shield_ship_s302", displayName = "Shield Ship",
            zoneType = ZoneType.GUILD_SHIP, subzoneRole = null, parentZoneId = null,
            ownerGuildId = guildId, ownerUserUuid = ownerUuid, dimensionId = "minecraft:overworld",
            bounds = ZoneBounds.Aabb3D(21, 0, 0, 60, 100, 40), priority = 10,
            operationalState = ZoneOperationalState.SHIELD_ENGAGED, stateReason = ZoneStateReason.WAR_SHIELD_TIMER,
            stateExpiresAt = now.plusSeconds(1800), trespassPolicy = TrespassPolicy.ALLOW_PASS,
            trespassGraceSeconds = 0, evictionPoint = null
        )
        // Even if custom flag allows outward projectiles from SAFE_HARBOR, shielded entry from SAFE_HARBOR must not emit shield_absorbed
        zoneCache.publish(
            ZoneSnapshot.buildFromRecords(
                zones = listOf(safeHarbor, shieldShip),
                flagsByZone = mapOf(safeHarbor.zoneId to mapOf(ZoneFlag.PROJECTILE_ENTRY to FlagValue.ALLOW))
            )
        )

        val projDecision = evaluator.evaluateBoundaryCross(
            "minecraft:overworld", 10.0, 64.0, 10.0, 30.0, 64.0, 10.0,
            BoundaryActionKind.PROJECTILE_ENTRY, now
        )
        assertFalse(projDecision.allowed)
        assertTrue(projDecision.reason != "shield_absorbed")

        val npcDecision = evaluator.evaluateEntityDamage(
            attackerUuid = safeActorUuid, victimUuid = UUID.randomUUID(),
            attackerDim = "minecraft:overworld", attackerX = 10.0, attackerY = 64.0, attackerZ = 10.0,
            victimDim = "minecraft:overworld", victimX = 30.0, victimY = 64.0, victimZ = 10.0,
            isVictimPlayer = false, isVictimNonHostile = true, now = now
        )
        assertFalse(npcDecision.allowed)
        assertTrue(npcDecision.reason != "shield_absorbed")

        val breakDecision = evaluator.evaluateBlockBreak(
            actorUuid = safeActorUuid, dimensionId = "minecraft:overworld",
            bx = 22, by = 64, bz = 10, now = now,
            actorX = 10.0, actorY = 64.0, actorZ = 10.0
        )
        assertFalse(breakDecision.allowed)
        assertTrue(breakDecision.reason != "shield_absorbed")

        val expBlockDecision = evaluator.evaluateBoundaryCross(
            "minecraft:overworld", 10.0, 64.0, 10.0, 22.5, 64.5, 10.5,
            BoundaryActionKind.EXPLOSION_BLOCK, now
        )
        assertFalse(expBlockDecision.allowed)
        assertTrue(expBlockDecision.reason != "shield_absorbed")

        val expEntityDecision = evaluator.evaluateBoundaryCross(
            "minecraft:overworld", 10.0, 64.0, 10.0, 30.0, 64.0, 10.0,
            BoundaryActionKind.EXPLOSION_ENTITY, now
        )
        assertFalse(expEntityDecision.allowed)
        assertTrue(expEntityDecision.reason != "shield_absorbed")
    }

    @Test
    fun `S3-01 claimStuckZeroHpCollapseTargets captures live epoch and markCollapseFailed ignores stale epoch`() {
        val now = Instant.parse("2026-12-15T06:00:00Z")
        val socialCache = SocialSnapshotCache()
        val iff = SocialIffResolver(PartyManager(), socialCache)
        val zoneCache = ZoneSnapshotCache()
        val evaluator = ZonePolicyEvaluator(zoneCache, iff)
        val engine = ZoneShieldCombatEngine(zoneCache)

        val zoneId = UUID.randomUUID()
        val ship = ZoneRecord(
            zoneId = zoneId, zoneKey = "stuck_epoch_ship", displayName = "Stuck Ship",
            zoneType = ZoneType.GUILD_SHIP, subzoneRole = null, parentZoneId = null,
            ownerGuildId = UUID.randomUUID(), ownerUserUuid = UUID.randomUUID(),
            dimensionId = "minecraft:overworld",
            bounds = ZoneBounds.Aabb3D(0, 0, 0, 20, 60, 20), priority = 10,
            operationalState = ZoneOperationalState.SHIELD_ENGAGED, stateReason = ZoneStateReason.WAR_SHIELD_TIMER,
            stateExpiresAt = now.plusSeconds(1800), trespassPolicy = TrespassPolicy.ALLOW_PASS,
            trespassGraceSeconds = 0, evictionPoint = null
        )
        val schedule = ZoneShieldScheduleRecord(
            zoneId = zoneId,
            activeDayMask = 127,
            activeStartMinuteUtc = 0,
            activeDurationMinutes = 60,
            pendingDayMask = null,
            pendingStartMinuteUtc = null,
            pendingDurationMinutes = null,
            pendingEffectiveAt = null,
            warGraceHours = 24,
            shieldMaxHp = 1_000L,
            shieldHp = 0L,
            shieldEpoch = 7L,
            shieldInvulnerable = false
        )
        zoneCache.publish(ZoneSnapshot.buildFromRecords(listOf(ship), shieldSchedules = mapOf(zoneId to schedule)))
        engine.syncFromSnapshot(zoneCache.snapshot())

        val claimed = engine.claimStuckZeroHpCollapseTargets(evaluator, now)
        assertEquals(1, claimed.size)
        assertEquals(7L, claimed.single().shieldEpoch)

        // Failure with wrong epoch must leave collapsePending claimed; matching epoch clears it for retry.
        engine.markCollapseFailed(zoneId, expectedEpoch = 6L)
        assertTrue(engine.claimStuckZeroHpCollapseTargets(evaluator, now).isEmpty())

        engine.markCollapseFailed(zoneId, expectedEpoch = 7L)
        assertEquals(1, engine.claimStuckZeroHpCollapseTargets(evaluator, now).size)
    }

    @Test
    fun `epoch advance unconditionally resets collapsePending even when hp remains 0`() {
        val now = Instant.parse("2026-12-15T06:30:00Z")
        val socialCache = SocialSnapshotCache()
        val iff = SocialIffResolver(PartyManager(), socialCache)
        val zoneCache = ZoneSnapshotCache()
        val evaluator = ZonePolicyEvaluator(zoneCache, iff)
        val engine = ZoneShieldCombatEngine(zoneCache)

        val zoneId = UUID.randomUUID()
        val ship = ZoneRecord(
            zoneId = zoneId, zoneKey = "epoch_reset_ship", displayName = "Epoch Reset Ship",
            zoneType = ZoneType.GUILD_SHIP, subzoneRole = null, parentZoneId = null,
            ownerGuildId = UUID.randomUUID(), ownerUserUuid = UUID.randomUUID(),
            dimensionId = "minecraft:overworld",
            bounds = ZoneBounds.Aabb3D(0, 0, 0, 20, 60, 20), priority = 10,
            operationalState = ZoneOperationalState.SHIELD_ENGAGED, stateReason = ZoneStateReason.WAR_SHIELD_TIMER,
            stateExpiresAt = now.plusSeconds(1800), trespassPolicy = TrespassPolicy.ALLOW_PASS,
            trespassGraceSeconds = 0, evictionPoint = null
        )
        val epoch1Schedule = ZoneShieldScheduleRecord(
            zoneId = zoneId,
            activeDayMask = 127,
            activeStartMinuteUtc = 0,
            activeDurationMinutes = 60,
            pendingDayMask = null,
            pendingStartMinuteUtc = null,
            pendingDurationMinutes = null,
            pendingEffectiveAt = null,
            warGraceHours = 24,
            shieldMaxHp = 1_000L,
            shieldHp = 100L,
            shieldEpoch = 1L,
            shieldInvulnerable = false
        )
        zoneCache.publish(ZoneSnapshot.buildFromRecords(listOf(ship), shieldSchedules = mapOf(zoneId to epoch1Schedule)))
        engine.syncFromSnapshot(zoneCache.snapshot())

        val collapse = engine.absorbHostileHit(ship, 200.0, ZoneShieldDamageKind.BALLISTIC_HEAVY, evaluator, now)
        assertTrue(collapse.absorbed)
        assertTrue(collapse.collapsedToBreached)
        assertEquals(0L, collapse.remainingHp)
        // While still on epoch 1, collapsePending is already claimed.
        assertTrue(engine.claimStuckZeroHpCollapseTargets(evaluator, now).isEmpty())

        // 1. Snapshot advances epoch 1 -> 2 with preservedHp == 0: collapsePending must reset to false.
        val epoch2Schedule = epoch1Schedule.copy(shieldHp = 0L, shieldEpoch = 2L)
        zoneCache.publish(ZoneSnapshot.buildFromRecords(listOf(ship), shieldSchedules = mapOf(zoneId to epoch2Schedule)))
        engine.syncFromSnapshot(zoneCache.snapshot())

        val claimedEpoch2 = engine.claimStuckZeroHpCollapseTargets(evaluator, now)
        assertEquals(1, claimedEpoch2.size)
        assertEquals(2L, claimedEpoch2.single().shieldEpoch)

        // 2. applyRechargeDelta advances epoch 2 -> 3 with committedDbHp == 0: collapsePending must reset to false.
        engine.applyRechargeDelta(
            zoneId = zoneId,
            addedHp = 0L,
            maxHp = 1_000L,
            newEpoch = 3L,
            committedDbHp = 0L
        )
        val epoch3Schedule = epoch1Schedule.copy(shieldHp = 0L, shieldEpoch = 3L)
        zoneCache.publish(ZoneSnapshot.buildFromRecords(listOf(ship), shieldSchedules = mapOf(zoneId to epoch3Schedule)))
        val claimedEpoch3 = engine.claimStuckZeroHpCollapseTargets(evaluator, now)
        assertEquals(1, claimedEpoch3.size)
        assertEquals(3L, claimedEpoch3.single().shieldEpoch)

        // 3. applyRechargeDelta advances epoch 3 -> 4 with committedDbHp == null and hp == 0: collapsePending must reset to false.
        engine.applyRechargeDelta(
            zoneId = zoneId,
            addedHp = 0L,
            maxHp = 1_000L,
            newEpoch = 4L,
            committedDbHp = null
        )
        val epoch4Schedule = epoch1Schedule.copy(shieldHp = 0L, shieldEpoch = 4L)
        zoneCache.publish(ZoneSnapshot.buildFromRecords(listOf(ship), shieldSchedules = mapOf(zoneId to epoch4Schedule)))
        val claimedEpoch4 = engine.claimStuckZeroHpCollapseTargets(evaluator, now)
        assertEquals(1, claimedEpoch4.size)
        assertEquals(4L, claimedEpoch4.single().shieldEpoch)
    }
}
