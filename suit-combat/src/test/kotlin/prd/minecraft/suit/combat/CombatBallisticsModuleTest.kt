package prd.minecraft.suit.combat

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import prd.minecraft.suit.core.CoreModuleBootstrap
import prd.minecraft.suit.social.SocialModule
import prd.minecraft.suit.zone.ZoneProtectionModule

class CombatBallisticsModuleTest {
    @Test
    fun `suit-combat module depends on suit-core, suit-social, and suit-zone`() {
        assertEquals("suit-combat", CombatBallisticsModule.MODULE_ID)
        assertEquals(
            listOf(
                CoreModuleBootstrap.MODULE_ID,
                SocialModule.MODULE_ID,
                ZoneProtectionModule.MODULE_ID
            ),
            CombatBallisticsModule.requiredModules
        )
    }
}
