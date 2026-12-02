package prd.minecraft.suit

import kotlinx.coroutines.isActive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class SuitBootstrapTest {
    @Test
    fun `Suit exposes expected mod id and active IO scope`() {
        assertEquals("suit", Suit.MOD_ID)
        assertTrue(Suit.ioScope.isActive)
    }
}

