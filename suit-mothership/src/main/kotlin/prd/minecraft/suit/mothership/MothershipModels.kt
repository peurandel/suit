package prd.minecraft.suit.mothership

import prd.minecraft.suit.vessel.VesselClass
import prd.minecraft.suit.vessel.VesselOwnerType
import prd.minecraft.suit.vessel.VesselRecord
import java.time.Instant
import java.util.UUID

enum class CouncilProposalStatus {
    OPEN,
    PASSED,
    REJECTED,
    EXPIRED
}

enum class CouncilVoteChoice {
    YES,
    NO
}

data class CouncilProposalRecord(
    val proposalId: UUID,
    val title: String,
    val description: String,
    val proposerUuid: UUID,
    val status: CouncilProposalStatus,
    val quorumVotes: Int,
    val yesVotes: Int,
    val noVotes: Int,
    val closesAt: Instant,
    val createdAt: Instant,
    val finalizedAt: Instant?
)

enum class ShipyardOrderStatus {
    ORDERED,
    COMPLETED,
    CANCELLED
}

data class ShipyardOrderRecord(
    val orderId: UUID,
    val buyerUuid: UUID,
    val ownerType: VesselOwnerType,
    val ownerId: UUID,
    val vesselClass: VesselClass,
    val displayName: String,
    val hullTier: Int,
    val costCoins: Long,
    val status: ShipyardOrderStatus,
    val vesselUuid: UUID,
    val idempotencyKey: UUID?,
    val createdAt: Instant,
    val completedAt: Instant?
)

data class ShipyardCommissionResult(
    val order: ShipyardOrderRecord,
    val vessel: VesselRecord,
    val idempotentReplay: Boolean = false
)

data class MothershipActionResult<T>(
    val success: Boolean,
    val data: T? = null,
    val message: String = ""
) {
    companion object {
        fun <T> ok(data: T, message: String = ""): MothershipActionResult<T> = MothershipActionResult(true, data, message)
        fun <T> fail(message: String): MothershipActionResult<T> = MothershipActionResult(false, null, message)
    }
}
