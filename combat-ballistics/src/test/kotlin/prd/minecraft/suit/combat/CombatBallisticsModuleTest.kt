package prd.minecraft.suit.combat

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import prd.minecraft.suit.core.CoreDesignModule
import prd.minecraft.suit.social.SocialModule
import prd.minecraft.suit.zone.ZoneProtectionModule

class CombatBallisticsModuleTest {
    @Test
    fun `combat-ballistics module depends on core-design, social, and zone-protection`() {
        assertEquals("suit-combat-ballistics", CombatBallisticsModule.MODULE_ID)
        assertEquals(
            listOf(
                CoreDesignModule.MODULE_ID,
                SocialModule.MODULE_ID,
                ZoneProtectionModule.MODULE_ID
            ),
            CombatBallisticsModule.requiredModules
        )
    }
}
