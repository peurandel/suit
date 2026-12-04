package prd.minecraft.suit.social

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
import java.sql.DriverManager
import java.time.Instant
import java.util.UUID

class AuditBatch5SocialOptTest {

    @Test
    fun `O-01 SocialIffResolver returns pre-allocated static instances and adjacency map resolves symmetric diplomacy`() {
        val g1 = UUID.randomUUID()
        val g2 = UUID.randomUUID()
        val g3 = UUID.randomUUID()
        val p1 = UUID.randomUUID()
        val p2 = UUID.randomUUID()
        val p3 = UUID.randomUUID()
        val p4 = UUID.randomUUID()
        val role = UUID.randomUUID()

        val snap = SocialSnapshot(
            guildMemberByUser = mapOf(
                p1 to GuildMemberSnapshot(p1, g1, role, 0L, true),
                p2 to GuildMemberSnapshot(p2, g1, role, 0L, false),
                p3 to GuildMemberSnapshot(p3, g2, role, 0L, true),
                p4 to GuildMemberSnapshot(p4, g3, role, 0L, true)
            ),
            diplomacyByPair = mapOf(
                CanonicalUuidPair.of(g1, g2) to DiplomacyStatus.ALLY,
                CanonicalUuidPair.of(g1, g3) to DiplomacyStatus.WAR
            )
        )
        assertEquals(DiplomacyStatus.ALLY, snap.diplomacyBetween(g1, g2))
        assertEquals(DiplomacyStatus.ALLY, snap.diplomacyBetween(g2, g1))
        assertEquals(DiplomacyStatus.WAR, snap.diplomacyBetween(g1, g3))
        assertEquals(DiplomacyStatus.WAR, snap.diplomacyBetween(g3, g1))
        assertEquals(DiplomacyStatus.NEUTRAL, snap.diplomacyBetween(g2, g3))

        val cache = SocialSnapshotCache().apply { publish(snap) }
        val partyMgr = PartyManager()
        val resolver = SocialIffResolver(partyMgr, cache)
        val now = Instant.now()

        // Pre-allocated static constants return the exact same object reference across calls (zero allocation)
        assertSame(resolver.resolve(p1, p1, IffContext.COMBAT_DAMAGE, now), resolver.resolve(p2, p2, IffContext.COMBAT_DAMAGE, now))
        assertSame(resolver.resolve(p1, p2, IffContext.COMBAT_DAMAGE, now), resolver.resolve(p2, p1, IffContext.COMBAT_DAMAGE, now))
        assertSame(resolver.resolve(p1, p3, IffContext.COMBAT_DAMAGE, now), resolver.resolve(p3, p1, IffContext.COMBAT_DAMAGE, now))
        assertSame(resolver.resolve(p1, p4, IffContext.COMBAT_DAMAGE, now), resolver.resolve(p4, p1, IffContext.COMBAT_DAMAGE, now))
        assertSame(resolver.resolve(p3, p4, IffContext.COMBAT_DAMAGE, now), resolver.resolve(p4, p3, IffContext.COMBAT_DAMAGE, now))
        assertEquals(IffRelation.ALLIED_GUILD, resolver.resolve(p1, p3, IffContext.COMBAT_DAMAGE, now).relation)
        assertEquals(IffRelation.WAR, resolver.resolve(p1, p4, IffContext.COMBAT_DAMAGE, now).relation)
        assertEquals(IffRelation.NEUTRAL, resolver.resolve(p3, p4, IffContext.COMBAT_DAMAGE, now).relation)
    }

    @Test
    fun `O-02 SocialSnapshotCache coalesces concurrent refreshFromDatabase bursts via requestedVersion and loadedVersion`() = runBlocking {
        val cfg = DatabaseConfig.fromTestEnv()
        assumeTrue(cfg != null, "PostgreSQL test env (SUIT_TEST_DB_URL) not configured")
        val schemaName = "suit_b5soc_${UUID.randomUUID().toString().replace("-", "").take(12)}"
        val db = DatabaseHandle.connect(cfg!!.copy(schema = schemaName), runMigrations = true)
        try {
            val cache = SocialSnapshotCache()
            cache.refreshDbQueryCount.set(0L)

            val results = (1..16).map {
                async(Dispatchers.IO) { cache.refreshFromDatabase(db) }
            }.awaitAll()
            assertEquals(16, results.size)
            val queriesExecuted = cache.refreshDbQueryCount.get()
            assertTrue(
                queriesExecuted in 1L..8L,
                "Expected 16 concurrent social refreshes to coalesce well below 16 DB scans, got $queriesExecuted"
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
    fun `SocialSnapshotCache rejects stale snapshot versions, preserves dirty state, and resolves mercenary lookup in O(1)`() {
        val cache = SocialSnapshotCache()
        val u1 = UUID.randomUUID()
        val g1 = UUID.randomUUID()
        val g2 = UUID.randomUUID()
        val now = java.time.Instant.now()

        val v5 = SocialSnapshot(
            mercenaryByUser = mapOf(u1 to listOf(ActiveMercenaryWindow(g1, now.plusSeconds(300)))),
            version = 5L
        )
        assertTrue(cache.publish(v5))
        assertEquals(5L, cache.snapshot().version)
        assertFalse(cache.isDirty())
        assertTrue(cache.snapshot().isInGuildOrActiveMercenary(u1, g1, now))
        assertFalse(cache.snapshot().isInGuildOrActiveMercenary(u1, g2, now))
        assertFalse(cache.snapshot().isInGuildOrActiveMercenary(u1, g1, now.plusSeconds(301)))

        // Mark dirty (requestedVersion -> 6); publishing stale v4 MUST be rejected and keep isDirty == true
        cache.markDirty()
        assertTrue(cache.isDirty())
        val staleV4 = SocialSnapshot(version = 4L)
        assertFalse(cache.publish(staleV4), "Stale version must not overwrite newer snapshot")
        assertEquals(5L, cache.snapshot().version)
        assertTrue(cache.isDirty(), "Rejected stale publish must not clear dirty state")
        assertTrue(cache.snapshot().isInGuildOrActiveMercenary(u1, g1, now))

        // Publishing v5 again while requestedVersion == 6 keeps isDirty == true
        assertTrue(cache.publish(v5))
        assertTrue(cache.isDirty(), "Publishing version < requestedVersion must preserve pending dirty state")

        // Publishing v6 catches up requestedVersion and clears dirty
        assertTrue(cache.publish(SocialSnapshot(version = 6L)))
        assertFalse(cache.isDirty())
        assertEquals(6L, cache.snapshot().version)
    }
}
