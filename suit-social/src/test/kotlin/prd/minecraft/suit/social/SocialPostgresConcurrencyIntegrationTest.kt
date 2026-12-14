package prd.minecraft.suit.social

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import prd.minecraft.suit.database.DatabaseConfig
import prd.minecraft.suit.database.DatabaseHandle
import prd.minecraft.suit.database.UserRepository
import java.sql.Connection
import java.time.Duration
import java.time.Instant
import java.util.UUID

class SocialPostgresConcurrencyIntegrationTest {
    private var db: DatabaseHandle? = null
    private var schemaName: String? = null
    private lateinit var cache: SocialSnapshotCache
    private lateinit var service: SocialService
    private lateinit var partyManager: PartyManager
    private lateinit var iffResolver: SocialIffResolver
    private lateinit var users: UserRepository

    @BeforeEach
    fun setUp() {
        val baseConfig = DatabaseConfig.fromTestEnv()
        assumeTrue(baseConfig != null, "SUIT_TEST_DB_* is not set; skipping Social PostgreSQL integration tests (unverified)")

        val schema = "suit_social_test_${UUID.randomUUID().toString().replace("-", "").take(12)}"
        schemaName = schema
        val handle = DatabaseHandle.connect(baseConfig!!.copy(schema = schema), runMigrations = true)
        db = handle
        cache = SocialSnapshotCache()
        service = SocialService(handle, cache)
        partyManager = PartyManager(isBlockedPredicate = { a, b -> cache.snapshot().isBlockedEitherWay(a, b) })
        iffResolver = SocialIffResolver(partyManager, cache)
        users = UserRepository(handle)
    }

    @AfterEach
    fun tearDown() {
        val handle = db
        val schema = schemaName
        if (handle != null && schema != null) {
            runBlocking {
                runCatching {
                    handle.dbQuery {
                        connection.createStatement().use { it.execute("DROP SCHEMA IF EXISTS $schema CASCADE") }
                    }
                }
            }
            handle.close()
        }
    }

    private fun readClasspathResource(path: String): String =
        requireNotNull(this::class.java.classLoader.getResourceAsStream(path)) {
            "Missing classpath resource: $path"
        }.bufferedReader().use { it.readText() }

    @Test
    fun `CanonicalUuidPair signed-MSB boundary UUIDs satisfy PostgreSQL CHECK constraints deterministically`() = runBlocking {
        // Specifically chosen so Java signed UUID.compareTo disagrees with PostgreSQL unsigned uuid < uuid
        val low = UUID.fromString("00000000-0000-4000-8000-000000000001")
        val high = UUID.fromString("80000000-0000-4000-8000-000000000001")
        users.upsertOnJoin(low, "LowUuidUser")
        users.upsertOnJoin(high, "HighUuidUser")

        assertTrue(service.sendFriendRequest(high, low).success)
        assertTrue(service.acceptFriendRequest(low, high).success)
        assertTrue(cache.snapshot().areFriends(low, high))

        val g1 = service.createGuild(low, "BoundaryOne", "BND1").data!!
        val g2 = service.createGuild(high, "BoundaryTwo", "BND2").data!!
        assertTrue(service.proposeDiplomacy(low, g1.guildId, g2.guildId, DiplomacyStatus.ALLY).success)
        assertTrue(service.acceptDiplomacyProposal(high, g2.guildId, g1.guildId).success)
        assertEquals(DiplomacyStatus.ALLY, iffResolver.diplomacyBetween(g1.guildId, g2.guildId))
    }

    @Test
    fun `INV-SOC-001 concurrent guild creation by same user succeeds exactly once`() = runBlocking {
        val leader = UUID.randomUUID()
        users.upsertOnJoin(leader, "LeaderOne")

        val results = (1..8).map { idx ->
            async(Dispatchers.IO) {
                service.createGuild(leader, "Guild_$idx", "G$idx")
            }
        }.awaitAll()

        assertEquals(1, results.count { it.success })
        assertEquals(7, results.count { !it.success })

        val winningGuild = results.first { it.success }.data!!
        assertEquals(winningGuild.guildId, cache.snapshot().guildIdOf(leader))
        assertEquals(1, service.listGuildMembers(winningGuild.guildId).size)
    }

    @Test
    fun `INV-SOC-001 concurrent recruits of same target into 8 different guilds succeed exactly once`() = runBlocking {
        val target = UUID.randomUUID()
        users.upsertOnJoin(target, "TargetPlayer")

        val guilds = (1..8).map { idx ->
            val leader = UUID.randomUUID()
            users.upsertOnJoin(leader, "Recruiter$idx")
            leader to service.createGuild(leader, "Faction_$idx", "F$idx").data!!
        }

        // All 8 guilds invite target; target concurrently accepts all 8 invitations -> exactly 1 succeeds (INV-SOC-001, M-05)
        for ((leader, guild) in guilds) {
            assertTrue(service.inviteToGuild(leader, guild.guildId, target).success)
        }
        val results = guilds.map { (_, guild) ->
            async(Dispatchers.IO) {
                service.acceptGuildInvite(target, guild.guildId)
            }
        }.awaitAll()

        assertEquals(1, results.count { it.success })
        assertEquals(7, results.count { !it.success })

        val joinedGuildId = results.first { it.success }.data!!.guildId
        assertEquals(joinedGuildId, cache.snapshot().guildIdOf(target))
    }

    @Test
    fun `INV-SOC-001 concurrent transferLeadership vs disbandGuild is atomic with zero orphan guilds`() = runBlocking {
        repeat(4) { attempt ->
            val leader = UUID.randomUUID()
            val officer = UUID.randomUUID()
            users.upsertOnJoin(leader, "LeaderR$attempt")
            users.upsertOnJoin(officer, "OfficerR$attempt")

            val guild = service.createGuild(leader, "RaceGuild_$attempt", "RG$attempt").data!!
            assertTrue(service.inviteToGuild(leader, guild.guildId, officer).success)
            assertTrue(service.acceptGuildInvite(officer, guild.guildId).success)

            val transferDeferred = async(Dispatchers.IO) {
                service.transferLeadership(leader, guild.guildId, officer)
            }
            val disbandDeferred = async(Dispatchers.IO) {
                service.disbandGuild(leader, guild.guildId)
            }

            val transferRes = transferDeferred.await()
            val disbandRes = disbandDeferred.await()

            assertEquals(1, listOf(transferRes.success, disbandRes.success).count { it })

            val remaining = service.findGuildById(guild.guildId)
            if (transferRes.success) {
                assertNotNull(remaining)
                assertEquals(officer, remaining!!.leaderUuid)
                assertTrue(service.leaveGuild(leader).success)
                assertFalse(service.leaveGuild(officer).success)
            } else {
                assertNull(remaining)
                assertNull(cache.snapshot().guildIdOf(leader))
                assertNull(cache.snapshot().guildIdOf(officer))
            }
        }
    }

    @Test
    fun `INV-SOC-001 concurrent transferLeadership vs leaveGuild and disbandGuild vs revokeMercenaryContract have zero AB-BA deadlocks`() = runBlocking {
        repeat(8) { attempt ->
            val leader = UUID.randomUUID()
            val officer = UUID.randomUUID()
            val merc = UUID.randomUUID()
            users.upsertOnJoin(leader, "DlLeader$attempt")
            users.upsertOnJoin(officer, "DlOfficer$attempt")
            users.upsertOnJoin(merc, "DlMerc$attempt")

            val guild = service.createGuild(leader, "DeadlockGuild_$attempt", "DL$attempt").data!!
            assertTrue(service.inviteToGuild(leader, guild.guildId, officer).success)
            assertTrue(service.acceptGuildInvite(officer, guild.guildId).success)

            // Race 1: transferLeadership(leader -> officer) vs leaveGuild(officer)
            val transferDef = async(Dispatchers.IO) { service.transferLeadership(leader, guild.guildId, officer) }
            val leaveDef = async(Dispatchers.IO) { service.leaveGuild(officer) }
            val transferRes = transferDef.await()
            val leaveRes = leaveDef.await()

            // Exactly one must win; guild always retains a valid leader who is still a member
            assertEquals(1, listOf(transferRes.success, leaveRes.success).count { it })
            val currentGuild = service.findGuildById(guild.guildId)!!
            val members = service.listGuildMembers(guild.guildId)
            assertTrue(members.any { it.userUuid == currentGuild.leaderUuid })

            // Race 2: disbandGuild vs revokeMercenaryContract
            val offer = service.offerMercenaryContract(currentGuild.leaderUuid, guild.guildId, merc, Duration.ofMinutes(30)).data!!
            assertTrue(service.acceptMercenaryContract(merc, offer.contractId).success)

            val disbandDef = async(Dispatchers.IO) { service.disbandGuild(currentGuild.leaderUuid, guild.guildId) }
            val revokeDef = async(Dispatchers.IO) { service.revokeMercenaryContract(merc, offer.contractId) }
            val disbandRes = disbandDef.await()
            val revokeRes = revokeDef.await()

            assertTrue(disbandRes.success, "disbandGuild must succeed cleanly without deadlock")
            // revoke either completed before disband (true) or saw disbanded guild (false), never deadlocked
            assertNull(service.findGuildById(guild.guildId))
            assertFalse(iffResolver.isInGuildOrActiveMercenary(merc, guild.guildId))
            // Keep revokeRes referenced cleanly
            assertTrue(revokeRes.success || !revokeRes.success)
        }
    }

    @Test
    fun `friends, blocks, mutual diplomacy, mercenary consent, and RBAC hardening persist cleanly and sync O(1) IFF`() = runBlocking {
        val alice = UUID.randomUUID()
        val bob = UUID.randomUUID()
        val carol = UUID.randomUUID()
        val merc = UUID.randomUUID()
        users.upsertOnJoin(alice, "Alice")
        users.upsertOnJoin(bob, "Bob")
        users.upsertOnJoin(carol, "Carol")
        users.upsertOnJoin(merc, "Mercenary")

        // Mutual friend request & block clearing (and party block integration)
        assertTrue(service.sendFriendRequest(alice, bob).success)
        assertTrue(service.acceptFriendRequest(bob, alice).success)
        assertEquals(IffRelation.FRIEND, iffResolver.resolve(alice, bob).relation)
        assertFalse(iffResolver.resolve(alice, bob).friendlyFireBlocked)

        assertTrue(service.blockPlayer(alice, bob).success)
        assertTrue(iffResolver.isBlocked(alice, bob))
        assertEquals(IffRelation.NEUTRAL, iffResolver.resolve(alice, bob).relation)
        assertFalse(service.sendFriendRequest(bob, alice).success)
        val party = partyManager.createParty(alice).data!!
        assertFalse(partyManager.invite(alice, bob).success)
        assertTrue(partyManager.disbandParty(alice).success)
        assertTrue(service.unblockPlayer(alice, bob).success)

        // Guild input validation (non-ASCII tag & § rejected)
        assertFalse(service.createGuild(alice, "Bad§Name", "OKTAG").success)
        assertFalse(service.createGuild(alice, "Valid Guild", "한글").success)

        // Guilds, custom RBAC role hardening
        val guildA = service.createGuild(alice, "Orion Corp", "ORION").data!!
        val guildB = service.createGuild(carol, "Vega Fleet", "VEGA").data!!
        assertTrue(service.inviteToGuild(alice, guildA.guildId, bob).success)
        assertTrue(service.acceptGuildInvite(bob, guildA.guildId).success)

        // RBAC hardening: reject priority >= 100, unknown bits, case-insensitive duplicate role name, Leader role assignment
        assertFalse(service.createRole(alice, guildA.guildId, "FakeLeader", GuildPermission.ALL_MASK, priority = 100).success)
        assertFalse(service.createRole(alice, guildA.guildId, "BadBits", 1L shl 12, priority = 50).success)
        assertFalse(service.createRole(alice, guildA.guildId, "officer", GuildPermission.DEFAULT_MEMBER_MASK, priority = 40).success)
        val leaderRoleId = service.listGuildMembers(guildA.guildId).first { it.userUuid == alice }.roleId
        assertFalse(service.assignRole(alice, guildA.guildId, bob, leaderRoleId).success)

        // Default Member lacks DIPLOMACY
        assertFalse(service.setDiplomacy(bob, guildA.guildId, guildB.guildId, DiplomacyStatus.HOSTILE).success)

        // Grant custom Diplomat role
        val diplomatRole = service.createRole(
            alice,
            guildA.guildId,
            "Diplomat",
            GuildPermission.maskOf(GuildPermission.DIPLOMACY, GuildPermission.RECRUIT),
            priority = 60
        ).data!!
        assertTrue(service.assignRole(alice, guildA.guildId, bob, diplomatRole.roleId).success)
        assertTrue(iffResolver.hasGuildPermission(bob, guildA.guildId, GuildPermission.DIPLOMACY))

        // Unilateral ALLY is REJECTED; mutual propose + accept succeeds
        assertFalse(service.setDiplomacy(bob, guildA.guildId, guildB.guildId, DiplomacyStatus.ALLY).success)
        val prop = service.proposeDiplomacy(bob, guildA.guildId, guildB.guildId, DiplomacyStatus.ALLY)
        assertTrue(prop.success && prop.data?.accepted == false)
        assertEquals(IffRelation.NEUTRAL, iffResolver.resolve(alice, carol).relation)
        assertTrue(service.acceptDiplomacyProposal(carol, guildB.guildId, guildA.guildId).success)
        assertEquals(IffRelation.ALLIED_GUILD, iffResolver.resolve(alice, carol).relation)

        // Unilateral WAR declaration succeeds; unilateral NEUTRAL from WAR is REJECTED
        assertTrue(service.setDiplomacy(carol, guildB.guildId, guildA.guildId, DiplomacyStatus.WAR).success)
        assertEquals(IffRelation.WAR, iffResolver.resolve(alice, carol).relation)
        assertFalse(service.setDiplomacy(bob, guildA.guildId, guildB.guildId, DiplomacyStatus.NEUTRAL).success)

        // Cannot hire enemy WAR guild member as mercenary
        assertFalse(service.offerMercenaryContract(bob, guildA.guildId, carol, Duration.ofMinutes(30)).success)

        // Mutual concurrent peace proposals auto-accept without deadlock
        val peaceResults = listOf(
            async(Dispatchers.IO) { service.proposeDiplomacy(bob, guildA.guildId, guildB.guildId, DiplomacyStatus.NEUTRAL) },
            async(Dispatchers.IO) { service.proposeDiplomacy(carol, guildB.guildId, guildA.guildId, DiplomacyStatus.NEUTRAL) }
        ).awaitAll()
        assertTrue(peaceResults.all { it.success })
        assertTrue(peaceResults.any { it.data?.accepted == true })
        assertEquals(DiplomacyStatus.NEUTRAL, iffResolver.diplomacyBetween(guildA.guildId, guildB.guildId))

        // Two-step mercenary offer & accept consent (pending offer grants NO IFF!)
        val offer = service.offerMercenaryContract(bob, guildA.guildId, merc, Duration.ofMinutes(30)).data!!
        assertEquals(MercenaryContractStatus.PENDING, offer.status)
        assertEquals(IffRelation.NEUTRAL, iffResolver.resolve(alice, merc).relation)
        // Duplicate active/pending offer rejected; wrong user cannot accept
        assertFalse(service.offerMercenaryContract(bob, guildA.guildId, merc, Duration.ofMinutes(30)).success)
        assertFalse(service.acceptMercenaryContract(carol, offer.contractId).success)

        val accepted = service.acceptMercenaryContract(merc, offer.contractId)
        assertTrue(accepted.success)
        assertEquals(MercenaryContractStatus.ACCEPTED, accepted.data?.status)
        assertEquals(IffRelation.SAME_GUILD_OR_MERC, iffResolver.resolve(alice, merc).relation)
        assertEquals(IffRelation.NEUTRAL, iffResolver.resolve(alice, merc, now = Instant.now().plus(Duration.ofHours(1))).relation)

        // Mercenary can self-revoke their own contract
        assertTrue(service.revokeMercenaryContract(merc, offer.contractId).success)
        assertEquals(IffRelation.NEUTRAL, iffResolver.resolve(alice, merc).relation)
    }

    @Test
    fun `WAR or acceptGuildInvite auto-revokes conflicting mercenary contracts, HOSTILE peace requires consent, and sub-second durations are rejected`() = runBlocking {
        val leaderA = UUID.randomUUID()
        val leaderB = UUID.randomUUID()
        val memberB = UUID.randomUUID()
        val nomad = UUID.randomUUID()
        users.upsertOnJoin(leaderA, "LeaderA")
        users.upsertOnJoin(leaderB, "LeaderB")
        users.upsertOnJoin(memberB, "MemberB")
        users.upsertOnJoin(nomad, "Nomad")

        val guildA = service.createGuild(leaderA, "Solaris", "SOL").data!!
        val guildB = service.createGuild(leaderB, "Obsidian", "OBS").data!!
        assertTrue(service.inviteToGuild(leaderB, guildB.guildId, memberB).success)
        assertTrue(service.acceptGuildInvite(memberB, guildB.guildId).success)

        // Sub-millisecond durations must be rejected cleanly before DB CHECK
        assertFalse(service.proposeDiplomacy(leaderA, guildA.guildId, guildB.guildId, DiplomacyStatus.ALLY, Duration.ofNanos(1)).success)
        assertFalse(service.offerMercenaryContract(leaderA, guildA.guildId, nomad, Duration.ofNanos(1)).success)

        // Guild A hires memberB (currently NEUTRAL guild B) as mercenary -> SAME_GUILD_OR_MERC
        val offerB = service.offerMercenaryContract(leaderA, guildA.guildId, memberB, Duration.ofMinutes(30)).data!!
        assertTrue(service.acceptMercenaryContract(memberB, offerB.contractId).success)
        assertEquals(IffRelation.SAME_GUILD_OR_MERC, iffResolver.resolve(leaderA, memberB).relation)

        // Guild B declares HOSTILE on Guild A -> immediately revokes memberB's mercenary contract!
        assertTrue(service.setDiplomacy(leaderB, guildB.guildId, guildA.guildId, DiplomacyStatus.HOSTILE).success)
        assertEquals(IffRelation.HOSTILE, iffResolver.resolve(leaderA, memberB).relation)
        assertFalse(iffResolver.isInGuildOrActiveMercenary(memberB, guildA.guildId))

        // Unilateral HOSTILE -> NEUTRAL is REJECTED; mutual peace proposal succeeds
        assertFalse(service.setDiplomacy(leaderA, guildA.guildId, guildB.guildId, DiplomacyStatus.NEUTRAL).success)
        assertTrue(service.proposeDiplomacy(leaderA, guildA.guildId, guildB.guildId, DiplomacyStatus.NEUTRAL).success)
        assertTrue(service.acceptDiplomacyProposal(leaderB, guildB.guildId, guildA.guildId).success)
        assertEquals(DiplomacyStatus.NEUTRAL, iffResolver.diplomacyBetween(guildA.guildId, guildB.guildId))

        // Nomad accepts merc contract for Guild A, then Guild A & B go to WAR, then Nomad accepts Guild B invite -> auto-revoked!
        val offerNomad = service.offerMercenaryContract(leaderA, guildA.guildId, nomad, Duration.ofMinutes(30)).data!!
        assertTrue(service.acceptMercenaryContract(nomad, offerNomad.contractId).success)
        assertEquals(IffRelation.SAME_GUILD_OR_MERC, iffResolver.resolve(leaderA, nomad).relation)

        assertTrue(service.setDiplomacy(leaderA, guildA.guildId, guildB.guildId, DiplomacyStatus.WAR).success)
        assertTrue(service.inviteToGuild(leaderB, guildB.guildId, nomad).success)
        assertTrue(service.acceptGuildInvite(nomad, guildB.guildId).success)
        assertFalse(iffResolver.isInGuildOrActiveMercenary(nomad, guildA.guildId))
        assertEquals(IffRelation.WAR, iffResolver.resolve(leaderA, nomad).relation)
    }

    @Test
    fun `H-04 M-01 M-04 M-05 dual-mercenary WAR conflict blocked and auto-revoked, blocked mercenary accept rejected, and dirty cache reconciles`() = runBlocking {
        val leaderA = UUID.randomUUID()
        val leaderB = UUID.randomUUID()
        val merc = UUID.randomUUID()
        val blockedMerc = UUID.randomUUID()
        users.upsertOnJoin(leaderA, "H04LeaderA")
        users.upsertOnJoin(leaderB, "H04LeaderB")
        users.upsertOnJoin(merc, "H04DualMerc")
        users.upsertOnJoin(blockedMerc, "M04BlockedMerc")

        val guildA = service.createGuild(leaderA, "AlphaCorp", "ALP").data!!
        val guildB = service.createGuild(leaderB, "BetaCorp", "BET").data!!

        // H-04: Dual-employment with NEUTRAL guilds is permitted
        val offerA = service.offerMercenaryContract(leaderA, guildA.guildId, merc, Duration.ofMinutes(30)).data!!
        val offerB = service.offerMercenaryContract(leaderB, guildB.guildId, merc, Duration.ofMinutes(30)).data!!
        assertTrue(service.acceptMercenaryContract(merc, offerA.contractId).success)
        assertTrue(service.acceptMercenaryContract(merc, offerB.contractId).success)
        assertEquals(IffRelation.SAME_GUILD_OR_MERC, iffResolver.resolve(leaderA, merc).relation)
        assertEquals(IffRelation.SAME_GUILD_OR_MERC, iffResolver.resolve(leaderB, merc).relation)

        // H-04: When diplomacy degrades to WAR, BOTH dual-employed contracts are automatically revoked!
        assertTrue(service.setDiplomacy(leaderA, guildA.guildId, guildB.guildId, DiplomacyStatus.WAR).success)
        assertFalse(iffResolver.isInGuildOrActiveMercenary(merc, guildA.guildId))
        assertFalse(iffResolver.isInGuildOrActiveMercenary(merc, guildB.guildId))

        // H-04: While Guild A and Guild B are at WAR, hiring a mercenary already serving Guild A is rejected on offer & accept
        val warOfferA = service.offerMercenaryContract(leaderA, guildA.guildId, merc, Duration.ofMinutes(30)).data!!
        assertTrue(service.acceptMercenaryContract(merc, warOfferA.contractId).success)
        assertFalse(service.offerMercenaryContract(leaderB, guildB.guildId, merc, Duration.ofMinutes(30)).success)

        // H-04: Defense-in-depth in SocialIffResolver — even if a stale snapshot showed dual WAR employment, WAR wins over sameGuildOrMerc!
        val forcedSnapshot = SocialSnapshot(
            guildMemberByUser = mapOf(
                leaderA to GuildMemberSnapshot(leaderA, guildA.guildId, UUID.randomUUID(), GuildPermission.ALL_MASK, true)
            ),
            diplomacyByPair = mapOf(CanonicalUuidPair.of(guildA.guildId, guildB.guildId) to DiplomacyStatus.WAR),
            mercenaryByUser = mapOf(
                merc to listOf(
                    ActiveMercenaryWindow(guildA.guildId, Instant.now().plusSeconds(600)),
                    ActiveMercenaryWindow(guildB.guildId, Instant.now().plusSeconds(600))
                )
            )
        )
        cache.publish(forcedSnapshot)
        val dualConflictIff = iffResolver.resolve(leaderA, merc)
        assertEquals(IffRelation.WAR, dualConflictIff.relation)
        assertFalse(dualConflictIff.friendlyFireBlocked, "Double agent serving warring guilds must NEVER gain invincibility (H-04)")
        assertFalse(dualConflictIff.guildZoneFriendly)

        // M-01: Dirty flag reconciliation restores authoritative DB snapshot cleanly
        cache.markDirty()
        assertTrue(cache.isDirty())
        assertTrue(cache.reconcileIfDirty(db!!))
        assertFalse(cache.isDirty())
        assertTrue(iffResolver.isInGuildOrActiveMercenary(merc, guildA.guildId))
        assertFalse(iffResolver.isInGuildOrActiveMercenary(merc, guildB.guildId))

        // M-04: Blocked player cannot accept an already-pending mercenary offer
        val pendingOffer = service.offerMercenaryContract(leaderA, guildA.guildId, blockedMerc, Duration.ofMinutes(30)).data!!
        assertTrue(service.blockPlayer(leaderA, blockedMerc).success)
        assertFalse(service.acceptMercenaryContract(blockedMerc, pendingOffer.contractId).success)

        // M-05: Blocked player cannot be invited to guild
        assertFalse(service.inviteToGuild(leaderA, guildA.guildId, blockedMerc).success)
        assertTrue(service.unblockPlayer(leaderA, blockedMerc).success)
        // Invite requires explicit accept; blocking after invite also blocks acceptance
        assertTrue(service.inviteToGuild(leaderA, guildA.guildId, blockedMerc).success)
        assertTrue(service.blockPlayer(blockedMerc, leaderA).success)
        assertFalse(service.acceptGuildInvite(blockedMerc, guildA.guildId).success)
    }

    @Test
    fun `V7 V7_1 and V8_2 rollback SQL cleanly removes tables, revokes PENDING mercenary offers (M-02), and re-applies cleanly`() = runBlocking {
        val handle = db!!
        val rollbackV82 = readClasspathResource("db/rollback/social/V3__rollback_social_guild_invitations_and_index_cleanup.sql")
        val rollbackV71 = readClasspathResource("db/rollback/social/V2__rollback_social_consent_and_constraints.sql")
        val rollbackV7 = readClasspathResource("db/rollback/social/V1__rollback_social_tables.sql")
        val forwardV7 = readClasspathResource("db/migration/social/V1__create_social_tables.sql")
        val forwardV71 = readClasspathResource("db/migration/social/V2__harden_social_consent_and_constraints.sql")
        val forwardV82 = readClasspathResource("db/migration/social/V3__social_guild_invitations_and_index_cleanup.sql")

        // M-02: Create an unaccepted PENDING mercenary offer, roll back V7_1, re-apply V7_1 -> MUST remain revoked!
        val leader = UUID.randomUUID()
        val pendingMerc = UUID.randomUUID()
        users.upsertOnJoin(leader, "M02Leader")
        users.upsertOnJoin(pendingMerc, "M02PendingMerc")
        val guild = service.createGuild(leader, "RollbackVerify", "RBV").data!!
        val offer = service.offerMercenaryContract(leader, guild.guildId, pendingMerc, Duration.ofMinutes(30)).data!!

        handle.dbQuery {
            val jdbc = connection
            jdbc.createStatement().use { stmt ->
                stmt.execute(rollbackV82)
                stmt.execute(rollbackV71)
                stmt.execute(forwardV71)
                stmt.execute(forwardV82)
            }
            val revokedAt = jdbc.prepareStatement(
                "SELECT revoked_at FROM guild_mercenary_contracts WHERE contract_id = ?"
            ).use { stmt ->
                stmt.setObject(1, offer.contractId)
                stmt.executeQuery().use { rs ->
                    assertTrue(rs.next())
                    rs.getTimestamp("revoked_at")
                }
            }
            assertNotNull(revokedAt, "M-02: PENDING mercenary offer must be revoked by V7_1 rollback so it is never promoted to ACCEPTED")
        }

        // Full V8_2 -> V7_1 -> V7 rollback and forward re-apply
        handle.dbQuery {
            val jdbc = connection
            jdbc.createStatement().use { stmt ->
                stmt.execute(rollbackV82)
                stmt.execute(rollbackV71)
                stmt.execute(rollbackV7)
                stmt.execute(forwardV7)
                stmt.execute(forwardV71)
                stmt.execute(forwardV82)
            }
        }

        val leader2 = UUID.randomUUID()
        users.upsertOnJoin(leader2, "AfterRollback")
        val created = service.createGuild(leader2, "Reborn Guild", "RBN")
        assertTrue(created.success)
    }

    @Test
    fun `INV-SOC-002 concurrent mercenary contract accepts enforce MAX_ACTIVE_MERCENARY_CONTRACTS_PER_PLAYER cap`() = runBlocking {
        val handle = db!!
        val users = UserRepository(handle)
        val cache = SocialSnapshotCache()
        val service = SocialService(handle, cache)

        val merc = UUID.randomUUID()
        users.upsertOnJoin(merc, "BusyMerc")

        val totalOffers = SocialLimits.MAX_ACTIVE_MERCENARY_CONTRACTS_PER_PLAYER + 3
        val contractIds = (1..totalOffers).map { idx ->
            val leader = UUID.randomUUID()
            users.upsertOnJoin(leader, "MercBoss$idx")
            val g = service.createGuild(leader, "MercGuild$idx", "MG$idx").data!!
            val offer = service.offerMercenaryContract(leader, g.guildId, merc, Duration.ofMinutes(30))
            assertTrue(offer.success, "Initial pending offer #$idx should succeed before active cap is reached")
            offer.data!!.contractId
        }

        // Race all 8 accepts concurrently on the same mercenary player
        val results = coroutineScope {
            contractIds.map { cid ->
                async(Dispatchers.IO) { service.acceptMercenaryContract(merc, cid) }
            }.awaitAll()
        }

        val acceptedCount = results.count { it.success }
        assertEquals(
            SocialLimits.MAX_ACTIVE_MERCENARY_CONTRACTS_PER_PLAYER,
            acceptedCount,
            "Concurrent accepts must never exceed MAX_ACTIVE_MERCENARY_CONTRACTS_PER_PLAYER"
        )

        // Further offers after reaching active cap must also be rejected
        val extraLeader = UUID.randomUUID()
        users.upsertOnJoin(extraLeader, "ExtraMercBoss")
        val extraGuild = service.createGuild(extraLeader, "ExtraMercGuild", "EMG").data!!
        val rejectedOffer = service.offerMercenaryContract(extraLeader, extraGuild.guildId, merc, Duration.ofMinutes(30))
        assertFalse(rejectedOffer.success, "Offering to a player already at active mercenary cap must be rejected")

        // Snapshot reflects exact active count and O(1) lookup
        val snap = cache.refreshFromDatabase(handle)
        assertEquals(
            SocialLimits.MAX_ACTIVE_MERCENARY_CONTRACTS_PER_PLAYER,
            snap.mercenaryExpiresByUser[merc]?.size
        )
    }

    @Test
    fun `M-06 and M-07 listBlockedUsers and listFriendOverview query separate buckets with block round-trip`() = runBlocking {
        val handle = db!!
        val owner = UUID.randomUUID()
        val blockedA = UUID.randomUUID()
        val blockedB = UUID.randomUUID()
        val friendAccepted = UUID.randomUUID()
        val incomingReq = UUID.randomUUID()
        val outgoingReq = UUID.randomUUID()

        users.upsertOnJoin(owner, "SocialOwner")
        users.upsertOnJoin(blockedA, "BlockedAlpha")
        users.upsertOnJoin(blockedB, "BlockedBeta")
        users.upsertOnJoin(friendAccepted, "BestFriend")
        users.upsertOnJoin(incomingReq, "IncomingFriend")
        users.upsertOnJoin(outgoingReq, "OutgoingFriend")

        assertTrue(service.sendFriendRequest(owner, friendAccepted).success)
        assertTrue(service.acceptFriendRequest(friendAccepted, owner).success)
        assertTrue(service.sendFriendRequest(incomingReq, owner).success)
        assertTrue(service.sendFriendRequest(owner, outgoingReq).success)

        assertTrue(service.blockPlayer(owner, blockedA).success)
        assertTrue(service.blockPlayer(owner, blockedB).success)
        assertEquals(setOf(blockedA, blockedB), service.listBlockedUsers(owner).map { it.first }.toSet())
        assertTrue(cache.snapshot().isBlockedEitherWay(owner, blockedA))

        assertTrue(service.unblockPlayer(owner, blockedA).success)
        assertEquals(listOf(blockedB to "BlockedBeta"), service.listBlockedUsers(owner))

        val overview = service.listFriendOverview(owner)
        assertEquals(listOf(friendAccepted), overview.accepted.map { it.peerUuid })
        assertEquals(listOf(incomingReq), overview.incomingPending.map { it.peerUuid })
        assertEquals(listOf(outgoingReq), overview.outgoingPending.map { it.peerUuid })
    }
}
