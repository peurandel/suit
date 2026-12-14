package prd.minecraft.suit.zone

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import prd.minecraft.suit.social.PartyManager
import prd.minecraft.suit.social.SocialIffResolver
import prd.minecraft.suit.social.SocialSnapshotCache
import java.time.Instant
import java.util.UUID

class AuditBatch4ZoneGeometryAndPolicyTest {

    @Test
    fun `M-09 and M-14 coordinate bounds, half-open block containment, scientific JSON, and exact polygon containment`() {
        // Coordinate bounds ±30,000,000
        assertThrows(IllegalArgumentException::class.java) {
            Point2D(30_000_001.0, 0.0)
        }
        assertThrows(IllegalArgumentException::class.java) {
            ZoneBounds.CylinderY(0.0, -30_000_001.0, 10.0, 0, 100)
        }
        assertThrows(IllegalArgumentException::class.java) {
            ZoneBounds.CylinderY(0.0, 0.0, 30_000_001.0, 0, 100)
        }

        // Scientific notation JSON parsing + strict rejection of trailing garbage
        val parsed = ZoneBounds.Polygon2DWithY.parseJson("[[0,0],[1e2,0],[1e2,1.0E2],[0,1e2]]", 0, 100)
        assertEquals(4, parsed.vertices.size)
        assertEquals(100.0, parsed.vertices[1].x, 1e-9)
        assertThrows(IllegalArgumentException::class.java) {
            ZoneBounds.Polygon2DWithY.parseJson("[[0,0],[10,0],[10,10]] garbage", 0, 100)
        }

        // Half-open [min, max + 1.0) containment on Aabb3D, CylinderY, Polygon2DWithY
        val box = ZoneBounds.Aabb3D(0, 64, 0, 10, 70, 10)
        assertTrue(box.contains(10.999, 70.999, 10.999))
        assertFalse(box.contains(11.0, 65.0, 5.0))
        assertFalse(box.contains(5.0, 71.0, 5.0))
        assertFalse(box.contains(5.0, 65.0, 11.0))

        val cyl = ZoneBounds.CylinderY(0.0, 0.0, 5.0, 64, 70)
        assertTrue(cyl.contains(0.0, 70.999, 0.0))
        assertFalse(cyl.contains(0.0, 71.0, 0.0))

        val squarePoly = ZoneBounds.Polygon2DWithY(
            listOf(Point2D(0.0, 0.0), Point2D(20.0, 0.0), Point2D(20.0, 20.0), Point2D(0.0, 20.0)),
            minY = 64,
            maxY = 70
        )
        assertTrue(squarePoly.contains(10.0, 70.999, 10.0))
        assertFalse(squarePoly.contains(10.0, 71.0, 10.0))

        // Exact point-to-segment distance in Polygon2DWithY.fullyContains(CylinderY)
        // Cylinder centered at (10, 3) with radius 4 fits inside vertices (dist to corners > 4)
        // but clips bottom edge z=0 (perpendicular distance is 3 < 4)!
        val clippingCyl = ZoneBounds.CylinderY(10.0, 3.0, 4.0, 64, 70)
        assertFalse(squarePoly.fullyContains(clippingCyl), "Cylinder clipping polygon edge must be rejected")
        val safeCyl = ZoneBounds.CylinderY(10.0, 10.0, 5.0, 64, 70)
        assertTrue(squarePoly.fullyContains(safeCyl))

        // Concave L-shape polygon must reject child polygon whose vertices are inside L-shape
        // but whose diagonal edge cuts across the empty notch [10..20] x [10..20]!
        val lShape = ZoneBounds.Polygon2DWithY(
            listOf(
                Point2D(0.0, 0.0),
                Point2D(20.0, 0.0),
                Point2D(20.0, 10.0),
                Point2D(10.0, 10.0),
                Point2D(10.0, 20.0),
                Point2D(0.0, 20.0)
            ),
            minY = 0,
            maxY = 100
        )
        val notchCrossingTriangle = ZoneBounds.Polygon2DWithY(
            listOf(Point2D(5.0, 18.0), Point2D(18.0, 5.0), Point2D(5.0, 5.0)),
            minY = 0,
            maxY = 100
        )
        assertFalse(
            lShape.fullyContains(notchCrossingTriangle),
            "Concave polygon must reject child whose edge crosses outside the concave notch"
        )
        val validSubTriangle = ZoneBounds.Polygon2DWithY(
            listOf(Point2D(2.0, 2.0), Point2D(8.0, 2.0), Point2D(8.0, 8.0)),
            minY = 0,
            maxY = 100
        )
        assertTrue(lShape.fullyContains(validSubTriangle))

        // AUD-50: Self-intersecting bowtie polygon and zero-area collinear polygon must be rejected
        assertThrows(IllegalArgumentException::class.java) {
            ZoneBounds.Polygon2DWithY(
                listOf(Point2D(0.0, 0.0), Point2D(10.0, 10.0), Point2D(10.0, 0.0), Point2D(0.0, 10.0)),
                minY = 0,
                maxY = 100
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            ZoneBounds.Polygon2DWithY(
                listOf(Point2D(0.0, 0.0), Point2D(5.0, 0.0), Point2D(10.0, 0.0)),
                minY = 0,
                maxY = 100
            )
        }

        // AUD-50: Child sharing parent's notch boundary vertices so parent's edge midpoint falls strictly inside child
        val narrowSlitParent = ZoneBounds.Polygon2DWithY(
            listOf(
                Point2D(0.0, 0.0),
                Point2D(20.0, 0.0),
                Point2D(20.0, 20.0),
                Point2D(10.0, 20.0),
                Point2D(10.0, 10.0),
                Point2D(10.0, 20.0).let { Point2D(9.5, 20.0) },
                Point2D(0.0, 20.0)
            ),
            minY = 0,
            maxY = 100
        )
        val slitSpanningChild = ZoneBounds.Polygon2DWithY(
            listOf(Point2D(5.0, 10.0), Point2D(15.0, 10.0), Point2D(15.0, 20.0), Point2D(5.0, 20.0)),
            minY = 0,
            maxY = 100
        )
        assertFalse(narrowSlitParent.fullyContains(slitSpanningChild))
    }

    @Test
    fun `H-15 and M-15 MinecartHopper suck AABB, ITEM_PICKUP_DROP flag, and Wither or FallingBlock env guard`() {
        val now = Instant.now()
        val zoneId = UUID.randomUUID()
        val guildId = UUID.randomUUID()
        val outsider = UUID.randomUUID()
        val zone = ZoneRecord(
            zoneId = zoneId,
            zoneKey = "vault_b4",
            displayName = "Vault B4",
            zoneType = ZoneType.GUILD_OUTPOST,
            subzoneRole = null,
            parentZoneId = null,
            ownerGuildId = guildId,
            ownerUserUuid = null,
            dimensionId = "minecraft:overworld",
            bounds = ZoneBounds.Aabb3D(0, 60, 0, 20, 80, 20),
            priority = 100,
            operationalState = ZoneOperationalState.RESTRICTED,
            stateReason = null,
            stateExpiresAt = null,
            trespassPolicy = TrespassPolicy.ALLOW_PASS,
            trespassGraceSeconds = 5,
            evictionPoint = null
        )
        val socialCache = SocialSnapshotCache()
        val zoneCache = ZoneSnapshotCache()
        zoneCache.publish(
            ZoneSnapshot.buildFromRecords(
                zones = listOf(zone),
                flagsByZone = mapOf(
                    zoneId to mapOf(
                        ZoneFlag.CONTAINER_ACCESS to FlagValue.DENY,
                        ZoneFlag.ITEM_PICKUP_DROP to FlagValue.DENY,
                        ZoneFlag.BLOCK_BREAK to FlagValue.DENY,
                        ZoneFlag.BLOCK_PLACE to FlagValue.DENY
                    )
                )
            )
        )
        val evaluator = ZonePolicyEvaluator(zoneCache, SocialIffResolver(PartyManager(), socialCache))

        // H-15: MinecartHopper inside protected zone (CONTAINER_ACCESS=DENY) is DENIED even without crossing boundary
        val insideCart = evaluator.evaluateHopperMinecartSuck(
            dimensionId = "minecraft:overworld",
            minX = 9.5, minY = 64.0, minZ = 9.5,
            maxX = 10.5, maxY = 65.5, maxZ = 10.5,
            hopperX = 10.0, hopperY = 64.0, hopperZ = 10.0,
            now = now
        )
        assertFalse(insideCart.allowed, "MinecartHopper inside protected zone must be denied")

        // H-15: MinecartHopper in wilderness straddling boundary (corner x=20.8 inside [0, 21.0)) is DENIED
        val straddlingCart = evaluator.evaluateHopperMinecartSuck(
            dimensionId = "minecraft:overworld",
            minX = 20.8, minY = 64.0, minZ = 9.5,
            maxX = 21.8, maxY = 65.5, maxZ = 10.5,
            hopperX = 21.3, hopperY = 64.0, hopperZ = 10.0,
            now = now
        )
        assertFalse(straddlingCart.allowed, "MinecartHopper straddling protected zone edge must be denied")

        // H-15: MinecartHopper completely in wilderness is ALLOWED
        val wildernessCart = evaluator.evaluateHopperMinecartSuck(
            dimensionId = "minecraft:overworld",
            minX = 50.0, minY = 64.0, minZ = 50.0,
            maxX = 51.0, maxY = 65.5, maxZ = 51.0,
            hopperX = 50.5, hopperY = 64.0, hopperZ = 50.5,
            now = now
        )
        assertTrue(wildernessCart.allowed)

        // M-15: ZoneFlag.ITEM_PICKUP_DROP enforced for outsider, bypassed for admin, allowed in wilderness
        assertFalse(evaluator.evaluateItemPickupDrop(outsider, "minecraft:overworld", 10.0, 65.0, 10.0, false, now).allowed)
        assertTrue(evaluator.evaluateItemPickupDrop(outsider, "minecraft:overworld", 10.0, 65.0, 10.0, true, now).allowed)
        assertTrue(evaluator.evaluateItemPickupDrop(outsider, "minecraft:overworld", 50.0, 65.0, 50.0, false, now).allowed)

        // M-15: Wither / FallingBlock environmental block modification denied in protected zone, allowed in wilderness
        assertFalse(evaluator.evaluateEnvironmentBlockModify("minecraft:overworld", 10.5, 65.5, 10.5, now).allowed)
        assertTrue(evaluator.evaluateEnvironmentBlockModify("minecraft:overworld", 50.5, 65.5, 50.5, now).allowed)
    }

    @Test
    fun `H-13 ZoneCommand parseShieldDayMask and formatDayMask support weekdays, weekend, and individual days`() {
        val cmd = prd.minecraft.suit.zone.command.ZoneCommand
        assertEquals(31, cmd.parseShieldDayMask("weekdays"))
        assertEquals(31, cmd.parseShieldDayMask("평일"))
        assertEquals(96, cmd.parseShieldDayMask("weekend"))
        assertEquals(96, cmd.parseShieldDayMask("주말"))
        assertEquals(127, cmd.parseShieldDayMask("daily"))
        assertEquals(1 or 4 or 16, cmd.parseShieldDayMask("mon,wed,fri"))
        assertEquals("평일(월~금)", cmd.formatDayMask(31))
        assertEquals("주말(토·일)", cmd.formatDayMask(96))
        assertEquals("월,수,금", cmd.formatDayMask(21))
    }

    @Test
    fun `H-15 ADMIN_PUBLIC in ADMIN_OVERRIDE BREACHED allows interact, enter, item pickup and drop, and MODULE_BAY breach consistently`() {
        val zoneId = UUID.randomUUID()
        val moduleZoneId = UUID.randomUUID()
        val outsider = UUID.randomUUID()
        val now = Instant.parse("2026-12-10T12:00:00Z")

        val adminRoot = ZoneRecord(
            zoneId = zoneId,
            zoneKey = "admin_outpost",
            displayName = "Admin Outpost",
            zoneType = ZoneType.ADMIN_PUBLIC,
            subzoneRole = null,
            parentZoneId = null,
            ownerGuildId = null,
            ownerUserUuid = null,
            dimensionId = "minecraft:overworld",
            bounds = ZoneBounds.Aabb3D(0, 60, 0, 20, 80, 20),
            priority = 100,
            operationalState = ZoneOperationalState.BREACHED,
            stateReason = ZoneStateReason.ADMIN_OVERRIDE,
            stateExpiresAt = null,
            trespassPolicy = TrespassPolicy.EVICT_TO_POINT,
            trespassGraceSeconds = 0,
            evictionPoint = null
        )
        val moduleBay = adminRoot.copy(
            zoneId = moduleZoneId,
            zoneKey = "admin_outpost_bay",
            subzoneRole = SubzoneRole.MODULE_BAY,
            parentZoneId = zoneId,
            bounds = ZoneBounds.Aabb3D(8, 62, 8, 12, 70, 12),
            priority = 200
        )
        val zoneCache = ZoneSnapshotCache()
        zoneCache.publish(
            ZoneSnapshot.buildFromRecords(
                zones = listOf(adminRoot, moduleBay),
                flagsByZone = mapOf(
                    zoneId to mapOf(
                        ZoneFlag.ENTRY to FlagValue.DENY,
                        ZoneFlag.INTERACT to FlagValue.DENY,
                        ZoneFlag.CONTAINER_ACCESS to FlagValue.DENY,
                        ZoneFlag.ITEM_PICKUP_DROP to FlagValue.DENY,
                        ZoneFlag.BLOCK_BREAK to FlagValue.DENY,
                        ZoneFlag.BLOCK_PLACE to FlagValue.DENY
                    )
                )
            )
        )
        val evaluator = ZonePolicyEvaluator(zoneCache, SocialIffResolver(PartyManager(), SocialSnapshotCache()))

        assertTrue(evaluator.evaluateEntry(outsider, "minecraft:overworld", 5.0, 65.0, 5.0, isPvpCombatTagged = false, now = now) is EntryDecision.Allow)
        assertTrue(evaluator.evaluateInteract(outsider, "minecraft:overworld", 5, 65, 5, now = now).allowed)
        assertTrue(evaluator.evaluateItemPickupDrop(outsider, "minecraft:overworld", 5.0, 65.0, 5.0, now = now).allowed)
        assertTrue(evaluator.evaluateContainerAccess(outsider, "minecraft:overworld", 5, 65, 5, now = now) is ContainerAccessDecision.AllowFull)
        assertTrue(evaluator.evaluateEnvironmentBlockModify("minecraft:overworld", 10.5, 65.5, 10.5, now).allowed)
    }
}
