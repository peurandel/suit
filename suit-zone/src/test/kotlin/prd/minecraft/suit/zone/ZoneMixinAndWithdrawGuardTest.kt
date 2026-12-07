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
    fun `converted zone Mixins use WrapOperation instead of Redirect and hopper Mixins enforce priority 500`() {
        val wrappedMixins = listOf(
            "ZoneExplosionMixin",
            "ZoneFallingBlockMixin",
            "ZoneLavaMixin",
            "ZoneWitherGriefMixin"
        )
        for (name in wrappedMixins) {
            val clazz = Class.forName("prd.minecraft.suit.zone.mixin.$name")
            val wrapAnnotations = clazz.declaredMethods.mapNotNull {
                it.getAnnotation(com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation::class.java)
            }
            assertTrue(wrapAnnotations.isNotEmpty(), "$name must declare @WrapOperation")
            if (name == "ZoneLavaMixin") {
                assertEquals(2, wrapAnnotations.single().require, "ZoneLavaMixin must require both randomTick call sites")
            }
            val bytes = requireNotNull(
                this::class.java.classLoader.getResourceAsStream("prd/minecraft/suit/zone/mixin/$name.class")
            ).use { it.readBytes() }
            val text = String(bytes, Charsets.ISO_8859_1)
            assertFalse(
                text.contains("org/spongepowered/asm/mixin/injection/Redirect"),
                "$name must not retain @Redirect"
            )
        }

        // CONSTANT_Integer(500) = tag 0x03 + big-endian 0x000001F4 in compiled class constant pool
        val priority500Constant = byteArrayOf(0x03, 0x00, 0x00, 0x01, 0xF4.toByte())
        for (hopperMixin in listOf("ZoneHopperMixin", "ZoneMinecartHopperMixin")) {
            val bytes = requireNotNull(
                this::class.java.classLoader.getResourceAsStream("prd/minecraft/suit/zone/mixin/$hopperMixin.class")
            ).use { it.readBytes() }
            val text = String(bytes, Charsets.ISO_8859_1)
            assertTrue(text.contains("priority"), "$hopperMixin must declare explicit Mixin priority")
            assertTrue(
                containsBytes(bytes, priority500Constant),
                "$hopperMixin must encode priority = 500 in Mixin annotation"
            )
        }
    }

    @Test
    fun `ops zone state and shield config require non-blank reason and user zone retains create subzone delete`() {
        net.minecraft.SharedConstants.tryDetectVersion()
        net.minecraft.server.Bootstrap.bootStrap()
        val dispatcher = com.mojang.brigadier.CommandDispatcher<net.minecraft.commands.CommandSourceStack>()
        val consoleSrc = net.minecraft.commands.CommandSourceStack::class.java
            .getConstructor(
                net.minecraft.commands.CommandSource::class.java,
                net.minecraft.world.phys.Vec3::class.java,
                net.minecraft.world.phys.Vec2::class.java,
                net.minecraft.server.level.ServerLevel::class.java,
                net.minecraft.server.permissions.PermissionSet::class.java,
                net.minecraft.network.chat.Component::class.java,
                net.minecraft.server.MinecraftServer::class.java
            )
            .newInstance(
                net.minecraft.commands.CommandSource.NULL,
                net.minecraft.world.phys.Vec3.ZERO,
                net.minecraft.world.phys.Vec2.ZERO,
                null,
                net.minecraft.server.permissions.PermissionSet.ALL_PERMISSIONS,
                net.minecraft.network.chat.Component.literal("Server"),
                null
            )

        prd.minecraft.suit.core.command.SuitCommandRegistry.beginRegistration()
        try {
            ZoneCommand.register(dispatcher)
            prd.minecraft.suit.core.command.SuitCommandRegistry.flushRoots(dispatcher, prodMode = true, devEnvValue = null)

            val zoneRoot = dispatcher.root.getChild("zone")
            assertTrue(zoneRoot.getChild("create") != null)
            assertTrue(zoneRoot.getChild("subzone") != null)
            assertTrue(zoneRoot.getChild("delete") != null)

            // /ops zone state requires <key> <state> <stateReason> <minutes> <reason>
            val missingStateReason = dispatcher.parse("ops zone state hub BREACHED ADMIN_OVERRIDE 10", consoleSrc)
            assertNull(missingStateReason.context.command, "/ops zone state must reject omitted audit reason")
            val validState = dispatcher.parse("ops zone state hub BREACHED ADMIN_OVERRIDE 10 siege drill", consoleSrc)
            assertTrue(validState.context.command != null && validState.exceptions.isEmpty())

            // /ops zone shield config requires <key> <maxHp> <invulnerable> <reason>
            val missingShieldReason = dispatcher.parse("ops zone shield config hub 50000 false", consoleSrc)
            assertNull(missingShieldReason.context.command, "/ops zone shield config must reject omitted audit reason")
            val validShield = dispatcher.parse("ops zone shield config hub 50000 false cataclysm test", consoleSrc)
            assertTrue(validShield.context.command != null && validShield.exceptions.isEmpty())
        } finally {
            prd.minecraft.suit.core.command.SuitCommandRegistry.beginRegistration()
        }
    }

    private fun containsBytes(haystack: ByteArray, needle: ByteArray): Boolean {
        if (needle.isEmpty() || haystack.size < needle.size) return false
        outer@ for (i in 0..(haystack.size - needle.size)) {
            for (j in needle.indices) {
                if (haystack[i + j] != needle[j]) continue@outer
            }
            return true
        }
        return false
    }
}
