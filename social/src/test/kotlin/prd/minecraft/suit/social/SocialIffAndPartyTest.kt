package prd.minecraft.suit.social

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import prd.minecraft.suit.thread.ServerSessionGuard
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.UUID

class SocialIffAndPartyTest {
    private class MutableClock(private var current: Instant) : Clock() {
        override fun getZone(): ZoneId = ZoneOffset.UTC
        override fun withZone(zone: ZoneId?): Clock = this
        override fun instant(): Instant = current
        fun advance(duration: Duration) {
            current = current.plus(duration)
        }
    }

    @Test
    fun `INV-SOC-002 deterministic IFF priority order enforces party over guild war and blocks friend bypass`() {
        val clock = MutableClock(Instant.parse("2026-12-02T00:00:00Z"))
        val partyManager = PartyManager(clock = clock)
        val cache = SocialSnapshotCache()
        val resolver = SocialIffResolver(partyManager, cache)

        val guildA = UUID.randomUUID()
        val guildB = UUID.randomUUID()
        val guildC = UUID.randomUUID()
        val roleId = UUID.randomUUID()

        val alice = UUID.randomUUID() // guildA
        val bob = UUID.randomUUID()   // guildA (same guild)
        val carol = UUID.randomUUID() // guildB (WAR with guildA)
        val dave = UUID.randomUUID()  // guildC (ALLY with guildA)
        val erin = UUID.randomUUID()  // no guild, accepted friend of alice
        val frank = UUID.randomUUID() // no guild, active mercenary for guildA

        val now = clock.instant()
        cache.publish(
            SocialSnapshot(
                acceptedFriendsByUser = mapOf(
                    alice to setOf(erin, carol),
                    erin to setOf(alice),
                    carol to setOf(alice)
                ),
                guildMemberByUser = mapOf(
                    alice to GuildMemberSnapshot(alice, guildA, roleId, GuildPermission.ALL_MASK, isLeader = true),
                    bob to GuildMemberSnapshot(bob, guildA, roleId, GuildPermission.DEFAULT_MEMBER_MASK, isLeader = false),
                    carol to GuildMemberSnapshot(carol, guildB, roleId, GuildPermission.ALL_MASK, isLeader = true),
                    dave to GuildMemberSnapshot(dave, guildC, roleId, GuildPermission.ALL_MASK, isLeader = true)
                ),
                diplomacyByPair = mapOf(
                    CanonicalUuidPair.of(guildA, guildB) to DiplomacyStatus.WAR,
                    CanonicalUuidPair.of(guildA, guildC) to DiplomacyStatus.ALLY
                ),
                mercenaryByUser = mapOf(
                    frank to listOf(ActiveMercenaryWindow(guildA, now.plusSeconds(60)))
                ),
                loadedAt = now
            )
        )

        // Bind current thread as Minecraft server thread to prove O(1) IFF makes ZERO DB calls (INV-SOC-002)
        ServerSessionGuard.bindServerThread(Thread.currentThread())
        try {
            // 0. SELF
            assertEquals(IffRelation.SELF, resolver.resolve(alice, alice, now = now).relation)

            // 2. SAME_GUILD_OR_MERC (same guild)
            val sameGuild = resolver.resolve(alice, bob, now = now)
            assertEquals(IffRelation.SAME_GUILD_OR_MERC, sameGuild.relation)
            assertTrue(sameGuild.friendlyFireBlocked)
            assertTrue(sameGuild.guildZoneFriendly)

            // 2. SAME_GUILD_OR_MERC (active mercenary -> expires immediately at now >= expiresAt)
            val activeMerc = resolver.resolve(alice, frank, now = now)
            assertEquals(IffRelation.SAME_GUILD_OR_MERC, activeMerc.relation)
            assertTrue(activeMerc.friendlyFireBlocked)
            assertTrue(resolver.isInGuildOrActiveMercenary(frank, guildA, now))

            val expiredMerc = resolver.resolve(alice, frank, now = now.plusSeconds(60))
            assertEquals(IffRelation.NEUTRAL, expiredMerc.relation)
            assertFalse(expiredMerc.friendlyFireBlocked)
            assertFalse(resolver.isInGuildOrActiveMercenary(frank, guildA, now.plusSeconds(60)))

            // 3. ALLIED_GUILD
            val allied = resolver.resolve(alice, dave, now = now)
            assertEquals(IffRelation.ALLIED_GUILD, allied.relation)
            assertTrue(allied.friendlyFireBlocked)
            assertTrue(allied.guildZoneFriendly)

            // 4. FRIEND — social convenience ONLY, NEVER bypasses combat IFF or zone protection!
            val friendRes = resolver.resolve(alice, erin, now = now)
            assertEquals(IffRelation.FRIEND, friendRes.relation)
            assertFalse(friendRes.friendlyFireBlocked)
            assertFalse(friendRes.guildZoneFriendly)

            // 5. WAR (even if accepted friend, friendly fire is NEVER blocked)
            val friendInWarGuild = resolver.resolve(alice, carol, now = now)
            assertFalse(friendInWarGuild.friendlyFireBlocked)
            assertFalse(friendInWarGuild.guildZoneFriendly)

            // 1. SAME_PARTY overrides WAR guild!
            val party = partyManager.createParty(alice).data!!
            assertTrue(partyManager.invite(alice, carol).success)
            assertTrue(partyManager.acceptInvite(carol, party.partyId).success)

            val partyOverride = resolver.resolve(alice, carol, now = now)
            assertEquals(IffRelation.SAME_PARTY, partyOverride.relation)
            assertTrue(partyOverride.friendlyFireBlocked)

            // Party leader toggles friendly fire allowed
            assertTrue(partyManager.setFriendlyFireAllowed(alice, true).success)
            val partyFfAllowed = resolver.resolve(alice, carol, now = now)
            assertEquals(IffRelation.SAME_PARTY, partyFfAllowed.relation)
            assertFalse(partyFfAllowed.friendlyFireBlocked)
        } finally {
            ServerSessionGuard.clearServerThread()
        }
    }

    @Test
    fun `PartyManager enforces max size cap, leader promotion, and reconnect grace expiry`() {
        val clock = MutableClock(Instant.parse("2026-12-02T01:00:00Z"))
        val manager = PartyManager(maxPartySize = 4, reconnectGrace = Duration.ofSeconds(30), clock = clock)

        val p1 = UUID.randomUUID()
        val p2 = UUID.randomUUID()
        val p3 = UUID.randomUUID()
        val p4 = UUID.randomUUID()
        val p5 = UUID.randomUUID()

        val party = manager.createParty(p1).data!!
        for (member in listOf(p2, p3, p4)) {
            assertTrue(manager.invite(p1, member).success)
            assertTrue(manager.acceptInvite(member, party.partyId).success)
        }
        // 5th player rejected at capacity 4
        assertFalse(manager.invite(p1, p5).success)

        // Disconnect p2 -> stays inside grace window, evicted after 30s
        manager.onPlayerDisconnect(p2)
        clock.advance(Duration.ofSeconds(29))
        assertTrue(manager.pruneExpiredDisconnects().isEmpty())
        assertNotNull(manager.partyOf(p2))

        clock.advance(Duration.ofSeconds(1))
        assertEquals(setOf(p2), manager.pruneExpiredDisconnects())
        assertNull(manager.partyOf(p2))

        // Leader leaves -> leadership auto-transfers to next member (p3)
        assertTrue(manager.leaveParty(p1).success)
        assertEquals(p3, manager.partyOf(p3)?.leaderUuid)
    }

    @Test
    fun `GuildPermission bitmask helpers evaluate flags accurately`() {
        val mask = GuildPermission.maskOf(GuildPermission.ZONE_BUILD, GuildPermission.DIPLOMACY)
        assertTrue(GuildPermission.hasPermission(mask, GuildPermission.ZONE_BUILD))
        assertTrue(GuildPermission.hasPermission(mask, GuildPermission.DIPLOMACY))
        assertFalse(GuildPermission.hasPermission(mask, GuildPermission.TREASURY))
        assertTrue(GuildPermission.hasPermission(GuildPermission.ALL_MASK, GuildPermission.KICK))
    }
}
