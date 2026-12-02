package prd.minecraft.suit.core

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class CoreDesignModuleTest {
    @Test
    fun `core-design module exposes expected module id`() {
        assertEquals("suit-core-design", CoreDesignModule.MODULE_ID)
    }
}
