package prd.minecraft.suit.core.event

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class VanillaRuntimePolicyGuardUnitTest {

    @Test
    fun `villager guard blocks normal players and allows admins, name tags, spawn eggs, or toggle off`() {
        assertTrue(VanillaRuntimePolicyGuard.shouldBlockVillagerInteraction(blockEnabled = true, isAdmin = false, isNameTagOrSpawnEgg = false))
        assertFalse(VanillaRuntimePolicyGuard.shouldBlockVillagerInteraction(blockEnabled = false, isAdmin = false, isNameTagOrSpawnEgg = false))
        assertFalse(VanillaRuntimePolicyGuard.shouldBlockVillagerInteraction(blockEnabled = true, isAdmin = true, isNameTagOrSpawnEgg = false))
        assertFalse(VanillaRuntimePolicyGuard.shouldBlockVillagerInteraction(blockEnabled = true, isAdmin = false, isNameTagOrSpawnEgg = true))
    }

    @Test
    fun `portal guard blocks obsidian ignition and end frame activation when enabled for non-admins`() {
        assertNotNull(
            VanillaRuntimePolicyGuard.portalBlockReason(
                blockNether = true,
                blockEnd = true,
                isAdmin = false,
                isNetherIgnitionOnObsidian = true,
                isEnderEyeOnPortalFrame = false
            )
        )
        assertNotNull(
            VanillaRuntimePolicyGuard.portalBlockReason(
                blockNether = true,
                blockEnd = true,
                isAdmin = false,
                isNetherIgnitionOnObsidian = false,
                isEnderEyeOnPortalFrame = true
            )
        )
        assertNull(
            VanillaRuntimePolicyGuard.portalBlockReason(
                blockNether = true,
                blockEnd = true,
                isAdmin = true,
                isNetherIgnitionOnObsidian = true,
                isEnderEyeOnPortalFrame = true
            )
        )
        assertNull(
            VanillaRuntimePolicyGuard.portalBlockReason(
                blockNether = false,
                blockEnd = false,
                isAdmin = false,
                isNetherIgnitionOnObsidian = true,
                isEnderEyeOnPortalFrame = true
            )
        )
    }

    @Test
    fun `dimension bounce guard only redirects non-admins from disabled nether or end`() {
        assertNotNull(VanillaRuntimePolicyGuard.blockedDimensionMessage(true, true, false, "minecraft:the_nether"))
        assertNotNull(VanillaRuntimePolicyGuard.blockedDimensionMessage(true, true, false, "minecraft:the_end"))
        assertNull(VanillaRuntimePolicyGuard.blockedDimensionMessage(true, true, false, "minecraft:overworld"))
        assertNull(VanillaRuntimePolicyGuard.blockedDimensionMessage(false, true, false, "minecraft:the_nether"))
        assertNull(VanillaRuntimePolicyGuard.blockedDimensionMessage(true, false, false, "minecraft:the_end"))
        assertNull(VanillaRuntimePolicyGuard.blockedDimensionMessage(true, true, true, "minecraft:the_nether"))
        assertEquals(
            VanillaRuntimePolicyGuard.blockedDimensionMessage(true, true, false, "minecraft:the_nether"),
            VanillaRuntimePolicyGuard.portalBlockReason(true, true, false, isNetherIgnitionOnObsidian = true, isEnderEyeOnPortalFrame = false)
        )
    }
}
