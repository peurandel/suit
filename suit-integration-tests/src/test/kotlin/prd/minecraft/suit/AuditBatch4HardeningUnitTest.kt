package prd.minecraft.suit

import net.minecraft.nbt.CompoundTag
import net.minecraft.world.item.BottleItem
import net.minecraft.world.item.EnderEyeItem
import net.minecraft.world.item.LeadItem
import net.minecraft.world.item.NameTagItem
import net.minecraft.world.item.PotionItem
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import prd.minecraft.suit.bazaar.BazaarReadGuard
import prd.minecraft.suit.bazaar.LazyStorageFeeCalculator
import prd.minecraft.suit.exosuit.ArmoryDeliveryItemEntry
import prd.minecraft.suit.exosuit.ArmoryWorkbenchSession
import prd.minecraft.suit.exosuit.EscrowDrainResult
import prd.minecraft.suit.exosuit.SuitBakedSpec
import prd.minecraft.suit.exosuit.SuitCarrierCodec
import prd.minecraft.suit.exosuit.SuitCarrierData
import prd.minecraft.suit.exosuit.SuitCarrierIdentity
import prd.minecraft.suit.exosuit.SuitCipherSlot
import prd.minecraft.suit.exosuit.SuitDeathListener
import prd.minecraft.suit.exosuit.SuitFlightState
import prd.minecraft.suit.exosuit.SuitPartCatalog
import prd.minecraft.suit.exosuit.SuitPartRegistry
import prd.minecraft.suit.exosuit.WorkbenchSessionState
import prd.minecraft.suit.exosuit.gui.SuitArmoryGui
import prd.minecraft.suit.zone.world.ZoneEnforcementController
import prd.minecraft.suit.zone.TrespassPolicy
import java.time.Instant
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

class AuditBatch4HardeningUnitTest {

    @Test
    fun `M-08 LazyStorageFeeCalculator uses BigDecimal CEILING without precision loss or fractional dodge`() {
        val created = Instant.parse("2026-01-01T00:00:00Z")
        // 1 second elapsed at 1% per hour on 100 coins -> fractional fee (> 0) MUST ceil to 1 coin, not 0!
        val feeMicro = LazyStorageFeeCalculator.calculate(
            grossProceeds = 100L,
            createdAt = created,
            filledAt = created.plusSeconds(1),
            feeRatePerHour = 0.01
        )
        assertEquals(1L, feeMicro.storageFee, "Fractional non-zero storage fee must round UP (CEILING) to prevent micro-fee dodge")
        assertEquals(99L, feeMicro.netProceeds)

        // Huge proceeds beyond Double 2^53 mantissa limit must not overflow or lose precision
        val hugeProceeds = 1_000_000_000_000_000_000L // 10^18
        val hugeFee = LazyStorageFeeCalculator.calculate(
            grossProceeds = hugeProceeds,
            createdAt = created,
            filledAt = created.plusSeconds(3600),
            feeRatePerHour = 0.01
        )
        assertEquals(10_000_000_000_000_000L, hugeFee.storageFee)
        assertEquals(hugeProceeds - 10_000_000_000_000_000L, hugeFee.netProceeds)

        // Zero elapsed or zero fee rate still yields 0
        assertEquals(0L, LazyStorageFeeCalculator.calculate(1000L, created, created, 0.05).storageFee)
        assertEquals(0L, LazyStorageFeeCalculator.calculate(1000L, created, created.plusSeconds(7200), 0.0).storageFee)

        // Excessive elapsed time clamps cleanly at grossProceeds
        val clamped = LazyStorageFeeCalculator.calculate(500L, created, created.plusSeconds(3600 * 500), 0.1)
        assertEquals(500L, clamped.storageFee)
        assertEquals(0L, clamped.netProceeds)
    }

    @Test
    fun `H-06 authorized_wearer_uuid persists across NBT runtime state flushes and triggers permadeath after reconnect`() {
        val wearerUuid = UUID.randomUUID()
        val otherUuid = UUID.randomUUID()
        val keyUuid = UUID.randomUUID()
        val carrier = SuitCarrierData(
            identity = SuitCarrierIdentity(
                suitUuid = UUID.randomUUID(),
                blueprintId = "standard_mk1",
                blueprintRevision = 1,
                displayName = "Test Suit",
                projectionItemId = "minecraft:iron_chestplate"
            ),
            bakedSpec = SuitBakedSpec(
                maxFuel = 1000,
                impulseFuelCost = 40,
                impulseHeatGain = 18.0,
                maxHeat = 100.0,
                passiveCoolingPerSecond = 8.0,
                maxImpulseCharges = 2,
                chargeRegenMs = 4000L,
                alpha = 0.3,
                beta = 0.5,
                baseThrustSpeed = 1.15,
                verticalLift = 0.65
            ),
            runtimeState = SuitFlightState(fuel = 1000, heat = 0.0, charges = 2, lastUpdatedMs = 0L, lastChargeRegenMs = 0L),
            cipher = SuitCipherSlot(encryptionUuid = keyUuid, encryptionStrength = 100L, decryptionProgress = 0L)
        )

        val rootTag = CompoundTag()
        SuitCarrierCodec.writeToRootTag(rootTag, carrier)
        assertNull(SuitCarrierCodec.readFromRootTag(rootTag)?.authorizedWearerUuid)

        // Persist authorized_wearer_uuid on cipher auth
        assertTrue(SuitCarrierCodec.setAuthorizedWearerUuidInRootTag(rootTag, wearerUuid))
        // Simulate DISCONNECT runtime state flush: must NOT wipe authorized_wearer_uuid!
        assertTrue(
            SuitCarrierCodec.updateRuntimeStateInRootTag(
                rootTag,
                SuitFlightState(fuel = 850, heat = 12.0, charges = 1, lastUpdatedMs = 1_000L, lastChargeRegenMs = 1_000L)
            )
        )

        val reloaded = SuitCarrierCodec.readFromRootTag(rootTag)!!
        assertEquals(wearerUuid, reloaded.authorizedWearerUuid)
        assertEquals(850, reloaded.runtimeState.fuel)

        // Even with empty heldKeys and empty in-memory wornCache (post-reconnect), persisted wearer triggers permadeath!
        assertTrue(
            SuitDeathListener.shouldProcessDeathPermadeath(
                carrier = reloaded,
                heldKeyUuids = emptySet(),
                wasAuthorizedWhileWorn = (reloaded.authorizedWearerUuid == wearerUuid)
            )
        )
        // A different unauthorized wearer does NOT match authorizedWearerUuid
        assertFalse(
            SuitDeathListener.shouldProcessDeathPermadeath(
                carrier = reloaded,
                heldKeyUuids = emptySet(),
                wasAuthorizedWhileWorn = (reloaded.authorizedWearerUuid == otherUuid)
            )
        )

        // Explicit unequip clears authorized_wearer_uuid
        assertTrue(SuitCarrierCodec.setAuthorizedWearerUuidInRootTag(rootTag, null))
        assertNull(SuitCarrierCodec.readFromRootTag(rootTag)?.authorizedWearerUuid)
    }

    @Test
    fun `H-09 and M-10 WorkbenchEscrow is thread-safe and committing session stays tracked after GUI close`() {
        val playerUuid = UUID.randomUUID()
        val session = ArmoryWorkbenchSession()
        val escrow = session.escrow
        val coreDef = SuitPartRegistry.findPart(SuitPartCatalog.CORE_STANDARD_MK1_ID)!!
        escrow.primaryEntry = ArmoryDeliveryItemEntry.PhysicalPart(definition = coreDef, count = 1)

        assertTrue(session.beginCommit(UUID.randomUUID()))
        SuitArmoryGui.registerCommittingSession(playerUuid, session)
        assertEquals(1, SuitArmoryGui.activeCommittingSessionCount(playerUuid))

        // Player closes GUI while COMMITTING -> session remains COMMITTING with guiClosedDuringCommit = true
        val closeDrain = session.onGuiRemovedDetailed()
        assertTrue(closeDrain.isEmpty)
        assertTrue(escrow.guiClosedDuringCommit)
        assertEquals(1, SuitArmoryGui.activeCommittingSessionCount(playerUuid))

        // Player dies AFTER closing GUI while still COMMITTING -> death context still recorded!
        var deathDropCount = 0
        escrow.recordDeathDuringCommit(keepInventory = false) { drained: EscrowDrainResult ->
            deathDropCount += drained.entries.size
        }
        assertFalse(escrow.deathDuringCommit?.keepInventory ?: true)

        // Concurrent threads racing rollbackCommitAndDrainDetailed must drain items AT MOST ONCE
        val pool = Executors.newFixedThreadPool(8)
        try {
            val drainedTotal = AtomicInteger(0)
            val tasks = List(8) {
                Callable {
                    val res = escrow.rollbackCommitAndDrainDetailed()
                    drainedTotal.addAndGet(res.entries.size)
                }
            }
            pool.invokeAll(tasks).forEach { it.get() }
            assertEquals(1, drainedTotal.get(), "Escrow items must be drained exactly once across concurrent rollbacks")
            assertEquals(WorkbenchSessionState.ABORTED, escrow.state)
            assertEquals(0, SuitArmoryGui.activeCommittingSessionCount(playerUuid), "Leaving COMMITTING must auto-unregister session")
            assertEquals(0, deathDropCount)
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun `M-07 and L-01 BazaarReadGuard enforces per-player single-flight, cooldown, and TTL market cache`() {
        BazaarReadGuard.clearAll()
        val playerUuid = UUID.randomUUID()

        // Single-flight: second acquire while first is in-flight is rejected
        assertTrue(BazaarReadGuard.tryAcquireRead(playerUuid, nowMs = 1_000L))
        assertFalse(BazaarReadGuard.tryAcquireRead(playerUuid, nowMs = 1_050L, bypassCooldown = true))
        BazaarReadGuard.releaseRead(playerUuid)

        // Cooldown: acquire within READ_COOLDOWN_MS (1000ms) is rejected; after cooldown succeeds
        assertFalse(BazaarReadGuard.tryAcquireRead(playerUuid, nowMs = 1_500L))
        assertTrue(BazaarReadGuard.tryAcquireRead(playerUuid, nowMs = 2_000L))
        BazaarReadGuard.releaseRead(playerUuid)

        // Market TTL cache hit/expiry/invalidation
        assertNull(BazaarReadGuard.getCachedMarketSnapshot(nowMs = 10_000L))
        BazaarReadGuard.putCachedMarketSnapshot(emptyList(), nowMs = 10_000L)
        assertEquals(emptyList<Any>(), BazaarReadGuard.getCachedMarketSnapshot(nowMs = 11_500L))
        assertNull(BazaarReadGuard.getCachedMarketSnapshot(nowMs = 12_500L))

        BazaarReadGuard.putCachedMarketSnapshot(emptyList(), nowMs = 20_000L)
        BazaarReadGuard.invalidateMarketCache()
        assertNull(BazaarReadGuard.getCachedMarketSnapshot(nowMs = 20_001L))

        BazaarReadGuard.clearPlayer(playerUuid)
        BazaarReadGuard.clearAll()
    }

    @Test
    fun `M-15 expanded world-modifying items and DenyBanned never skips eviction on ALLOW_PASS`() {
        assertTrue(ZoneEnforcementController.isWorldModifyingItemClass(PotionItem::class.java))
        assertTrue(ZoneEnforcementController.isWorldModifyingItemClass(BottleItem::class.java))
        assertTrue(ZoneEnforcementController.isWorldModifyingItemClass(EnderEyeItem::class.java))
        assertTrue(ZoneEnforcementController.isWorldModifyingItemClass(LeadItem::class.java))
        assertTrue(ZoneEnforcementController.isWorldModifyingItemClass(NameTagItem::class.java))

        assertTrue(ZoneEnforcementController.shouldSkipEvictionOnTrespassPolicy(TrespassPolicy.ALLOW_PASS, isBanned = false))
        assertFalse(ZoneEnforcementController.shouldSkipEvictionOnTrespassPolicy(TrespassPolicy.ALLOW_PASS, isBanned = true))
        assertFalse(ZoneEnforcementController.shouldSkipEvictionOnTrespassPolicy(TrespassPolicy.EVICT_TO_POINT, isBanned = false))
    }
}
