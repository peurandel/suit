package prd.minecraft.suit.social

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import prd.minecraft.suit.core.CoreModuleBootstrap

class SocialModuleTest {
    @Test
    fun `suit-social module depends only on suit-core`() {
        assertEquals("suit-social", SocialModule.MODULE_ID)
        assertEquals(listOf(CoreModuleBootstrap.MODULE_ID), SocialModule.requiredModules)
    }
}
