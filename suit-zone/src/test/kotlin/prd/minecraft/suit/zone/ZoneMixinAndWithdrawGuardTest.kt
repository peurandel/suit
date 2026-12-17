package prd.minecraft.suit.zone

import net.minecraft.world.inventory.ContainerInput
import net.minecraft.world.item.ArmorStandItem
import net.minecraft.world.item.BlockItem
import net.minecraft.world.item.BoatItem
import net.minecraft.world.item.BoneMealItem
import net.minecraft.world.item.BrushItem
import net.minecraft.world.item.BucketItem
import net.minecraft.world.item.EndCrystalItem
import net.minecraft.world.item.FireChargeItem
import net.minecraft.world.item.FlintAndSteelItem
import net.minecraft.world.item.HangingEntityItem
import net.minecraft.world.item.Item
import net.minecraft.world.item.MinecartItem
import net.minecraft.world.item.ShearsItem
import net.minecraft.world.item.SpawnEggItem
import net.minecraft.world.item.WindChargeItem
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import prd.minecraft.suit.core.combat.CombatTagTracker
import prd.minecraft.suit.zone.command.ZoneCommand
import prd.minecraft.suit.zone.world.ZoneEnforcementController
import prd.minecraft.suit.zone.world.ZoneWithdrawOnlyGuard
import prd.minecraft.suit.zone.ZonePermission
import java.time.Instant

class ZoneMixinAndWithdrawGuardTest {

    @Test
    fun `INV-ZONE-005 ZoneWithdrawOnlyGuard permits container withdrawal only and blocks all deposit paths`() {
        // PICKUP on container slot: allowed ONLY when cursor is empty (taking items OUT)
        assertTrue(ZoneWithdrawOnlyGuard.isClickAllowed(ContainerInput.PICKUP, isContainerSlot = true, isCarriedNonEmpty = false))
        assertFalse(ZoneWithdrawOnlyGuard.isClickAllowed(ContainerInput.PICKUP, isContainerSlot = true, isCarriedNonEmpty = true))
        // PICKUP on player's own inventory slot: always allowed (placing withdrawn items into own inventory)
        assertTrue(ZoneWithdrawOnlyGuard.isClickAllowed(ContainerInput.PICKUP, isContainerSlot = false, isCarriedNonEmpty = true))
        assertTrue(ZoneWithdrawOnlyGuard.isClickAllowed(ContainerInput.PICKUP, isContainerSlot = false, isCarriedNonEmpty = false))

        // QUICK_MOVE (Shift-click): allowed FROM container, DENIED from player inventory into container
        assertTrue(ZoneWithdrawOnlyGuard.isClickAllowed(ContainerInput.QUICK_MOVE, isContainerSlot = true, isCarriedNonEmpty = false))
        assertFalse(ZoneWithdrawOnlyGuard.isClickAllowed(ContainerInput.QUICK_MOVE, isContainerSlot = false, isCarriedNonEmpty = false))

        // SWAP (hotbar keys 1-9 / F): DENIED on container slots, allowed on own inventory
        assertFalse(ZoneWithdrawOnlyGuard.isClickAllowed(ContainerInput.SWAP, isContainerSlot = true, isCarriedNonEmpty = false))
        assertTrue(ZoneWithdrawOnlyGuard.isClickAllowed(ContainerInput.SWAP, isContainerSlot = false, isCarriedNonEmpty = false))

        // QUICK_CRAFT (drag): always DENIED during WITHDRAW_ONLY
        assertFalse(ZoneWithdrawOnlyGuard.isClickAllowed(ContainerInput.QUICK_CRAFT, isContainerSlot = true, isCarriedNonEmpty = true))
        assertFalse(ZoneWithdrawOnlyGuard.isClickAllowed(ContainerInput.QUICK_CRAFT, isContainerSlot = false, isCarriedNonEmpty = true))

        // THROW: allowed (never inserts into container)
        assertTrue(ZoneWithdrawOnlyGuard.isClickAllowed(ContainerInput.THROW, isContainerSlot = true, isCarriedNonEmpty = false))
    }

    @Test
    fun `INV-ZONE-002 empty-hand sneak never bypasses container access and WITHDRAW_ONLY expires strictly at graceEndsAt`() {
        // Sneaking with BOTH hands empty still opens containers in vanilla -> must NOT skip container check!
        assertFalse(
            ZoneWithdrawOnlyGuard.shouldSkipBlockUseWhenSneaking(
                isSecondaryUseActive = true,
                isMainHandEmpty = true,
                isOffHandEmpty = true
            )
        )
        // Sneaking with at least one non-empty hand skips block use (places block / uses item instead)
        assertTrue(
            ZoneWithdrawOnlyGuard.shouldSkipBlockUseWhenSneaking(
                isSecondaryUseActive = true,
                isMainHandEmpty = false,
                isOffHandEmpty = true
            )
        )
        assertTrue(
            ZoneWithdrawOnlyGuard.shouldSkipBlockUseWhenSneaking(
                isSecondaryUseActive = true,
                isMainHandEmpty = true,
                isOffHandEmpty = false
            )
        )
        assertFalse(
            ZoneWithdrawOnlyGuard.shouldSkipBlockUseWhenSneaking(
                isSecondaryUseActive = false,
                isMainHandEmpty = false,
                isOffHandEmpty = false
            )
        )

        val graceEnds = Instant.parse("2026-12-02T12:00:00Z")
        assertTrue(ZoneWithdrawOnlyGuard.isSessionActive(graceEnds, graceEnds.minusMillis(1)))
        assertFalse(ZoneWithdrawOnlyGuard.isSessionActive(graceEnds, graceEnds))
        assertFalse(ZoneWithdrawOnlyGuard.isSessionActive(graceEnds, graceEnds.plusSeconds(1)))
    }

    @Test
    fun `C-2 non-BlockItem world-modifying items are classified for evaluateBlockPlace enforcement and ACL mask parses cleanly`() {
        val protectedClasses = listOf(
            BlockItem::class.java,
            BucketItem::class.java,
            FlintAndSteelItem::class.java,
            FireChargeItem::class.java,
            EndCrystalItem::class.java,
            ArmorStandItem::class.java,
            HangingEntityItem::class.java,
            MinecartItem::class.java,
            BoatItem::class.java,
            BoneMealItem::class.java,
            SpawnEggItem::class.java,
            ShearsItem::class.java,
            BrushItem::class.java,
            WindChargeItem::class.java
        )
        for (cls in protectedClasses) {
            assertTrue(
                ZoneEnforcementController.isWorldModifyingItemClass(cls),
                "Expected ${cls.simpleName} to be classified as world-modifying"
            )
        }
        assertFalse(ZoneEnforcementController.isWorldModifyingItemClass(Item::class.java))

        assertEquals(
            ZonePermission.ENTRY.bit or ZonePermission.CONTAINER.bit,
            ZoneCommand.parsePermissionMask("entry,container")
        )
        assertEquals(ZonePermission.ALL_MASK, ZoneCommand.parsePermissionMask("ALL"))
        assertEquals(ZonePermission.BUILD.bit, ZoneCommand.parsePermissionMask("break"))
        assertEquals(0L, ZoneCommand.parsePermissionMask("none"))
        assertNull(ZoneCommand.parsePermissionMask("INVALID_PERM"))
        assertNull(ZoneCommand.parsePermissionMask(" , "))
    }

    @Test
    fun `INV-ZONE-001 all 20 zone protection Mixins are compiled and registered in suit mixins json`() {
        val mixinsJson = requireNotNull(this::class.java.classLoader.getResourceAsStream("suit-zone.mixins.json"))
            .bufferedReader().use { it.readText() }

        val expectedMixins = listOf(
            "ZonePistonMixin",
            "ZoneExplosionMixin",
            "ZoneFluidMixin",
            "ZoneLavaMixin",
            "ZoneFireMixin",
            "ZoneDispenserMixin",
            "ZoneHopperMixin",
            "ZoneMinecartHopperMixin",
            "ZoneProjectileMixin",
            "ZoneTeleportMixin",
            "ZoneChorusMixin",
            "ZoneRandomTeleportMixin",
            "ZoneDropperMixin",
            "ZoneCrafterMixin",
            "ZoneHorseInventoryMixin",
            "ZoneItemPickupMixin",
            "ZoneWitherGriefMixin",
            "ZoneFallingBlockMixin",
            "ZoneSpongeMixin",
            "ZoneWithdrawOnlyContainerMixin"
        )
        for (name in expectedMixins) {
            assertTrue(mixinsJson.contains("\"$name\""), "suit-zone.mixins.json must register $name")
            val clazz = Class.forName("prd.minecraft.suit.zone.mixin.$name")
            assertTrue(clazz.annotations.isNotEmpty() || clazz.declaredMethods.isNotEmpty(), "$name must load cleanly")
        }

        // Verify ZoneProjectileMixin injects at non-overridden Projectile.hitTargetOrDeflectSelf (C-1)
        // (@Inject uses RetentionPolicy.CLASS, so verify directly from compiled bytecode constant pool)
        val projBytes = requireNotNull(
            this::class.java.classLoader.getResourceAsStream("prd/minecraft/suit/zone/mixin/ZoneProjectileMixin.class")
        ).use { it.readBytes() }
        val projBytecodeText = String(projBytes, Charsets.ISO_8859_1)
        assertTrue(
            projBytecodeText.contains("hitTargetOrDeflectSelf"),
            "ZoneProjectileMixin bytecode must target Projectile.hitTargetOrDeflectSelf"
        )
    }

    @Test
    fun `C-3 PvE damage triggers armor-lock combat tag without triggering PvP safezone entry combat tag`() {
        val playerUuid = java.util.UUID.randomUUID()
        val nowMs = 1_000_000L
        try {
            // PvE / fall / mob damage -> triggers Suit armor-lock combat tag, NOT PvP zone entry tag!
            CombatTagTracker.recordCombatActivity(playerUuid, nowMs)
            assertTrue(CombatTagTracker.isCombatTagged(playerUuid, nowMs + 1_000L))
            assertFalse(CombatTagTracker.isPvpCombatTagged(playerUuid, nowMs + 1_000L))

            // Real PvP damage -> triggers BOTH armor-lock and PvP zone entry tag!
            CombatTagTracker.recordPvpCombatActivity(playerUuid, nowMs + 2_000L)
            assertTrue(CombatTagTracker.isCombatTagged(playerUuid, nowMs + 3_000L))
            assertTrue(CombatTagTracker.isPvpCombatTagged(playerUuid, nowMs + 3_000L))
        } finally {
            CombatTagTracker.clearPlayer(playerUuid)
        }
    }

    @Test
    fun `ZoneWithdrawOnlyGuard blocks powered shelves and deduplicates multi-block container positions`() {
        assertTrue(ZoneWithdrawOnlyGuard.isPoweredShelfBlockedInWithdrawOnly(isShelfBlock = true, isPowered = true))
        assertFalse(ZoneWithdrawOnlyGuard.isPoweredShelfBlockedInWithdrawOnly(isShelfBlock = true, isPowered = false))
        assertFalse(ZoneWithdrawOnlyGuard.isPoweredShelfBlockedInWithdrawOnly(isShelfBlock = false, isPowered = true))

        val p1 = net.minecraft.core.BlockPos(10, 64, 10)
        val p2 = net.minecraft.core.BlockPos(11, 64, 10)
        val p3 = net.minecraft.core.BlockPos(12, 64, 10)
        val collected = ZoneWithdrawOnlyGuard.collectContainerPositions(
            primary = p1,
            partner = p2,
            sideChainConnected = listOf(p2, p1, p3)
        )
        assertEquals(listOf(p1, p2, p3), collected)
    }

    @Test
    fun `INV-ZONE-002 UseBlockCallback cleanup helpers preserve open container sessions unless containerMenu is inventoryMenu`() {
        val playerUuid = java.util.UUID.randomUUID()
        val zoneId = java.util.UUID.randomUUID()
        val leaseId = java.util.UUID.randomUUID()
        val pos = net.minecraft.core.BlockPos(10, 64, 10)
        try {
            ZoneEnforcementController.trackOpenContainerSession(playerUuid, "minecraft:overworld", listOf(pos))
            ZoneEnforcementController.activateWithdrawOnlySession(
                playerUuid,
                ZoneEnforcementController.WithdrawOnlySession(
                    zoneId = zoneId,
                    leaseId = leaseId,
                    graceEndsAt = Instant.now().plusSeconds(60)
                )
            )

            // Non-inventory menu still open (forged UseItemOnPacket before ContainerClosePacket): must NOT clear
            ZoneEnforcementController.clearContainerSessionsIfInventoryMenu(playerUuid, isInventoryMenu = false)
            ZoneEnforcementController.clearWithdrawOnlyIfInventoryMenu(playerUuid, isInventoryMenu = false)
            assertTrue(ZoneEnforcementController.activeOpenContainerSession(playerUuid) != null)
            assertTrue(ZoneEnforcementController.activeWithdrawOnlySession(playerUuid) != null)

            // Returned to player inventoryMenu: clears both cleanly
            ZoneEnforcementController.clearContainerSessionsIfInventoryMenu(playerUuid, isInventoryMenu = true)
            assertNull(ZoneEnforcementController.activeOpenContainerSession(playerUuid))
            assertNull(ZoneEnforcementController.activeWithdrawOnlySession(playerUuid))
        } finally {
            ZoneEnforcementController.clearOpenContainerSessions(playerUuid)
        }
    }
}
