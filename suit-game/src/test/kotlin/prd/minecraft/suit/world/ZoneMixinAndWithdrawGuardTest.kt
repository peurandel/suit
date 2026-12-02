package prd.minecraft.suit.world

import net.minecraft.world.inventory.ContainerInput
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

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
    fun `INV-ZONE-001 all 9 zone protection Mixins are compiled and registered in suit mixins json`() {
        val mixinsJson = requireNotNull(this::class.java.classLoader.getResourceAsStream("suit.mixins.json"))
            .bufferedReader().use { it.readText() }

        val expectedMixins = listOf(
            "ZonePistonMixin",
            "ZoneExplosionMixin",
            "ZoneFluidMixin",
            "ZoneFireMixin",
            "ZoneHopperMixin",
            "ZoneProjectileMixin",
            "ZoneTeleportMixin",
            "ZoneChorusMixin",
            "ZoneWithdrawOnlyContainerMixin"
        )
        for (name in expectedMixins) {
            assertTrue(mixinsJson.contains("\"$name\""), "suit.mixins.json must register $name")
            val clazz = Class.forName("prd.minecraft.suit.mixin.$name")
            assertTrue(clazz.annotations.isNotEmpty() || clazz.declaredMethods.isNotEmpty(), "$name must load cleanly")
        }
    }
}
