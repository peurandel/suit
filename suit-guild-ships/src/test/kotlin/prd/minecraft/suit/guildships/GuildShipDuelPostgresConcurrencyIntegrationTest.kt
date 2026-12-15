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
import prd.minecraft.suit.core.SuitCoreRuntime
import prd.minecraft.suit.core.event.SuitEventBus
import prd.minecraft.suit.core.module.CapabilityRegistry
import prd.minecraft.suit.core.module.SuitModuleContext
import prd.minecraft.suit.core.module.SuitModuleRegistry
import prd.minecraft.suit.core.registry.SuitContentRegistry
import prd.minecraft.suit.database.DatabaseConfig
import prd.minecraft.suit.database.DatabaseHandle
import prd.minecraft.suit.database.UserRepository
import prd.minecraft.suit.database.jdbcConnection
import prd.minecraft.suit.social.SocialModule
import prd.minecraft.suit.social.SocialRuntime
import prd.minecraft.suit.social.SocialService
import prd.minecraft.suit.social.SocialSnapshotCache
import prd.minecraft.suit.vessel.VesselClass
import prd.minecraft.suit.vessel.VesselCoreModule
import prd.minecraft.suit.vessel.VesselOwnerType
import prd.minecraft.suit.vessel.VesselService
import prd.minecraft.suit.zone.ZoneBounds
import prd.minecraft.suit.zone.ZoneModuleBootstrap
import prd.minecraft.suit.zone.ZoneOperationalState
import prd.minecraft.suit.zone.ZoneProtectionModule
import prd.minecraft.suit.zone.ZoneRuntime
import prd.minecraft.suit.zone.ZoneService
import prd.minecraft.suit.zone.ZoneSnapshotCache
import prd.minecraft.suit.zone.ZoneStateReason
import prd.minecraft.suit.zone.ZoneType
import java.sql.DriverManager
import java.time.Duration
import java.time.Instant
import java.util.UUID
import prd.minecraft.suit.social.createGuild
import prd.minecraft.suit.social.disbandGuild
import prd.minecraft.suit.zone.createRootZone
import prd.minecraft.suit.zone.transitionOperationalState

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

    @Test
    fun `INV-SOC-001 INV-ZONE-004 real SocialRuntime disband runs guild-ships guard before zone-protection without 23503 or duel cascade wipe`() = runBlocking {
        val database = db!!
        val previousVerifier = ZoneRuntime.duelVerifier
        val ctx = object : SuitModuleContext {
            override val registry: SuitModuleRegistry = SuitModuleRegistry()
            override val capabilities: CapabilityRegistry = CapabilityRegistry()
            override val events: SuitEventBus = SuitEventBus { SuitCoreRuntime.ioScope }
            override val content: SuitContentRegistry = SuitContentRegistry()
        }
        ZoneModuleBootstrap().onInitialize(ctx)
        GuildShipsModuleBootstrap().onInitialize(ctx)

        try {
            val runtimeSocial = SocialRuntime.createService(database)

            // Case 1: Guild with an ACTIVE registered guild ship -> rejected cleanly by suit-guild-ships
            // BEFORE zone-protection runs `DELETE FROM zones` (zero uncaught 23503 FK violation).
            val shipLeader = UUID.randomUUID()
            users.upsertOnJoin(shipLeader, "GuardShipLead")
            val shipGuild = requireNotNull(social.createGuild(shipLeader, "ShipGuardFleet", "SGF").data)
            val shipZone = requireNotNull(
                zone.createRootZone(
                    actorUuid = shipLeader,
                    isAdmin = false,
                    rawZoneKey = "disband_guard_ship_zone",
                    rawDisplayName = "Disband Guard Ship",
                    zoneType = ZoneType.GUILD_SHIP,
                    dimensionId = "minecraft:overworld",
                    bounds = ZoneBounds.Aabb3D(8500, 60, 8500, 8564, 140, 8564),
                    ownerGuildId = shipGuild.guildId
                ).data
            )
            val shipVessel = requireNotNull(
                vessel.registerVessel(
                    vesselClass = VesselClass.GUILD_SHIP,
                    ownerType = VesselOwnerType.GUILD,
                    ownerId = shipGuild.guildId,
                    displayName = "HMS Guard",
                    zoneId = shipZone.zoneId
                ).data
            )
            val shipReg = guildShips.registerGuildShip(
                actorUuid = shipLeader,
                shipUuid = shipVessel.vesselUuid,
                guildId = shipGuild.guildId,
                zoneId = shipZone.zoneId,
                shipName = "HMS Guard"
            )
            assertTrue(shipReg.success, shipReg.message)

            val disbandActiveShip = runtimeSocial.disbandGuild(shipLeader, shipGuild.guildId)
            assertFalse(disbandActiveShip.success, "Disband with active ship must fail cleanly without 23503")
            assertTrue(
                disbandActiveShip.message.contains("함선"),
                "Expected guild-ships guard rejection before zone cleanup, got: ${disbandActiveShip.message}"
            )
            assertTrue(
                database.readOnlyJdbc { conn ->
                    conn.prepareStatement("SELECT 1 FROM zones WHERE zone_id = ?").use { st ->
                        st.setObject(1, shipZone.zoneId)
                        st.executeQuery().use { it.next() }
                    }
                },
                "Ship zone must remain intact after rejected disband"
            )

            // Case 2: Guild owning a GUILD_OUTPOST (SAFE_HARBOR, no guild_ship_registry row) with a live ACTIVE duel
            // -> rejected cleanly BEFORE zone-protection runs `DELETE FROM zones` (zero V2 ON DELETE CASCADE duel wipe).
            val outpostDefLeader = UUID.randomUUID()
            val outpostChlLeader = UUID.randomUUID()
            users.upsertOnJoin(outpostDefLeader, "OutpostDefL")
            users.upsertOnJoin(outpostChlLeader, "OutpostChlL")
            val outpostDefGuild = requireNotNull(social.createGuild(outpostDefLeader, "OutpostDef", "OPD").data)
            val outpostChlGuild = requireNotNull(social.createGuild(outpostChlLeader, "OutpostChl", "OPC").data)
            val outpostZone = requireNotNull(
                zone.createRootZone(
                    actorUuid = outpostDefLeader,
                    isAdmin = false,
                    rawZoneKey = "disband_guard_outpost_zone",
                    rawDisplayName = "Disband Guard Outpost",
                    zoneType = ZoneType.GUILD_OUTPOST,
                    dimensionId = "minecraft:overworld",
                    bounds = ZoneBounds.Aabb3D(8700, 60, 8700, 8764, 140, 8764),
                    ownerGuildId = outpostDefGuild.guildId
                ).data
            )
            val proposed = guildShips.proposeDuel(
                proposerUuid = outpostChlLeader,
                challengerGuildId = outpostChlGuild.guildId,
                defenderGuildId = outpostDefGuild.guildId,
                targetZoneId = outpostZone.zoneId,
                duration = Duration.ofMinutes(30)
            )
            assertTrue(proposed.success, proposed.message)
            val duelId = proposed.data!!.duelId
            val accepted = guildShips.acceptDuel(outpostDefLeader, duelId)
            assertTrue(accepted.success, accepted.message)

            val disbandDefWithDuel = runtimeSocial.disbandGuild(outpostDefLeader, outpostDefGuild.guildId)
            assertFalse(disbandDefWithDuel.success, "Defender disband during live ACTIVE duel must be rejected")
            assertTrue(
                disbandDefWithDuel.message.contains("결투"),
                "Expected guild-ships live-duel rejection before zone deletion, got: ${disbandDefWithDuel.message}"
            )
            val duelStatusAfterAttempt = database.readOnlyJdbc { conn ->
                conn.prepareStatement("SELECT status FROM guild_ship_duel_contracts WHERE duel_id = ?").use { st ->
                    st.setObject(1, duelId)
                    st.executeQuery().use { rs -> if (rs.next()) rs.getString("status") else null }
                }
            }
            assertEquals("ACTIVE", duelStatusAfterAttempt, "Live ACTIVE duel must not be wiped by zone ON DELETE CASCADE")
            assertTrue(
                database.readOnlyJdbc { conn ->
                    conn.prepareStatement("SELECT 1 FROM zones WHERE zone_id = ?").use { st ->
                        st.setObject(1, outpostZone.zoneId)
                        st.executeQuery().use { it.next() }
                    }
                },
                "Outpost zone must remain intact after rejected disband"
            )

            // Challenger also blocked while duel is live; once completed, both guilds disband cleanly.
            assertFalse(runtimeSocial.disbandGuild(outpostChlLeader, outpostChlGuild.guildId).success)
            assertTrue(guildShips.completeDuel(outpostDefLeader, duelId).success)
            assertTrue(runtimeSocial.disbandGuild(outpostDefLeader, outpostDefGuild.guildId).success)
            assertTrue(runtimeSocial.disbandGuild(outpostChlLeader, outpostChlGuild.guildId).success)

            // Case 3: Once ship is DISABLED, priority-0 guard deletes the DISABLED row BEFORE zone-protection deletes zones.
            database.dbQuery {
                val conn = jdbcConnection()
                conn.prepareStatement("UPDATE guild_ship_registry SET status = 'DISABLED' WHERE ship_uuid = ?").use { st ->
                    st.setObject(1, shipVessel.vesselUuid)
                    st.executeUpdate()
                }
            }
            val disbandDisabledShip = runtimeSocial.disbandGuild(shipLeader, shipGuild.guildId)
            assertTrue(
                disbandDisabledShip.success,
                "Disbanding after disabling ship must succeed without 23503: ${disbandDisabledShip.message}"
            )
        } finally {
            SocialRuntime.unregisterGuildDisbandHooks(GuildShipsModule.MODULE_ID)
            ZoneRuntime.duelVerifier = previousVerifier
        }
    }

    @Test
    fun `disableGuildShip, coalesced refreshFromDatabase, and pruneMissingZones behave cleanly`() = runBlocking {
        assumeTrue(db != null, "SUIT_TEST_DB_* must be set for PostgreSQL concurrency verification")
        val verifier = GuildShipDuelVerifier()
        val testZone = ZoneService(db!!, ZoneSnapshotCache(), duelVerifier = verifier)
        val testGuildShips = GuildShipService(db!!, verifier)

        val leader = UUID.randomUUID()
        val outsider = UUID.randomUUID()
        users.upsertOnJoin(leader, "ShipLeader")
        users.upsertOnJoin(outsider, "Outsider")
        val guild = requireNotNull(social.createGuild(leader, "FleetGuild_${UUID.randomUUID().toString().take(6)}", "FLT").data)
        val shipZone = requireNotNull(
            testZone.createRootZone(
                actorUuid = leader,
                isAdmin = true,
                rawZoneKey = "fleet-ship-${UUID.randomUUID().toString().take(8)}",
                rawDisplayName = "Fleet Ship",
                zoneType = ZoneType.GUILD_SHIP,
                dimensionId = "minecraft:overworld",
                bounds = ZoneBounds.Aabb3D(0, 60, 0, 16, 80, 16),
                ownerGuildId = guild.guildId
            ).data
        )
        val shipVessel = requireNotNull(
            vessel.registerVessel(
                vesselClass = VesselClass.GUILD_SHIP,
                ownerType = VesselOwnerType.GUILD,
                ownerId = guild.guildId,
                displayName = "Destroyer",
                zoneId = shipZone.zoneId
            ).data
        )
        assertTrue(testGuildShips.registerGuildShip(leader, shipVessel.vesselUuid, guild.guildId, shipZone.zoneId, "Destroyer").success)

        // Outsider cannot disable
        assertFalse(testGuildShips.disableGuildShip(outsider, shipVessel.vesselUuid).success)
        // Leader can disable, and repeat is idempotent
        val disabled = testGuildShips.disableGuildShip(leader, shipVessel.vesselUuid)
        assertTrue(disabled.success, disabled.message)
        assertEquals(GuildShipStatus.DISABLED, disabled.data!!.status)
        assertTrue(testGuildShips.disableGuildShip(leader, shipVessel.vesselUuid).success)

        // Coalesced refreshFromDatabase & pruneMissingZones
        val defenderGuild = requireNotNull(social.createGuild(outsider, "TargetGuild_${UUID.randomUUID().toString().take(6)}", "TGT").data)
        val duelZone = requireNotNull(
            testZone.createRootZone(
                actorUuid = outsider,
                isAdmin = true,
                rawZoneKey = "duel-ship-${UUID.randomUUID().toString().take(8)}",
                rawDisplayName = "Duel Ship",
                zoneType = ZoneType.GUILD_SHIP,
                dimensionId = "minecraft:overworld",
                bounds = ZoneBounds.Aabb3D(50, 60, 50, 66, 80, 66),
                ownerGuildId = defenderGuild.guildId
            ).data
        )
        // S4-10: DISABLED registered guild ship cannot be targeted for a duel
        assertFalse(
            testGuildShips.proposeDuel(outsider, defenderGuild.guildId, guild.guildId, shipZone.zoneId).success,
            "Duel targeting DISABLED registered guild ship must be rejected"
        )
        val proposed = requireNotNull(testGuildShips.proposeDuel(leader, guild.guildId, defenderGuild.guildId, duelZone.zoneId).data)
        val accepted = requireNotNull(testGuildShips.acceptDuel(outsider, proposed.duelId).data)
        assertTrue(verifier.isMutualDuelAuthorized(duelZone.zoneId, outsider, accepted.startsAt!!.plusSeconds(1)))

        // Concurrent refreshFromDatabase calls coalesce cleanly
        coroutineScope {
            (1..6).map { async(Dispatchers.IO) { verifier.refreshFromDatabase(db!!) } }.awaitAll()
        }
        assertTrue(verifier.isMutualDuelAuthorized(duelZone.zoneId, outsider, accepted.startsAt!!.plusSeconds(1)))

        // Deleting zone prunes duel window
        verifier.pruneMissingZones(emptySet())
        assertFalse(verifier.isMutualDuelAuthorized(duelZone.zoneId, outsider, accepted.startsAt!!.plusSeconds(1)))
    }
}
