package prd.minecraft.suit.core.persistence

import java.sql.Connection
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

    fun depositInConnection(
        conn: Connection,
        sourceTag: String,
        amount: Long,
        actorUuid: UUID? = null,
        referenceId: UUID? = null,
        reason: String
    ): Long

    suspend fun escrowForEvent(
        amount: Long,
        actorUuid: UUID?,
        eventId: UUID,
        reason: String
    ): Boolean

    fun escrowForEventInConnection(
        conn: Connection,
        amount: Long,
        actorUuid: UUID?,
        eventId: UUID,
        reason: String
    ): Boolean

    suspend fun refundFromEvent(
        amount: Long,
        eventId: UUID,
        reason: String
    ): Long

    fun refundFromEventInConnection(
        conn: Connection,
        amount: Long,
        eventId: UUID,
        reason: String
    ): Long

    /**
     * Acquires `FOR UPDATE` on `mothership_treasury('MAIN')` BEFORE any child-table lock
     * when updating treasury in the same transaction (Global lock DAG: `users -> mothership_treasury -> child tables`).
     */
    fun lockMainTreasuryInConnection(conn: Connection): Long = 0L
}

/**
 * Cross-module SPI implemented by `:suit-ops` so `:suit-news-quest` validates campaign escrow
 * against the parent event's real reserved budget (`INV-CONS-001`, `INV-EVT-001`).
 */
interface EventEscrowBudgetPort {
    suspend fun escrowedBudgetForEvent(eventId: UUID): Long?

    fun isEventActiveForCampaignInConnection(conn: Connection, eventId: UUID): Boolean = true
}

data class CampaignSettlementSummary(
    val eventId: UUID,
    val settledContracts: Int,
    val totalPaidCoins: Long,
    val totalRefundCoins: Long,
    val cumulativeEventPaidCoins: Long = totalPaidCoins
)

/**
 * Cross-module SPI for `:suit-news-quest` campaign archetypes (`news_quest V3`, `REQ-EVT-003`).
 */
interface EventQuestCampaignPort {
    suspend fun activateEventCampaigns(eventId: UUID): Int

    suspend fun settleEventCampaigns(eventId: UUID): CampaignSettlementSummary

    fun cancelEventCampaignsInConnection(conn: Connection, eventId: UUID): Int = 0
}
