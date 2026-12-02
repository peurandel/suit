package prd.minecraft.suit.social

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import prd.minecraft.suit.core.CoreDesignModule

class SocialModuleTest {
    @Test
    fun `social module depends only on core-design`() {
        assertEquals("suit-social", SocialModule.MODULE_ID)
        assertEquals(listOf(CoreDesignModule.MODULE_ID), SocialModule.requiredModules)
    }
}
