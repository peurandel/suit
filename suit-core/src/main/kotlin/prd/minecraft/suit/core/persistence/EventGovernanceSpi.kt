package prd.minecraft.suit.core.persistence

import java.util.UUID

/**
 * Cross-module SPI for `:suit-mothership` public treasury (`mothership V3`, `REQ-EVT-001`).
 */
interface MothershipTreasuryPort {
    suspend fun balance(): Long

    suspend fun deposit(
        sourceTag: String,
        amount: Long,
        actorUuid: UUID? = null,
        referenceId: UUID? = null,
        reason: String
    ): Long

    suspend fun escrowForEvent(
        amount: Long,
        actorUuid: UUID,
        eventId: UUID,
        reason: String
    ): Boolean

    suspend fun refundFromEvent(
        amount: Long,
        eventId: UUID,
        reason: String
    ): Long
}

data class CampaignSettlementSummary(
    val eventId: UUID,
    val settledContracts: Int,
    val totalPaidCoins: Long,
    val totalRefundCoins: Long
)

/**
 * Cross-module SPI for `:suit-news-quest` campaign archetypes (`news_quest V3`, `REQ-EVT-003`).
 */
interface EventQuestCampaignPort {
    suspend fun activateEventCampaigns(eventId: UUID): Int

    suspend fun settleEventCampaigns(eventId: UUID): CampaignSettlementSummary
}
