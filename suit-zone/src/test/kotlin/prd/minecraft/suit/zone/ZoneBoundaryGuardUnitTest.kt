package prd.minecraft.suit.zone

import net.minecraft.core.BlockPos
import net.minecraft.core.Direction
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import prd.minecraft.suit.social.PartyManager
import prd.minecraft.suit.social.SocialIffResolver
import prd.minecraft.suit.social.SocialSnapshotCache
import prd.minecraft.suit.zone.world.ZoneBoundaryGuard
import prd.minecraft.suit.zone.world.ZoneEnforcementController
import java.time.Instant
import java.util.UUID

class ZoneBoundaryGuardUnitTest {

    @Test
    fun `M-10 effectiveExplosionRadius clamps below 1 and maxBlastDistanceSq uses doubled radius`() {
        assertEquals(1.0, ZoneBoundaryGuard.effectiveExplosionRadius(-3.0f))
        assertEquals(1.0, ZoneBoundaryGuard.effectiveExplosionRadius(0.0f))
        assertEquals(1.0, ZoneBoundaryGuard.effectiveExplosionRadius(0.5f))
        assertEquals(1.0, ZoneBoundaryGuard.effectiveExplosionRadius(1.0f))
        assertEquals(4.0, ZoneBoundaryGuard.effectiveExplosionRadius(4.0f))

        assertEquals(4.0, ZoneBoundaryGuard.explosionMaxBlastDistanceSq(0.25f))
        assertEquals(4.0, ZoneBoundaryGuard.explosionMaxBlastDistanceSq(1.0f))
        assertEquals(64.0, ZoneBoundaryGuard.explosionMaxBlastDistanceSq(4.0f))
    }

    private class FakeEntity(
        val id: String,
        val ignores: Boolean,
        val distSq: Double,
        val allow: Boolean
    )

    @Test
    fun `M-10 filterExplosionCandidates returns empty list as-is and handles blast range and short-circuiting`() {
        val empty = emptyList<String>()
        val emptyResult = ZoneBoundaryGuard.filterExplosionCandidates(
            candidates = empty,
            rawRadius = 4.0f,
            ignoresExplosion = { error("must not evaluate ignoresExplosion on empty list") },
            distanceSq = { error("must not evaluate distanceSq on empty list") },
            allow = { _, _, _ -> error("must not evaluate allow on empty list") }
        )
        assertSame(empty, emptyResult)

        val candidates = listOf(
            FakeEntity("at-boundary", ignores = false, distSq = 64.0, allow = true),
            FakeEntity("outside-range", ignores = false, distSq = 64.0001, allow = true),
            FakeEntity("ignored-by-flag", ignores = true, distSq = 0.0, allow = false),
            FakeEntity("denied-inside", ignores = false, distSq = 9.0, allow = false),
            FakeEntity("ignored-but-kept", ignores = true, distSq = 1.0, allow = true)
        )
        val recordedRanges = LinkedHashMap<String, Boolean>()
        val recordedRadii = LinkedHashMap<String, Double>()
        val distanceChecked = HashSet<String>()

        val kept = ZoneBoundaryGuard.filterExplosionCandidates(
            candidates = candidates,
            rawRadius = 4.0f,
            ignoresExplosion = { it.ignores },
            distanceSq = {
                distanceChecked.add(it.id)
                it.distSq
            },
            allow = { candidate, radius, inBlastRange ->
                recordedRadii[candidate.id] = radius
                recordedRanges[candidate.id] = inBlastRange
                candidate.allow
            }
        )

        assertEquals(listOf("at-boundary", "outside-range", "ignored-but-kept"), kept.map { it.id })
        assertEquals(true, recordedRanges["at-boundary"])
        assertEquals(false, recordedRanges["outside-range"])
        assertEquals(false, recordedRanges["ignored-by-flag"])
        assertEquals(true, recordedRanges["denied-inside"])
        assertEquals(false, recordedRanges["ignored-but-kept"])
        assertTrue(recordedRadii.values.all { it == 4.0 })
        assertFalse("ignored-by-flag" in distanceChecked)
        assertFalse("ignored-but-kept" in distanceChecked)
        assertTrue("at-boundary" in distanceChecked)
    }

    @Test
    fun `M-10 filterExplosionCandidates clamps sub-unit rawRadius before checking distanceSq`() {
        var seenRadius = 0.0
        var seenInRange = false
        val kept = ZoneBoundaryGuard.filterExplosionCandidates(
            candidates = listOf("inside-clamped"),
            rawRadius = 0.25f,
            ignoresExplosion = { false },
            distanceSq = { 4.0 },
            allow = { _, radius, inBlastRange ->
                seenRadius = radius
                seenInRange = inBlastRange
                true
            }
        )
        assertEquals(listOf("inside-clamped"), kept)
        assertEquals(1.0, seenRadius)
        assertTrue(seenInRange)
    }

    @Test
    fun `M-10 filterBlockPositions removes denied blocks in place and preserves allowed order`() {
        val allowedA = BlockPos(1, 64, 1)
        val denied = BlockPos(2, 64, 2)
        val allowedB = BlockPos(3, 64, 3)
        val blocks = mutableListOf(allowedA, denied, allowedB)

        ZoneBoundaryGuard.filterBlockPositions(blocks) { pos -> pos != denied }

        assertEquals(listOf(allowedA, allowedB), blocks)
    }

    @Test
    fun `ZoneSnapshot copy updating version preserves bansByZone map identity without rebuilding`() {
        val zoneId = UUID.randomUUID()
        val userId = UUID.randomUUID()
        val now = Instant.parse("2026-12-08T05:00:00Z")
        val ban = ZoneBanRecord(
            zoneId = zoneId,
            bannedUserUuid = userId,
            bannedBy = null,
            reason = "griefing",
            createdAt = now.minusSeconds(60),
            expiresAt = now.plusSeconds(3600)
        )
        val original = ZoneSnapshot.buildFromRecords(
            zones = emptyList(),
            bans = listOf(ban),
            loadedAt = now
        )
        val copied = original.copy(version = 42L)

        assertSame(original.bansByZone, copied.bansByZone)
        assertEquals(42L, copied.version)
        assertSame(ban, copied.activeBan(zoneId, userId, now))
        assertEquals(ZoneSnapshot(), ZoneSnapshot())

        val cache = ZoneSnapshotCache()
        assertTrue(cache.publish(original))
        assertEquals(1L, cache.snapshot().version)
        assertSame(original.bansByZone, cache.snapshot().bansByZone)
    }

    @Test
    fun `allowSpongeAbsorb candidate lookup includes chunk-indexed AABB zones alongside dimension zones deduplicated`() {
        val dimZone = ZoneRecord(
            zoneId = UUID.randomUUID(),
            zoneKey = "dim_overworld",
            displayName = "Overworld",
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
        val outpost = ZoneRecord(
            zoneId = UUID.randomUUID(),
            zoneKey = "outpost_a",
            displayName = "Outpost A",
            zoneType = ZoneType.GUILD_OUTPOST,
            subzoneRole = null,
            parentZoneId = dimZone.zoneId,
            ownerGuildId = UUID.randomUUID(),
            ownerUserUuid = null,
            dimensionId = "minecraft:overworld",
            bounds = ZoneBounds.Aabb3D(0, 60, 0, 40, 90, 40),
            priority = 10,
            operationalState = ZoneOperationalState.SAFE_HARBOR,
            stateReason = null,
            stateExpiresAt = null,
            trespassPolicy = TrespassPolicy.ALLOW_PASS,
            trespassGraceSeconds = 0,
            evictionPoint = null
        )
        val snapshot = ZoneSnapshot.buildFromRecords(zones = listOf(dimZone, outpost))
        val candidates = ZoneBoundaryGuard.findSpongeCandidateZones(
            snapshot = snapshot,
            dimId = "minecraft:overworld",
            minBx = -6,
            maxBx = 6,
            minBz = -6,
            maxBz = 6
        )
        val ids = candidates.map { it.zoneId }
        assertEquals(2, ids.size, "Expected both DIMENSION and overlapping AABB outpost deduplicated")
        assertTrue(dimZone.zoneId in ids)
        assertTrue(outpost.zoneId in ids)
    }

    @Test
    fun `isExplosionShieldImpactBlockedBySafezone blocks detonation, projectile launch origin, and causer inside SAFE_HARBOR unless admin`() {
        val iff = SocialIffResolver(PartyManager(), SocialSnapshotCache())
        val zoneCache = ZoneSnapshotCache()
        val evaluator = ZonePolicyEvaluator(zoneCache, iff)

        val safeId = UUID.randomUUID()
        val safezone = ZoneRecord(
            zoneId = safeId,
            zoneKey = "safe_harbor",
            displayName = "Safe Harbor",
            zoneType = ZoneType.GUILD_OUTPOST,
            subzoneRole = null,
            parentZoneId = null,
            ownerGuildId = UUID.randomUUID(),
            ownerUserUuid = null,
            dimensionId = "minecraft:overworld",
            bounds = ZoneBounds.Aabb3D(0, 0, 0, 40, 100, 40),
            priority = 10,
            operationalState = ZoneOperationalState.SAFE_HARBOR,
            stateReason = null,
            stateExpiresAt = null,
            trespassPolicy = TrespassPolicy.ALLOW_PASS,
            trespassGraceSeconds = 0,
            evictionPoint = null
        )
        zoneCache.publish(
            ZoneSnapshot.buildFromRecords(
                zones = listOf(safezone),
                flagsByZone = mapOf(safeId to mapOf(ZoneFlag.PVP_DAMAGE to FlagValue.DENY))
            )
        )

        // 1. Detonation inside safezone -> blocked
        assertTrue(
            ZoneBoundaryGuard.isExplosionShieldImpactBlockedBySafezone(
                evaluator = evaluator,
                explosionDim = "minecraft:overworld",
                explosionX = 20.0, explosionY = 64.0, explosionZ = 20.0
            )
        )
        // 2. Explosion outside safezone, but projectile launched inside safezone -> blocked
        assertTrue(
            ZoneBoundaryGuard.isExplosionShieldImpactBlockedBySafezone(
                evaluator = evaluator,
                explosionDim = "minecraft:overworld",
                explosionX = 120.0, explosionY = 64.0, explosionZ = 120.0,
                launchDim = "minecraft:overworld",
                launchX = 20.0, launchY = 64.0, launchZ = 20.0
            )
        )
        // 3. Explosion & launch outside safezone, but causer standing inside safezone -> blocked
        assertTrue(
            ZoneBoundaryGuard.isExplosionShieldImpactBlockedBySafezone(
                evaluator = evaluator,
                explosionDim = "minecraft:overworld",
                explosionX = 120.0, explosionY = 64.0, explosionZ = 120.0,
                launchDim = "minecraft:overworld",
                launchX = 110.0, launchY = 64.0, launchZ = 110.0,
                causerDim = "minecraft:overworld",
                causerX = 20.0, causerY = 64.0, causerZ = 20.0
            )
        )
        // 4. All three outside safezone -> allowed
        assertFalse(
            ZoneBoundaryGuard.isExplosionShieldImpactBlockedBySafezone(
                evaluator = evaluator,
                explosionDim = "minecraft:overworld",
                explosionX = 120.0, explosionY = 64.0, explosionZ = 120.0,
                launchDim = "minecraft:overworld",
                launchX = 110.0, launchY = 64.0, launchZ = 110.0,
                causerDim = "minecraft:overworld",
                causerX = 105.0, causerY = 64.0, causerZ = 105.0
            )
        )
        // 5. Admin bypass -> allowed even when inside safezone
        assertFalse(
            ZoneBoundaryGuard.isExplosionShieldImpactBlockedBySafezone(
                evaluator = evaluator,
                explosionDim = "minecraft:overworld",
                explosionX = 20.0, explosionY = 64.0, explosionZ = 20.0,
                launchDim = "minecraft:overworld",
                launchX = 20.0, launchY = 64.0, launchZ = 20.0,
                causerDim = "minecraft:overworld",
                causerX = 20.0, causerY = 64.0, causerZ = 20.0,
                isCauserAdmin = true
            )
        )
    }

    @Test
    fun `worldModifyingPlacePositions and raycastItemPlacePositions include EndCrystal and PlaceOnWater side-click above positions`() {
        val clicked = BlockPos(10, 64, 10)

        val crystalSide = ZoneEnforcementController.worldModifyingPlacePositions(clicked, Direction.NORTH, isEndCrystal = true)
        assertEquals(listOf(BlockPos(10, 64, 10), BlockPos(10, 64, 9), BlockPos(10, 65, 10)), crystalSide)

        val normalSide = ZoneEnforcementController.worldModifyingPlacePositions(clicked, Direction.NORTH, isEndCrystal = false)
        assertEquals(listOf(BlockPos(10, 64, 10), BlockPos(10, 64, 9)), normalSide)

        val lilySide = ZoneEnforcementController.raycastItemPlacePositions(clicked, Direction.EAST, isPlaceOnWater = true)
        assertEquals(
            listOf(BlockPos(10, 64, 10), BlockPos(11, 64, 10), BlockPos(10, 65, 10), BlockPos(11, 65, 10)),
            lilySide
        )

        val bucketSide = ZoneEnforcementController.raycastItemPlacePositions(clicked, Direction.EAST, isPlaceOnWater = false)
        assertEquals(listOf(BlockPos(10, 64, 10), BlockPos(11, 64, 10)), bucketSide)
    }
}
