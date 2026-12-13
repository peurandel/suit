package prd.minecraft.suit.social

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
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
    fun `CanonicalUuidPair matches PostgreSQL unsigned UUID ordering across signed-MSB boundary`() {
        val low = UUID.fromString("00000000-0000-4000-8000-000000000001")
        val high = UUID.fromString("80000000-0000-4000-8000-000000000001")
        // Java signed UUID.compareTo disagrees with PostgreSQL unsigned ordering here
        assertTrue(low.compareTo(high) > 0)

        val pair1 = CanonicalUuidPair.of(low, high)
        val pair2 = CanonicalUuidPair.of(high, low)
        assertEquals(low, pair1.first)
        assertEquals(high, pair1.second)
        assertEquals(pair1, pair2)

        // LSB signed-bit boundary check
        val lsbLow = UUID.fromString("12345678-1234-4000-0000-000000000001")
        val lsbHigh = UUID.fromString("12345678-1234-4000-8000-000000000001")
        val lsbPair = CanonicalUuidPair.of(lsbHigh, lsbLow)
        assertEquals(lsbLow, lsbPair.first)
        assertEquals(lsbHigh, lsbPair.second)

        // Fuzz 500 random v4 UUID pairs against canonical lowercase hex (identical to PG uuid < uuid)
        repeat(500) {
            val a = UUID.randomUUID()
            val b = UUID.randomUUID()
            if (a != b) {
                val p = CanonicalUuidPair.of(a, b)
                assertTrue(p.first.toString() < p.second.toString(), "Unsigned order mismatch for ${p.first} vs ${p.second}")
            }
        }
    }

    @Test
    fun `INV-SOC-002 deterministic IFF priority order preserves guild zone friendliness in parties and never masks WAR with FRIEND`() {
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

            // 5. WAR — NEVER masked by FRIEND in COMBAT_DAMAGE / ZONE_ACCESS
            val warCombat = resolver.resolve(alice, carol, context = IffContext.COMBAT_DAMAGE, now = now)
            assertEquals(IffRelation.WAR, warCombat.relation)
            assertFalse(warCombat.friendlyFireBlocked)
            assertFalse(warCombat.guildZoneFriendly)

            val warZone = resolver.resolve(alice, carol, context = IffContext.ZONE_ACCESS, now = now)
            assertEquals(IffRelation.WAR, warZone.relation)
            assertFalse(warZone.guildZoneFriendly)

            // In SOCIAL_INTERACTION, FRIEND is recognized while still granting zero combat/zone bypass
            val warSocial = resolver.resolve(alice, carol, context = IffContext.SOCIAL_INTERACTION, now = now)
            assertEquals(IffRelation.FRIEND, warSocial.relation)
            assertFalse(warSocial.friendlyFireBlocked)
            assertFalse(warSocial.guildZoneFriendly)

            // 1. SAME_PARTY overrides WAR guild for friendly fire, while keeping guildZoneFriendly = false for enemies
            //    and PRESERVING guildZoneFriendly = true for same-guild squadmates!
            val party = partyManager.createParty(alice).data!!
            assertTrue(partyManager.invite(alice, carol).success)
            assertTrue(partyManager.acceptInvite(carol, party.partyId).success)
            assertTrue(partyManager.invite(alice, bob).success)
            assertTrue(partyManager.acceptInvite(bob, party.partyId).success)

            val partyEnemy = resolver.resolve(alice, carol, now = now)
            assertEquals(IffRelation.SAME_PARTY, partyEnemy.relation)
            assertTrue(partyEnemy.friendlyFireBlocked)
            assertFalse(partyEnemy.guildZoneFriendly)

            val partySameGuild = resolver.resolve(alice, bob, now = now)
            assertEquals(IffRelation.SAME_PARTY, partySameGuild.relation)
            assertTrue(partySameGuild.friendlyFireBlocked)
            assertTrue(partySameGuild.guildZoneFriendly)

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
    fun `PartyManager enforces max size cap, block checks, invite cleanup, leader promotion, and reconnect grace expiry`() {
        val clock = MutableClock(Instant.parse("2026-12-02T01:00:00Z"))
        val blockedPairs = mutableSetOf<Pair<UUID, UUID>>()
        val manager = PartyManager(
            maxPartySize = 4,
            reconnectGrace = Duration.ofSeconds(30),
            clock = clock,
            isBlockedPredicate = { a, b -> (a to b) in blockedPairs || (b to a) in blockedPairs }
        )

        val p1 = UUID.randomUUID()
        val p2 = UUID.randomUUID()
        val p3 = UUID.randomUUID()
        val p4 = UUID.randomUUID()
        val p5 = UUID.randomUUID()
        val blockedUser = UUID.randomUUID()
        blockedPairs.add(p1 to blockedUser)

        val party = manager.createParty(p1).data!!
        // Blocked player cannot be invited; invalid TTL rejected
        assertFalse(manager.invite(p1, blockedUser).success)
        assertFalse(manager.invite(p1, p2, inviteTtl = Duration.ZERO).success)
        assertFalse(manager.invite(p1, p2, inviteTtl = Duration.ofHours(1)).success)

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

        // Invite p5 with 10s TTL, verify pruneExpiredDisconnects cleans expired invites
        assertTrue(manager.invite(p1, p5, inviteTtl = Duration.ofSeconds(10)).success)
        assertEquals(1, manager.pendingInviteCountForTest())
        clock.advance(Duration.ofSeconds(10))
        manager.pruneExpiredDisconnects()
        assertEquals(0, manager.pendingInviteCountForTest())

        // Re-invite p5, then disband after leader leaves -> pending invites cleared cleanly
        assertTrue(manager.leaveParty(p1).success)
        assertEquals(p3, manager.partyOf(p3)?.leaderUuid)
        assertTrue(manager.invite(p3, p5).success)
        assertEquals(1, manager.pendingInviteCountForTest())
        assertTrue(manager.disbandParty(p3).success)
        assertEquals(0, manager.pendingInviteCountForTest())
    }

    @Test
    fun `GuildPermission bitmask helpers evaluate flags and reject unknown bits accurately`() {
        val mask = GuildPermission.maskOf(GuildPermission.ZONE_BUILD, GuildPermission.DIPLOMACY)
        assertTrue(GuildPermission.hasPermission(mask, GuildPermission.ZONE_BUILD))
        assertTrue(GuildPermission.hasPermission(mask, GuildPermission.DIPLOMACY))
        assertFalse(GuildPermission.hasPermission(mask, GuildPermission.TREASURY))
        assertTrue(GuildPermission.hasPermission(GuildPermission.ALL_MASK, GuildPermission.KICK))
        assertTrue(GuildPermission.isValidMask(mask))
        assertTrue(GuildPermission.isValidMask(GuildPermission.ALL_MASK))
        assertFalse(GuildPermission.isValidMask(-1L))
        assertFalse(GuildPermission.isValidMask(1L shl 8))
    }

    @Test
    fun `isFriendlyToGuild honors guildless ally-merc and blocks warring prior-merc`() {
        val now = Instant.parse("2026-12-06T06:00:00Z")
        val targetGuild = UUID.randomUUID()
        val allyGuild = UUID.randomUUID()
        val enemyGuild = UUID.randomUUID()
        val roleId = UUID.randomUUID()
        val allyMerc = UUID.randomUUID()
        val warringPriorMerc = UUID.randomUUID()

        val clock = MutableClock(now)
        val cache = SocialSnapshotCache()
        cache.publish(
            SocialSnapshot(
                guildMemberByUser = mapOf(
                    warringPriorMerc to GuildMemberSnapshot(warringPriorMerc, enemyGuild, roleId, GuildPermission.DEFAULT_MEMBER_MASK, isLeader = false)
                ),
                diplomacyByPair = mapOf(
                    CanonicalUuidPair.of(targetGuild, allyGuild) to DiplomacyStatus.ALLY,
                    CanonicalUuidPair.of(targetGuild, enemyGuild) to DiplomacyStatus.WAR
                ),
                mercenaryByUser = mapOf(
                    allyMerc to listOf(ActiveMercenaryWindow(allyGuild, now.plusSeconds(3600))),
                    warringPriorMerc to listOf(ActiveMercenaryWindow(targetGuild, now.plusSeconds(3600)))
                ),
                loadedAt = now
            )
        )
        val resolver = SocialIffResolver(PartyManager(clock = clock), cache)
        assertTrue(resolver.isFriendlyToGuild(allyMerc, targetGuild, now))
        assertFalse(resolver.isFriendlyToGuild(warringPriorMerc, targetGuild, now))
    }

    @Test
    fun `onPlayerReconnect evicts expired members at or after deadline without sweep while keeping active grace windows`() {
        val clock = MutableClock(Instant.parse("2026-12-06T07:00:00Z"))
        val manager = PartyManager(reconnectGrace = Duration.ofSeconds(30), clock = clock)
        val p1 = UUID.randomUUID()
        val p2 = UUID.randomUUID()
        val p3 = UUID.randomUUID()
        val p4 = UUID.randomUUID()

        val party1 = manager.createParty(p1).data!!
        assertTrue(manager.invite(p1, p2).success)
        assertTrue(manager.acceptInvite(p2, party1.partyId).success)

        // Exact boundary (now == deadline): reconnect without pruneExpiredDisconnects must evict p1 and promote p2.
        manager.onPlayerDisconnect(p1)
        clock.advance(Duration.ofSeconds(30))
        manager.onPlayerReconnect(p1)
        assertNull(manager.partyOf(p1))
        val updatedParty = requireNotNull(manager.partyOf(p2))
        assertEquals(p2, updatedParty.leaderUuid)
        assertEquals(setOf(p2), updatedParty.members)

        // Past deadline for sole remaining member: reconnect disbands the party cleanly.
        manager.onPlayerDisconnect(p2)
        clock.advance(Duration.ofSeconds(31))
        manager.onPlayerReconnect(p2)
        assertNull(manager.partyOf(p2))
        assertTrue(manager.snapshot().partiesById.isEmpty())

        // Strictly before deadline: reconnect preserves membership even after original deadline elapses later.
        val party2 = manager.createParty(p3).data!!
        assertTrue(manager.invite(p3, p4).success)
        assertTrue(manager.acceptInvite(p4, party2.partyId).success)
        manager.onPlayerDisconnect(p4)
        clock.advance(Duration.ofSeconds(29))
        manager.onPlayerReconnect(p4)
        clock.advance(Duration.ofSeconds(10))
        assertTrue(manager.pruneExpiredDisconnects().isEmpty())
        assertEquals(setOf(p3, p4), manager.partyOf(p4)?.members)
    }

    @Test
    fun `PartySnapshot and PartyState collections are unmodifiable across all member counts`() {
        val manager = PartyManager()
        val p1 = UUID.randomUUID()
        val p2 = UUID.randomUUID()

        val created = manager.createParty(p1).data!!
        assertTrue(manager.invite(p1, p2).success)
        val joined = manager.acceptInvite(p2, created.partyId).data!!
        val snap = manager.snapshot()

        assertEquals(2, joined.members.size)
        @Suppress("UNCHECKED_CAST")
        assertThrows(UnsupportedOperationException::class.java) {
            (joined.members as MutableSet<UUID>).add(UUID.randomUUID())
        }
        @Suppress("UNCHECKED_CAST")
        assertThrows(UnsupportedOperationException::class.java) {
            (snap.partiesById as MutableMap<UUID, PartyState>).clear()
        }
        @Suppress("UNCHECKED_CAST")
        assertThrows(UnsupportedOperationException::class.java) {
            (snap.partyIdByMember as MutableMap<UUID, UUID>).clear()
        }
    }

    @Test
    fun `BK-005 HOSTILE conflict on dual affiliation withholds friendly and allied protection while WAR still outranks HOSTILE`() {
        val now = Instant.parse("2026-12-13T00:00:00Z")
        val targetGuild = UUID.randomUUID()
        val allyGuild = UUID.randomUUID()
        val hostileGuild = UUID.randomUUID()
        val warGuild = UUID.randomUUID()
        val roleId = UUID.randomUUID()

        val targetMember = UUID.randomUUID()
        val hostileDoubleAgent = UUID.randomUUID() // own hostileGuild + merc for targetGuild
        val warAndHostileAgent = UUID.randomUUID() // own warGuild + merc for hostileGuild
        val alliedHostileMerc = UUID.randomUUID()  // merc for allyGuild AND merc for hostileGuild

        val cache = SocialSnapshotCache()
        cache.publish(
            SocialSnapshot(
                guildMemberByUser = mapOf(
                    targetMember to GuildMemberSnapshot(targetMember, targetGuild, roleId, GuildPermission.DEFAULT_MEMBER_MASK, isLeader = false),
                    hostileDoubleAgent to GuildMemberSnapshot(hostileDoubleAgent, hostileGuild, roleId, GuildPermission.DEFAULT_MEMBER_MASK, isLeader = false),
                    warAndHostileAgent to GuildMemberSnapshot(warAndHostileAgent, warGuild, roleId, GuildPermission.DEFAULT_MEMBER_MASK, isLeader = false)
                ),
                diplomacyByPair = mapOf(
                    CanonicalUuidPair.of(targetGuild, allyGuild) to DiplomacyStatus.ALLY,
                    CanonicalUuidPair.of(targetGuild, hostileGuild) to DiplomacyStatus.HOSTILE,
                    CanonicalUuidPair.of(targetGuild, warGuild) to DiplomacyStatus.WAR
                ),
                mercenaryByUser = mapOf(
                    hostileDoubleAgent to listOf(ActiveMercenaryWindow(targetGuild, now.plusSeconds(3600))),
                    warAndHostileAgent to listOf(ActiveMercenaryWindow(hostileGuild, now.plusSeconds(3600))),
                    alliedHostileMerc to listOf(
                        ActiveMercenaryWindow(allyGuild, now.plusSeconds(3600)),
                        ActiveMercenaryWindow(hostileGuild, now.plusSeconds(3600))
                    )
                ),
                loadedAt = now
            )
        )
        val resolver = SocialIffResolver(PartyManager(clock = MutableClock(now)), cache)

        val hostileRes = resolver.resolve(hostileDoubleAgent, targetMember, IffContext.COMBAT_DAMAGE, now)
        assertEquals(IffRelation.HOSTILE, hostileRes.relation)
        assertFalse(hostileRes.friendlyFireBlocked)
        assertFalse(hostileRes.guildZoneFriendly)
        assertFalse(resolver.isFriendlyToGuild(hostileDoubleAgent, targetGuild, now))
        assertFalse(resolver.isFriendlyToGuild(alliedHostileMerc, targetGuild, now))

        val warOverHostile = resolver.resolve(warAndHostileAgent, targetMember, IffContext.COMBAT_DAMAGE, now)
        assertEquals(IffRelation.WAR, warOverHostile.relation)
    }
}
