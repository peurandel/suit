package prd.minecraft.suit.exosuit

import net.minecraft.SharedConstants
import net.minecraft.server.Bootstrap
import net.minecraft.world.phys.Vec3
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import prd.minecraft.suit.core.combat.CombatTagTracker
import prd.minecraft.suit.exosuit.mixin.ArmorSlotCipherMixin
import prd.minecraft.suit.exosuit.mixin.EquippableSwapMixin
import prd.minecraft.suit.exosuit.mixin.ExosuitDamageMitigationMixin
import java.util.UUID

class HighSecurityHardeningTest {
    companion object {
        @JvmStatic
        @BeforeAll
        fun bootstrapMinecraft() {
            SharedConstants.tryDetectVersion()
            Bootstrap.bootStrap()
        }
    }

    @Test
    fun `H-1 TunedSuitCarrier preserves runtimeState, trim, and revision across ROLLBACK_ESCROW and re-tuning`() {
        val suitUuid = UUID.randomUUID()
        val baked = SuitBakedSpec(
            maxFuel = 1_000,
            impulseFuelCost = 40,
            impulseHeatGain = 18.0,
            maxHeat = 100.0,
            passiveCoolingPerSecond = 8.0,
            maxImpulseCharges = 3,
            chargeRegenMs = 4_000L
        )
        val loadout = SuitPartLoadout(
            corePartId = "core_mk1",
            armorPartId = "armor_light",
            propulsionPartId = "prop_std",
            framePartId = "frame_std",
            muzzlePartId = "muzzle_rail"
        )
        val depletedRuntime = SuitFlightState(
            fuel = 17,
            heat = 94.5,
            charges = 0,
            lastUpdatedMs = 1_700_000_000_000L,
            lastChargeRegenMs = 1_699_999_998_000L,
            overheated = true
        )
        val entry = ArmoryDeliveryItemEntry.TunedSuitCarrier(
            suitUuid = suitUuid,
            modelId = "custom_mk2",
            displayName = "Valkyrie Mk.2",
            projectionItemId = "minecraft:netherite_chestplate",
            tintRgb = 0x112233,
            bakedSpec = baked,
            loadout = loadout,
            armorSnapshot = null,
            deploymentMode = SuitDeploymentMode.DIRECT_CHEST,
            sealed = false,
            tuningCount = 2,
            cipher = SuitCipherSlot.UNENCRYPTED,
            blueprintRevision = 4,
            trimPattern = "minecraft:silence",
            trimMaterial = "minecraft:gold",
            runtimeState = depletedRuntime
        )

        val payloadJson = ArmoryDeliveryPayload(listOf(entry)).toJson()
        val decoded = requireNotNull(ArmoryDeliveryPayload.fromJson(payloadJson))
        val decodedEntry = decoded.items.single() as ArmoryDeliveryItemEntry.TunedSuitCarrier
        val carrierData = decodedEntry.toCarrierData()

        // Round-trip through SuitCarrierCodec NBT to verify overheated + runtime + trim + revision persist cleanly.
        val rootTag = net.minecraft.nbt.CompoundTag()
        SuitCarrierCodec.writeToRootTag(rootTag, carrierData)
        val restored = requireNotNull(SuitCarrierCodec.readActiveFromRootTag(rootTag))

        // No 0-coin refuel or heat reset!
        assertEquals(17, restored.runtimeState.fuel)
        assertEquals(94.5, restored.runtimeState.heat, 1e-6)
        assertEquals(0, restored.runtimeState.charges)
        assertTrue(restored.runtimeState.overheated)
        assertEquals(4, restored.identity.blueprintRevision)
        assertEquals("minecraft:silence", restored.identity.trimPattern)
        assertEquals("minecraft:gold", restored.identity.trimMaterial)

        // Clamping when re-tuning onto a smaller-capacity spec preserves depletion without free refuel.
        val smallerSpec = baked.copy(maxFuel = 500, maxHeat = 80.0, maxImpulseCharges = 1)
        val clamped = depletedRuntime.copy(fuel = 600, charges = 2).clampedTo(smallerSpec)
        assertEquals(500, clamped.fuel)
        assertEquals(80.0, clamped.heat, 1e-6)
        assertEquals(1, clamped.charges)
        assertTrue(clamped.overheated)

        // Verify fromTunePlan also preserves runtimeState (clamped), trim, and blueprintRevision.
        val tunePlan = WorkbenchCommitPlan(
            mode = WorkbenchCommitPlan.Mode.TUNE_EXISTING,
            existingSuitUuid = suitUuid,
            existingCarrier = restored,
            coreUuid = null,
            assembly = ComposedSuitAssembly(
                displayName = restored.identity.displayName,
                modelId = restored.identity.blueprintId,
                projectionItemId = restored.identity.projectionItemId,
                tintRgb = restored.identity.tintRgb,
                bakedSpec = smallerSpec,
                loadout = loadout,
                armorSnapshot = null,
                deploymentMode = SuitDeploymentMode.DIRECT_CHEST,
                sealed = false,
                tuningCount = 3
            ),
            tuningFeeCoins = 500L,
            returnedDetachedParts = emptyList(),
            recoveredPartDefinitions = emptyList(),
            destroyedOnRemovePartIds = emptyList(),
            returnedDetachedArmor = emptyList(),
            recoveredArmorSnbts = emptyMap()
        )
        val tunePayload = ArmoryDeliveryPayload.fromTunePlan(tunePlan)
        val tunedEntry = tunePayload.items.single() as ArmoryDeliveryItemEntry.TunedSuitCarrier
        val tunedData = tunedEntry.toCarrierData()
        assertEquals(17, tunedData.runtimeState.fuel)
        assertEquals(80.0, tunedData.runtimeState.heat, 1e-6)
        assertTrue(tunedData.runtimeState.overheated)
        assertEquals(4, tunedData.identity.blueprintRevision)
        assertEquals("minecraft:silence", tunedData.identity.trimPattern)
        assertEquals("minecraft:gold", tunedData.identity.trimMaterial)
    }

    @Test
    fun `H-2 and H-5 combat tag, mid-air lock, and equip warmup guard unequip and multi-suit hot-swap`() {
        val now = 10_000_000L

        // Within 10s combat tag -> blocked
        val tagged = SuitFlightController.evaluateUnequipBlockReason(
            isCreative = false,
            mayFly = false,
            onGround = true,
            lastCombatMs = now - 3_500L,
            nowMs = now
        )
        assertTrue(tagged is SuitUnequipBlockReason.CombatTagged)
        assertEquals(6_500L, (tagged as SuitUnequipBlockReason.CombatTagged).remainingMs)

        // After 10s combat tag on ground -> allowed
        assertNull(
            SuitFlightController.evaluateUnequipBlockReason(
                isCreative = false,
                mayFly = false,
                onGround = true,
                lastCombatMs = now - SuitFlightController.COMBAT_UNEQUIP_LOCK_MS,
                nowMs = now
            )
        )

        // Mid-air without flight -> blocked even outside combat
        val midAir = SuitFlightController.evaluateUnequipBlockReason(
            isCreative = false,
            mayFly = false,
            onGround = false,
            lastCombatMs = null,
            nowMs = now
        )
        assertEquals(SuitUnequipBlockReason.MidAir, midAir)

        // Creative bypasses both combat and mid-air locks
        assertNull(
            SuitFlightController.evaluateUnequipBlockReason(
                isCreative = true,
                mayFly = true,
                onGround = false,
                lastCombatMs = now - 500L,
                nowMs = now
            )
        )

        // H-5: 3-second equip warmup after suit equip/swap
        assertEquals(2_200L, SuitFlightController.remainingEquipWarmupMs(now - 800L, now))
        assertEquals(0L, SuitFlightController.remainingEquipWarmupMs(now - SuitFlightController.EQUIP_WARMUP_MS, now))
        assertEquals(0L, SuitFlightController.remainingEquipWarmupMs(null, now))
    }

    @Test
    fun `H-3 and H-2 mixins are present with expected injection hooks`() {
        val mitigationMethods = ExosuitDamageMitigationMixin::class.java.declaredMethods.map { it.name }
        assertTrue("suitMitigateIncomingDamage" in mitigationMethods)
        val combatTagMethods = CombatTagTracker::class.java.declaredMethods.map { it.name }
        assertTrue("onLivingDamaged" in combatTagMethods)
        assertTrue("onLivingKilled" in combatTagMethods)

        val equipSwapMethods = EquippableSwapMixin::class.java.declaredMethods.map { it.name }
        assertTrue("suitGuardEquipmentSwap" in equipSwapMethods)

        val armorSlotMethods = ArmorSlotCipherMixin::class.java.declaredMethods.map { it.name }
        assertTrue("suitBlockUnauthorizedEncryptedEquip" in armorSlotMethods)
        assertTrue("suitBlockUnequipDuringCombatOrMidAir" in armorSlotMethods)
    }

    @Test
    fun `H-4 impulse overheat pre-check blocks over-cap firing and enforces 70 percent hysteresis lockout`() {
        val spec = SuitMk1Spec.DEFAULT.toBakedSpec() // maxHeat=100, impulseHeatGain=18, cooling=8/s
        val t0 = 5_000_000L

        // 1) Pre-check: heat 85 + gain 18 = 103 > 100 -> rejected BEFORE consuming fuel/charges
        val nearCap = SuitFlightState.initial(spec, t0).copy(heat = 85.0)
        val overCapEval = ImpulseThrusterPhysics.tryImpulse(nearCap, 64.0, t0, spec, SuitMk1Spec.DEFAULT.toAtmosphereProfile())
        assertFalse(overCapEval.succeeded)
        assertEquals(ImpulseFailureReason.OVERHEATED, overCapEval.failureReason)
        assertEquals(spec.maxFuel, overCapEval.state.fuel)
        assertEquals(spec.maxImpulseCharges, overCapEval.state.charges)

        // 2) Exact hit to 100.0 enters overheat lockout (overheated=true)
        val exactCap = SuitFlightState.initial(spec, t0).copy(heat = 82.0)
        val hitCap = ImpulseThrusterPhysics.tryImpulse(exactCap, 64.0, t0, spec, SuitMk1Spec.DEFAULT.toAtmosphereProfile())
        assertTrue(hitCap.succeeded)
        assertEquals(100.0, hitCap.state.heat, 1e-6)
        assertTrue(hitCap.state.overheated)

        // 3) Waiting 1 tick (50ms -> heat 99.6°C) STILL blocked by hysteresis!
        val afterOneTick = ImpulseThrusterPhysics.tryImpulse(hitCap.state, 64.0, t0 + 50L, spec, SuitMk1Spec.DEFAULT.toAtmosphereProfile())
        assertFalse(afterOneTick.succeeded)
        assertEquals(ImpulseFailureReason.OVERHEATED, afterOneTick.failureReason)
        assertTrue(afterOneTick.state.overheated)

        // 4) Waiting 3.5s -> cooled by 28°C to 72°C (> 70°C) -> STILL locked for both impulse and weapons!
        val stillLocked = ImpulseThrusterPhysics.tryImpulse(hitCap.state, 64.0, t0 + 3_500L, spec, SuitMk1Spec.DEFAULT.toAtmosphereProfile())
        assertFalse(stillLocked.succeeded)
        assertEquals(ImpulseFailureReason.OVERHEATED, stillLocked.failureReason)
        assertTrue(stillLocked.state.overheated)

        val weaponLocked = SuitWeaponController.evaluateActivation(
            currentState = hitCap.state,
            bakedSpec = spec,
            fuelCost = 5,
            heatGain = 5.0,
            cooldownMs = 100L,
            lastUsedMs = null,
            nowMs = t0 + 3_500L
        )
        assertFalse(weaponLocked.allowed)
        assertEquals(WeaponRejectionReason.OVERHEATED, weaponLocked.rejectionReason)

        // 5) Waiting 4.0s -> cooled by 32°C to 68°C (<= 70°C) -> hysteresis unlocks!
        val recovered = ImpulseThrusterPhysics.tryImpulse(hitCap.state, 64.0, t0 + 4_000L, spec, SuitMk1Spec.DEFAULT.toAtmosphereProfile())
        assertTrue(recovered.succeeded)
        assertFalse(recovered.state.overheated)
    }

    @Test
    fun `H-10 weapon target gating, AoE wall occlusion, and relog cooldown preservation`() {
        // Target gating: reject self, dead, spectator, creative, and PvP/friendlyFire-blocked players
        assertFalse(SuitWeaponController.canTargetEntity(isSelf = true, isAlive = true, isSpectator = false, isCreativePlayer = false, isPlayerTarget = true, canHarmPlayerTarget = true))
        assertFalse(SuitWeaponController.canTargetEntity(isSelf = false, isAlive = false, isSpectator = false, isCreativePlayer = false, isPlayerTarget = true, canHarmPlayerTarget = true))
        assertFalse(SuitWeaponController.canTargetEntity(isSelf = false, isAlive = true, isSpectator = true, isCreativePlayer = false, isPlayerTarget = true, canHarmPlayerTarget = true))
        assertFalse(SuitWeaponController.canTargetEntity(isSelf = false, isAlive = true, isSpectator = false, isCreativePlayer = true, isPlayerTarget = true, canHarmPlayerTarget = true))
        assertFalse(SuitWeaponController.canTargetEntity(isSelf = false, isAlive = true, isSpectator = false, isCreativePlayer = false, isPlayerTarget = true, canHarmPlayerTarget = false))
        assertTrue(SuitWeaponController.canTargetEntity(isSelf = false, isAlive = true, isSpectator = false, isCreativePlayer = false, isPlayerTarget = true, canHarmPlayerTarget = true))
        assertTrue(SuitWeaponController.canTargetEntity(isSelf = false, isAlive = true, isSpectator = false, isCreativePlayer = false, isPlayerTarget = false, canHarmPlayerTarget = false))

        // AoE spherical radius + wall occlusion
        val center = Vec3(0.0, 64.0, 0.0)
        // Corner of 5x5x5 cube is at distance sqrt(75) ~= 8.66 > 5.0 -> rejected
        assertFalse(SuitWeaponController.isWithinUnobstructedAoe(center, Vec3(4.5, 64.0, 4.5), 5.0) { _, _ -> true })
        // Within radius but wall blocks line of sight -> rejected
        assertFalse(SuitWeaponController.isWithinUnobstructedAoe(center, Vec3(3.0, 64.0, 0.0), 5.0) { _, _ -> false })
        // Within radius with clear line of sight -> allowed
        assertTrue(SuitWeaponController.isWithinUnobstructedAoe(center, Vec3(3.0, 64.0, 0.0), 5.0) { _, _ -> true })

        // Relog cooldown preservation: clearPlayerState must NOT erase active tactical/muzzle cooldowns
        val playerUuid = UUID.randomUUID()
        val firedAt = 9_000_000L
        SuitWeaponController.recordCooldownForTest(playerUuid, null, firedAt)
        SuitWeaponController.recordCooldownForTest(playerUuid, "tac_blink", firedAt)
        SuitWeaponController.clearPlayerState(playerUuid, nowMs = firedAt + 1_000L)
        assertNotNull(SuitWeaponController.getLastMuzzleFireMs(playerUuid))
        assertEquals(firedAt, SuitWeaponController.getLastMuzzleFireMs(playerUuid))
        assertEquals(firedAt, SuitWeaponController.getLastTacticalUseMs(playerUuid, "tac_blink"))
    }
}
