package prd.minecraft.suit.zone

import net.minecraft.core.BlockPos
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import prd.minecraft.suit.zone.world.ZoneBoundaryGuard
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
}
