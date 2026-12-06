package prd.minecraft.suit.zone

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import prd.minecraft.suit.core.CoreModuleBootstrap
import prd.minecraft.suit.social.SocialModule

class ZoneProtectionModuleTest {
    @Test
    fun `suit-zone module depends on suit-core and suit-social`() {
        assertEquals("suit-zone", ZoneProtectionModule.MODULE_ID)
        assertEquals(
            listOf(CoreModuleBootstrap.MODULE_ID, SocialModule.MODULE_ID),
            ZoneProtectionModule.requiredModules
        )
    }

    @Test
    fun `ZoneRuntime registers zone-protection disband cleanup at priority 100 after default validators`() {
        assertEquals("zone-protection", ZoneRuntime.ZONE_DISBAND_HOOK_KEY)
        assertEquals(100, ZoneRuntime.ZONE_DISBAND_HOOK_PRIORITY)
    }
}
