package prd.minecraft.suit.social

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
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
import java.nio.file.Files
import java.nio.file.Path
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
        partyManager = PartyManager()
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
                        exec("DROP SCHEMA IF EXISTS $schema CASCADE")
                    }
                }
            }
            handle.close()
        }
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

        val results = guilds.map { (leader, guild) ->
            async(Dispatchers.IO) {
                service.addMember(leader, guild.guildId, target)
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
            assertTrue(service.addMember(leader, guild.guildId, officer).success)

            val transferDeferred = async(Dispatchers.IO) {
                service.transferLeadership(leader, guild.guildId, officer)
            }
            val disbandDeferred = async(Dispatchers.IO) {
                service.disbandGuild(leader, guild.guildId)
            }

            val transferRes = transferDeferred.await()
            val disbandRes = disbandDeferred.await()

            // Exactly one must win under FOR UPDATE row lock
            assertEquals(1, listOf(transferRes.success, disbandRes.success).count { it })

            val remaining = service.findGuildById(guild.guildId)
            if (transferRes.success) {
                assertNotNull(remaining)
                assertEquals(officer, remaining!!.leaderUuid)
                // Previous leader can now leave cleanly, new leader cannot leave without transferring/disbanding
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
    fun `friends, blocks, diplomacy, mercenary contracts, and RBAC persist cleanly and sync O(1) IFF`() = runBlocking {
        val alice = UUID.randomUUID()
        val bob = UUID.randomUUID()
        val carol = UUID.randomUUID()
        val merc = UUID.randomUUID()
        users.upsertOnJoin(alice, "Alice")
        users.upsertOnJoin(bob, "Bob")
        users.upsertOnJoin(carol, "Carol")
        users.upsertOnJoin(merc, "Mercenary")

        // Mutual friend request & block clearing
        assertTrue(service.sendFriendRequest(alice, bob).success)
        assertTrue(service.acceptFriendRequest(bob, alice).success)
        assertEquals(IffRelation.FRIEND, iffResolver.resolve(alice, bob).relation)
        assertFalse(iffResolver.resolve(alice, bob).friendlyFireBlocked)

        assertTrue(service.blockPlayer(alice, bob).success)
        assertTrue(iffResolver.isBlocked(alice, bob))
        assertEquals(IffRelation.NEUTRAL, iffResolver.resolve(alice, bob).relation)
        assertFalse(service.sendFriendRequest(bob, alice).success)
        assertTrue(service.unblockPlayer(alice, bob).success)

        // Guilds, custom RBAC role, diplomacy, and mercenary contract
        val guildA = service.createGuild(alice, "Orion Corp", "ORION").data!!
        val guildB = service.createGuild(carol, "Vega Fleet", "VEGA").data!!
        assertTrue(service.addMember(alice, guildA.guildId, bob).success)

        // Default Member lacks DIPLOMACY
        assertFalse(service.setDiplomacy(bob, guildA.guildId, guildB.guildId, DiplomacyStatus.ALLY).success)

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

        // Deadlock-free concurrent bidirectional diplomacy updates
        val dipResults = listOf(
            async(Dispatchers.IO) { service.setDiplomacy(bob, guildA.guildId, guildB.guildId, DiplomacyStatus.ALLY) },
            async(Dispatchers.IO) { service.setDiplomacy(carol, guildB.guildId, guildA.guildId, DiplomacyStatus.WAR) }
        ).awaitAll()
        assertTrue(dipResults.all { it.success })

        // Explicit ALLY -> O(1) IFF ALLIED_GUILD
        assertTrue(service.setDiplomacy(bob, guildA.guildId, guildB.guildId, DiplomacyStatus.ALLY).success)
        assertEquals(IffRelation.ALLIED_GUILD, iffResolver.resolve(alice, carol).relation)

        // Mercenary contract -> SAME_GUILD_OR_MERC, then revoke -> NEUTRAL
        val contract = service.hireMercenary(bob, guildA.guildId, merc, Duration.ofMinutes(30)).data!!
        assertEquals(IffRelation.SAME_GUILD_OR_MERC, iffResolver.resolve(alice, merc).relation)
        assertEquals(IffRelation.NEUTRAL, iffResolver.resolve(alice, merc, now = Instant.now().plus(Duration.ofHours(1))).relation)
        assertTrue(service.revokeMercenaryContract(bob, contract.contractId).success)
        assertEquals(IffRelation.NEUTRAL, iffResolver.resolve(alice, merc).relation)
    }

    @Test
    fun `V7 rollback SQL cleanly removes social tables and forward SQL re-applies without error`() = runBlocking {
        val handle = db!!
        val rollbackSql = Files.readString(Path.of("src/main/resources/db/rollback/V7__rollback_social_tables.sql"))
        val forwardSql = Files.readString(Path.of("src/main/resources/db/migration/V7__create_social_tables.sql"))

        handle.dbQuery {
            val jdbc = connection.connection as Connection
            jdbc.createStatement().use { stmt ->
                stmt.execute(rollbackSql)
                stmt.execute(forwardSql)
            }
        }

        // Verify re-applied schema accepts normal writes
        val leader = UUID.randomUUID()
        users.upsertOnJoin(leader, "AfterRollback")
        val created = service.createGuild(leader, "Reborn Guild", "RBN")
        assertTrue(created.success)
    }
}
