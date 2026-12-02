package prd.minecraft.suit.zone

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import prd.minecraft.suit.core.CoreDesignModule
import prd.minecraft.suit.social.SocialModule

class ZoneProtectionModuleTest {
    @Test
    fun `zone-protection module depends on core-design and social`() {
        assertEquals("suit-zone-protection", ZoneProtectionModule.MODULE_ID)
        assertEquals(
            listOf(CoreDesignModule.MODULE_ID, SocialModule.MODULE_ID),
            ZoneProtectionModule.requiredModules
        )
    }
}
