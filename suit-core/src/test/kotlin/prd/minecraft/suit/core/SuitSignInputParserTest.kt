package prd.minecraft.suit.core

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import prd.minecraft.suit.core.gui.SuitSignInputGui

class SuitSignInputParserTest {

    @Test
    fun `parseIntInput accepts plain and comma-separated values within bounds`() {
        assertEquals(256, SuitSignInputGui.parseIntInput("256").getOrThrow())
        assertEquals(1280, SuitSignInputGui.parseIntInput(" 1,280 ").getOrThrow())
        assertEquals(64, SuitSignInputGui.parseIntInput("64", min = 1, max = 64).getOrThrow())
    }

    @Test
    fun `parseIntInput rejects blank, non-numeric, out-of-range, and overflow inputs`() {
        assertTrue(SuitSignInputGui.parseIntInput("   ").isFailure)
        assertTrue(SuitSignInputGui.parseIntInput("abc").isFailure)
        assertTrue(SuitSignInputGui.parseIntInput("0", min = 1).isFailure)
        assertTrue(SuitSignInputGui.parseIntInput("-10", min = 1).isFailure)
        assertTrue(SuitSignInputGui.parseIntInput("257", min = 1, max = 256).isFailure)
        assertTrue(SuitSignInputGui.parseIntInput("99999999999999").isFailure)
    }

    @Test
    fun `parseLongInput enforces range and parses large coin values`() {
        assertEquals(5_000_000_000L, SuitSignInputGui.parseLongInput("5,000,000,000").getOrThrow())
        assertTrue(SuitSignInputGui.parseLongInput("0", min = 1L).isFailure)
        assertTrue(SuitSignInputGui.parseLongInput("99999999999999999999999").isFailure)
    }

    @Test
    fun `sanitizeTextInput strips control chars trims and bounds length`() {
        assertNull(SuitSignInputGui.sanitizeTextInput("   \u0000\t "))
        assertEquals("철 주괴", SuitSignInputGui.sanitizeTextInput("  철 주괴\u0007 ").orEmpty())
        assertEquals("abcde", SuitSignInputGui.sanitizeTextInput("abcdefghij", maxLength = 5))
    }
}
