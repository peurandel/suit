package prd.minecraft.suit.ops

import java.time.Instant
import java.util.UUID

enum class SanctionTrack {
    SYSTEM,
    CIVIC
}

enum class SanctionType(
    val track: SanctionTrack,
    val zanzibarNamespace: String?,
    val zanzibarObjectId: String?,
    val zanzibarRelation: String?
) {
    SYSTEM_BAN(SanctionTrack.SYSTEM, "server", "global", "banned"),
    CHAT_MUTE(SanctionTrack.SYSTEM, "server", "global", "muted"),
    TRADE_FREEZE(SanctionTrack.SYSTEM, "server", "global", "trade_frozen"),
    MOTHERSHIP_EXILE(SanctionTrack.CIVIC, "mothership", "main", "exiled"),
    CARGO_FREEZE(SanctionTrack.CIVIC, null, null, null),
    CARGO_QUOTA_REDUCE(SanctionTrack.CIVIC, null, null, null),
    CARGO_CONFISCATE(SanctionTrack.CIVIC, null, null, null),
    CIVIC_FINE(SanctionTrack.CIVIC, null, null, null);

    val isEnforced: Boolean
        get() = zanzibarNamespace != null

    companion object {
        fun fromNameOrNull(raw: String): SanctionType? =
            entries.firstOrNull { it.name.equals(raw.trim(), ignoreCase = true) }
    }
}

enum class SanctionStatus {
    ACTIVE,
    REVOKED,
    EXPIRED
}

data class SanctionRecord(
    val sanctionId: UUID,
    val track: SanctionTrack,
    val type: SanctionType,
    val targetUuid: UUID,
    val issuerUuid: UUID?,
    val status: SanctionStatus,
    val reason: String,
    val evidenceRef: String?,
    val zookieSeq: Long,
    val createdAt: Instant,
    val expiresAt: Instant?,
    val revokedBy: UUID? = null,
    val revokedReason: String? = null,
    val revokedAt: Instant? = null
)

enum class TicketType {
    REPORT,
    APPEAL,
    STALE_CLAIM
}

enum class TicketStatus {
    OPEN,
    IN_PROGRESS,
    RESOLVED,
    DISMISSED
}

data class TicketRecord(
    val ticketId: UUID,
    val type: TicketType,
    val reporterUuid: UUID,
    val targetUuid: UUID?,
    val relatedSanctionId: UUID?,
    val status: TicketStatus,
    val summary: String,
    val evidenceRef: String?,
    val assignedStaffUuid: UUID?,
    val resolutionNote: String?,
    val createdAt: Instant,
    val updatedAt: Instant
)

data class CircuitBreakerState(
    val gateKey: String,
    val isTripped: Boolean,
    val reason: String,
    val updatedBy: UUID?,
    val updatedAt: Instant?
)

data class OpsActionResult<T>(
    val success: Boolean,
    val message: String,
    val data: T? = null
) {
    companion object {
        fun <T> ok(message: String, data: T): OpsActionResult<T> = OpsActionResult(true, message, data)
        fun ok(message: String): OpsActionResult<Unit> = OpsActionResult(true, message, Unit)
        fun <T> fail(message: String): OpsActionResult<T> = OpsActionResult(false, message, null)
    }
}
