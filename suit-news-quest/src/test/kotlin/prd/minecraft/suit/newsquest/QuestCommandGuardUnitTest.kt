package prd.minecraft.suit.newsquest

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class QuestCommandGuardUnitTest {

    @Test
    fun `canAcceptDeliveryNow rejects shutdown or inactive ioScope`() {
        assertTrue(QuestCommand.canAcceptDeliveryNow(isShuttingDown = false, ioScopeActive = true))
        assertFalse(QuestCommand.canAcceptDeliveryNow(isShuttingDown = true, ioScopeActive = true))
        assertFalse(QuestCommand.canAcceptDeliveryNow(isShuttingDown = false, ioScopeActive = false))
        assertFalse(QuestCommand.canAcceptDeliveryNow(isShuttingDown = true, ioScopeActive = false))
    }
}
