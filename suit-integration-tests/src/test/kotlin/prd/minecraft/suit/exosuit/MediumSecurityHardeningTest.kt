package prd.minecraft.suit.exosuit

import net.minecraft.SharedConstants
import net.minecraft.nbt.CompoundTag
import net.minecraft.server.Bootstrap
import net.minecraft.world.entity.EquipmentSlot
import net.minecraft.world.phys.AABB
import net.minecraft.world.phys.Vec3
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import prd.minecraft.suit.bazaar.BazaarCoordinator
import prd.minecraft.suit.bazaar.BazaarItemResolver
import prd.minecraft.suit.bazaar.BazaarService
import prd.minecraft.suit.config.DynamicParameterRegistry
import prd.minecraft.suit.config.ParameterValueType
import prd.minecraft.suit.database.DatabaseConfig
import prd.minecraft.suit.database.DatabaseManager
import prd.minecraft.suit.bazaar.gui.BazaarMarketGui
import prd.minecraft.suit.config.MothershipSafezoneConfig
import java.util.UUID

/**
 * Deterministic unit regression tests covering Medium Security Hardening (`M-1` ~ `M-9` & `L-3`).
 */
class MediumSecurityHardeningTest {
    companion object {
        @JvmStatic
        @BeforeAll
        fun bootstrapMinecraft() {
            SharedConstants.tryDetectVersion()
            Bootstrap.bootStrap()
        }
    }

    @Test
    fun `M-1 DatabaseConfig redacts credentials in toString rejects non-positive pool size and fails fast on PROD`() {
        val cfg = DatabaseConfig(
            jdbcUrl = "jdbc:postgresql://suit_admin:url_pass_999@db.internal:5432/suit_prod?password=query_secret_888&sslmode=require",
            username = "suit_admin",
            password = "super_secret_password_123",
            maxPoolSize = 10
        )
        val rendered = cfg.toString()
        assertFalse(rendered.contains("super_secret_password_123"), "Password must never appear in toString()")
        assertFalse(rendered.contains("url_pass_999"), "Embedded JDBC URL userinfo password must be redacted")
        assertFalse(rendered.contains("query_secret_888"), "Sensitive JDBC URL query parameters must be redacted")
        assertTrue(rendered.contains("***REDACTED***"))

        assertThrows(IllegalArgumentException::class.java) {
            DatabaseConfig(
                jdbcUrl = "jdbc:postgresql://localhost:5432/suit",
                username = "suit",
                password = "pw",
                maxPoolSize = 0
            )
        }

        // PROD fail-fast on missing DB credentials while non-PROD returns null cleanly
        assertNull(DatabaseManager.openHandleFromEnv(env = mapOf("SUIT_ENV" to "DEV"), failFastOnProd = true))
        assertThrows(IllegalStateException::class.java) {
            DatabaseManager.openHandleFromEnv(env = mapOf("SUIT_ENV" to "PROD"), failFastOnProd = true)
        }
    }

    @Test
    fun `M-2 WorkbenchInventory preserves H-1 carrier metadata on unpack and compacts sparse tactical slots`() {
        SuitPartRegistry.resetToDefaults()
        val coreDef = requireNotNull(SuitPartRegistry.findCore(SuitPartCatalog.CORE_STANDARD_MK1_ID))
        val armorDef = requireNotNull(SuitPartRegistry.findPart(SuitPartCatalog.ARMOR_SPACED_HULL_ID))
        val propDef = requireNotNull(SuitPartRegistry.findPart(SuitPartCatalog.PROP_TVC_VECTOR_ID))
        val frameDef = requireNotNull(SuitPartRegistry.findPart(SuitPartCatalog.FRAME_SERVO_STABILIZER_ID))
        val muzzleDef = requireNotNull(SuitPartRegistry.findPart(SuitPartCatalog.MUZZLE_ETC_RAIL_ID))
        val tac1 = requireNotNull(SuitPartRegistry.findPart(SuitPartCatalog.TACTICAL_PHASE_BLINK_ID))
        val tac2 = requireNotNull(SuitPartRegistry.findPart(SuitPartCatalog.TACTICAL_NANO_COATING_ID))

        val bakedParts = listOf(coreDef, armorDef, propDef, frameDef, muzzleDef, tac1, tac2).associateBy { it.partId }
        val loadout = SuitPartLoadout(
            corePartId = coreDef.partId,
            armorPartId = armorDef.partId,
            propulsionPartId = propDef.partId,
            framePartId = frameDef.partId,
            muzzlePartId = muzzleDef.partId,
            tacticalPartIds = listOf(tac1.partId, tac2.partId),
            tacticalSlotCapacity = coreDef.tacticalSlotCount,
            softwareSlotCapacity = coreDef.softwareSlotCount,
            bakedParts = bakedParts
        )
        val depletedRuntime = SuitFlightState(
            fuel = 42,
            heat = 88.5,
            charges = 0,
            lastUpdatedMs = 1_700_000_000_000L,
            lastChargeRegenMs = 1_699_999_995_000L,
            overheated = true
        )
        val carrier = SuitCarrierData(
            identity = SuitCarrierIdentity(
                suitUuid = UUID.randomUUID(),
                blueprintId = "custom_mk2",
                blueprintRevision = 7,
                displayName = "Valkyrie Test",
                projectionItemId = "minecraft:netherite_chestplate",
                tintRgb = 0x336699,
                trimPattern = "minecraft:silence",
                trimMaterial = "minecraft:amethyst"
            ),
            bakedSpec = SuitBakedSpec.STANDARD_MK1,
            runtimeState = depletedRuntime,
            cipher = SuitCipherSlot.UNENCRYPTED,
            loadout = loadout,
            deploymentMode = SuitDeploymentMode.DIRECT_CHEST,
            sealed = false,
            tuningCount = 3
        )

        val session = ArmoryWorkbenchSession()
        assertTrue(session.inventory.insertExistingCarrierData(carrier) is WorkbenchInsertResult.Accepted)

        val primaryEntry = session.escrow.primaryEntry as? ArmoryDeliveryItemEntry.TunedSuitCarrier
        assertNotNull(primaryEntry)
        assertEquals(7, primaryEntry!!.blueprintRevision)
        assertEquals("minecraft:silence", primaryEntry.trimPattern)
        assertEquals("minecraft:amethyst", primaryEntry.trimMaterial)
        assertEquals(42, primaryEntry.runtimeState?.fuel)
        assertEquals(88.5, primaryEntry.runtimeState?.heat ?: 0.0, 1e-6)
        assertTrue(primaryEntry.runtimeState?.overheated == true)

        // Hotbar 0..7 preserves sparse player-chosen slots (all 8 hotbar slots are visible; no hidden locked slots)
        val freshSession = ArmoryWorkbenchSession()
        assertTrue(freshSession.inventory.insertPartDefinition(tac1) is WorkbenchInsertResult.Accepted)
        assertTrue(freshSession.inventory.insertPartDefinition(tac2) is WorkbenchInsertResult.Accepted)
        assertEquals(setOf(0, 1), freshSession.escrow.hotbarSlots.keys)
        freshSession.removeHotbar(0)
        assertEquals(setOf(1), freshSession.escrow.hotbarSlots.keys, "Remaining hotbar part preserves its player-assigned index")
        assertEquals(tac2.partId, freshSession.escrow.hotbarSlots[1]?.partDef?.partId)
        assertTrue(freshSession.moveOrSwapHotbarSlot(1, 5))
        assertEquals(setOf(5), freshSession.escrow.hotbarSlots.keys)
        assertEquals(tac2.partId, freshSession.escrow.hotbarSlots[5]?.partDef?.partId)

        // M-2 sparse software slot compaction: removing index 0 compacts index 1 -> 0 so no chip is hidden behind locked core slots
        val sw1 = SuitPartRegistry.findPart(SuitPartCatalog.SOFTWARE_THERMAL_GOVERNOR_ID)!!
        val sw2 = SuitPartRegistry.findPart(SuitPartCatalog.SOFTWARE_BALLISTIC_COPILOT_ID)!!
        assertTrue(freshSession.inventory.insertPartDefinition(sw1) is WorkbenchInsertResult.Accepted)
        assertTrue(freshSession.inventory.insertPartDefinition(sw2) is WorkbenchInsertResult.Accepted)
        freshSession.removeSoftware(0)
        assertEquals(1, freshSession.mountedSoftwareCount())
        assertEquals(sw2.partId, freshSession.softwarePartDef(0)?.partId)
    }

    @Test
    fun `M-3 ArmorConstraintValidator rejects nested container and oversized SNBT payloads on armor`() {
        val nestedCheck = ArmorConstraintValidator.validateItemId(
            constraint = ArmorConstraint.ANY,
            slot = EquipmentSlot.CHEST,
            itemId = "minecraft:netherite_chestplate",
            hasNestedContainerPayload = true
        )
        assertFalse(nestedCheck.valid, "Armor carrying CONTAINER or BUNDLE_CONTENTS must be rejected")

        val oversizedCheck = ArmorConstraintValidator.validateItemId(
            constraint = ArmorConstraint.ANY,
            slot = EquipmentSlot.CHEST,
            itemId = "minecraft:netherite_chestplate",
            snbtLength = ArmorConstraintValidator.MAX_ARMOR_SNBT_LENGTH + 1
        )
        assertFalse(oversizedCheck.valid, "Oversized armor SNBT payload must be rejected")

        val cleanCheck = ArmorConstraintValidator.validateItemId(
            constraint = ArmorConstraint.ANY,
            slot = EquipmentSlot.CHEST,
            itemId = "minecraft:netherite_chestplate",
            hasNestedContainerPayload = false,
            snbtLength = 512
        )
        assertTrue(cleanCheck.valid)
        assertEquals(16_384, ArmorConstraintValidator.MAX_ARMOR_SNBT_LENGTH)
    }

    @Test
    fun `M-4 cipher slot saturates Long addition rejects same-UUID rekey and blocks key-drop permadeath dodge`() {
        val keyUuid = UUID.randomUUID()
        val encrypted = SuitCipherSlot(
            encryptionUuid = keyUuid,
            encryptionStrength = Long.MAX_VALUE,
            decryptionProgress = Long.MAX_VALUE - 5L
        )
        val (progressed, newlyCompleted) = encrypted.applyDecryption(DecryptionCodeSpec("test_code", 100L))
        assertTrue(newlyCompleted)
        assertEquals(Long.MAX_VALUE, progressed.decryptionProgress, "Decryption progress must saturate instead of wrapping negative")
        assertTrue(progressed.isDecrypted)

        // Same-UUID rekey must be rejected
        assertThrows(IllegalArgumentException::class.java) {
            encrypted.rekey(
                newCipher = CipherCodeSpec(encryptionUuid = keyUuid, encryptionStrength = 1_000L),
                heldKeyUuids = setOf(keyUuid)
            )
        }

        // M-4a: Authorized wearer who drops their key right before death still triggers permadeath,
        // while an unauthorized thief who never held the key while wearing still stays blocked (C-1).
        val carrier = SuitCarrierData(
            identity = SuitCarrierIdentity(
                suitUuid = UUID.randomUUID(),
                blueprintId = "standard_mk1",
                blueprintRevision = 1,
                displayName = "Encrypted Mk1",
                projectionItemId = "minecraft:netherite_chestplate"
            ),
            bakedSpec = SuitBakedSpec.STANDARD_MK1,
            runtimeState = SuitFlightState.initial(SuitBakedSpec.STANDARD_MK1, 1_000L),
            cipher = SuitCipherSlot(encryptionUuid = keyUuid, encryptionStrength = 100L, decryptionProgress = 0L)
        )
        assertFalse(
            SuitDeathListener.shouldProcessDeathPermadeath(carrier, emptySet(), wasAuthorizedWhileWorn = false),
            "Unauthorized thief must still be blocked from suicide-stripping (C-1)"
        )
        assertTrue(
            SuitDeathListener.shouldProcessDeathPermadeath(carrier, emptySet(), wasAuthorizedWhileWorn = true),
            "Authorized pilot who dropped key right before dying must still suffer permadeath (M-4a)"
        )
    }

    @Test
    fun `M-5 fail-closed DB verification equip warmup defense mitigation NaN sanitization and refuel overflow`() {
        // M-5a: PENDING / null / UNREGISTERED_BLOCKED fail closed when DB is online
        assertFalse(SuitFlightController.isSuitReconciliationVerified(null, dbOnline = true))
        assertFalse(SuitFlightController.isSuitReconciliationVerified(SuitReconcileState.PENDING, dbOnline = true))
        assertFalse(SuitFlightController.isSuitReconciliationVerified(SuitReconcileState.UNREGISTERED_BLOCKED, dbOnline = true))
        assertTrue(SuitFlightController.isSuitReconciliationVerified(SuitReconcileState.VERIFIED_ACTIVE, dbOnline = true))
        assertTrue(SuitFlightController.isSuitReconciliationVerified(SuitReconcileState.PENDING, dbOnline = false))

        // M-5c: Equip warmup blocks defense mitigation; NaN damage handled safely
        val loadout = SuitPartLoadout(
            corePartId = "c",
            armorPartId = "a",
            propulsionPartId = "p",
            framePartId = "f",
            muzzlePartId = "m",
            ballisticMitigation = 0.4,
            explosionMitigation = 0.5
        )
        val carrier = SuitCarrierData(
            identity = SuitCarrierIdentity(
                suitUuid = UUID.randomUUID(),
                blueprintId = "standard_mk1",
                blueprintRevision = 1,
                displayName = "Test",
                projectionItemId = "minecraft:netherite_chestplate"
            ),
            bakedSpec = SuitBakedSpec.STANDARD_MK1,
            runtimeState = SuitFlightState.initial(SuitBakedSpec.STANDARD_MK1, 1_000L),
            cipher = SuitCipherSlot.UNENCRYPTED,
            loadout = loadout
        )
        assertNull(
            SuitDefenseMitigation.resolveMitigationLoadout(carrier, isAuthorizedWearer = true, heldKeyUuids = emptySet(), warmupRemainingMs = 1_500L),
            "Active equip warmup must block armor mitigation"
        )
        assertNotNull(
            SuitDefenseMitigation.resolveMitigationLoadout(carrier, isAuthorizedWearer = true, heldKeyUuids = emptySet(), warmupRemainingMs = 0L)
        )
        assertTrue(SuitDefenseMitigation.applyBallisticMitigation(Float.NaN, loadout).isNaN())
        assertEquals(0.0f, SuitDefenseMitigation.applyExplosionMitigation(-5.0f, loadout))

        // NaN heat sanitization + huge elapsed time charge regen without Long->Int overflow
        val nanState = SuitFlightState(
            fuel = 500,
            heat = Double.NaN,
            charges = 0,
            lastUpdatedMs = 1_000L,
            lastChargeRegenMs = 1_000L,
            overheated = false
        )
        val advanced = ImpulseThrusterPhysics.advanceState(
            state = nanState,
            nowMs = 1_000L + 10_000_000_000_000L,
            bakedSpec = SuitBakedSpec.STANDARD_MK1
        )
        assertTrue(advanced.heat.isFinite())
        assertEquals(SuitBakedSpec.STANDARD_MK1.maxImpulseCharges, advanced.charges)

        // SuitCarrierCodec.refuelInRootTag handles Int.MAX_VALUE addition without overflow
        val tag = CompoundTag()
        SuitCarrierCodec.writeToRootTag(tag, carrier.copy(runtimeState = carrier.runtimeState.copy(fuel = 100)))
        val refueled = SuitCarrierCodec.refuelInRootTag(tag, Int.MAX_VALUE)
        assertNotNull(refueled)
        assertEquals(SuitBakedSpec.STANDARD_MK1.maxFuel, refueled!!.runtimeState.fuel)
    }

    @Test
    fun `M-6 CombatMode same-tick UseItem suppression blocks double-trigger and post-unequip item leak`() {
        val playerUuid = UUID.randomUUID()
        SuitCombatModeController.clearPlayer(playerUuid)
        try {
            assertFalse(SuitCombatModeController.shouldSuppressSameTickUseItem(playerUuid, tickCount = 100))

            SuitCombatModeController.recordCombatRightClickTick(playerUuid, tickCount = 100)
            assertTrue(SuitCombatModeController.shouldSuppressSameTickUseItem(playerUuid, tickCount = 100))
            assertFalse(SuitCombatModeController.shouldSuppressSameTickUseItem(playerUuid, tickCount = 101))

            SuitCombatModeController.recordCombatExitTick(playerUuid, tickCount = 105)
            assertTrue(SuitCombatModeController.shouldSuppressSameTickUseItem(playerUuid, tickCount = 105))
            assertFalse(SuitCombatModeController.shouldSuppressSameTickUseItem(playerUuid, tickCount = 106))
        } finally {
            SuitCombatModeController.clearPlayer(playerUuid)
        }
    }

    @Test
    fun `M-7 PHASE_BLINK swept AABB blocks 1x1 eye-level peephole wall clip and SuitPartDefinition enforces range caps`() {
        // Wall at x in [3.0, 4.0] with a 1-block eye-level peephole at y in [65.0, 66.0]:
        // Lower solid block y in [64.0, 65.0], upper solid block y in [66.0, 68.0].
        // Ray from eye (0, 65.62, 0) passes cleanly through the peephole to (7, 65.62, 0),
        // and landing feet at (7, 64, 0) is open air, BUT swept standing AABB (height 1.8) hits lower wall!
        val lowerWall = AABB(3.0, 64.0, -5.0, 4.0, 65.0, 5.0)
        val upperWall = AABB(3.0, 66.0, -5.0, 4.0, 68.0, 5.0)
        val dest = SuitWeaponController.resolveSafeBlinkDestination(
            eyePos = Vec3(0.0, 65.62, 0.0),
            feetPos = Vec3(0.0, 64.0, 0.0),
            lookDir = Vec3(1.0, 0.0, 0.0),
            maxDist = 10.0,
            rayHitDistance = 10.0,
            minY = -64.0,
            maxY = 320.0,
            bboxWidth = 0.6,
            bboxHeight = 1.8,
            isWithinWorldBorder = { true },
            hasNoCollision = { box -> !box.intersects(lowerWall) && !box.intersects(upperWall) },
            hasClearPath = { _, _ -> true }
        )
        assertNotNull(dest, "Should still allow landing safely in front of the peephole wall")
        assertTrue(dest!!.x + 0.3 <= 3.0, "Swept AABB must prevent blinking past the 1x1 peephole wall (x=${dest.x})")

        // SuitPartDefinition range caps & NaN checks
        assertThrows(IllegalArgumentException::class.java) {
            SuitPartDefinition(
                partId = "bad_nan",
                slot = SuitPartSlot.FRAME,
                displayName = "Bad",
                heatCapacityDelta = Double.NaN
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            SuitPartDefinition(
                partId = "bad_range",
                slot = SuitPartSlot.MUZZLE,
                displayName = "Bad",
                weaponRange = 500.0
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            SuitPartDefinition(
                partId = "bad_radius",
                slot = SuitPartSlot.TACTICAL,
                displayName = "Bad",
                effectRadius = 64.0
            )
        }
    }

    @Test
    fun `M-8 Bazaar CEILING tax slippage bounds fungible item denylist and single-flight guard`() {
        // CEILING tax eliminates 0%-tax penny trades while preserving exact multiples
        assertEquals(0L, BazaarService.computeTradeTax(0L, 0.05))
        assertEquals(0L, BazaarService.computeTradeTax(100L, 0.0))
        assertEquals(1L, BazaarService.computeTradeTax(1L, 0.05))
        assertEquals(1L, BazaarService.computeTradeTax(19L, 0.05))
        assertEquals(1L, BazaarService.computeTradeTax(20L, 0.05))
        assertEquals(5L, BazaarService.computeTradeTax(100L, 0.05))
        assertEquals(6L, BazaarService.computeTradeTax(101L, 0.05))

        // ±5% slippage caps
        assertEquals(105L, BazaarMarketGui.computeBuySlippageCap(100L))
        assertEquals(95L, BazaarMarketGui.computeSellSlippageFloor(100L))
        assertEquals(2L, BazaarMarketGui.computeBuySlippageCap(1L))
        assertEquals(1L, BazaarMarketGui.computeSellSlippageFloor(1L))

        // Fungible item denylist blocks air and stateful suit:* items
        assertFalse(BazaarItemResolver.isFungibleBazaarItemId("minecraft:air"))
        assertFalse(BazaarItemResolver.isFungibleBazaarItemId("suit:exosuit_carrier"))
        assertFalse(BazaarItemResolver.isFungibleBazaarItemId("suit:suit_core"))
        assertFalse(BazaarItemResolver.isFungibleBazaarItemId("suit:cipher_key"))
        assertTrue(BazaarItemResolver.isFungibleBazaarItemId("minecraft:iron_ingot"))

        // Single-flight guard blocks concurrent double-click per player
        val p = UUID.randomUUID()
        assertTrue(BazaarCoordinator.tryAcquireInFlight(p))
        assertFalse(BazaarCoordinator.tryAcquireInFlight(p))
        BazaarCoordinator.releaseInFlight(p)
        assertTrue(BazaarCoordinator.tryAcquireInFlight(p))
        BazaarCoordinator.releaseInFlight(p)
    }

    @Test
    fun `M-9 and L-3 blueprint strict validation bakedSpec bounds config constraints and safezone radius overflow`() {
        // SuitBakedSpec upper bounds
        assertThrows(IllegalArgumentException::class.java) {
            SuitBakedSpec.STANDARD_MK1.copy(baseThrustSpeed = 50.0)
        }
        assertThrows(IllegalArgumentException::class.java) {
            SuitBakedSpec.STANDARD_MK1.copy(maxFuel = 2_000_000)
        }

        // SuitBlueprintCodec length cap and strict JSON primitive validation (must throw IllegalArgumentException, not ClassCastException)
        val oversized = SuitBlueprintCodec.PREFIX + "A".repeat(SuitBlueprintCodec.MAX_ENCODED_LENGTH)
        assertThrows(IllegalArgumentException::class.java) {
            SuitBlueprintCodec.decode(oversized)
        }
        assertThrows(IllegalArgumentException::class.java) {
            SuitBlueprintCodec.fromSpecJson("""{"blueprintId":["bad"],"displayName":"x","purchasePrice":10,"bakedSpec":{}}""")
        }
        assertThrows(IllegalArgumentException::class.java) {
            SuitBlueprint(
                blueprintId = "INVALID ID!",
                displayName = "Bad",
                purchasePrice = 100L
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            SuitBlueprint(
                blueprintId = "valid_id",
                displayName = "Bad Tint",
                purchasePrice = 100L,
                tintRgb = 0x1_000_000
            )
        }

        // DynamicParameterRegistry rejects malformed or inverted min/max constraints
        assertThrows(IllegalArgumentException::class.java) {
            DynamicParameterRegistry.validateValueAgainstConstraints(
                paramKey = "test.param",
                valueType = ParameterValueType.DOUBLE,
                rawValue = "5.0",
                minValue = "10.0",
                maxValue = "1.0"
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            DynamicParameterRegistry.validateValueAgainstConstraints(
                paramKey = "test.param",
                valueType = ParameterValueType.INT,
                rawValue = "5",
                minValue = "not_an_int",
                maxValue = null
            )
        }

        // L-3: MothershipSafezoneConfig rejects huge radius whose radiusSquared overflows to Infinity
        assertThrows(IllegalArgumentException::class.java) {
            MothershipSafezoneConfig(radius = 1e200)
        }
    }
}
