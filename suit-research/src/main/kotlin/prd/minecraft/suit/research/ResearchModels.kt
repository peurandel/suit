package prd.minecraft.suit.research

import java.time.Instant
import java.util.UUID
import kotlin.math.floor

enum class ResearchNodeStatus {
    LOCKED,
    ACTIVE,
    UNLOCKED
}

enum class ResearchContributionSource {
    TIME,
    INGAME_RESOURCE,
    QUEST,
    DONATION
}

enum class CosmeticKind {
    TITLE,
    SKIN
}

data class ResearchActionResult<T>(
    val success: Boolean,
    val data: T? = null,
    val message: String = ""
) {
    companion object {
        fun <T> ok(data: T, message: String = ""): ResearchActionResult<T> =
            ResearchActionResult(true, data, message)

        fun <T> fail(message: String): ResearchActionResult<T> =
            ResearchActionResult(false, null, message)
    }
}

data class ResearchNodeRecord(
    val nodeKey: String,
    val seasonId: String,
    val tier: Int,
    val status: ResearchNodeStatus,
    val requiredPoints: Long,
    val currentPoints: Long,
    val donationPointsApplied: Long,
    val maxDonationRatio: Double,
    val minUnlockAt: Instant,
    val unlockedAt: Instant?,
    val createdAt: Instant,
    val updatedAt: Instant
) {
    fun maxDonationPoints(): Long {
        if (requiredPoints <= 0L || !maxDonationRatio.isFinite() || maxDonationRatio <= 0.0) return 0L
        val ratio = java.math.BigDecimal.valueOf(maxDonationRatio.coerceAtMost(1.0))
        val raw = java.math.BigDecimal.valueOf(requiredPoints)
            .multiply(ratio)
            .setScale(0, java.math.RoundingMode.FLOOR)
        return raw.toLong().coerceIn(0L, requiredPoints)
    }

    fun remainingDonationAllowance(): Long = (maxDonationPoints() - donationPointsApplied).coerceAtLeast(0L)

    fun isEligibleToUnlock(now: Instant): Boolean =
        status == ResearchNodeStatus.ACTIVE && currentPoints >= requiredPoints && !now.isBefore(minUnlockAt)
}

data class ResearchContributionRecord(
    val contributionId: UUID,
    val nodeKey: String,
    val actorUuid: UUID?,
    val sourceType: ResearchContributionSource,
    val pointsDelta: Long,
    val receiptId: String?,
    val createdAt: Instant
)

data class CosmeticEntitlementRecord(
    val entitlementId: UUID,
    val accountUuid: UUID,
    val cosmeticKey: String,
    val kind: CosmeticKind,
    val sourceNodeKey: String?,
    val permanent: Boolean,
    val grantedAt: Instant
)

data class DonationApplyOutcome(
    val node: ResearchNodeRecord,
    val appliedPoints: Long,
    val clampedByPacingCap: Boolean,
    val idempotentReplay: Boolean,
    val cosmeticGranted: Boolean
)
