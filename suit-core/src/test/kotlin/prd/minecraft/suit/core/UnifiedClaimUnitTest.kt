package prd.minecraft.suit.core

import kotlinx.coroutines.runBlocking
import net.minecraft.server.level.ServerPlayer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import prd.minecraft.suit.core.command.SuitClaimCommand
import prd.minecraft.suit.core.module.CapabilityRegistry
import prd.minecraft.suit.core.module.registerCapability
import prd.minecraft.suit.core.persistence.OpsCircuitBreakerGate
import prd.minecraft.suit.core.persistence.UnifiedClaimPort
import prd.minecraft.suit.core.persistence.UnifiedClaimSummary
import prd.minecraft.suit.database.DatabaseHandle
import java.util.UUID

class UnifiedClaimUnitTest {

    @Test
    fun `OpsCircuitBreakerGate exposes all 7 gates including GATE_AUCTION_TRADING`() {
        assertEquals(7, OpsCircuitBreakerGate.ALL_GATES.size)
        assertTrue(OpsCircuitBreakerGate.GATE_AUCTION_TRADING in OpsCircuitBreakerGate.ALL_GATES)
    }

    @Test
    fun `UnifiedClaimCommand safely handles empty and multi-domain summaries without mutating stale counts`() = runBlocking {
        val emptyCaps = CapabilityRegistry()
        val emptyTotals = SuitClaimCommand.aggregatePortSummaries(emptyCaps) {
            error("Should not be called when empty")
        }
        assertEquals(0, emptyTotals.entries.size)
        assertEquals(0, emptyTotals.totalAvailableItems)
        assertEquals(0L, emptyTotals.totalAvailableCoins)
        assertEquals(0, emptyTotals.totalStaleDelivering)

        val caps = CapabilityRegistry()
        caps.registerCapability<UnifiedClaimPort>(object : UnifiedClaimPort {
            override val domainId: String = "bazaar"
            override val displayName: String = "바자"
            override val order: Int = 10
            override suspend fun summarize(handle: DatabaseHandle, playerUuid: UUID): UnifiedClaimSummary =
                UnifiedClaimSummary("bazaar", "바자", availableItemCount = 3, availableCoinAmount = 5_000L, staleDeliveringCount = 1)

            override fun triggerClaim(player: ServerPlayer, onComplete: () -> Unit) {}
        })
        caps.registerCapability<UnifiedClaimPort>(object : UnifiedClaimPort {
            override val domainId: String = "auction"
            override val displayName: String = "경매장"
            override val order: Int = 20
            override suspend fun summarize(handle: DatabaseHandle, playerUuid: UUID): UnifiedClaimSummary =
                UnifiedClaimSummary("auction", "경매장", availableItemCount = 2, availableCoinAmount = 12_500L, staleDeliveringCount = 2)

            override fun triggerClaim(player: ServerPlayer, onComplete: () -> Unit) {}
        })
        caps.registerCapability<UnifiedClaimPort>(object : UnifiedClaimPort {
            override val domainId: String = "broken"
            override val displayName: String = "고장 도메인"
            override val order: Int = 30
            override suspend fun summarize(handle: DatabaseHandle, playerUuid: UUID): UnifiedClaimSummary {
                throw IllegalStateException("simulated failure")
            }

            override fun triggerClaim(player: ServerPlayer, onComplete: () -> Unit) {}
        })

        val totals = SuitClaimCommand.aggregatePortSummaries(caps) { port ->
            when (port.domainId) {
                "bazaar" -> UnifiedClaimSummary("bazaar", "바자", availableItemCount = 3, availableCoinAmount = 5_000L, staleDeliveringCount = 1)
                "auction" -> UnifiedClaimSummary("auction", "경매장", availableItemCount = 2, availableCoinAmount = 12_500L, staleDeliveringCount = 2)
                else -> throw IllegalStateException("simulated failure")
            }
        }
        assertEquals(3, totals.entries.size)
        assertEquals(listOf("bazaar", "auction", "broken"), totals.entries.map { it.first.domainId })
        assertEquals(5, totals.totalAvailableItems)
        assertEquals(17_500L, totals.totalAvailableCoins)
        assertEquals(3, totals.totalStaleDelivering)
    }
}
