package prd.minecraft.suit.exosuit

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import net.minecraft.SharedConstants
import net.minecraft.server.Bootstrap
import net.minecraft.world.entity.EquipmentSlot
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.Items
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import prd.minecraft.suit.core.SuitCoreRuntime
import prd.minecraft.suit.core.module.registerCapability
import prd.minecraft.suit.core.persistence.OpsCircuitBreakerGate
import prd.minecraft.suit.database.DatabaseConfig
import prd.minecraft.suit.database.DatabaseHandle
import prd.minecraft.suit.database.UserRepository
import java.sql.DriverManager
import java.util.UUID
import java.util.concurrent.CountDownLatch

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class SuitArmoryPostgresConcurrencyIntegrationTest {

    private var baseConfig: DatabaseConfig? = null
    private var isolatedSchema: String? = null
    private var handle: DatabaseHandle? = null

    @BeforeAll
    fun setUp() {
        SharedConstants.tryDetectVersion()
        Bootstrap.bootStrap()

        val testConfig = DatabaseConfig.fromTestEnv()
        assumeTrue(
            testConfig != null,
            "Skipping PostgreSQL Phase 3A-1 Armory integration tests: SUIT_TEST_DB_URL / USER / PASSWORD not set"
        )
        baseConfig = testConfig
        val schemaName = "suit_p3a1_${UUID.randomUUID().toString().replace("-", "").take(12)}"
        isolatedSchema = schemaName
        handle = DatabaseHandle.connect(testConfig!!.copy(schema = schemaName), runMigrations = true)
        runBlocking {
            SuitPartRegistry.loadFromDatabase(handle!!)
        }
    }

    @AfterAll
    fun tearDown() {
        SuitPartRegistry.resetToDefaults()
        handle?.close()
        val cfg = baseConfig
        val schema = isolatedSchema
        if (cfg != null && schema != null) {
            DriverManager.getConnection(cfg.jdbcUrl, cfg.username, cfg.password).use { conn ->
                conn.createStatement().use { stmt ->
                    stmt.execute("DROP SCHEMA IF EXISTS \"$schema\" CASCADE")
                }
            }
        }
    }

    @Test
    fun `INV-CNC-002 concurrent core purchases serialize balance debit and never allow negative balance`() = runBlocking {
        val db = requireNotNull(handle)
        val users = UserRepository(db)
        val armory = SuitArmoryService(db)

        val buyer = UUID.randomUUID()
        users.upsertOnJoin(buyer, "CoreBuyer")
        setBalance(db, buyer, 22_000L) // Enough for exactly 4 standard cores (5,000 each)

        val startGate = CountDownLatch(1)
        val tasks = (1..15).map {
            async(Dispatchers.IO) {
                startGate.await()
                armory.purchaseCore(buyer, SuitPartCatalog.CORE_STANDARD_MK1_ID)
            }
        }
        startGate.countDown()
        val results = tasks.awaitAll()

        val succeeded = results.filterNotNull()
        assertEquals(4, succeeded.size, "Exactly 4 cores should be purchased from 22,000 coins")
        assertEquals(2_000L, users.findByUuid(buyer)?.balance)
        assertEquals(4, armory.listAvailableCoresMintedBy(buyer).size)
    }

    @Test
    fun `INV-CORE-ONCE tradable physical core minted by A can be assembled by B at most once under 20-thread contention`() = runBlocking {
        val db = requireNotNull(handle)
        val users = UserRepository(db)
        val armory = SuitArmoryService(db)
        val suitService = SuitService(db)

        val minter = UUID.randomUUID()
        val traderRecipient = UUID.randomUUID()
        users.upsertOnJoin(minter, "CoreMinter")
        users.upsertOnJoin(traderRecipient, "CoreBuyerViaTrade")

        val core = armory.mintCore(minter, SuitPartCatalog.CORE_MHD_PLASMA_ID)
        val assembly = SuitAssemblyComposer.composePreset(SuitPartCatalog.PRESET_HEAVY)

        val startGate = CountDownLatch(1)
        val tasks = (1..20).map { idx ->
            async(Dispatchers.IO) {
                startGate.await()
                val actor = if (idx % 2 == 0) traderRecipient else minter
                armory.assembleSuitFromCore(actor, core.coreUuid, assembly)
            }
        }
        startGate.countDown()
        val results = tasks.awaitAll()

        val winners = results.filterNotNull()
        assertEquals(1, winners.size, "Exactly 1 assembly must promote the single physical core")
        val winner = winners.single()
        assertEquals(core.coreUuid, winner.coreUuid)
        assertNotNull(winner.bakedSpecJson)
        assertNotNull(winner.loadoutJson)
        assertEquals(assembly.bakedSpec, SuitBakedSpec.fromJson(winner.bakedSpecJson!!))
        assertEquals(assembly.loadout, SuitPartLoadout.fromJson(winner.loadoutJson!!))

        val updatedCore = armory.getCore(core.coreUuid)!!
        assertEquals(SuitCoreStatus.ASSEMBLED, updatedCore.status)
        assertEquals(winner.suitUuid, updatedCore.assembledSuitUuid)
        assertNotNull(updatedCore.assembledAt)

        val events = suitService.listEventsForSuit(winner.suitUuid)
        assertEquals(1, events.size)
        assertEquals(SuitEventType.ASSEMBLED, events.single().eventType)
    }

    @Test
    fun `INV-SPEC-IMMUTABLE and REQ-3A1-007 DB part revision or retirement never mutates delayed claim snapshot`() = runBlocking {
        val db = requireNotNull(handle)
        val users = UserRepository(db)
        val armory = SuitArmoryService(db)
        val suitService = SuitService(db)

        val pilot = UUID.randomUUID()
        users.upsertOnJoin(pilot, "VintagePilot")

        val core = armory.mintCore(pilot, SuitPartCatalog.CORE_STANDARD_MK1_ID)
        val originalArmorSnapshot = SuitArmorSnapshot(headSnbt = "{id:\"minecraft:diamond_helmet\",count:1}")
        val assembly = SuitAssemblyComposer.composeFromDefinitions(
            core = SuitPartRegistry.findCore(SuitPartCatalog.CORE_STANDARD_MK1_ID)!!,
            armor = SuitPartRegistry.findPart(SuitPartCatalog.ARMOR_STF_NANOMESH_ID)!!,
            propulsion = SuitPartRegistry.findPart(SuitPartCatalog.PROP_REAPER_IMPULSE_ID)!!,
            frame = SuitPartRegistry.findPart(SuitPartCatalog.FRAME_STANDARD_ID)!!,
            muzzle = SuitPartRegistry.findPart(SuitPartCatalog.MUZZLE_ETC_RAIL_ID)!!,
            armorSnapshotOverride = originalArmorSnapshot
        )
        val suit = armory.assembleSuitFromCore(pilot, core.coreUuid, assembly)!!

        // Now revise the muzzle in PostgreSQL suit_part_definitions and retire the armor module
        val origRail = SuitPartRegistry.findPart(SuitPartCatalog.MUZZLE_ETC_RAIL_ID)!!
        val revisedRail = SuitPartRegistry.upsertPartDefinition(
            db,
            origRail.copy(weaponDamage = 99.0f, heatGainMultiplier = 2.0)
        )
        assertEquals(origRail.revision + 1, revisedRail.revision)
        assertTrue(SuitPartRegistry.retirePartDefinition(db, SuitPartCatalog.ARMOR_STF_NANOMESH_ID))
        assertNull(SuitPartRegistry.findPart(SuitPartCatalog.ARMOR_STF_NANOMESH_ID))

        // Delayed /suit claim reconstructs carrier strictly from DB snapshots (zero live catalog recalculation)
        val reservation = suitService.reserveSuitDelivery(pilot, suit.suitUuid)!!
        val claimedData = ExosuitCarrierItem.buildCarrierDataFromReservation(reservation)

        assertEquals(assembly.bakedSpec, claimedData.bakedSpec)
        assertEquals(origRail.weaponDamage, claimedData.loadout!!.resolvePart(SuitPartCatalog.MUZZLE_ETC_RAIL_ID)!!.weaponDamage, 1e-6f)
        assertEquals(originalArmorSnapshot, claimedData.armorSnapshot)

        // Restore active state for subsequent tests
        SuitPartRegistry.upsertPartDefinition(db, origRail)
        val retiredStf = SuitPartRegistry.findAnyPartIncludingRetired(SuitPartCatalog.ARMOR_STF_NANOMESH_ID)!!
        SuitPartRegistry.upsertPartDefinition(db, retiredStf.copy(active = true))
        Unit
    }

    @Test
    fun `INV-PART-CONSERVATION and INV-DEATH-LOOT-ONCE sealed blocks tuning, concurrent tuning serializes fees, death destroys core`() = runBlocking {
        val db = requireNotNull(handle)
        val users = UserRepository(db)
        val armory = SuitArmoryService(db)
        val suitService = SuitService(db)

        val pilot = UUID.randomUUID()
        users.upsertOnJoin(pilot, "TunerPilot")
        setBalance(db, pilot, 1_600L) // Enough for exactly 3 tunings at 500 coins each (100 left)

        // 1. Sealed prototype suit rejects tuning
        val sealedCore = armory.mintCore(pilot, SuitPartCatalog.CORE_SEALED_PROTOTYPE_ID)
        val sealedAssembly = SuitAssemblyComposer.compose(
            corePartId = SuitPartCatalog.CORE_SEALED_PROTOTYPE_ID,
            armorPartId = SuitPartCatalog.ARMOR_STF_NANOMESH_ID,
            propulsionPartId = SuitPartCatalog.PROP_REAPER_IMPULSE_ID,
            framePartId = SuitPartCatalog.FRAME_STANDARD_ID,
            muzzlePartId = SuitPartCatalog.MUZZLE_ETC_RAIL_ID
        )
        val sealedSuit = armory.assembleSuitFromCore(pilot, sealedCore.coreUuid, sealedAssembly)!!
        val sealedRes = suitService.reserveSuitDelivery(pilot, sealedSuit.suitUuid)!!
        assertTrue(suitService.finishSuitDelivery(sealedRes.suitUuid, sealedRes.deliveryToken, delivered = true))
        assertTrue(sealedSuit.sealed)
        assertEquals(
            SuitTuneResult.Sealed,
            armory.tuneExistingSuit(pilot, sealedSuit.suitUuid, sealedAssembly, 500L)
        )

        // 2. Mutable suit under 10-thread concurrent tuning serializes fee debit (exactly 3 succeed)
        val mutableCore = armory.mintCore(pilot, SuitPartCatalog.CORE_STANDARD_MK1_ID)
        val initialAssembly = SuitAssemblyComposer.compose(
            corePartId = SuitPartCatalog.CORE_STANDARD_MK1_ID,
            armorPartId = SuitPartCatalog.ARMOR_STF_NANOMESH_ID,
            propulsionPartId = SuitPartCatalog.PROP_REAPER_IMPULSE_ID,
            framePartId = SuitPartCatalog.FRAME_STANDARD_ID,
            muzzlePartId = SuitPartCatalog.MUZZLE_ETC_RAIL_ID
        )
        val mutableSuit = armory.assembleSuitFromCore(pilot, mutableCore.coreUuid, initialAssembly)!!
        val mutableRes = suitService.reserveSuitDelivery(pilot, mutableSuit.suitUuid)!!
        assertTrue(suitService.finishSuitDelivery(mutableRes.suitUuid, mutableRes.deliveryToken, delivered = true))
        val tunedAssembly = SuitAssemblyComposer.compose(
            corePartId = SuitPartCatalog.CORE_STANDARD_MK1_ID,
            armorPartId = SuitPartCatalog.ARMOR_SPACED_HULL_ID,
            propulsionPartId = SuitPartCatalog.PROP_TVC_VECTOR_ID,
            framePartId = SuitPartCatalog.FRAME_GYRO_DAMPER_ID,
            muzzlePartId = SuitPartCatalog.MUZZLE_ROTARY_VENTURI_ID
        )

        val startGate = CountDownLatch(1)
        val tuneTasks = (1..10).map {
            async(Dispatchers.IO) {
                startGate.await()
                armory.tuneExistingSuit(pilot, mutableSuit.suitUuid, tunedAssembly, 500L)
            }
        }
        startGate.countDown()
        val tuneResults = tuneTasks.awaitAll()

        val successes = tuneResults.filterIsInstance<SuitTuneResult.Success>()
        assertEquals(3, successes.size, "Exactly 3 concurrent tunings should succeed from 1,600 coins")
        assertEquals(100L, users.findByUuid(pilot)?.balance)
        val afterTune = suitService.getSuit(mutableSuit.suitUuid)!!
        assertEquals(3, afterTune.tuningCount)
        assertEquals(SuitPartCatalog.MUZZLE_ROTARY_VENTURI_ID, SuitPartLoadout.fromJson(afterTune.loadoutJson!!)!!.muzzlePartId)

        // 3. Confirmed death destroys BOTH suit and linked core exactly once
        assertTrue(suitService.destroySuitOnDeath(mutableSuit.suitUuid, pilot, "combat"))
        assertFalse(suitService.destroySuitOnDeath(mutableSuit.suitUuid, pilot, "combat"))
        assertEquals(SuitStatus.DESTROYED, suitService.getSuit(mutableSuit.suitUuid)!!.status)
        assertEquals(SuitCoreStatus.DESTROYED, armory.getCore(mutableCore.coreUuid)!!.status)
    }

    @Test
    fun `INV-DEATH-LOOT-ONCE AUD-10 AUD-09 concurrent death salvage retries with deterministic idempotencyKey create exactly one delivery and register utility behaviors`() = runBlocking {
        // AUD-09: All 4 Phase 3A-2 utility behaviors must be registered so JSON import/export never fails.
        for (key in SuitUtilityController.ALL_UTILITY_BEHAVIORS) {
            assertTrue(SuitBehaviorRegistry.isRegisteredBehavior(key), "Expected $key to be registered")
        }

        val db = requireNotNull(handle)
        val users = UserRepository(db)
        val pilot = UUID.randomUUID()
        users.upsertOnJoin(pilot, "SalvagePilot")
        val armory = SuitArmoryService(db)
        val salvageSuitUuid = UUID.randomUUID()
        val idempotencyKey = UUID.nameUUIDFromBytes("death-salvage:$salvageSuitUuid".toByteArray(Charsets.UTF_8))
        val rotaryDef = requireNotNull(SuitPartRegistry.findPart(SuitPartCatalog.MUZZLE_ROTARY_VENTURI_ID))
        val payload = ArmoryDeliveryPayload(
            listOf(ArmoryDeliveryItemEntry.PhysicalPart(definition = rotaryDef, count = 1))
        )

        val gate = CountDownLatch(1)
        val created = (1..8).map {
            async(Dispatchers.IO) {
                gate.await()
                armory.createRollbackEscrowDelivery(
                    ownerUuid = pilot,
                    payload = payload,
                    suitUuid = null,
                    packageType = ArmoryDeliveryPackageType.DETACHED_SALVAGE,
                    idempotencyKey = idempotencyKey
                )
            }
        }
        gate.countDown()
        val results = created.awaitAll()
        assertEquals(1, results.map { it.deliveryId }.distinct().size, "All concurrent retries must resolve to the exact same deliveryId")
        val available = armory.listClaimableArmoryDeliveries(pilot)
        assertEquals(1, available.size, "Exactly one salvage delivery row must be persisted (0 duplication)")
    }

    @Test
    fun `purchaseCoreAndReserve concurrent retries with same idempotencyKey debit once and insert one core`() = runBlocking {
        val db = requireNotNull(handle)
        val users = UserRepository(db)
        val armory = SuitArmoryService(db)

        val buyer = UUID.randomUUID()
        users.upsertOnJoin(buyer, "IdempotentCoreBuyer")
        setBalance(db, buyer, 20_000L) // Enough for 4 cores; only 1 debit (5,000) should happen

        val idemKey = UUID.randomUUID()
        val gate = CountDownLatch(1)
        val tasks = (1..8).map {
            async(Dispatchers.IO) {
                gate.await()
                armory.purchaseCoreAndReserve(
                    buyerUuid = buyer,
                    corePartId = SuitPartCatalog.CORE_STANDARD_MK1_ID,
                    idempotencyKey = idemKey
                )
            }
        }
        gate.countDown()
        val results = tasks.awaitAll().filterNotNull()

        assertEquals(8, results.size, "All idempotent retries must return the reservation")
        assertEquals(1, results.map { it.core.coreUuid }.distinct().size, "Exactly one coreUuid must be created")
        assertEquals(1, results.map { it.delivery.deliveryId }.distinct().size, "Exactly one deliveryId must be created")

        val finalBalance = db.readOnlyJdbc { conn ->
            conn.prepareStatement("SELECT balance FROM users WHERE uuid = ?").use { stmt ->
                stmt.setObject(1, buyer)
                stmt.executeQuery().use { rs -> rs.next(); rs.getLong("balance") }
            }
        }
        assertEquals(15_000L, finalBalance, "Balance must be debited exactly once (5,000 coins)")
    }

    @Test
    fun `A-10 ARMORY_COMMIT circuit breaker blocks purchaseCore, reserveArmoryDelivery, and reserveSuitDelivery while failing open`() {
        runBlocking {
            val db = handle!!
            val users = UserRepository(db)
            val armory = SuitArmoryService(db)
            val suits = SuitService(db)
            val owner = UUID.randomUUID()
            users.upsertOnJoin(owner, "GateCheckPilot")
            setBalance(db, owner, 20_000L)

            val suit = suits.mintSuit(owner)
            val partA = requireNotNull(SuitPartRegistry.findPart(SuitPartCatalog.CORE_STANDARD_MK1_ID))
            val delivery = armory.createRollbackEscrowDelivery(
                ownerUuid = owner,
                payload = ArmoryDeliveryPayload(listOf(ArmoryDeliveryItemEntry.PhysicalPart(partA, 1))),
                packageType = ArmoryDeliveryPackageType.ROLLBACK_ESCROW
            )

            val trippedGate = object : OpsCircuitBreakerGate {
                override fun isTripped(gateKey: String): Boolean = gateKey == OpsCircuitBreakerGate.GATE_ARMORY_COMMIT
                override fun reasonOf(gateKey: String): String? =
                    if (gateKey == OpsCircuitBreakerGate.GATE_ARMORY_COMMIT) "maintenance" else null
            }
            SuitCoreRuntime.capabilities.registerCapability<OpsCircuitBreakerGate>(trippedGate)
            try {
                val ex = assertThrows(IllegalStateException::class.java) {
                    runBlocking { armory.purchaseCore(owner, SuitPartCatalog.CORE_STANDARD_MK1_ID) }
                }
                assertTrue(ex.message?.contains("maintenance") == true)
                assertThrows(IllegalStateException::class.java) {
                    runBlocking { armory.purchaseCoreAndReserve(owner, SuitPartCatalog.CORE_STANDARD_MK1_ID) }
                }
                assertThrows(IllegalStateException::class.java) {
                    runBlocking { armory.reserveArmoryDelivery(owner, delivery.deliveryId) }
                }
                assertThrows(IllegalStateException::class.java) {
                    runBlocking { suits.reserveSuitDelivery(owner, suit.suitUuid) }
                }

                val balanceAfter = db.readOnlyJdbc { conn ->
                    conn.prepareStatement("SELECT balance FROM users WHERE uuid = ?").use { stmt ->
                        stmt.setObject(1, owner)
                        stmt.executeQuery().use { rs -> rs.next(); rs.getLong("balance") }
                    }
                }
                assertEquals(20_000L, balanceAfter)
                assertEquals(SuitDeliveryStatus.AVAILABLE, suits.getSuit(suit.suitUuid)?.deliveryStatus)
                assertEquals(SuitDeliveryStatus.AVAILABLE, armory.getArmoryDelivery(delivery.deliveryId)?.deliveryStatus)
            } finally {
                SuitCoreRuntime.capabilities.unregister(OpsCircuitBreakerGate::class.java, trippedGate)
            }

            // INV-MOD-001: fail-open when no OpsCircuitBreakerGate capability is registered
            assertNotNull(armory.purchaseCore(owner, SuitPartCatalog.CORE_STANDARD_MK1_ID))
            assertNotNull(armory.purchaseCoreAndReserve(owner, SuitPartCatalog.CORE_STANDARD_MK1_ID))
            assertNotNull(armory.reserveArmoryDelivery(owner, delivery.deliveryId))
            assertNotNull(suits.reserveSuitDelivery(owner, suit.suitUuid))
        }
    }

    private suspend fun setBalance(db: DatabaseHandle, userUuid: UUID, amount: Long) {
        db.dbQuery {
            val conn = connection.connection as java.sql.Connection
            conn.prepareStatement("UPDATE users SET balance = ? WHERE uuid = ?").use { stmt ->
                stmt.setLong(1, amount)
                stmt.setObject(2, userUuid)
                stmt.executeUpdate()
            }
        }
    }
}
