package prd.minecraft.suit.exosuit

import net.minecraft.nbt.CompoundTag
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import prd.minecraft.suit.config.AtmosphereProfile
import prd.minecraft.suit.config.SystemParameterSnapshot
import prd.minecraft.suit.mothership.MothershipSafezone
import prd.minecraft.suit.mothership.MothershipSafezoneConfig
import java.util.UUID

class Phase25CarrierAndCipherTest {

    @Test
    fun `INV-SPEC-IMMUTABLE SBP1 blueprint codec round-trips custom visuals and rejects tampered CRC32 checksum`() {
        val customBlueprint = SuitBlueprint(
            blueprintId = "guild_vanguard_a",
            revision = 3,
            displayName = "길드 선봉 슈트 A",
            purchasePrice = 42_500L,
            projectionItemId = "minecraft:leather_chestplate",
            tintRgb = 0x1E90FF,
            trimPattern = "minecraft:silence",
            trimMaterial = "minecraft:amethyst",
            bakedSpec = SuitBakedSpec(
                maxFuel = 2_400,
                impulseFuelCost = 35,
                impulseHeatGain = 14.5,
                maxHeat = 140.0,
                passiveCoolingPerSecond = 12.0,
                maxImpulseCharges = 3,
                chargeRegenMs = 3_000L,
                alpha = 0.25,
                beta = 0.40,
                baseThrustSpeed = 1.45,
                verticalLift = 0.80
            ),
            active = true
        )

        val encoded = SuitBlueprintCodec.encode(customBlueprint)
        assertTrue(encoded.startsWith(SuitBlueprintCodec.PREFIX))
        val decoded = SuitBlueprintCodec.decode(encoded)
        assertEquals(customBlueprint, decoded)

        // Standard Mk.1 round-trip
        val mk1Encoded = SuitBlueprintCodec.encode(SuitBlueprint.STANDARD_MK1)
        assertEquals(SuitBlueprint.STANDARD_MK1, SuitBlueprintCodec.decode(mk1Encoded))

        // Corrupt a payload character and verify CRC32 rejection
        val lastChar = encoded.last()
        val replacement = if (lastChar == 'A') 'B' else 'A'
        val tampered = encoded.dropLast(1) + replacement
        assertThrows(IllegalArgumentException::class.java) {
            SuitBlueprintCodec.decode(tampered)
        }
    }

    @Test
    fun `INV-SPEC-IMMUTABLE SuitCarrierCodec preserves vintage baked_spec runtime_state and cipher across blueprint updates`() {
        val suitUuid = UUID.randomUUID()
        val encUuid = UUID.randomUUID()
        val vintageSpec = SuitBakedSpec(
            maxFuel = 1_800,
            impulseFuelCost = 30,
            impulseHeatGain = 12.0,
            maxHeat = 120.0,
            passiveCoolingPerSecond = 10.0,
            maxImpulseCharges = 3,
            chargeRegenMs = 3_500L,
            alpha = 0.2,
            beta = 0.35,
            baseThrustSpeed = 1.35,
            verticalLift = 0.72
        )
        val initialCarrier = SuitCarrierData(
            identity = SuitCarrierIdentity(
                suitUuid = suitUuid,
                blueprintId = "guild_vanguard_a",
                blueprintRevision = 1,
                displayName = "빈티지 선봉 슈트",
                projectionItemId = "minecraft:leather_chestplate",
                tintRgb = 0xAA33FF,
                trimPattern = "minecraft:ward",
                trimMaterial = "minecraft:diamond"
            ),
            bakedSpec = vintageSpec,
            runtimeState = SuitFlightState(
                fuel = 1_234,
                heat = 42.5,
                charges = 2,
                lastUpdatedMs = 10_000L,
                lastChargeRegenMs = 9_000L
            ),
            cipher = SuitCipherSlot(
                encryptionUuid = encUuid,
                encryptionStrength = 500L,
                decryptionProgress = 125L
            )
        )

        val rootTag = CompoundTag()
        SuitCarrierCodec.writeToRootTag(rootTag, initialCarrier)

        val decoded = requireNotNull(SuitCarrierCodec.readFromRootTag(rootTag))
        assertEquals(initialCarrier, decoded)

        // Update only runtime_state and verify baked_spec and cipher remain untouched.
        val nextRuntime = SuitFlightState(
            fuel = 1_100,
            heat = 58.0,
            charges = 1,
            lastUpdatedMs = 15_000L,
            lastChargeRegenMs = 15_000L
        )
        assertTrue(SuitCarrierCodec.updateRuntimeStateInRootTag(rootTag, nextRuntime))
        val afterRuntime = requireNotNull(SuitCarrierCodec.readFromRootTag(rootTag))
        assertEquals(vintageSpec, afterRuntime.bakedSpec)
        assertEquals(nextRuntime, afterRuntime.runtimeState)
        assertEquals(initialCarrier.cipher, afterRuntime.cipher)

        // Direct carrier refuel advances lazy cooling/charges, clamps fuel, and preserves bakedSpec/cipher
        val refueled = requireNotNull(
            SuitCarrierCodec.refuelInRootTag(rootTag, addFuel = 1_000, nowMs = 17_000L)
        )
        assertEquals(1_800, refueled.runtimeState.fuel)
        assertEquals(38.0, refueled.runtimeState.heat, 1e-6)
        assertEquals(vintageSpec, refueled.bakedSpec)
        assertEquals(initialCarrier.cipher, refueled.cipher)

        // Strict canonical codec: legacy Phase 2 root-only keys and incomplete core compounds are rejected
        val legacyRoot = CompoundTag().apply {
            putString("suit_uuid", suitUuid.toString())
            putString("suit_model", "standard_mk1")
        }
        assertNull(SuitCarrierCodec.readFromRootTag(legacyRoot))

        val incompleteRoot = CompoundTag()
        SuitCarrierCodec.writeToRootTag(incompleteRoot, initialCarrier)
        incompleteRoot.getCompound(SuitCarrierCodec.KEY_SUIT).orElseThrow().remove(SuitCarrierCodec.KEY_RUNTIME_STATE)
        assertNull(SuitCarrierCodec.readFromRootTag(incompleteRoot))

        // Corrupted or missing cipher sub-tag heals cleanly to UNENCRYPTED without invalidating the suit
        val missingCipherRoot = CompoundTag()
        SuitCarrierCodec.writeToRootTag(missingCipherRoot, initialCarrier)
        missingCipherRoot.getCompound(SuitCarrierCodec.KEY_SUIT).orElseThrow().remove(SuitCarrierCodec.KEY_CIPHER)
        val healedMissingCipher = requireNotNull(SuitCarrierCodec.readFromRootTag(missingCipherRoot))
        assertEquals(SuitCipherSlot.UNENCRYPTED, healedMissingCipher.cipher)
        assertTrue(CipherKeyAuthorization.canOperateSuit(healedMissingCipher.cipher, emptySet()))

        val corruptedCipherUuidRoot = CompoundTag()
        SuitCarrierCodec.writeToRootTag(corruptedCipherUuidRoot, initialCarrier)
        corruptedCipherUuidRoot.getCompound(SuitCarrierCodec.KEY_SUIT).orElseThrow()
            .getCompound(SuitCarrierCodec.KEY_CIPHER).orElseThrow()
            .putString("encryption_uuid", "not-a-valid-uuid")
        val healedBadUuid = requireNotNull(SuitCarrierCodec.readFromRootTag(corruptedCipherUuidRoot))
        assertEquals(SuitCipherSlot.UNENCRYPTED, healedBadUuid.cipher)

        val badStrengthCipherRoot = CompoundTag()
        SuitCarrierCodec.writeToRootTag(badStrengthCipherRoot, initialCarrier)
        badStrengthCipherRoot.getCompound(SuitCarrierCodec.KEY_SUIT).orElseThrow()
            .getCompound(SuitCarrierCodec.KEY_CIPHER).orElseThrow()
            .putLong("encryption_strength", 0L)
        val healedBadStrength = requireNotNull(SuitCarrierCodec.readFromRootTag(badStrengthCipherRoot))
        assertEquals(SuitCipherSlot.UNENCRYPTED, healedBadStrength.cipher)

        // Marking destroyed stamps carrier NBT directly without retaining UUIDs in server heap memory
        assertTrue(SuitCarrierCodec.markDestroyedInRootTag(rootTag))
        assertTrue(requireNotNull(SuitCarrierCodec.readFromRootTag(rootTag)).destroyed)
        assertNull(SuitCarrierCodec.readActiveFromRootTag(rootTag))
        assertNull(SuitCarrierCodec.refuelInRootTag(rootTag, addFuel = 100, nowMs = 18_000L))
        assertFalse(SuitCarrierCodec.updateRuntimeStateInRootTag(rootTag, nextRuntime))
        assertNull(SuitFlightController.getStateSnapshot(suitUuid))
    }

    @Test
    fun `INV-SPEC-IMMUTABLE duplicate suitUuid allows single active wearer without reissuing UUID and preserves runtime_state across reconnect`() {
        val tracker = ActiveSuitOwnershipTracker()
        val suitUuid = UUID.randomUUID()
        val playerA = UUID.randomUUID()
        val playerB = UUID.randomUUID()

        assertTrue(tracker.tryAcquire(suitUuid, playerA))
        assertEquals(playerA, tracker.ownerOf(suitUuid))

        // Duplicate wearer with identical suitUuid is rejected while playerA actively wears it
        assertFalse(tracker.tryAcquire(suitUuid, playerB))
        assertEquals(playerA, tracker.ownerOf(suitUuid))
        assertEquals(1, tracker.activeSuitCount())

        // Once playerA unequips/disconnects, playerB can legitimately operate the same suitUuid
        assertEquals(suitUuid, tracker.releaseWearer(playerA))
        assertEquals(0, tracker.activeSuitCount())
        assertTrue(tracker.tryAcquire(suitUuid, playerB))
        assertEquals(playerB, tracker.ownerOf(suitUuid))

        // Stale wearer eviction: if current owner is no longer active, new wearer reclaims cleanly
        val playerC = UUID.randomUUID()
        assertTrue(tracker.tryAcquire(suitUuid, playerC) { _, _ -> false })
        assertEquals(playerC, tracker.ownerOf(suitUuid))

        // Reconnect / server restart state restoration round-trip via CompoundTag
        val preRestart = SuitCarrierData(
            identity = SuitCarrierIdentity(
                suitUuid = suitUuid,
                blueprintId = "standard_mk1",
                blueprintRevision = 1,
                displayName = "표준 슈트 Mk.1"
            ),
            bakedSpec = SuitBakedSpec.STANDARD_MK1,
            runtimeState = SuitFlightState(
                fuel = 720,
                heat = 31.5,
                charges = 1,
                lastUpdatedMs = 50_000L,
                lastChargeRegenMs = 48_000L
            ),
            cipher = SuitCipherSlot.UNENCRYPTED
        )
        val persistedTag = CompoundTag()
        SuitCarrierCodec.writeToRootTag(persistedTag, preRestart)
        val restored = requireNotNull(SuitCarrierCodec.readActiveFromRootTag(persistedTag))
        assertEquals(preRestart.runtimeState, restored.runtimeState)
    }

    @Test
    fun `INV-CIPHER-KEY unencrypted suit permits impulse while encrypted suit requires matching key UUID and enforces rekey ownership`() {
        val keyA = UUID.randomUUID()
        val keyB = UUID.randomUUID()
        val wrongKey = UUID.randomUUID()

        assertTrue(CipherKeyAuthorization.canOperateSuit(SuitCipherSlot.UNENCRYPTED, emptySet()))

        val locked = SuitCipherSlot.locked(CipherCodeSpec(encryptionUuid = keyA, encryptionStrength = 100L))
        assertFalse(CipherKeyAuthorization.canOperateSuit(locked, emptySet()))
        assertFalse(CipherKeyAuthorization.canOperateSuit(locked, setOf(wrongKey)))
        assertTrue(CipherKeyAuthorization.canOperateSuit(locked, setOf(wrongKey, keyA)))

        // Decryption progression accumulates until completion
        val code = DecryptionCodeSpec(codeId = "guild_cracker_v1", decryptionPower = 60L)
        val (step1, done1) = locked.applyDecryption(code)
        assertFalse(done1)
        assertEquals(60L, step1.decryptionProgress)
        val (step2, done2) = step1.applyDecryption(code)
        assertTrue(done2)
        assertEquals(100L, step2.decryptionProgress)
        assertTrue(step2.isDecrypted)

        // Rekey without owning active key A must fail
        val nextCipher = CipherCodeSpec(encryptionUuid = keyB, encryptionStrength = 250L)
        assertThrows(IllegalArgumentException::class.java) {
            step1.rekey(nextCipher, setOf(wrongKey))
        }

        // Rekey with active key A rotates to key B and resets decryption progress
        val rotated = step1.rekey(nextCipher, setOf(keyA))
        assertEquals(keyB, rotated.encryptionUuid)
        assertEquals(250L, rotated.encryptionStrength)
        assertEquals(0L, rotated.decryptionProgress)
        assertFalse(CipherKeyAuthorization.canOperateSuit(rotated, setOf(keyA)))
        assertTrue(CipherKeyAuthorization.canOperateSuit(rotated, setOf(keyB)))
    }

    @Test
    fun `INV-THR-002 unregistered dimensions default to vacuum rho0 zero and safezone obeys dynamic enabled flag`() {
        val defaults = SystemParameterSnapshot.DEFAULT
        val unregistered = defaults.atmosphereForDimension("suit:deep_void")
        assertEquals(0.0, unregistered.rho0, 1e-9)

        val baked = SuitBakedSpec.STANDARD_MK1
        assertEquals(0.0, ImpulseThrusterPhysics.atmosphericDensity(64.0, unregistered), 1e-9)
        assertEquals(1.0 - baked.alpha, ImpulseThrusterPhysics.effectiveThrustMultiplier(64.0, baked, unregistered), 1e-9)
        assertEquals(1.0 + baked.beta, ImpulseThrusterPhysics.costMultiplier(64.0, baked, unregistered), 1e-9)

        val overworld = defaults.atmosphereForDimension("minecraft:overworld")
        assertEquals(AtmosphereProfile.OVERWORLD, overworld)
        assertEquals(1.0, ImpulseThrusterPhysics.atmosphericDensity(64.0, overworld), 1e-9)

        val enabledZone = MothershipSafezoneConfig(dimensionId = "minecraft:overworld", centerX = 0.0, centerZ = 0.0, radius = 64.0, enabled = true)
        val disabledZone = enabledZone.copy(enabled = false)
        assertTrue(MothershipSafezone.isInside("minecraft:overworld", 0.0, 0.0, enabledZone))
        assertFalse(MothershipSafezone.isInside("minecraft:overworld", 0.0, 0.0, disabledZone))
    }
}
