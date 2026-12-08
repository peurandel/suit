package prd.minecraft.suit.vessel

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import prd.minecraft.suit.core.CoreModuleBootstrap
import prd.minecraft.suit.social.SocialModule
import prd.minecraft.suit.zone.ZoneProtectionModule

class VesselCoreModuleTest {
    @Test
    fun `suit-vessel-core depends on suit-core, suit-social, and suit-zone`() {
        assertEquals("suit-vessel-core", VesselCoreModule.MODULE_ID)
        assertEquals(
            listOf(CoreModuleBootstrap.MODULE_ID, SocialModule.MODULE_ID, ZoneProtectionModule.MODULE_ID),
            VesselCoreModule.requiredModules
        )
    }
}
