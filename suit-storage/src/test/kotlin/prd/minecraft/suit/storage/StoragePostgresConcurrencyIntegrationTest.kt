package prd.minecraft.suit.storage

import kotlinx.coroutines.CompletableDeferred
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
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import prd.minecraft.suit.core.CoreModuleBootstrap
import prd.minecraft.suit.core.SuitCoreRuntime
import prd.minecraft.suit.core.module.registerCapability
import prd.minecraft.suit.core.persistence.OpsCircuitBreakerGate
import prd.minecraft.suit.core.persistence.StaleResolutionAction
import prd.minecraft.suit.database.DatabaseConfig
import prd.minecraft.suit.database.DatabaseHandle
import prd.minecraft.suit.database.jdbcConnection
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

    @Test
    fun `INV-STR-001 deposit idempotency replay after full withdrawal returns IDEMPOTENT_REPLAY not REJECTED and probe works`() = runBlocking {
        val cfg = testDbConfig()
        assumeTrue(cfg != null, "SUIT_TEST_DB_* must be set for PostgreSQL concurrency verification")

        openHandle(cfg!!).use { handle ->
            val service = StorageService(handle)
            val guildId = UUID.randomUUID()
            val actorA = UUID.randomUUID()
            val actorB = UUID.randomUUID()
            val judge = UUID.randomUUID()
            val container1 = service.createGuildContainer(guildId = guildId, zoneId = null, maxSlots = 18)
            val container2 = service.createGuildContainer(guildId = guildId, zoneId = null, maxSlots = 18)
            val idemKey = UUID.randomUUID()

            // 1. Fresh deposit commits with StorageDepositOutcome.COMMITTED
            val first = service.depositEntry(
                containerUuid = container1.containerUuid,
                actorUuid = actorA,
                slotIndex = 0,
                resourceKind = StorageResourceKind.ITEM_STACK,
                resourceKey = "minecraft:diamond",
                payloadBytes = byteArrayOf(1, 2, 3),
                quantity = 64,
                isAuthorized = true,
                idempotencyKey = idemKey
            )
            assertTrue(first.success, first.message)
            assertEquals(StorageDepositOutcome.COMMITTED, first.depositOutcome)
            assertFalse(first.isIdempotentReplay)
            val entryId = requireNotNull(first.data).entryId

            // Read-only probe confirms actor-scoped idempotency record
            val probed = service.findDepositIdempotency(actorA, idemKey)
            assertNotNull(probed)
            assertEquals(actorA, probed!!.actorUuid)
            assertEquals(container1.containerUuid, probed.containerUuid)
            assertEquals(entryId, probed.entryId)
            assertEquals(64, probed.quantity)
            assertNull(service.findDepositIdempotency(actorB, idemKey))

            // 2. Live replay returns IDEMPOTENT_REPLAY with existing entry
            val liveReplay = service.depositEntry(
                containerUuid = container1.containerUuid,
                actorUuid = actorA,
                slotIndex = 0,
                resourceKind = StorageResourceKind.ITEM_STACK,
                resourceKey = "minecraft:diamond",
                payloadBytes = byteArrayOf(1, 2, 3),
                quantity = 64,
                isAuthorized = true,
                idempotencyKey = idemKey
            )
            assertTrue(liveReplay.success)
            assertEquals(StorageDepositOutcome.IDEMPOTENT_REPLAY, liveReplay.depositOutcome)
            assertTrue(liveReplay.isIdempotentReplay)
            assertEquals(entryId, liveReplay.data?.entryId)

            // 3. Guildmate withdraws ALL 64 items (deletes row from storage_entries)
            val withdrawal = service.reserveWithdrawal(
                containerUuid = container1.containerUuid,
                entryId = entryId,
                actorUuid = actorB,
                requestedQuantity = 64,
                isAuthorized = true
            )
            assertTrue(withdrawal.success, withdrawal.message)
            assertTrue(service.listEntries(container1.containerUuid).isEmpty())

            // 4. Retry after full withdrawal MUST return IDEMPOTENT_REPLAY (success=true, data=null) — NEVER REJECTED!
            val postWithdrawReplay = service.depositEntry(
                containerUuid = container1.containerUuid,
                actorUuid = actorA,
                slotIndex = 0,
                resourceKind = StorageResourceKind.ITEM_STACK,
                resourceKey = "minecraft:diamond",
                payloadBytes = byteArrayOf(1, 2, 3),
                quantity = 64,
                isAuthorized = true,
                idempotencyKey = idemKey
            )
            assertTrue(postWithdrawReplay.success, "Post-withdrawal idempotent replay must stay success=true to prevent caller refund dupes")
            assertEquals(StorageDepositOutcome.IDEMPOTENT_REPLAY, postWithdrawReplay.depositOutcome)
            assertTrue(postWithdrawReplay.isIdempotentReplay)
            assertNull(postWithdrawReplay.data)
            assertTrue(service.listEntries(container1.containerUuid).isEmpty(), "Replay must not re-insert withdrawn items")

            // 5. Even after container is FROZEN, retrying the already-committed key still returns IDEMPOTENT_REPLAY
            assertTrue(service.applyFreeze(container1.containerUuid, judge, null, "Audit freeze").success)
            val frozenReplay = service.depositEntry(
                containerUuid = container1.containerUuid,
                actorUuid = actorA,
                slotIndex = 0,
                resourceKind = StorageResourceKind.ITEM_STACK,
                resourceKey = "minecraft:diamond",
                payloadBytes = byteArrayOf(1, 2, 3),
                quantity = 64,
                isAuthorized = true,
                idempotencyKey = idemKey
            )
            assertTrue(frozenReplay.success)
            assertEquals(StorageDepositOutcome.IDEMPOTENT_REPLAY, frozenReplay.depositOutcome)

            // 6. Same actor reusing the same key on a DIFFERENT container is REJECTED
            val wrongContainer = service.depositEntry(
                containerUuid = container2.containerUuid,
                actorUuid = actorA,
                slotIndex = 0,
                resourceKind = StorageResourceKind.ITEM_STACK,
                resourceKey = "minecraft:diamond",
                payloadBytes = byteArrayOf(1, 2, 3),
                quantity = 64,
                isAuthorized = true,
                idempotencyKey = idemKey
            )
            assertFalse(wrongContainer.success)
            assertEquals(StorageDepositOutcome.REJECTED, wrongContainer.depositOutcome)
            assertFalse(wrongContainer.isIdempotentReplay)
        }
    }

    @Test
    fun `INV-STR-001 storage V3 actor-scoped deposit idempotency isolates concurrent actors sharing identical key`() = runBlocking {
        val cfg = testDbConfig()
        assumeTrue(cfg != null, "SUIT_TEST_DB_* must be set for PostgreSQL concurrency verification")

        openHandle(cfg!!).use { handle ->
            val service = StorageService(handle)
            val guildId = UUID.randomUUID()
            val actorA = UUID.randomUUID()
            val actorB = UUID.randomUUID()
            val guildCargo = service.createGuildContainer(guildId = guildId, zoneId = null, maxSlots = 18)
            val sharedKey = UUID.randomUUID()

            // Two distinct guild members concurrently deposit into the SAME GUILD_CARGO using the exact same idempotencyKey
            val gate = CompletableDeferred<Unit>()
            val (resA, resB) = coroutineScope {
                val jobA = async(Dispatchers.IO) {
                    gate.await()
                    service.depositEntry(
                        containerUuid = guildCargo.containerUuid,
                        actorUuid = actorA,
                        slotIndex = 0,
                        resourceKind = StorageResourceKind.ITEM_STACK,
                        resourceKey = "minecraft:iron_ingot",
                        payloadBytes = byteArrayOf(1),
                        quantity = 12,
                        isAuthorized = true,
                        idempotencyKey = sharedKey
                    )
                }
                val jobB = async(Dispatchers.IO) {
                    gate.await()
                    service.depositEntry(
                        containerUuid = guildCargo.containerUuid,
                        actorUuid = actorB,
                        slotIndex = 1,
                        resourceKind = StorageResourceKind.ITEM_STACK,
                        resourceKey = "minecraft:gold_ingot",
                        payloadBytes = byteArrayOf(2),
                        quantity = 20,
                        isAuthorized = true,
                        idempotencyKey = sharedKey
                    )
                }
                gate.complete(Unit)
                jobA.await() to jobB.await()
            }

            assertTrue(resA.success, resA.message)
            assertTrue(resB.success, resB.message)
            assertEquals(StorageDepositOutcome.COMMITTED, resA.depositOutcome)
            assertEquals(StorageDepositOutcome.COMMITTED, resB.depositOutcome)
            assertEquals(2, service.listEntries(guildCargo.containerUuid).size)

            val probeA = requireNotNull(service.findDepositIdempotency(actorA, sharedKey))
            val probeB = requireNotNull(service.findDepositIdempotency(actorB, sharedKey))
            assertEquals(resA.data!!.entryId, probeA.entryId)
            assertEquals(12, probeA.quantity)
            assertEquals(resB.data!!.entryId, probeB.entryId)
            assertEquals(20, probeB.quantity)
        }
    }

    @Test
    fun `INV-MOD-002 storage V3 rollback and forward re-apply handles cross-actor keys and legacy guild rows cleanly`() = runBlocking {
        val cfg = testDbConfig()
        assumeTrue(cfg != null, "SUIT_TEST_DB_* must be set for PostgreSQL concurrency verification")

        openHandle(cfg!!).use { handle ->
            val service = StorageService(handle)
            val playerOwner = UUID.randomUUID()
            val guildMemberA = UUID.randomUUID()
            val guildMemberB = UUID.randomUUID()
            val personal = service.ensureMothershipPersonalContainer(playerOwner, defaultSlots = 18)
            val guildCargo = service.createGuildContainer(guildId = UUID.randomUUID(), zoneId = null, maxSlots = 18)

            val personalKey = UUID.randomUUID()
            val sharedGuildKey = UUID.randomUUID()
            assertTrue(
                service.depositEntry(
                    containerUuid = personal.containerUuid,
                    actorUuid = playerOwner,
                    slotIndex = 0,
                    resourceKind = StorageResourceKind.ITEM_STACK,
                    resourceKey = "minecraft:iron_ingot",
                    payloadBytes = byteArrayOf(1),
                    quantity = 5,
                    isAuthorized = true,
                    idempotencyKey = personalKey
                ).success
            )
            assertTrue(
                service.depositEntry(
                    containerUuid = guildCargo.containerUuid,
                    actorUuid = guildMemberA,
                    slotIndex = 0,
                    resourceKind = StorageResourceKind.ITEM_STACK,
                    resourceKey = "minecraft:gold_ingot",
                    payloadBytes = byteArrayOf(2),
                    quantity = 7,
                    isAuthorized = true,
                    idempotencyKey = sharedGuildKey
                ).success
            )
            assertTrue(
                service.depositEntry(
                    containerUuid = guildCargo.containerUuid,
                    actorUuid = guildMemberB,
                    slotIndex = 1,
                    resourceKind = StorageResourceKind.ITEM_STACK,
                    resourceKey = "minecraft:diamond",
                    payloadBytes = byteArrayOf(3),
                    quantity = 9,
                    isAuthorized = true,
                    idempotencyKey = sharedGuildKey
                ).success
            )

            val cl = Thread.currentThread().contextClassLoader
            val rollbackSql = requireNotNull(cl.getResourceAsStream("db/rollback/storage/V3__rollback.sql"))
                .bufferedReader().use { it.readText() }
            val forwardSql = requireNotNull(cl.getResourceAsStream("db/migration/storage/V3__scope_deposit_idempotency_by_actor.sql"))
                .bufferedReader().use { it.readText() }

            handle.dbQuery {
                val conn = jdbcConnection()
                conn.createStatement().use { stmt ->
                    stmt.execute(rollbackSql)
                    stmt.execute(forwardSql)
                }
            }

            // Personal row was backfilled with real playerOwner; guild legacy row backfilled safely with legacy sentinel
            val backfilledPersonal = service.findDepositIdempotency(playerOwner, personalKey)
            assertNotNull(backfilledPersonal)
            assertEquals(personal.containerUuid, backfilledPersonal!!.containerUuid)
            assertEquals(5, backfilledPersonal.quantity)

            val legacySentinel = UUID.fromString("00000000-0000-4000-8000-000000000000")
            val backfilledGuild = service.findDepositIdempotency(legacySentinel, sharedGuildKey)
            assertNotNull(backfilledGuild, "Legacy GUILD_CARGO idempotency row must survive V3 backfill under sentinel actor")
            assertEquals(guildCargo.containerUuid, backfilledGuild!!.containerUuid)

            // Post-reapply actor-scoped deposits work cleanly for multiple actors sharing a fresh key
            val postKey = UUID.randomUUID()
            val postA = service.depositEntry(
                containerUuid = guildCargo.containerUuid,
                actorUuid = guildMemberA,
                slotIndex = 2,
                resourceKind = StorageResourceKind.ITEM_STACK,
                resourceKey = "minecraft:emerald",
                payloadBytes = byteArrayOf(4),
                quantity = 3,
                isAuthorized = true,
                idempotencyKey = postKey
            )
            val postB = service.depositEntry(
                containerUuid = guildCargo.containerUuid,
                actorUuid = guildMemberB,
                slotIndex = 3,
                resourceKind = StorageResourceKind.ITEM_STACK,
                resourceKey = "minecraft:emerald",
                payloadBytes = byteArrayOf(4),
                quantity = 4,
                isAuthorized = true,
                idempotencyKey = postKey
            )
            assertTrue(postA.success && postA.depositOutcome == StorageDepositOutcome.COMMITTED)
            assertTrue(postB.success && postB.depositOutcome == StorageDepositOutcome.COMMITTED)
        }
    }

    @Test
    fun `confiscateEntry normalizes expired FROZEN container state and listSanctionAudits respects limit`() = runBlocking {
        val cfg = testDbConfig()
        assumeTrue(cfg != null, "SUIT_TEST_DB_* must be set for PostgreSQL concurrency verification")

        openHandle(cfg!!).use { handle ->
            val service = StorageService(handle)
            val owner = UUID.randomUUID()
            val admin = UUID.randomUUID()

            val container = service.ensureMothershipPersonalContainer(owner, defaultSlots = 10)
            val dep0 = service.depositEntry(
                containerUuid = container.containerUuid,
                actorUuid = owner,
                slotIndex = 0,
                resourceKind = StorageResourceKind.ITEM_STACK,
                resourceKey = "minecraft:iron_ingot",
                payloadBytes = byteArrayOf(1),
                quantity = 5,
                isAuthorized = true
            ).data!!
            val dep8 = service.depositEntry(
                containerUuid = container.containerUuid,
                actorUuid = owner,
                slotIndex = 8,
                resourceKind = StorageResourceKind.ITEM_STACK,
                resourceKey = "minecraft:diamond",
                payloadBytes = byteArrayOf(2),
                quantity = 3,
                isAuthorized = true
            ).data!!

            // Shrink quota to 4 so slot 8 is overflow, then freeze for 60s
            assertTrue(service.applyQuotaChange(container.containerUuid, admin, newMaxSlots = 4, reason = "shrink").success)
            val freezeUntil = Instant.now().plusSeconds(60)
            assertTrue(service.applyFreeze(container.containerUuid, admin, freezeUntil, reason = "audit freeze").success)

            // Confiscate slot 0 while freeze is STILL ACTIVE -> container stays FROZEN
            val duringFreeze = service.confiscateEntry(
                containerUuid = container.containerUuid,
                entryId = dep0.entryId,
                actorUuid = admin,
                destinationRef = "treasury:vault-1",
                reason = "during freeze",
                nowOverride = freezeUntil.minusSeconds(10)
            )
            assertTrue(duringFreeze.success, duringFreeze.message)
            val afterFirst = service.ensureMothershipPersonalContainer(owner)
            assertEquals(StorageAccessState.FROZEN, afterFirst.accessState)

            // Confiscate last overflow slot 8 AFTER freezeUntil expired -> normalizes FROZEN -> ACTIVE
            val afterExpiry = service.confiscateEntry(
                containerUuid = container.containerUuid,
                entryId = dep8.entryId,
                actorUuid = admin,
                destinationRef = "treasury:vault-2",
                reason = "after freeze expiry",
                nowOverride = freezeUntil.plusSeconds(10)
            )
            assertTrue(afterExpiry.success, afterExpiry.message)
            val afterSecond = service.ensureMothershipPersonalContainer(owner)
            assertEquals(StorageAccessState.ACTIVE, afterSecond.accessState)
            assertNull(afterSecond.freezeUntil)

            // listSanctionAudits respects limit
            val capped = service.listSanctionAudits(container.containerUuid, limit = 1)
            assertEquals(1, capped.size)
            val allAudits = service.listSanctionAudits(container.containerUuid, limit = 10)
            assertTrue(allAudits.size >= 3)
        }
    }

    @Test
    fun `A-10 STORAGE_WITHDRAW gate blocks reserveAvailableDelivery and fails open when unregistered`() {
        runBlocking {
            val cfg = testDbConfig()
            assumeTrue(cfg != null, "SUIT_TEST_DB_* must be set for PostgreSQL concurrency verification")

            openHandle(cfg!!).use { handle ->
                val service = StorageService(handle)
                val owner = UUID.randomUUID()
                val container = service.ensureMothershipPersonalContainer(owner)
                val entry = service.depositEntry(
                    containerUuid = container.containerUuid,
                    actorUuid = owner,
                    slotIndex = 0,
                    resourceKind = StorageResourceKind.ITEM_STACK,
                    resourceKey = "suit:gate_plate",
                    payloadBytes = byteArrayOf(7),
                    quantity = 4,
                    isAuthorized = true
                ).data!!
                val initial = service.reserveWithdrawal(
                    containerUuid = container.containerUuid,
                    entryId = entry.entryId,
                    actorUuid = owner,
                    requestedQuantity = 4,
                    isAuthorized = true
                ).data!!
                // Return to AVAILABLE with 0 delivered
                val reopened = requireNotNull(service.finishDelivery(initial.deliveryId, initial.deliveryToken, deliveredQuantity = 0))
                assertEquals(StorageDeliveryStatus.AVAILABLE, reopened.finalStatus)

                val trippedGate = object : OpsCircuitBreakerGate {
                    override fun isTripped(gateKey: String): Boolean = gateKey == OpsCircuitBreakerGate.GATE_STORAGE_WITHDRAW
                    override fun reasonOf(gateKey: String): String? = if (isTripped(gateKey)) "withdraw halt" else null
                }
                SuitCoreRuntime.capabilities.registerCapability<OpsCircuitBreakerGate>(trippedGate)
                try {
                    assertThrows(IllegalStateException::class.java) {
                        runBlocking { service.reserveAvailableDelivery(owner, initial.deliveryId) }
                    }
                    assertEquals(StorageDeliveryStatus.AVAILABLE, requireNotNull(service.getDelivery(initial.deliveryId)).status)
                } finally {
                    SuitCoreRuntime.capabilities.unregister(OpsCircuitBreakerGate::class.java, trippedGate)
                }

                // Fail-open when OpsCircuitBreakerGate capability is absent
                val reReserved = requireNotNull(service.reserveAvailableDelivery(owner, initial.deliveryId))
                assertEquals(initial.deliveryId, reReserved.deliveryId)
            }
        }
    }

    @Test
    fun `reserveAvailableDelivery blocks FROZEN containers and serializes safely against concurrent applyFreeze`() = runBlocking {
        val cfg = testDbConfig()
        assumeTrue(cfg != null, "SUIT_TEST_DB_* must be set for PostgreSQL concurrency verification")

        openHandle(cfg!!).use { handle ->
            val service = StorageService(handle)
            val owner = UUID.randomUUID()
            val admin = UUID.randomUUID()
            val container = service.ensureMothershipPersonalContainer(owner)
            val entry = service.depositEntry(
                containerUuid = container.containerUuid,
                actorUuid = owner,
                slotIndex = 0,
                resourceKind = StorageResourceKind.ITEM_STACK,
                resourceKey = "suit:freeze_plate",
                payloadBytes = byteArrayOf(3),
                quantity = 6,
                isAuthorized = true
            ).data!!
            val res = service.reserveWithdrawal(
                containerUuid = container.containerUuid,
                entryId = entry.entryId,
                actorUuid = owner,
                requestedQuantity = 6,
                isAuthorized = true
            ).data!!
            val reopened = requireNotNull(service.finishDelivery(res.deliveryId, res.deliveryToken, deliveredQuantity = 0))
            assertEquals(StorageDeliveryStatus.AVAILABLE, reopened.finalStatus)

            // 1. Frozen container blocks reserveAvailableDelivery and leaves row AVAILABLE
            assertTrue(service.applyFreeze(container.containerUuid, admin, Instant.now().plusSeconds(120), "sanction freeze").success)
            assertThrows(IllegalStateException::class.java) {
                runBlocking { service.reserveAvailableDelivery(owner, res.deliveryId) }
            }
            assertEquals(StorageDeliveryStatus.AVAILABLE, requireNotNull(service.getDelivery(res.deliveryId)).status)

            // 2. Unfreezing restores reserveAvailableDelivery
            assertTrue(service.unfreezeContainer(container.containerUuid, admin, "unfreeze verified").success)
            val reservedAfterUnfreeze = requireNotNull(service.reserveAvailableDelivery(owner, res.deliveryId))
            assertEquals(res.deliveryId, reservedAfterUnfreeze.deliveryId)
            assertEquals(StorageDeliveryStatus.DELIVERING, requireNotNull(service.getDelivery(res.deliveryId)).status)
            assertEquals(
                StorageDeliveryStatus.AVAILABLE,
                requireNotNull(service.finishDelivery(res.deliveryId, reservedAfterUnfreeze.deliveryToken, deliveredQuantity = 0)).finalStatus
            )

            // 3. Concurrent race between applyFreeze and reserveAvailableDelivery preserves lock DAG & consistency
            val gate = CompletableDeferred<Unit>()
            val freezeJob = async(Dispatchers.IO) {
                gate.await()
                service.applyFreeze(container.containerUuid, admin, Instant.now().plusSeconds(120), "race freeze").success
            }
            val claimJob = async(Dispatchers.IO) {
                gate.await()
                runCatching { service.reserveAvailableDelivery(owner, res.deliveryId) }
            }
            gate.complete(Unit)
            assertTrue(freezeJob.await())
            val claimOutcome = claimJob.await()
            val rowAfterRace = requireNotNull(service.getDelivery(res.deliveryId))
            if (claimOutcome.isSuccess) {
                assertNotNull(claimOutcome.getOrNull())
                assertEquals(StorageDeliveryStatus.DELIVERING, rowAfterRace.status)
            } else {
                assertTrue(claimOutcome.exceptionOrNull() is IllegalStateException)
                assertEquals(StorageDeliveryStatus.AVAILABLE, rowAfterRace.status)
            }
        }
    }
}
