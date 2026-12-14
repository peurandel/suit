package prd.minecraft.suit.newsquest

import java.time.Instant
import java.util.UUID

enum class QuestIssuerType {
    FIXED_NPC,
    FACTORY_AI,
    GUILD,
    PLAYER
}

enum class QuestObjectiveType {
    DELIVERY,
    MINING,
    COORDINATE_REACH,
    KILL,
    RESEARCH_CONTRIBUTION
}

enum class QuestContractStatus {
    OPEN,
    LOCKED_STAGE,
    COMPLETED,
    CANCELLED,
    EXPIRED
}

enum class QuestClaimStatus {
    ACTIVE,
    PAID,
    ABANDONED
}

data class QuestContractRecord(
    val contractId: UUID,
    val contractKey: String?,
    val issuerType: QuestIssuerType,
    val issuerUuid: UUID?,
    val title: String,
    val objectiveType: QuestObjectiveType,
    val objectiveTarget: String,
    val targetAmount: Long,
    val rewardCoins: Long,
    val escrowedCoins: Long,
    val remainingEscrowCoins: Long,
    val maxCompletions: Int,
    val completedCount: Int,
    val perAccountLimit: Int,
    val status: QuestContractStatus,
    val expiresAt: Instant?,
    val idempotencyKey: UUID?,
    val createdAt: Instant,
    val updatedAt: Instant,
    val campaignMode: CampaignMode = CampaignMode.INDIVIDUAL
)

data class QuestClaimRecord(
    val claimId: UUID,
    val contractId: UUID,
    val claimerUuid: UUID,
    val progressAmount: Long,
    val status: QuestClaimStatus,
    val payoutCoins: Long,
    val claimedAt: Instant,
    val paidAt: Instant?
)

data class QuestProgressOutcome(
    val claim: QuestClaimRecord,
    val contract: QuestContractRecord,
    val settledNow: Boolean
)

data class ActivePlayerQuest(
    val claim: QuestClaimRecord,
    val contract: QuestContractRecord
)

data class QuestCancelOutcome(
    val contract: QuestContractRecord,
    val refundedCoins: Long
)

data class QuestActionResult<T>(
    val success: Boolean,
    val data: T? = null,
    val message: String = ""
) {
    companion object {
        fun <T> ok(data: T, message: String = ""): QuestActionResult<T> = QuestActionResult(true, data, message)
        fun <T> fail(message: String): QuestActionResult<T> = QuestActionResult(false, null, message)
    }
}
