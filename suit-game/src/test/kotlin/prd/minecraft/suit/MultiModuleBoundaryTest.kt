package prd.minecraft.suit

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import prd.minecraft.suit.combat.CombatBallisticsModule
import prd.minecraft.suit.core.CoreDesignModule
import prd.minecraft.suit.social.SocialModule
import prd.minecraft.suit.zone.ZoneProtectionModule

class MultiModuleBoundaryTest {
    @Test
    fun `ADR-014 suit-game resolves all four platform foundation modules in DAG order`() {
        assertEquals("suit-core-design", CoreDesignModule.MODULE_ID)
        assertEquals("suit-social", SocialModule.MODULE_ID)
        assertEquals("suit-zone-protection", ZoneProtectionModule.MODULE_ID)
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
