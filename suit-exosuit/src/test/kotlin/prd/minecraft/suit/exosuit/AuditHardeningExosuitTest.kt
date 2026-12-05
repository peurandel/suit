package prd.minecraft.suit.exosuit

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import prd.minecraft.suit.core.persistence.StaleResolutionAction
import prd.minecraft.suit.database.DatabaseConfig
import prd.minecraft.suit.database.DatabaseHandle
import prd.minecraft.suit.database.UserRepository
import prd.minecraft.suit.exosuit.gui.SuitArmoryGui
import java.sql.DriverManager
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

class AuditHardeningExosuitTest {

    @Test
    fun `BUG-01 executeSingleSlotRetrieval enforces editability and routes post-insert overflow safely`() {
        var overflowCaptured = emptyList<String>()
        var cannotFitCount = 0
        var completedCount = 0

        // 1. Non-editable session (COMMITTING/COMMITTED/ABORTED) is rejected without removing item
        var removeCalled = false
        val rejectedNotEditable = SuitArmoryGui.executeSingleSlotRetrieval(
            isEditable = false,
            peek = { "tactical_part" },
            canFit = { true },
            remove = {
                removeCalled = true
                "tactical_part"
            },
            insertReturningOverflow = { emptyList() },
            onCannotFit = { cannotFitCount++ },
            onOverflow = { overflowCaptured = it },
            onCompleted = { completedCount++ }
        )
        assertFalse(rejectedNotEditable)
        assertFalse(removeCalled)
        assertEquals(0, completedCount)

        // 2. Pre-check rejects when inventory cannot fit peeked item
        val rejectedFull = SuitArmoryGui.executeSingleSlotRetrieval(
            isEditable = true,
            peek = { "software_chip" },
            canFit = { false },
            remove = {
                removeCalled = true
                "software_chip"
            },
            insertReturningOverflow = { emptyList() },
            onCannotFit = { cannotFitCount++ },
            onOverflow = { overflowCaptured = it },
            onCompleted = { completedCount++ }
        )
        assertFalse(rejectedFull)
        assertFalse(removeCalled)
        assertEquals(1, cannotFitCount)

        // 3. Even if pre-check passed (e.g. stack/NBT mismatch or race), any post-insert overflow MUST be forwarded to onOverflow
        val acceptedWithOverflow = SuitArmoryGui.executeSingleSlotRetrieval(
            isEditable = true,
            peek = { "rare_tactical_part" },
            canFit = { true },
            remove = { "rare_tactical_part" },
            insertReturningOverflow = { listOf(it) },
            onCannotFit = { cannotFitCount++ },
            onOverflow = { overflowCaptured = it },
            onCompleted = { completedCount++ }
        )
        assertTrue(acceptedWithOverflow)
        assertEquals(listOf("rare_tactical_part"), overflowCaptured)
        assertEquals(1, completedCount)
    }

    @Test
    fun `BUG-04 launchDbConfirmedSalvage retries transient DB failures and confirms salvage on recovery`() = runBlocking {
        val suitUuid = UUID.randomUUID()
        val playerUuid = UUID.randomUUID()
        val plan = DeathSalvagePlan(
            armorSnbts = mapOf(net.minecraft.world.entity.EquipmentSlot.HEAD to "{id:\"minecraft:diamond_helmet\"}"),
            recoverableParts = emptyList()
        )

        // Transient DB failure twice -> succeeds on 3rd attempt -> salvage confirmed once
        val attempts = AtomicInteger(0)
        val confirmed = AtomicInteger(0)
        val failures = AtomicInteger(0)
        val job1 = SuitDeathListener.launchDbConfirmedSalvage(
            suitUuid = suitUuid,
            playerUuid = playerUuid,
            cause = "player",
            salvagePlan = plan,
            scope = this,
            destroyInDb = {
                if (attempts.incrementAndGet() < 3) {
                    throw IllegalStateException("Transient Hikari pool timeout")
                }
                true
            },
            executeOnServer = { task -> task() },
            onConfirmedSalvage = { confirmed.incrementAndGet() },
            onDbFailure = { failures.incrementAndGet() },
            maxDbAttempts = 4,
            retryBaseDelayMs = 1L
        )
        job1.join()
        assertEquals(3, attempts.get())
        assertEquals(1, confirmed.get())
        assertEquals(0, failures.get())

        // Persistent DB failure exhausts retries -> salvage withheld and onDbFailure invoked once
        val attempts2 = AtomicInteger(0)
        val confirmed2 = AtomicInteger(0)
        val failures2 = AtomicInteger(0)
        val job2 = SuitDeathListener.launchDbConfirmedSalvage(
            suitUuid = UUID.randomUUID(),
            playerUuid = playerUuid,
            cause = "lava",
            salvagePlan = plan,
            scope = this,
            destroyInDb = {
                attempts2.incrementAndGet()
                throw IllegalStateException("DB down")
            },
            executeOnServer = { task -> task() },
            onConfirmedSalvage = { confirmed2.incrementAndGet() },
            onDbFailure = { failures2.incrementAndGet() },
            maxDbAttempts = 3,
            retryBaseDelayMs = 1L
        )
        job2.join()
        assertEquals(3, attempts2.get())
        assertEquals(0, confirmed2.get())
        assertEquals(1, failures2.get())
    }

    @Test
    fun `BUG-06 and OPT-03 SuitWeaponController separates monotonic cooldown clock from wall clock and preserves cooldowns across clearPlayerState`() {
        SuitWeaponController.clearAllState()
        val spec = SuitBakedSpec(
            maxFuel = 1000,
            impulseFuelCost = 40,
            impulseHeatGain = 10.0,
            maxHeat = 100.0,
            passiveCoolingPerSecond = 5.0,
            maxImpulseCharges = 2,
            chargeRegenMs = 4000L,
            alpha = 0.3,
            beta = 0.5,
            baseThrustSpeed = 1.15,
            verticalLift = 0.65
        )
        val state = SuitFlightState(fuel = 1000, heat = 0.0, charges = 2, lastUpdatedMs = 100_000L, lastChargeRegenMs = 100_000L)

        // Wall clock jumps forward +10s (NTP), but monotonic cooldown clock only advanced +200ms -> STILL blocked by 1000ms cooldown
        val blocked = SuitWeaponController.evaluateActivation(
            currentState = state,
            bakedSpec = spec,
            fuelCost = 10,
            heatGain = 5.0,
            cooldownMs = 1_000L,
            lastUsedMs = 5_000L,
            nowMs = 110_000L,
            cooldownNowMs = 5_200L
        )
        assertFalse(blocked.allowed)
        assertEquals(WeaponRejectionReason.COOLDOWN, blocked.rejectionReason)

        // Monotonic clock jumps backward (defensive negative-elapsed safety) -> does NOT lock player permanently
        val negativeElapsed = SuitWeaponController.evaluateActivation(
            currentState = state,
            bakedSpec = spec,
            fuelCost = 10,
            heatGain = 5.0,
            cooldownMs = 1_000L,
            lastUsedMs = 5_000L,
            nowMs = 110_000L,
            cooldownNowMs = 4_900L
        )
        assertTrue(negativeElapsed.allowed)

        // Per-player cooldown map preserves timestamps across disconnect clearPlayerState
        val playerUuid = UUID.randomUUID()
        SuitWeaponController.recordCooldownForTest(playerUuid, null, 1_000L)
        SuitWeaponController.recordCooldownForTest(playerUuid, "tac_phase_blink", 2_000L)
        SuitWeaponController.clearPlayerState(playerUuid, nowMs = 3_000L)
        assertEquals(1_000L, SuitWeaponController.getLastMuzzleFireMs(playerUuid))
        assertEquals(2_000L, SuitWeaponController.getLastTacticalUseMs(playerUuid, "tac_phase_blink"))
        SuitWeaponController.clearAllState()
    }

    @Test
    fun `BUG-10-A SuitArmoryService clears delivery_token to NULL on all DELIVERED transitions in PostgreSQL`() = runBlocking {
        val cfg = DatabaseConfig.fromTestEnv()
        assumeTrue(cfg != null, "PostgreSQL test env (SUIT_TEST_DB_URL) not configured")
        val schemaName = "suit_arm_tok_${UUID.randomUUID().toString().replace("-", "").take(12)}"
        val db = DatabaseHandle.connect(cfg!!.copy(schema = schemaName), runMigrations = true)
        try {
            val users = UserRepository(db)
            val armory = SuitArmoryService(db)
            val owner = UUID.randomUUID()
            users.upsertOnJoin(owner, "TokenCheckPilot")
            val partA = SuitPartRegistry.findPart(SuitPartCatalog.CORE_STANDARD_MK1_ID)!!
            val partB = SuitPartRegistry.findPart(SuitPartCatalog.MUZZLE_ETC_RAIL_ID)!!

            // 1. finishArmoryDelivery -> DELIVERED must clear delivery_token = NULL
            val d1 = armory.createRollbackEscrowDelivery(
                ownerUuid = owner,
                payload = ArmoryDeliveryPayload(listOf(ArmoryDeliveryItemEntry.PhysicalPart(partA, 1))),
                packageType = ArmoryDeliveryPackageType.ROLLBACK_ESCROW
            )
            val r1 = requireNotNull(armory.reserveArmoryDelivery(owner, d1.deliveryId))
            armory.finishArmoryDelivery(d1.deliveryId, r1.deliveryToken, deliveredEntries = 1, remainingPayload = null)
            val after1 = requireNotNull(armory.getArmoryDelivery(d1.deliveryId))
            assertEquals(SuitDeliveryStatus.DELIVERED, after1.deliveryStatus)
            assertNull(after1.deliveryToken, "finishArmoryDelivery(DELIVERED) must clear delivery_token")

            // 2. resolveStaleArmoryDelivery(CONFIRM_DELIVERED) must clear delivery_token = NULL
            val d2 = armory.createRollbackEscrowDelivery(
                ownerUuid = owner,
                payload = ArmoryDeliveryPayload(listOf(ArmoryDeliveryItemEntry.PhysicalPart(partA, 1))),
                packageType = ArmoryDeliveryPackageType.ROLLBACK_ESCROW
            )
            requireNotNull(armory.reserveArmoryDelivery(owner, d2.deliveryId))
            assertTrue(armory.resolveStaleArmoryDelivery(d2.deliveryId, StaleResolutionAction.CONFIRM_DELIVERED, minAgeMinutes = null))
            val after2 = requireNotNull(armory.getArmoryDelivery(d2.deliveryId))
            assertEquals(SuitDeliveryStatus.DELIVERED, after2.deliveryStatus)
            assertNull(after2.deliveryToken, "resolveStaleArmoryDelivery(CONFIRM_DELIVERED) must clear delivery_token")

            // 3. resolveStaleArmoryDeliveryPartial must clear delivery_token = NULL on parent DELIVERED row
            val d3 = armory.createRollbackEscrowDelivery(
                ownerUuid = owner,
                payload = ArmoryDeliveryPayload(
                    listOf(
                        ArmoryDeliveryItemEntry.PhysicalPart(partA, 1),
                        ArmoryDeliveryItemEntry.PhysicalPart(partB, 1)
                    )
                ),
                packageType = ArmoryDeliveryPackageType.ROLLBACK_ESCROW
            )
            requireNotNull(armory.reserveArmoryDelivery(owner, d3.deliveryId))
            val childId = armory.resolveStaleArmoryDeliveryPartial(d3.deliveryId, remainingIndices = setOf(1), minAgeMinutes = null)
            assertTrue(childId != null)
            val after3 = requireNotNull(armory.getArmoryDelivery(d3.deliveryId))
            assertEquals(SuitDeliveryStatus.DELIVERED, after3.deliveryStatus)
            assertNull(after3.deliveryToken, "resolveStaleArmoryDeliveryPartial must clear parent delivery_token")
        } finally {
            db.close()
            DriverManager.getConnection(cfg.jdbcUrl, cfg.username, cfg.password).use { conn ->
                conn.createStatement().use { it.execute("DROP SCHEMA IF EXISTS \"$schemaName\" CASCADE") }
            }
        }
    }
}
