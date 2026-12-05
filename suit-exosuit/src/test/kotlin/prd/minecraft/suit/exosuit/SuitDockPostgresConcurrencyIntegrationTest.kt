package prd.minecraft.suit.exosuit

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
import java.sql.DriverManager
import java.util.UUID

/**
 * Mandatory concurrency & security integration tests for `ARMOR_STAND_DOCK` (`REQ-3A2-003`,
 * `INV-CIPHER-KEY`, `INV-PART-CONSERVATION`, `exosuit V4`).
 */
class SuitDockPostgresConcurrencyIntegrationTest {
    companion object {
        private var baseCfg: DatabaseConfig? = null
        private var schema: String? = null
        private var db: DatabaseHandle? = null
        private lateinit var users: UserRepository
        private lateinit var suitService: SuitService
        private lateinit var dockService: SuitDockService

        @JvmStatic
        @BeforeAll
        fun setUp() = runBlocking {
            val cfg = DatabaseConfig.fromTestEnv()
            assumeTrue(cfg != null, "PostgreSQL test env (SUIT_TEST_DB_URL) not configured")
            val schemaName = "suit_dock_${UUID.randomUUID().toString().replace("-", "").take(12)}"
            baseCfg = cfg
            schema = schemaName
            val connected = DatabaseHandle.connect(
                cfg!!.copy(schema = schemaName),
                runMigrations = true,
                migrationSpecs = listOf(CoreModuleBootstrap.MIGRATION_SPEC, ExosuitModule.MIGRATION_SPEC)
            )
            db = connected
            users = UserRepository(connected)
            suitService = SuitService(connected)
            dockService = SuitDockService(connected)
        }

        @JvmStatic
        @AfterAll
        fun tearDown() {
            SuitPartRegistry.resetToDefaults()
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
    fun `exosuit V4 seeds all 4 ADR-012 non-combat utility parts into suit_part_definitions`() = runBlocking {
        val loaded = SuitPartRegistry.loadFromDatabase(db!!)
        assertTrue(loaded.find("muzzle_mining_laser") != null)
        assertTrue(loaded.find("tac_ore_scanner") != null)
        assertTrue(loaded.find("tac_precision_hover") != null)
        assertTrue(loaded.find("tac_repair_beam") != null)
        assertFalse(loaded.find("muzzle_mining_laser")!!.weaponOffensive)
    }

    @Test
    fun `REQ-3A2-003 16-way concurrent reclaim vs capture race yields exactly 1 winner and enforces cipher and safezone`() = runBlocking {
        val owner = UUID.randomUUID()
        val attacker = UUID.randomUUID()
        val keyUuid = UUID.randomUUID()
        users.upsertOnJoin(owner, "DockOwner")
        users.upsertOnJoin(attacker, "DockRaider")

        // Credit owner and purchase a suit to obtain a real ACTIVE suits row
        db!!.dbQuery {
            val conn = connection.connection as java.sql.Connection
            conn.prepareStatement("UPDATE users SET balance = 100000 WHERE uuid = ?").use { st ->
                st.setObject(1, owner)
                st.executeUpdate()
            }
        }
        val suit = requireNotNull(suitService.purchaseSuit(owner))

        // AUD-32: Undelivered (AVAILABLE) suit cannot be docked before delivery
        assertFalse(
            dockService.dockSuit(
                ownerUuid = owner,
                suitUuid = suit.suitUuid,
                dimensionId = "minecraft:overworld",
                posX = 100.5, posY = 64.0, posZ = -20.5,
                encryptionUuid = keyUuid,
                carrierNbtJson = """{"suit_uuid":"${suit.suitUuid}"}"""
            ).success
        )

        // Deliver suit so delivery_status = DELIVERED
        val deliveryRes = requireNotNull(suitService.reserveSuitDelivery(owner, suit.suitUuid))
        assertTrue(suitService.finishSuitDelivery(suit.suitUuid, deliveryRes.deliveryToken, delivered = true))

        // Dock suit
        val docked = dockService.dockSuit(
            ownerUuid = owner,
            suitUuid = suit.suitUuid,
            dimensionId = "minecraft:overworld",
            posX = 100.5, posY = 64.0, posZ = -20.5,
            encryptionUuid = keyUuid,
            carrierNbtJson = """{"suit_uuid":"${suit.suitUuid}"}"""
        )
        assertTrue(docked.success, docked.message)
        val dockId = docked.data!!.dockId

        // Double-docking the same active suit must fail
        val doubleDock = dockService.dockSuit(
            ownerUuid = owner,
            suitUuid = suit.suitUuid,
            dimensionId = "minecraft:overworld",
            posX = 101.0, posY = 64.0, posZ = -20.0,
            encryptionUuid = keyUuid,
            carrierNbtJson = """{"suit_uuid":"${suit.suitUuid}"}"""
        )
        assertFalse(doubleDock.success)

        // Safezone capture must fail and preserve DOCKED
        assertFalse(dockService.captureDockedSuit(attacker, dockId, inSafezone = true).success)

        // Reclaim without cipher key must fail EVEN IF isDecrypted=true (AUD-32, INV-CIPHER-KEY)
        assertFalse(dockService.reclaimDockedSuit(owner, dockId, heldCipherKeyUuids = emptySet()).success)
        assertFalse(dockService.reclaimDockedSuit(owner, dockId, heldCipherKeyUuids = emptySet(), isDecrypted = true).success)

        // 16-way concurrent race: 8 authorized reclaims vs 8 outside-safezone captures -> EXACTLY 1 winner!
        val gate = CompletableDeferred<Unit>()
        val results = coroutineScope {
            val reclaims = (1..8).map {
                async(Dispatchers.IO) {
                    gate.await()
                    dockService.reclaimDockedSuit(owner, dockId, heldCipherKeyUuids = setOf(keyUuid))
                }
            }
            val captures = (1..8).map {
                async(Dispatchers.IO) {
                    gate.await()
                    dockService.captureDockedSuit(attacker, dockId, inSafezone = false)
                }
            }
            gate.complete(Unit)
            (reclaims + captures).awaitAll()
        }

        val winners = results.filter { it.success }
        assertEquals(1, winners.size, "Exactly one reclaim or capture must win the 16-way race (INV-PART-CONSERVATION)")
        assertTrue(dockService.listActiveDocksInDimension("minecraft:overworld").none { it.dockId == dockId })

        // Re-docking the same suit after resolution is allowed by partial unique index
        val redocked = dockService.dockSuit(
            ownerUuid = owner,
            suitUuid = suit.suitUuid,
            dimensionId = "minecraft:overworld",
            posX = 200.0, posY = 70.0, posZ = 0.0,
            encryptionUuid = null,
            carrierNbtJson = """{"suit_uuid":"${suit.suitUuid}"}"""
        )
        assertTrue(redocked.success, "Re-docking after prior dock resolution must succeed: ${redocked.message}")
        val unencryptedDockId = redocked.data!!.dockId

        // AUD-32: Unencrypted dock inside safezone rejects non-owner reclaim
        assertFalse(dockService.reclaimDockedSuit(attacker, unencryptedDockId, emptySet(), inSafezone = true).success)

        // AUD-32: Destroying suit on death invalidates active dock so it can never be resurrected!
        assertTrue(suitService.destroySuitOnDeath(suit.suitUuid, owner, "combat"))
        assertFalse(dockService.reclaimDockedSuit(owner, unencryptedDockId, emptySet(), inSafezone = true).success)
    }

    @Test
    fun `AUD-31 nanoparticle deploy-adjust-retract never duplicates nano beyond deployedDial`() {
        val minDial = ArmorDurabilityDial(10, 10, 10, 10)
        val initial = SuitNanoparticleState(nano = 500, maxNano = 1_000, dial = minDial, deployed = false)
        val deployed = SuitNanoparticleEngine.deployNanoArmor(initial, usesNanoparticles = true)
        assertTrue(deployed.success)
        assertEquals(40, deployed.spentNano)
        assertEquals(460, deployed.nextState.nano)

        // Attempt dial inflation exploit while deployed (10 -> 100 per piece = 400 total)
        var inflated = deployed.nextState.dial
        for (piece in NanoArmorPiece.entries) {
            inflated = SuitNanoparticleEngine.adjustDial(inflated, piece, Int.MAX_VALUE)
        }
        assertEquals(400, inflated.totalDeployCost)
        val tamperedState = deployed.nextState.copy(dial = inflated)

        val retracted = SuitNanoparticleEngine.retractNanoArmor(
            state = tamperedState,
            usesNanoparticles = true,
            remainingDurabilityRatios = NanoArmorPiece.entries.associateWith { 1.0 }
        )
        assertTrue(retracted.success)
        assertEquals(40, retracted.refundedNano, "Retract refund must strictly cap at deployedDial (40), not tampered dial (400)")
        assertEquals(500, retracted.nextState.nano)
    }
}
