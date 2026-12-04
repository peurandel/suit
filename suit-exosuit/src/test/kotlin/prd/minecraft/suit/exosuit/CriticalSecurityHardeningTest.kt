package prd.minecraft.suit.exosuit

import net.minecraft.SharedConstants
import net.minecraft.server.Bootstrap
import net.minecraft.world.phys.AABB
import net.minecraft.world.phys.Vec3
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import prd.minecraft.suit.exosuit.gui.ArmoryEscrowReturnTarget
import prd.minecraft.suit.exosuit.gui.SuitArmoryGui
import prd.minecraft.suit.thread.ServerSessionGuard
import java.lang.classfile.AnnotationValue
import java.lang.classfile.Attributes
import java.lang.classfile.ClassFile
import java.util.UUID

/**
 * Deterministic security regression tests for CRITICAL glitch audit findings (C-1, C-3, C-5, C-6, C-7, C-8, C-9).
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class CriticalSecurityHardeningTest {

    @BeforeAll
    fun bootstrapMinecraft() {
        SharedConstants.tryDetectVersion()
        Bootstrap.bootStrap()
        SuitPartRegistry.resetToDefaults()
    }

    private fun sampleCarrier(cipher: SuitCipherSlot = SuitCipherSlot.UNENCRYPTED): SuitCarrierData {
        val bp = SuitBlueprintRegistry.resolveOrDefault("standard_mk1")
        return SuitCarrierData(
            identity = SuitCarrierIdentity(
                suitUuid = UUID.randomUUID(),
                blueprintId = bp.blueprintId,
                blueprintRevision = bp.revision,
                displayName = bp.displayName,
                projectionItemId = bp.projectionItemId
            ),
            bakedSpec = bp.bakedSpec,
            runtimeState = SuitFlightState.initial(bp.bakedSpec, 1_000L),
            cipher = cipher
        )
    }

    @Test
    fun `C-1 INV-CIPHER-KEY blocks unauthorized encrypted equip and suicide salvage bypass`() {
        val keyUuid = UUID.randomUUID()
        val wrongKeyUuid = UUID.randomUUID()
        val encrypted = sampleCarrier(SuitCipherSlot(encryptionUuid = keyUuid, encryptionStrength = 100L))
        val unencrypted = sampleCarrier(SuitCipherSlot.UNENCRYPTED)

        // Equip gates
        assertTrue(ExosuitCarrierItem.canPlayerEquipCarrier(unencrypted, emptySet()))
        assertFalse(ExosuitCarrierItem.canPlayerEquipCarrier(encrypted, emptySet()))
        assertFalse(ExosuitCarrierItem.canPlayerEquipCarrier(encrypted, setOf(wrongKeyUuid)))
        assertTrue(ExosuitCarrierItem.canPlayerEquipCarrier(encrypted, setOf(keyUuid)))

        // Suicide death permadeath/salvage gates
        assertTrue(SuitDeathListener.shouldProcessDeathPermadeath(unencrypted, emptySet()))
        assertFalse(SuitDeathListener.shouldProcessDeathPermadeath(encrypted, emptySet()))
        assertFalse(SuitDeathListener.shouldProcessDeathPermadeath(encrypted, setOf(wrongKeyUuid)))
        assertTrue(SuitDeathListener.shouldProcessDeathPermadeath(encrypted, setOf(keyUuid)))
        assertFalse(SuitDeathListener.shouldProcessDeathPermadeath(encrypted.copy(destroyed = true), setOf(keyUuid)))
    }

    @Test
    fun `C-1 ArmorSlotCipherMixin intercepts ArmorSlot mayPlace at HEAD cancellably`() {
        val classBytes = checkNotNull(
            this::class.java.classLoader.getResourceAsStream("prd/minecraft/suit/exosuit/mixin/ArmorSlotCipherMixin.class")
        ) { "ArmorSlotCipherMixin.class must be present on classpath" }.use { it.readAllBytes() }

        val classModel = ClassFile.of().parse(classBytes)
        val method = classModel.methods().firstOrNull { it.methodName().stringValue() == "suitBlockUnauthorizedEncryptedEquip" }
        assertNotNull(method, "ArmorSlotCipherMixin must define suitBlockUnauthorizedEncryptedEquip")

        val annotations = method!!.findAttribute(Attributes.runtimeVisibleAnnotations()).orElseThrow().annotations()
        val injectAnn = annotations.firstOrNull { it.className().stringValue().contains("Inject") }
        assertNotNull(injectAnn)

        val methodElement = injectAnn!!.elements().first { it.name().stringValue() == "method" }.value() as AnnotationValue.OfArray
        assertEquals(listOf("mayPlace"), methodElement.values().map { (it as AnnotationValue.OfString).stringValue() })

        val cancellable = injectAnn.elements().first { it.name().stringValue() == "cancellable" }.value() as AnnotationValue.OfBoolean
        assertTrue(cancellable.booleanValue(), "ArmorSlotCipherMixin must be cancellable")
    }

    @Test
    fun `C-3 SuitFlightController reconciliation defaults to PENDING and classifies ACTIVE DESTROYED UNREGISTERED`() {
        val suitA = UUID.randomUUID()
        val suitB = UUID.randomUUID()

        // First equip (no prior cache) MUST be PENDING, never auto-reconciled
        assertEquals(
            SuitReconcileState.PENDING,
            SuitFlightController.inheritReconcileState(null, null, suitA)
        )
        // Switching to a different suit MUST reset to PENDING
        assertEquals(
            SuitReconcileState.PENDING,
            SuitFlightController.inheritReconcileState(suitA, SuitReconcileState.VERIFIED_ACTIVE, suitB)
        )
        // Updating NBT on the same suit preserves verified or blocked state
        assertEquals(
            SuitReconcileState.VERIFIED_ACTIVE,
            SuitFlightController.inheritReconcileState(suitA, SuitReconcileState.VERIFIED_ACTIVE, suitA)
        )
        assertEquals(
            SuitReconcileState.UNREGISTERED_BLOCKED,
            SuitFlightController.inheritReconcileState(suitA, SuitReconcileState.UNREGISTERED_BLOCKED, suitA)
        )

        // DB record classification
        assertEquals(SuitReconcileAction.MARK_VERIFIED_ACTIVE, SuitFlightController.classifyReconcileRecord(SuitStatus.ACTIVE))
        assertEquals(SuitReconcileAction.PURGE_DESTROYED, SuitFlightController.classifyReconcileRecord(SuitStatus.DESTROYED))
        assertEquals(SuitReconcileAction.BLOCK_UNREGISTERED, SuitFlightController.classifyReconcileRecord(null))
    }

    @Test
    fun `C-5 and C-6 Armory GUI close policy never writes to dead or disconnected player inventory`() {
        // Live player normal close -> inventory + DB overflow
        assertEquals(
            ArmoryEscrowReturnTarget.INVENTORY_WITH_DB_OVERFLOW,
            SuitArmoryGui.decideCloseReturnAction(
                isAlive = true,
                isDeadOrDying = false,
                hasDisconnected = false,
                isRemoved = false,
                isDeathHook = false,
                keepInventory = false
            )
        )

        // Disconnected or removed player -> strictly PostgreSQL ROLLBACK_ESCROW (never already-saved memory inventory)
        assertEquals(
            ArmoryEscrowReturnTarget.DB_ROLLBACK_ESCROW_ONLY,
            SuitArmoryGui.decideCloseReturnAction(
                isAlive = true,
                isDeadOrDying = false,
                hasDisconnected = true,
                isRemoved = false,
                isDeathHook = false,
                keepInventory = false
            )
        )
        assertEquals(
            ArmoryEscrowReturnTarget.DB_ROLLBACK_ESCROW_ONLY,
            SuitArmoryGui.decideCloseReturnAction(
                isAlive = true,
                isDeadOrDying = false,
                hasDisconnected = false,
                isRemoved = true,
                isDeathHook = false,
                keepInventory = false
            )
        )

        // Confirmed death with keepInventory=false -> drop at death site (prevents PvP loot hiding + corpse loss)
        assertEquals(
            ArmoryEscrowReturnTarget.DROP_AT_DEATH_SITE,
            SuitArmoryGui.decideCloseReturnAction(
                isAlive = false,
                isDeadOrDying = true,
                hasDisconnected = false,
                isRemoved = false,
                isDeathHook = true,
                keepInventory = false
            )
        )

        // Confirmed death with keepInventory=true -> PostgreSQL ROLLBACK_ESCROW (prevents corpse loss)
        assertEquals(
            ArmoryEscrowReturnTarget.DB_ROLLBACK_ESCROW_ONLY,
            SuitArmoryGui.decideCloseReturnAction(
                isAlive = false,
                isDeadOrDying = true,
                hasDisconnected = false,
                isRemoved = false,
                isDeathHook = true,
                keepInventory = true
            )
        )

        // Late onRemoved() on already-dead player -> strictly ROLLBACK_ESCROW
        assertEquals(
            ArmoryEscrowReturnTarget.DB_ROLLBACK_ESCROW_ONLY,
            SuitArmoryGui.decideCloseReturnAction(
                isAlive = false,
                isDeadOrDying = true,
                hasDisconnected = false,
                isRemoved = false,
                isDeathHook = false,
                keepInventory = false
            )
        )
    }

    @Test
    fun `C-7 INV-THR-003 ServerSessionGuard rejects dead dying disconnected and removed sessions`() {
        assertTrue(ServerSessionGuard.isLivePlayerSession(isAlive = true, isDeadOrDying = false, hasDisconnected = false, isRemoved = false))
        assertFalse(ServerSessionGuard.isLivePlayerSession(isAlive = false, isDeadOrDying = false, hasDisconnected = false, isRemoved = false))
        assertFalse(ServerSessionGuard.isLivePlayerSession(isAlive = true, isDeadOrDying = true, hasDisconnected = false, isRemoved = false))
        assertFalse(ServerSessionGuard.isLivePlayerSession(isAlive = true, isDeadOrDying = false, hasDisconnected = true, isRemoved = false))
        assertFalse(ServerSessionGuard.isLivePlayerSession(isAlive = true, isDeadOrDying = false, hasDisconnected = false, isRemoved = true))
    }

    @Test
    fun `C-8 disconnect flush prefers fresh NBT runtime state when wornCache reference is stale`() {
        val oldRef = Any()
        val newRef = Any()
        val staleCacheState = SuitFlightState(fuel = 1000, heat = 0.0, charges = 3, lastChargeRegenMs = 1_000L, lastUpdatedMs = 1_000L)
        val freshWeaponState = SuitFlightState(fuel = 850, heat = 45.0, charges = 3, lastChargeRegenMs = 1_500L, lastUpdatedMs = 1_500L)

        // Mismatched CustomData ref (weapon fired after cache populated) -> MUST pick freshWeaponState
        val selectedOnStale = SuitFlightController.selectAuthoritativeFlushState(
            cachedCustomDataRef = oldRef,
            liveCustomDataRef = newRef,
            cachedState = staleCacheState,
            liveCarrierState = freshWeaponState
        )
        assertEquals(freshWeaponState, selectedOnStale)

        // Matching ref -> uses cached state
        val selectedOnMatch = SuitFlightController.selectAuthoritativeFlushState(
            cachedCustomDataRef = newRef,
            liveCustomDataRef = newRef,
            cachedState = freshWeaponState,
            liveCarrierState = staleCacheState
        )
        assertEquals(freshWeaponState, selectedOnMatch)
    }

    @Test
    fun `C-9 PHASE_BLINK blocks ceiling bedrock clipping world border escape and spectator operation`() {
        // 1. Looking straight up at Nether bedrock ceiling (y=127 solid, player standing at y=125, eye=126.62)
        val bedrockCeiling = AABB(-100.0, 127.0, -100.0, 100.0, 128.0, 100.0)
        val ceilingResult = SuitWeaponController.resolveSafeBlinkDestination(
            eyePos = Vec3(0.0, 126.62, 0.0),
            feetPos = Vec3(0.0, 125.0, 0.0),
            lookDir = Vec3(0.0, 1.0, 0.0),
            maxDist = 12.0,
            rayHitDistance = 0.38,
            minY = 0.0,
            maxY = 256.0,
            bboxWidth = 0.6,
            bboxHeight = 1.8,
            isWithinWorldBorder = { true },
            hasNoCollision = { box -> !box.intersects(bedrockCeiling) }
        )
        assertNull(ceilingResult, "Looking straight up at bedrock ceiling must NOT blink above it")

        // 2. Looking horizontally at a wall 5 blocks away -> lands safely in front of wall without colliding
        val wall = AABB(5.0, 60.0, -10.0, 6.0, 80.0, 10.0)
        val wallResult = SuitWeaponController.resolveSafeBlinkDestination(
            eyePos = Vec3(0.0, 65.62, 0.0),
            feetPos = Vec3(0.0, 64.0, 0.0),
            lookDir = Vec3(1.0, 0.0, 0.0),
            maxDist = 12.0,
            rayHitDistance = 5.0,
            minY = -64.0,
            maxY = 320.0,
            bboxWidth = 0.6,
            bboxHeight = 1.8,
            isWithinWorldBorder = { true },
            hasNoCollision = { box -> !box.intersects(wall) }
        )
        assertNotNull(wallResult)
        assertTrue(wallResult!!.x + 0.3 <= 5.0, "Player AABB must remain completely outside the wall (x=${wallResult.x})")
        assertEquals(64.0, wallResult.y, 1e-6)

        // 3. World border enforcement: border ends at x=3.0 -> blink must stop inside x <= 3.0 - halfWidth
        val borderResult = SuitWeaponController.resolveSafeBlinkDestination(
            eyePos = Vec3(0.0, 65.62, 0.0),
            feetPos = Vec3(0.0, 64.0, 0.0),
            lookDir = Vec3(1.0, 0.0, 0.0),
            maxDist = 12.0,
            rayHitDistance = 12.0,
            minY = -64.0,
            maxY = 320.0,
            bboxWidth = 0.6,
            bboxHeight = 1.8,
            isWithinWorldBorder = { box -> box.maxX <= 3.0 && box.minX >= -3.0 },
            hasNoCollision = { true }
        )
        assertNotNull(borderResult)
        assertTrue(borderResult!!.x + 0.3 <= 3.0, "Player AABB must stay strictly inside world border")

        // 4. Spectator / dead players cannot operate suit
        assertTrue(SuitFlightController.canOperateAsPlayer(isSpectator = false, isAlive = true, isDeadOrDying = false))
        assertFalse(SuitFlightController.canOperateAsPlayer(isSpectator = true, isAlive = true, isDeadOrDying = false))
        assertFalse(SuitFlightController.canOperateAsPlayer(isSpectator = false, isAlive = false, isDeadOrDying = false))
        assertFalse(SuitFlightController.canOperateAsPlayer(isSpectator = false, isAlive = true, isDeadOrDying = true))
    }
}
