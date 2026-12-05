package prd.minecraft.suit.guildships

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import prd.minecraft.suit.core.CoreModuleBootstrap
import prd.minecraft.suit.database.DatabaseConfig
import prd.minecraft.suit.database.DatabaseHandle
import prd.minecraft.suit.database.UserRepository
import prd.minecraft.suit.social.SocialModule
import prd.minecraft.suit.social.SocialService
import prd.minecraft.suit.social.SocialSnapshotCache
import prd.minecraft.suit.vessel.VesselClass
import prd.minecraft.suit.vessel.VesselCoreModule
import prd.minecraft.suit.vessel.VesselOwnerType
import prd.minecraft.suit.vessel.VesselService
import prd.minecraft.suit.zone.ZoneBounds
import prd.minecraft.suit.zone.ZoneOperationalState
import prd.minecraft.suit.zone.ZoneProtectionModule
import prd.minecraft.suit.zone.ZoneService
import prd.minecraft.suit.zone.ZoneSnapshotCache
import prd.minecraft.suit.zone.ZoneStateReason
import prd.minecraft.suit.zone.ZoneType
import java.sql.DriverManager
import java.time.Duration
import java.time.Instant
import java.util.UUID

class GuildShipDuelPostgresConcurrencyIntegrationTest {
    companion object {
        private var baseCfg: DatabaseConfig? = null
        private var schema: String? = null
        private var db: DatabaseHandle? = null
        private lateinit var users: UserRepository
        private lateinit var social: SocialService
        private lateinit var zone: ZoneService
        private lateinit var vessel: VesselService
        private lateinit var duelVerifier: GuildShipDuelVerifier
        private lateinit var guildShips: GuildShipService

        @JvmStatic
        @BeforeAll
        fun setUp() = runBlocking {
            val cfg = DatabaseConfig.fromTestEnv()
            assumeTrue(cfg != null, "PostgreSQL test env (SUIT_TEST_DB_URL) not configured")
            val schemaName = "suit_gship_${UUID.randomUUID().toString().replace("-", "").take(12)}"
            baseCfg = cfg
            schema = schemaName
            val connected = DatabaseHandle.connect(
                cfg!!.copy(schema = schemaName),
                runMigrations = true,
                migrationSpecs = listOf(
                    CoreModuleBootstrap.MIGRATION_SPEC,
                    SocialModule.MIGRATION_SPEC,
                    ZoneProtectionModule.MIGRATION_SPEC,
                    VesselCoreModule.MIGRATION_SPEC,
                    GuildShipsModule.MIGRATION_SPEC
                )
            )
            db = connected
            users = UserRepository(connected)
            social = SocialService(connected, SocialSnapshotCache())
            duelVerifier = GuildShipDuelVerifier()
            zone = ZoneService(connected, ZoneSnapshotCache(), duelVerifier = duelVerifier)
            vessel = VesselService(connected)
            guildShips = GuildShipService(connected, duelVerifier)
        }

        @JvmStatic
        @AfterAll
        fun tearDown() {
            db?.close()
            val cfg = baseCfg ?: return
            val s = schema ?: return
            runCatching {
                DriverManager.getConnection(cfg.jdbcUrl, cfg.username, cfg.password).use { conn ->
                    conn.createStatement().use { st -> st.execute("DROP SCHEMA IF EXISTS \"$s\" CASCADE") }
                }
            }
        }
    }

    @Test
    fun `INV-ZONE-004 mutual duel contract authorizes DUEL_COMBAT via GuildShipDuelVerifier and serializes 12-way accept race`() = runBlocking {
        val challengerLeader = UUID.randomUUID()
        val defenderLeader = UUID.randomUUID()
        val outsider = UUID.randomUUID()
        users.upsertOnJoin(challengerLeader, "DuelChallenger")
        users.upsertOnJoin(defenderLeader, "DuelDefender")
        users.upsertOnJoin(outsider, "DuelOutsider")

        val challengerGuild = requireNotNull(social.createGuild(challengerLeader, "AlphaFleet", "ALP").data)
        val defenderGuild = requireNotNull(social.createGuild(defenderLeader, "BetaFleet", "BET").data)

        val shipZone = requireNotNull(
            zone.createRootZone(
                actorUuid = defenderLeader,
                isAdmin = false,
                rawZoneKey = "beta_flagship_zone",
                rawDisplayName = "Beta Flagship",
                zoneType = ZoneType.GUILD_SHIP,
                dimensionId = "minecraft:overworld",
                bounds = ZoneBounds.Aabb3D(8000, 60, 8000, 8064, 140, 8064),
                ownerGuildId = defenderGuild.guildId
            ).data
        )

        val shipVessel = requireNotNull(
            vessel.registerVessel(
                vesselClass = VesselClass.GUILD_SHIP,
                ownerType = VesselOwnerType.GUILD,
                ownerId = defenderGuild.guildId,
                displayName = "HMS Beta",
                zoneId = shipZone.zoneId
            ).data
        )

        val regShip = guildShips.registerGuildShip(
            actorUuid = defenderLeader,
            shipUuid = shipVessel.vesselUuid,
            guildId = defenderGuild.guildId,
            zoneId = shipZone.zoneId,
            shipName = "HMS Beta",
            hullClass = "CRUISER"
        )
        assertTrue(regShip.success, regShip.message)

        val now = Instant.now()
        // Without an accepted duel contract, ZoneService rejects DUEL_COMBAT (fail-closed)
        val deniedBefore = zone.transitionOperationalState(
            actorUuid = defenderLeader,
            isAdmin = false,
            zoneId = shipZone.zoneId,
            targetState = ZoneOperationalState.DUEL_COMBAT,
            reason = ZoneStateReason.DUEL,
            duration = Duration.ofMinutes(20),
            evaluationNow = now
        )
        assertFalse(deniedBefore.success, "DUEL_COMBAT must fail-closed before mutual duel acceptance")

        // Propose duel
        val proposed = guildShips.proposeDuel(
            proposerUuid = challengerLeader,
            challengerGuildId = challengerGuild.guildId,
            defenderGuildId = defenderGuild.guildId,
            targetZoneId = shipZone.zoneId,
            duration = Duration.ofMinutes(30),
            nowOverride = now
        )
        assertTrue(proposed.success, proposed.message)
        val duelId = proposed.data!!.duelId

        // Outsider cannot accept
        assertFalse(guildShips.acceptDuel(outsider, duelId, nowOverride = now.plusSeconds(5)).success)

        // 12-way concurrent acceptance by defenderLeader -> exactly 1 succeeds
        val gate = CompletableDeferred<Unit>()
        val accepts = coroutineScope {
            (1..12).map {
                async(Dispatchers.IO) {
                    gate.await()
                    guildShips.acceptDuel(defenderLeader, duelId, nowOverride = now.plusSeconds(10))
                }
            }.also { gate.complete(Unit) }.awaitAll()
        }
        assertEquals(1, accepts.count { it.success })

        // Now ZoneService allows DUEL_COMBAT via real GuildShipDuelVerifier!
        val entered = zone.transitionOperationalState(
            actorUuid = defenderLeader,
            isAdmin = false,
            zoneId = shipZone.zoneId,
            targetState = ZoneOperationalState.DUEL_COMBAT,
            reason = ZoneStateReason.DUEL,
            duration = Duration.ofMinutes(20),
            evaluationNow = now.plusSeconds(15)
        )
        assertTrue(entered.success, "Expected DUEL_COMBAT authorized after mutual contract: ${entered.message}")
        assertEquals(ZoneOperationalState.DUEL_COMBAT, entered.data)

        // Refreshing from DB preserves authorization; completing revokes it
        duelVerifier.clear()
        assertFalse(duelVerifier.isMutualDuelAuthorized(shipZone.zoneId, defenderLeader, now.plusSeconds(20)))
        duelVerifier.refreshFromDatabase(db!!)
        assertTrue(duelVerifier.isMutualDuelAuthorized(shipZone.zoneId, defenderLeader, now.plusSeconds(20)))

        assertTrue(guildShips.completeDuel(defenderLeader, duelId).success)
        assertFalse(duelVerifier.isMutualDuelAuthorized(shipZone.zoneId, defenderLeader, now.plusSeconds(25)))

        // AUD-07: Outsider cannot complete duel, and rogue guild cannot target victim guild's shipZone!
        val rogueLeaderA = UUID.randomUUID()
        val rogueLeaderB = UUID.randomUUID()
        users.upsertOnJoin(rogueLeaderA, "RogueA")
        users.upsertOnJoin(rogueLeaderB, "RogueB")
        val rogueA = requireNotNull(social.createGuild(rogueLeaderA, "RogueA", "RGA").data)
        val rogueB = requireNotNull(social.createGuild(rogueLeaderB, "RogueB", "RGB").data)
        assertFalse(
            guildShips.proposeDuel(
                proposerUuid = rogueLeaderA,
                challengerGuildId = rogueA.guildId,
                defenderGuildId = rogueB.guildId,
                targetZoneId = shipZone.zoneId,
                duration = Duration.ofMinutes(30),
                nowOverride = now
            ).success,
            "Rogue guilds must be blocked from targeting a third-party victim guild's zone (AUD-07)"
        )

        // AUD-07: Two distinct challengers racing acceptDuel on the same targetZoneId serialize via zones FOR UPDATE -> exactly 1 wins, 0 23505
        val duel1 = requireNotNull(guildShips.proposeDuel(challengerLeader, challengerGuild.guildId, defenderGuild.guildId, shipZone.zoneId, Duration.ofMinutes(30), now).data)
        val duel2 = requireNotNull(guildShips.proposeDuel(rogueLeaderA, rogueA.guildId, defenderGuild.guildId, shipZone.zoneId, Duration.ofMinutes(30), now).data)
        val raceGate = CompletableDeferred<Unit>()
        val race = coroutineScope {
            listOf(duel1.duelId, duel2.duelId).map { id ->
                async(Dispatchers.IO) {
                    raceGate.await()
                    guildShips.acceptDuel(defenderLeader, id, nowOverride = now.plusSeconds(10))
                }
            }.also { raceGate.complete(Unit) }.awaitAll()
        }
        assertEquals(1, race.count { it.success })
        val winningDuelId = race.first { it.success }.data!!.duelId
        assertFalse(guildShips.completeDuel(outsider, winningDuelId).success, "Outsider must not be able to complete duel")
        assertTrue(guildShips.completeDuel(defenderLeader, winningDuelId).success)

        // AUD-19: Disbanding challengerGuild after completed duels succeeds cleanly via V2 ON DELETE CASCADE + GuildDisbandGuard
        val guardedSocial = SocialService(
            db = db!!,
            snapshotCache = SocialSnapshotCache(),
            disbandGuards = {
                listOf(prd.minecraft.suit.social.GuildDisbandGuard { jdbc, gId ->
                    GuildShipsModule.validateAndPrepareGuildDisband(jdbc, gId)
                })
            }
        )
        // Defender still has an ACTIVE guild_ship_registry row -> guard blocks disband cleanly
        assertFalse(guardedSocial.disbandGuild(defenderLeader, defenderGuild.guildId).success)
        // Challenger has only completed duels and no active ship -> disband succeeds without 23503!
        val disbanded = guardedSocial.disbandGuild(challengerLeader, challengerGuild.guildId)
        assertTrue(disbanded.success, "Disbanding guild with historical duel contracts must succeed (AUD-19): ${disbanded.message}")
    }
}
