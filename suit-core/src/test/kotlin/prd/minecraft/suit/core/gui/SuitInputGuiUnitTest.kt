package prd.minecraft.suit.core.gui

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class SuitInputGuiUnitTest {

    @Test
    fun `parseTextInput handles empty cancel, max length, and control character rejection`() {
        assertEquals(SuitInputParseResult.Cancelled, SuitInputGui.parseTextInput("", 16))
        assertEquals(SuitInputParseResult.Cancelled, SuitInputGui.parseTextInput("   ", 16))
        assertEquals(
            SuitInputParseResult.Value("기동형 슈트"),
            SuitInputGui.parseTextInput("  기동형 슈트  ", 16)
        )
        assertTrue(SuitInputGui.parseTextInput("12345678901234567", 16) is SuitInputParseResult.Invalid)
        assertTrue(SuitInputGui.parseTextInput("bad§color", 16) is SuitInputParseResult.Invalid)
        assertTrue(SuitInputGui.parseTextInput("bad\u0000null", 16) is SuitInputParseResult.Invalid)
        assertTrue(SuitInputGui.parseTextInput("bad\u007Fdel", 16) is SuitInputParseResult.Invalid)
        assertTrue(SuitInputGui.parseTextInput("bad\u202Ebidi", 16) is SuitInputParseResult.Invalid)
        assertTrue(SuitInputGui.parseTextInput("bad\u200Bzw", 16) is SuitInputParseResult.Invalid)
    }

    @Test
    fun `SuitSignCloseTracker distinguishes sgui submit-then-remove from unsubmitted cancel`() {
        val submitTracker = SuitSignCloseTracker()
        submitTracker.markSignUpdateReceived()
        assertFalse(submitTracker.tryConsumeRemovedAsCancel(), "onRemoved after submit must not fire onCancel")
        assertTrue(submitTracker.tryConsumeManualClose(), "onManualClose after submit must settle once")
        assertFalse(submitTracker.tryConsumeManualClose(), "duplicate close must be idempotent")

        val cancelTracker = SuitSignCloseTracker()
        assertTrue(cancelTracker.tryConsumeRemovedAsCancel(), "unsubmitted onRemoved must fire onCancel once")
        assertFalse(cancelTracker.tryConsumeManualClose(), "subsequent onManualClose must not double-fire")
    }

    @Test
    fun `parsePositiveInt enforces bounds, commas, overflow, and blank cancellation`() {
        assertEquals(SuitInputParseResult.Cancelled, SuitInputGui.parsePositiveInt(" ", "수량", 1, 2304))
        assertEquals(SuitInputParseResult.Value(128), SuitInputGui.parsePositiveInt("128", "수량", 1, 2304))
        assertEquals(SuitInputParseResult.Value(1024), SuitInputGui.parsePositiveInt(" 1,024 ", "수량", 1, 2304))
        assertTrue(SuitInputGui.parsePositiveInt("0", "수량", 1, 2304) is SuitInputParseResult.Invalid)
        assertTrue(SuitInputGui.parsePositiveInt("-5", "수량", 1, 2304) is SuitInputParseResult.Invalid)
        assertTrue(SuitInputGui.parsePositiveInt("2305", "수량", 1, 2304) is SuitInputParseResult.Invalid)
        assertTrue(SuitInputGui.parsePositiveInt("999999999999", "수량", 1, 2304) is SuitInputParseResult.Invalid)
        assertTrue(SuitInputGui.parsePositiveInt("abc", "수량", 1, 2304) is SuitInputParseResult.Invalid)
    }

    @Test
    fun `parsePositiveLong enforces positive long bounds and rejects non-numeric input`() {
        assertEquals(SuitInputParseResult.Cancelled, SuitInputGui.parsePositiveLong("", "단가"))
        assertEquals(SuitInputParseResult.Value(150_000L), SuitInputGui.parsePositiveLong("150,000", "단가", 1L, 1_000_000L))
        assertTrue(SuitInputGui.parsePositiveLong("0", "단가", 1L, 1_000_000L) is SuitInputParseResult.Invalid)
        assertTrue(SuitInputGui.parsePositiveLong("1000001", "단가", 1L, 1_000_000L) is SuitInputParseResult.Invalid)
        assertTrue(SuitInputGui.parsePositiveLong("12.5", "단가", 1L, 1_000_000L) is SuitInputParseResult.Invalid)
    }

    @Test
    fun `INV-THR-002 and INV-THR-003 dispatchValidatedCallback blocks disconnected or shutting down sessions`() {
        var invoked = false
        assertFalse(SuitInputGui.dispatchValidatedCallback(isLive = false, isShuttingDown = false) { invoked = true })
        assertFalse(SuitInputGui.dispatchValidatedCallback(isLive = true, isShuttingDown = true) { invoked = true })
        assertFalse(invoked)

        assertTrue(SuitInputGui.dispatchValidatedCallback(isLive = true, isShuttingDown = false) { invoked = true })
        assertTrue(invoked)
    }
}
