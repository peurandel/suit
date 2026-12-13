package prd.minecraft.suit.zone

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import prd.minecraft.suit.database.DatabaseConfig
import prd.minecraft.suit.database.DatabaseHandle
import prd.minecraft.suit.social.PartyManager
import prd.minecraft.suit.social.SocialIffResolver
import prd.minecraft.suit.social.SocialService
import prd.minecraft.suit.social.SocialSnapshotCache
import java.sql.DriverManager
import java.util.UUID
import prd.minecraft.suit.social.createGuild

class AuditBatch5ZoneOptPostgresTest {

    @Test
    fun `O-08 and O-09 primaryZoneAt matches zonesAt, virtual mothership is cached, wilderness chunk fast-path works, and shieldRootZones precomputed`() {
        val rootId = UUID.randomUUID()
        val subId = UUID.randomUUID()
        val root = ZoneRecord(
            zoneId = rootId,
            zoneKey = "root_opt",
            displayName = "Root Opt",
            zoneType = ZoneType.GUILD_OUTPOST,
            subzoneRole = null,
            parentZoneId = null,
            ownerGuildId = UUID.randomUUID(),
            ownerUserUuid = null,
            dimensionId = "minecraft:overworld",
            bounds = ZoneBounds.Aabb3D(0, 60, 0, 50, 90, 50),
            priority = 20,
            operationalState = ZoneOperationalState.SAFE_HARBOR,
            stateReason = null,
            stateExpiresAt = null,
            trespassPolicy = TrespassPolicy.ALLOW_PASS,
            trespassGraceSeconds = 0,
            evictionPoint = null
        )
        val sub = ZoneRecord(
            zoneId = subId,
            zoneKey = "sub_opt",
            displayName = "Sub Opt",
            zoneType = ZoneType.GUILD_SUBZONE,
            subzoneRole = SubzoneRole.CABIN,
            parentZoneId = rootId,
            ownerGuildId = root.ownerGuildId,
            ownerUserUuid = null,
            dimensionId = "minecraft:overworld",
            bounds = ZoneBounds.Aabb3D(10, 65, 10, 20, 75, 20),
            priority = 40,
            operationalState = ZoneOperationalState.SAFE_HARBOR,
            stateReason = null,
            stateExpiresAt = null,
            trespassPolicy = TrespassPolicy.ALLOW_PASS,
            trespassGraceSeconds = 0,
            evictionPoint = null
        )
        val schedule = ZoneShieldScheduleRecord(
            zoneId = rootId,
            activeDayMask = 127,
            activeStartMinuteUtc = 0,
            activeDurationMinutes = 60,
            pendingDayMask = null,
            pendingStartMinuteUtc = null,
            pendingDurationMinutes = null,
            pendingEffectiveAt = null,
            warGraceHours = 24,
            shieldHp = 500L,
            shieldMaxHp = 1000L,
            shieldInvulnerable = false,
            shieldRebootLockedUntil = null,
            shieldEpoch = 1L
        )
        val snap = ZoneSnapshot.buildFromRecords(
            zones = listOf(root, sub),
            shieldSchedules = mapOf(rootId to schedule)
        )

        // primaryZoneAt matches zonesAt().firstOrNull() inside subzone, inside root only, and in wilderness
        assertEquals(sub, snap.primaryZoneAt("minecraft:overworld", 15.0, 70.0, 15.0))
        assertEquals(snap.zonesAt("minecraft:overworld", 15.0, 70.0, 15.0).firstOrNull(), snap.primaryZoneAt("minecraft:overworld", 15.0, 70.0, 15.0))
        assertEquals(root, snap.primaryZoneAt("minecraft:overworld", 40.0, 70.0, 40.0))
        assertEquals(null, snap.primaryZoneAt("minecraft:overworld", 500.0, 70.0, 500.0))

        // Wilderness chunk fast-path returns false without inspecting blocks
        assertTrue(snap.hasPotentialZoneAt("minecraft:overworld", 15, 15, null))
        assertFalse(snap.hasPotentialZoneAt("minecraft:overworld", 500, 500, null))

        // Virtual mothership ZoneRecord is cached by equality
        val cfg = VirtualMothershipFallback(true, "minecraft:overworld", 0.0, 0.0, 64.0, true)
        assertSame(ZoneSnapshot.buildVirtualMothershipZone(cfg), ZoneSnapshot.buildVirtualMothershipZone(cfg.copy()))

        // shieldRootZones contains ONLY the root zone with a shield schedule
        assertEquals(listOf(root), snap.shieldRootZones)
    }

    @Test
    fun `O-09 and O-10 batch shield checkpoint persistence and ZoneSnapshotCache refresh coalescing on PostgreSQL`() = runBlocking {
        val cfg = DatabaseConfig.fromTestEnv()
        assumeTrue(cfg != null, "PostgreSQL test env (SUIT_TEST_DB_URL) not configured")
        val schemaName = "suit_b5zone_${UUID.randomUUID().toString().replace("-", "").take(12)}"
        val db = DatabaseHandle.connect(cfg!!.copy(schema = schemaName), runMigrations = true)
        try {
            val users = prd.minecraft.suit.database.UserRepository(db)
            val socialCache = SocialSnapshotCache()
            val socialService = SocialService(db, socialCache)
            val zoneCache = ZoneSnapshotCache()
            val zoneService = ZoneService(db, zoneCache)

            val leader1 = UUID.randomUUID()
            val leader2 = UUID.randomUUID()
            users.upsertOnJoin(leader1, "B5Leader1")
            users.upsertOnJoin(leader2, "B5Leader2")
            val g1 = socialService.createGuild(leader1, "GuildOne", "G1").data!!
            val g2 = socialService.createGuild(leader2, "GuildTwo", "G2").data!!

            val z1 = zoneService.createRootZone(
                actorUuid = leader1,
                isAdmin = true,
                rawZoneKey = "b5_outpost_1",
                rawDisplayName = "B5 Outpost 1",
                zoneType = ZoneType.GUILD_OUTPOST,
                dimensionId = "minecraft:overworld",
                bounds = ZoneBounds.Aabb3D(0, 60, 0, 32, 90, 32),
                ownerGuildId = g1.guildId
            ).data!!
            val z2 = zoneService.createRootZone(
                actorUuid = leader2,
                isAdmin = true,
                rawZoneKey = "b5_outpost_2",
                rawDisplayName = "B5 Outpost 2",
                zoneType = ZoneType.GUILD_OUTPOST,
                dimensionId = "minecraft:overworld",
                bounds = ZoneBounds.Aabb3D(100, 60, 100, 132, 90, 132),
                ownerGuildId = g2.guildId
            ).data!!

            // O-09: Batch persist dirty shield HP checkpoints in 1 TX with epoch CAS
            val s1 = zoneCache.snapshot().shieldSchedulesByZone[z1.zoneId]!!
            val s2 = zoneCache.snapshot().shieldSchedulesByZone[z2.zoneId]!!
            val updatedCount = zoneService.persistShieldHpCheckpointsBatch(
                mapOf(
                    z1.zoneId to ShieldCheckpoint(hp = s1.shieldHp - 150L, epoch = s1.shieldEpoch),
                    z2.zoneId to ShieldCheckpoint(hp = s2.shieldHp - 250L, epoch = s2.shieldEpoch)
                )
            )
            assertEquals(2, updatedCount, "Both shield HP checkpoints must persist in 1 batched TX")

            // Stale epoch must be ignored by batch CAS
            val staleCount = zoneService.persistShieldHpCheckpointsBatch(
                mapOf(
                    z1.zoneId to ShieldCheckpoint(hp = 10L, epoch = s1.shieldEpoch + 99L)
                )
            )
            assertEquals(0, staleCount)

            val refreshed = zoneCache.refreshFromDatabase(db)
            assertEquals(s1.shieldHp - 150L, refreshed.shieldSchedulesByZone[z1.zoneId]!!.shieldHp)
            assertEquals(s2.shieldHp - 250L, refreshed.shieldSchedulesByZone[z2.zoneId]!!.shieldHp)

            // O-10: Coalescing 16 concurrent ZoneSnapshotCache.refreshFromDatabase calls
            zoneCache.refreshDbQueryCount.set(0L)
            val snaps = (1..16).map {
                async(Dispatchers.IO) { zoneCache.refreshFromDatabase(db) }
            }.awaitAll()
            assertEquals(16, snaps.size)
            val scans = zoneCache.refreshDbQueryCount.get()
            assertTrue(
                scans in 1L..8L,
                "Expected 16 concurrent zone refreshes to coalesce well below 16 scans, got $scans"
            )
        } finally {
            db.close()
            runCatching {
                DriverManager.getConnection(cfg.jdbcUrl, cfg.username, cfg.password).use { conn ->
                    conn.createStatement().use { st -> st.execute("DROP SCHEMA IF EXISTS \"$schemaName\" CASCADE") }
                }
            }
        }
    }

    @Test
    fun `ZoneSnapshotCache rejects stale snapshot versions and preserves pending dirty state across publish`() {
        val cache = ZoneSnapshotCache()
        var listenerCalls = 0
        cache.addPublishListener { listenerCalls++ }

        assertTrue(cache.publish(ZoneSnapshot(version = 3L)))
        assertEquals(3L, cache.snapshot().version)
        assertEquals(1, listenerCalls)
        assertFalse(cache.isDirty())

        // Mark dirty (requestedVersion -> 4); stale v2 must be rejected without firing listeners or clearing dirty
        cache.markDirty()
        assertTrue(cache.isDirty())
        assertFalse(cache.publish(ZoneSnapshot(version = 2L)))
        assertEquals(3L, cache.snapshot().version)
        assertEquals(1, listenerCalls)
        assertTrue(cache.isDirty())

        // Re-publishing v3 while requestedVersion == 4 must NOT clear dirty
        assertTrue(cache.publish(ZoneSnapshot(version = 3L)))
        assertTrue(cache.isDirty())

        // Publishing v4 resolves pending dirty
        assertTrue(cache.publish(ZoneSnapshot(version = 4L)))
        assertFalse(cache.isDirty())
        assertEquals(4L, cache.snapshot().version)
    }
}
