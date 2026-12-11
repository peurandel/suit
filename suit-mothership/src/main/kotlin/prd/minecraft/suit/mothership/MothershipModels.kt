package prd.minecraft.suit.mothership

import prd.minecraft.suit.vessel.VesselClass
import prd.minecraft.suit.vessel.VesselOwnerType
import prd.minecraft.suit.vessel.VesselRecord
import java.time.Instant
import java.util.UUID

enum class CouncilProposalStatus {
    OPEN,
    PASSED,
    AWAITING_OPS_REVIEW,
    ENACTED,
    REJECTED,
    EXPIRED,
    VETOED
}

enum class CouncilProposalType {
    GENERAL,
    APPOINT_ROLE,
    TREASURY_EVENT,
    MOVE_MOTHERSHIP,
    SET_PLANET_SECURITY,
    AMNESTY_DEAL,
    AMEND_SECURITY_LAW;

    fun defaultExecutionMode(): CouncilExecutionMode = when (this) {
        GENERAL -> CouncilExecutionMode.DECLARATIVE
        APPOINT_ROLE,
        TREASURY_EVENT,
        MOVE_MOTHERSHIP,
        SET_PLANET_SECURITY,
        AMNESTY_DEAL -> CouncilExecutionMode.AUTO_ENACT
        AMEND_SECURITY_LAW -> CouncilExecutionMode.OPS_MANUAL_REVIEW
    }
}

enum class CouncilExecutionMode {
    DECLARATIVE,
    AUTO_ENACT,
    OPS_MANUAL_REVIEW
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
    val finalizedAt: Instant?,
    val proposalType: CouncilProposalType = CouncilProposalType.GENERAL,
    val executionMode: CouncilExecutionMode = proposalType.defaultExecutionMode(),
    val payloadJson: String = "{}",
    val targetUserUuid: UUID? = null,
    val targetRole: String? = null,
    val roleTtlSeconds: Long? = null,
    val enactedAt: Instant? = null,
    val reviewedBy: UUID? = null,
    val reviewedAt: Instant? = null,
    val reviewNote: String = "",
    val executionResult: String = ""
)

data class MothershipStateRecord(
    val stateId: String,
    val mothershipVesselUuid: UUID?,
    val orbitedPlanetKey: String?,
    val orbitedDimensionId: String?,
    val lastMovedProposalId: UUID?,
    val updatedAt: Instant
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
