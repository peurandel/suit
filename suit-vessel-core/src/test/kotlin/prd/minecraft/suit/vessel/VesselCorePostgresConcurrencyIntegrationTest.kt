package prd.minecraft.suit.vessel

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import prd.minecraft.suit.core.CoreModuleBootstrap
import prd.minecraft.suit.database.DatabaseConfig
import prd.minecraft.suit.database.DatabaseHandle
import prd.minecraft.suit.database.UserRepository
import java.sql.DriverManager
import java.time.Duration
import java.time.Instant
import java.util.UUID

class VesselCorePostgresConcurrencyIntegrationTest {
    companion object {
        private var baseCfg: DatabaseConfig? = null
        private var schema: String? = null
        private var db: DatabaseHandle? = null
        private lateinit var users: UserRepository
        private lateinit var service: VesselService

        @JvmStatic
        @BeforeAll
        fun setUp() = runBlocking {
            val cfg = DatabaseConfig.fromTestEnv()
            assumeTrue(cfg != null, "PostgreSQL test env (SUIT_TEST_DB_URL) not configured")
            val schemaName = "suit_vessel_${UUID.randomUUID().toString().replace("-", "").take(12)}"
            baseCfg = cfg
            schema = schemaName
            val connected = DatabaseHandle.connect(
                cfg!!.copy(schema = schemaName),
                runMigrations = true,
                migrationSpecs = listOf(CoreModuleBootstrap.MIGRATION_SPEC, VesselCoreModule.MIGRATION_SPEC)
            )
            db = connected
            users = UserRepository(connected)
            service = VesselService(connected)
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
    fun `12-way concurrent warp on same vessel executes exactly once under cooldown and records residual warp wave`() = runBlocking {
        val captain = UUID.randomUUID()
        users.upsertOnJoin(captain, "WarpCaptain")

        val reg = service.registerVessel(
            vesselClass = VesselClass.GUILD_SHIP,
            ownerType = VesselOwnerType.PLAYER,
            ownerId = captain,
            displayName = "USS Determinism",
            hullTier = 2,
            maxFuel = 2_000L,
            initialFuel = 1_500L
        )
        assertTrue(reg.success, reg.message)
        val vesselId = reg.data!!.vesselUuid

        val now = Instant.now()
        val dest = VesselCoordinates("suit:frontier_alpha", 400.0, 128.0, -250.0)
        val gate = CompletableDeferred<Unit>()
        val results = coroutineScope {
            (1..12).map {
                async(Dispatchers.IO) {
                    gate.await()
                    service.executeWarp(
                        actorUuid = captain,
                        vesselUuid = vesselId,
                        destination = dest,
                        cooldown = Duration.ofMinutes(15),
                        nowOverride = now
                    )
                }
            }.also { gate.complete(Unit) }.awaitAll()
        }

        val winners = results.filter { it.success }
        assertEquals(1, winners.size, "Exactly one concurrent warp should succeed before cooldown blocks all others")
        val updated = requireNotNull(service.getVessel(vesselId))
        assertEquals(1_000L, updated.fuel)
        assertEquals(VesselStatus.DEPLOYED, updated.status)
        assertEquals("suit:frontier_alpha", updated.coordinates.dimensionId)

        val waves = service.listActiveWarpWaves(now.plusSeconds(5))
        assertEquals(1, waves.count { it.vesselUuid == vesselId })

        val refueled = service.refuelVessel(captain, vesselId, 5_000L)
        assertTrue(refueled.success)
        assertEquals(2_000L, refueled.data!!.fuel)

        // AUD-33 & AUD-47: Unauthorized actor rejected on refuelVessel and executeWarp
        val intruder = UUID.randomUUID()
        users.upsertOnJoin(intruder, "WarpIntruder")
        assertTrue(!service.refuelVessel(intruder, vesselId, 100L).success, "Unauthorized refuel must be rejected")
        assertTrue(
            !service.executeWarp(
                actorUuid = intruder,
                vesselUuid = vesselId,
                destination = dest,
                cooldown = Duration.ZERO,
                nowOverride = now.plusSeconds(3600)
            ).success,
            "Unauthorized warp must be rejected"
        )

        // Extreme-distance fuel cost saturates cleanly without Long overflow
        val saturatedCost = VesselService.calculateWarpFuelCost(
            origin = VesselCoordinates("minecraft:overworld", -30_000_000.0, 64.0, -30_000_000.0),
            destination = VesselCoordinates("minecraft:overworld", 30_000_000.0, 64.0, 30_000_000.0)
        )
        assertTrue(saturatedCost > 0L, "Fuel cost must never overflow to negative: $saturatedCost")

        // Long.MAX_VALUE refuel saturates cleanly to maxFuel without SQL CHECK error
        val maxRefuel = service.refuelVessel(captain, vesselId, Long.MAX_VALUE)
        assertTrue(maxRefuel.success, maxRefuel.message)
        assertEquals(2_000L, maxRefuel.data!!.fuel)
    }
}
