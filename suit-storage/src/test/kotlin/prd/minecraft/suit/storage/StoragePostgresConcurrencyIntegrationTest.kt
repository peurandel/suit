package prd.minecraft.suit.storage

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
import org.junit.jupiter.api.Test
import prd.minecraft.suit.core.CoreModuleBootstrap
import prd.minecraft.suit.core.persistence.StaleResolutionAction
import prd.minecraft.suit.database.DatabaseConfig
import prd.minecraft.suit.database.DatabaseHandle
import java.sql.DriverManager
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

/**
 * Real PostgreSQL concurrency & invariant verification for `:suit-storage`
 * (`INV-STR-001`, `INV-STR-002`, `INV-STR-003`, `INV-CNC-003`, `INV-CNC-005`).
 *
 * Uses isolated `SUIT_TEST_DB_*` schemas only; runs cleanly without `suit-social` or `suit-zone`.
 */
class StoragePostgresConcurrencyIntegrationTest {

    private val schemasToDrop = mutableListOf<String>()

    private fun testDbConfig(): DatabaseConfig? {
        val cfg = DatabaseConfig.fromTestEnv() ?: return null
        val schema = "suit_str_${UUID.randomUUID().toString().replace("-", "").take(12)}"
        schemasToDrop.add(schema)
        return cfg.copy(schema = schema, maxPoolSize = 16)
    }

    @AfterEach
    fun cleanupSchemas() {
        val base = DatabaseConfig.fromTestEnv() ?: return
        if (schemasToDrop.isEmpty()) return
        DriverManager.getConnection(base.jdbcUrl, base.username, base.password).use { conn ->
            conn.createStatement().use { stmt ->
                for (schema in schemasToDrop) {
                    stmt.execute("DROP SCHEMA IF EXISTS \"$schema\" CASCADE")
                }
            }
        }
        schemasToDrop.clear()
    }

    private fun openHandle(cfg: DatabaseConfig): DatabaseHandle = DatabaseHandle.connect(
        config = cfg,
        runMigrations = true,
        migrationSpecs = listOf(CoreModuleBootstrap.MIGRATION_SPEC, StorageModule.MIGRATION_SPEC)
    )

    @Test
    fun `INV-STR-001 16-way concurrent BREACHED guild raid withdrawal preserves exact item conservation`() = runBlocking {
        val cfg = testDbConfig()
        assumeTrue(cfg != null, "SUIT_TEST_DB_* must be set for PostgreSQL concurrency verification")

        openHandle(cfg!!).use { handle ->
            val service = StorageService(handle)
            val guildId = UUID.randomUUID()
            val depositor = UUID.randomUUID()
            val container = service.createGuildContainer(guildId = guildId, zoneId = UUID.randomUUID(), maxSlots = 18)

            val initialQty = 50
            val deposit = service.depositEntry(
                containerUuid = container.containerUuid,
                actorUuid = depositor,
                slotIndex = 0,
                resourceKind = StorageResourceKind.ITEM_STACK,
                resourceKey = "suit:refined_titanium",
                payloadBytes = byteArrayOf(10, 20, 30),
                quantity = initialQty,
                isAuthorized = true
            )
            assertTrue(deposit.success, deposit.message)
            val entryId = deposit.data!!.entryId

            // Unauthorized withdrawal must fail when NOT BREACHED
            val nonBreached = service.reserveWithdrawal(
                containerUuid = container.containerUuid,
                entryId = entryId,
                actorUuid = UUID.randomUUID(),
                requestedQuantity = 10,
                isAuthorized = false,
                isZoneBreached = false
            )
            assertFalse(nonBreached.success)

            // 16 raiders concurrently attempt to withdraw 7 units each (112 requested vs 50 available)
            val raiders = List(16) { UUID.randomUUID() }
            val reservations = coroutineScope {
                raiders.map { raider ->
                    async(Dispatchers.IO) {
                        service.reserveWithdrawal(
                            containerUuid = container.containerUuid,
                            entryId = entryId,
                            actorUuid = raider,
                            requestedQuantity = 7,
                            isAuthorized = false,
                            isZoneBreached = true
                        )
                    }
                }.awaitAll()
            }

            val succeeded = reservations.filter { it.success }.mapNotNull { it.data }
            val totalReserved = succeeded.sumOf { it.quantity }
            val remainingInCargo = service.listEntries(container.containerUuid).sumOf { it.quantity }
            assertEquals(initialQty, totalReserved + remainingInCargo)
            assertEquals(0, remainingInCargo)
            assertEquals(initialQty, totalReserved)

            // Complete all deliveries and verify double-finish rejection (`INV-CNC-003`)
            for (res in succeeded) {
                val first = service.finishDelivery(res.deliveryId, res.deliveryToken, res.quantity)
                assertNotNull(first)
                assertEquals(StorageDeliveryStatus.DELIVERED, first!!.finalStatus)
                assertNull(service.finishDelivery(res.deliveryId, res.deliveryToken, res.quantity))
            }
        }
    }

    @Test
    fun `INV-STR-001 concurrent deposit with identical idempotency key commits exactly once`() = runBlocking {
        val cfg = testDbConfig()
        assumeTrue(cfg != null, "SUIT_TEST_DB_* must be set for PostgreSQL concurrency verification")

        openHandle(cfg!!).use { handle ->
            val service = StorageService(handle)
            val owner = UUID.randomUUID()
            val container = service.ensureMothershipPersonalContainer(owner, defaultSlots = 27)
            val idemKey = UUID.randomUUID()

            val results = coroutineScope {
                List(8) {
                    async(Dispatchers.IO) {
                        service.depositEntry(
                            containerUuid = container.containerUuid,
                            actorUuid = owner,
                            slotIndex = 3,
                            resourceKind = StorageResourceKind.TYPED_RESOURCE,
                            resourceKey = "suit:deuterium_cell",
                            payloadBytes = byteArrayOf(7, 7),
                            quantity = 25,
                            isAuthorized = true,
                            idempotencyKey = idemKey
                        )
                    }
                }.awaitAll()
            }

            assertTrue(results.all { it.success })
            val entries = service.listEntries(container.containerUuid)
            assertEquals(1, entries.size)
            assertEquals(25, entries.single().quantity)
        }
    }

    @Test
    fun `INV-STR-001 and INV-CNC-005 3-step delivery partial split, zero rollback, and read-only stale audit`() = runBlocking {
        val cfg = testDbConfig()
        assumeTrue(cfg != null, "SUIT_TEST_DB_* must be set for PostgreSQL concurrency verification")

        val baseTime = Instant.parse("2026-12-05T00:00:00Z")
        val mutableClock = object : Clock() {
            var now: Instant = baseTime
            override fun getZone() = ZoneOffset.UTC
            override fun withZone(zone: java.time.ZoneId) = this
            override fun instant(): Instant = now
        }

        openHandle(cfg!!).use { handle ->
            val service = StorageService(handle, clock = mutableClock)
            val owner = UUID.randomUUID()
            val container = service.ensureMothershipPersonalContainer(owner)

            val deposited = service.depositEntry(
                containerUuid = container.containerUuid,
                actorUuid = owner,
                slotIndex = 0,
                resourceKind = StorageResourceKind.ITEM_STACK,
                resourceKey = "suit:alloy_plate",
                payloadBytes = byteArrayOf(1, 2),
                quantity = 20,
                isAuthorized = true
            ).data!!

            val res1 = service.reserveWithdrawal(
                containerUuid = container.containerUuid,
                entryId = deposited.entryId,
                actorUuid = owner,
                requestedQuantity = 20,
                isAuthorized = true
            ).data!!

            // 1. Partial delivery (7 delivered, 13 split into AVAILABLE child)
            val partial = service.finishDelivery(res1.deliveryId, res1.deliveryToken, deliveredQuantity = 7)!!
            assertEquals(StorageDeliveryStatus.DELIVERED, partial.finalStatus)
            assertEquals(7, partial.deliveredQuantity)
            assertEquals(13, partial.remainderQuantity)
            assertNotNull(partial.remainderDeliveryId)

            // 2. Re-reserve remainder, then simulate 0 delivered (reopens same row to AVAILABLE)
            val res2 = service.reserveAvailableDelivery(owner, partial.remainderDeliveryId!!)!!
            val zeroFinish = service.finishDelivery(res2.deliveryId, res2.deliveryToken, deliveredQuantity = 0)!!
            assertEquals(StorageDeliveryStatus.AVAILABLE, zeroFinish.finalStatus)
            assertEquals(13, zeroFinish.remainderQuantity)

            // 3. Re-reserve again and leave stuck in DELIVERING for 15 minutes
            val res3 = service.reserveAvailableDelivery(owner, res2.deliveryId)!!
            mutableClock.now = baseTime.plus(Duration.ofMinutes(15))

            // Read-only stale audit detects it without mutating state (`INV-CNC-005`)
            val stale = service.findStaleDeliveries(olderThanMinutes = 5)
            assertEquals(1, stale.size)
            assertEquals(res3.deliveryId, stale.single().deliveryId)
            assertEquals(StorageDeliveryStatus.DELIVERING, service.getDelivery(res3.deliveryId)!!.status)

            // Explicit manual resolution works once
            assertTrue(service.resolveStaleDelivery(res3.deliveryId, StaleResolutionAction.CONFIRM_DELIVERED, minAgeMinutes = 5))
            assertEquals(StorageDeliveryStatus.DELIVERED, service.getDelivery(res3.deliveryId)!!.status)
            assertFalse(service.resolveStaleDelivery(res3.deliveryId, StaleResolutionAction.REOPEN_AVAILABLE))
        }
    }

    @Test
    fun `INV-STR-002 mothership personal raid immunity, quota shrink WITHDRAW_ONLY, freeze, and audited confiscation`() = runBlocking {
        val cfg = testDbConfig()
        assumeTrue(cfg != null, "SUIT_TEST_DB_* must be set for PostgreSQL concurrency verification")

        openHandle(cfg!!).use { handle ->
            val service = StorageService(handle)
            val owner = UUID.randomUUID()
            val raider = UUID.randomUUID()
            val judge = UUID.randomUUID()
            val container = service.ensureMothershipPersonalContainer(owner, defaultSlots = 10)

            val slot8 = service.depositEntry(
                containerUuid = container.containerUuid,
                actorUuid = owner,
                slotIndex = 8,
                resourceKind = StorageResourceKind.ITEM_STACK,
                resourceKey = "suit:rare_core",
                payloadBytes = byteArrayOf(42),
                quantity = 5,
                isAuthorized = true
            ).data!!

            // 1. Mothership personal Cargo is ALWAYS immune to raids, even if isZoneBreached = true
            val raidAttempt = service.reserveWithdrawal(
                containerUuid = container.containerUuid,
                entryId = slot8.entryId,
                actorUuid = raider,
                requestedQuantity = 5,
                isAuthorized = false,
                isZoneBreached = true
            )
            assertFalse(raidAttempt.success)

            // 2. Quota reduction below slot 8 transitions container to WITHDRAW_ONLY without deleting slot 8
            val shrunk = service.applyQuotaChange(
                containerUuid = container.containerUuid,
                actorUuid = judge,
                newMaxSlots = 5,
                reason = "Civic fine tier 2"
            )
            assertTrue(shrunk.success)
            assertEquals(StorageAccessState.WITHDRAW_ONLY, shrunk.data!!.accessState)

            // New deposits rejected in WITHDRAW_ONLY
            val blockedDeposit = service.depositEntry(
                containerUuid = container.containerUuid,
                actorUuid = owner,
                slotIndex = 0,
                resourceKind = StorageResourceKind.ITEM_STACK,
                resourceKey = "minecraft:iron_ingot",
                payloadBytes = byteArrayOf(1),
                quantity = 1,
                isAuthorized = true
            )
            assertFalse(blockedDeposit.success)

            // Owner CAN withdraw 2 from overflow slot 8 while WITHDRAW_ONLY
            val withdrawOverflow = service.reserveWithdrawal(
                containerUuid = container.containerUuid,
                entryId = slot8.entryId,
                actorUuid = owner,
                requestedQuantity = 2,
                isAuthorized = true
            )
            assertTrue(withdrawOverflow.success)
            assertEquals(2, withdrawOverflow.data!!.quantity)

            // 3. Freeze blocks withdrawal until freezeUntil expires
            val freezeEnd = Instant.parse("2026-12-06T00:00:00Z")
            val frozen = service.applyFreeze(
                containerUuid = container.containerUuid,
                actorUuid = judge,
                freezeUntil = freezeEnd,
                reason = "Court freeze order"
            )
            assertTrue(frozen.success)
            assertEquals(StorageAccessState.FROZEN, frozen.data!!.accessState)

            val blockedDuringFreeze = service.reserveWithdrawal(
                containerUuid = container.containerUuid,
                entryId = slot8.entryId,
                actorUuid = owner,
                requestedQuantity = 1,
                isAuthorized = true,
                nowOverride = freezeEnd.minusSeconds(60)
            )
            assertFalse(blockedDuringFreeze.success)

            // AUD-24: After freezeUntil expires while overflow slot 8 still exists, deposit MUST stay blocked (WITHDRAW_ONLY)!
            val stillBlockedAfterFreezeExpiry = service.depositEntry(
                containerUuid = container.containerUuid,
                actorUuid = owner,
                slotIndex = 0,
                resourceKind = StorageResourceKind.ITEM_STACK,
                resourceKey = "minecraft:iron_ingot",
                payloadBytes = byteArrayOf(1),
                quantity = 1,
                isAuthorized = true,
                nowOverride = freezeEnd.plusSeconds(60)
            )
            assertFalse(stillBlockedAfterFreezeExpiry.success, "Expired FROZEN with overflow slots must remain WITHDRAW_ONLY")

            // 4. Confiscation requires destinationRef and writes audit log
            val missingDest = service.confiscateEntry(
                containerUuid = container.containerUuid,
                entryId = slot8.entryId,
                actorUuid = judge,
                destinationRef = "   ",
                reason = "Seizure"
            )
            assertFalse(missingDest.success)

            val confiscated = service.confiscateEntry(
                containerUuid = container.containerUuid,
                entryId = slot8.entryId,
                actorUuid = judge,
                destinationRef = "mothership:treasury:public_auction",
                reason = "Civic debt confiscation"
            )
            assertTrue(confiscated.success)
            assertEquals("mothership:treasury:public_auction", confiscated.data!!.destinationRef)
            assertTrue(service.listEntries(container.containerUuid).isEmpty())

            // AUD-24: After last overflow slot was removed by confiscation, container automatically returns to ACTIVE!
            val activeAgain = service.depositEntry(
                containerUuid = container.containerUuid,
                actorUuid = owner,
                slotIndex = 0,
                resourceKind = StorageResourceKind.ITEM_STACK,
                resourceKey = "minecraft:iron_ingot",
                payloadBytes = byteArrayOf(1),
                quantity = 2,
                isAuthorized = true
            )
            assertTrue(activeAgain.success, "Emptying overflow slots must restore ACTIVE: ${activeAgain.message}")

            // AUD-24: unfreezeContainer transitions to ACTIVE and logs UNFREEZE audit
            assertTrue(service.applyFreeze(container.containerUuid, judge, null, "Indefinite freeze").success)
            val unfrozen = service.unfreezeContainer(container.containerUuid, judge, "Appeal granted")
            assertTrue(unfrozen.success)
            assertEquals(StorageAccessState.ACTIVE, unfrozen.data!!.accessState)

            val audits = service.listSanctionAudits(container.containerUuid)
            assertEquals(5, audits.size)
            assertEquals(
                setOf(StorageSanctionAction.QUOTA_CHANGE, StorageSanctionAction.FREEZE, StorageSanctionAction.UNFREEZE, StorageSanctionAction.CONFISCATE),
                audits.map { it.actionType }.toSet()
            )
        }
    }

    @Test
    fun `AUD-05 16-way concurrent partial finishDelivery vs full reserveWithdrawal never deadlocks`() = runBlocking {
        val cfg = testDbConfig()
        assumeTrue(cfg != null, "SUIT_TEST_DB_* must be set for PostgreSQL concurrency verification")

        openHandle(cfg!!).use { handle ->
            val service = StorageService(handle)
            val owner = UUID.randomUUID()
            val container = service.ensureMothershipPersonalContainer(owner, defaultSlots = 32)

            val pairs = (0 until 16).map { slot ->
                val entry = service.depositEntry(
                    containerUuid = container.containerUuid,
                    actorUuid = owner,
                    slotIndex = slot,
                    resourceKind = StorageResourceKind.ITEM_STACK,
                    resourceKey = "suit:alloy_$slot",
                    payloadBytes = byteArrayOf(slot.toByte()),
                    quantity = 10,
                    isAuthorized = true
                ).data!!
                val partialRes = service.reserveWithdrawal(
                    containerUuid = container.containerUuid,
                    entryId = entry.entryId,
                    actorUuid = owner,
                    requestedQuantity = 4,
                    isAuthorized = true
                ).data!!
                entry to partialRes
            }

            val outcomes = coroutineScope {
                val finishes = pairs.map { (_, res) ->
                    async(Dispatchers.IO) {
                        service.finishDelivery(res.deliveryId, res.deliveryToken, deliveredQuantity = 2)
                    }
                }
                val withdrawals = pairs.map { (entry, _) ->
                    async(Dispatchers.IO) {
                        service.reserveWithdrawal(
                            containerUuid = container.containerUuid,
                            entryId = entry.entryId,
                            actorUuid = owner,
                            requestedQuantity = 6,
                            isAuthorized = true
                        )
                    }
                }
                finishes.awaitAll() to withdrawals.awaitAll()
            }

            assertTrue(outcomes.first.all { it != null && it.remainderQuantity == 2 })
            assertTrue(outcomes.second.all { it.success && it.data!!.quantity == 6 })
            assertTrue(service.listEntries(container.containerUuid).isEmpty())
        }
    }
}
