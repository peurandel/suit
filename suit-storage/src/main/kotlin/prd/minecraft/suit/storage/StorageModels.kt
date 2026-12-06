package prd.minecraft.suit.storage

import java.time.Instant
import java.util.UUID

enum class StorageContainerType {
    MOTHERSHIP_PERSONAL,
    GUILD_CARGO,
    SHELF
}

enum class StorageOwnerType {
    PLAYER,
    GUILD
}

enum class StorageAccessState {
    ACTIVE,
    WITHDRAW_ONLY,
    FROZEN
}

enum class StorageResourceKind {
    ITEM_STACK,
    TYPED_RESOURCE
}

enum class StorageDeliveryStatus {
    AVAILABLE,
    DELIVERING,
    DELIVERED
}

enum class StorageSanctionAction {
    QUOTA_CHANGE,
    FREEZE,
    UNFREEZE,
    CONFISCATE
}

enum class StorageDepositOutcome {
    COMMITTED,
    IDEMPOTENT_REPLAY,
    REJECTED
}

data class StorageDepositIdempotencyRecord(
    val actorUuid: UUID,
    val idempotencyKey: UUID,
    val containerUuid: UUID,
    val entryId: UUID,
    val quantity: Int,
    val createdAt: Instant
)

data class StorageActionResult<T>(
    val success: Boolean,
    val data: T? = null,
    val message: String = "",
    val depositOutcome: StorageDepositOutcome? = null
) {
    val isIdempotentReplay: Boolean
        get() = depositOutcome == StorageDepositOutcome.IDEMPOTENT_REPLAY

    companion object {
        fun <T> ok(
            data: T,
            message: String = "",
            depositOutcome: StorageDepositOutcome? = null
        ): StorageActionResult<T> =
            StorageActionResult(true, data, message, depositOutcome)

        fun <T> idempotentReplay(
            data: T?,
            message: String = "idempotent replay"
        ): StorageActionResult<T> =
            StorageActionResult(true, data, message, StorageDepositOutcome.IDEMPOTENT_REPLAY)

        fun <T> fail(
            message: String,
            depositOutcome: StorageDepositOutcome? = null
        ): StorageActionResult<T> =
            StorageActionResult(false, null, message, depositOutcome)
    }
}

data class StorageContainerRecord(
    val containerUuid: UUID,
    val containerType: StorageContainerType,
    val ownerType: StorageOwnerType,
    val ownerId: UUID,
    val zoneId: UUID?,
    val maxSlots: Int,
    val accessState: StorageAccessState,
    val freezeUntil: Instant?,
    val createdAt: Instant,
    val updatedAt: Instant
) {
    fun effectiveAccessState(now: Instant, hasOverflowSlots: Boolean = false): StorageAccessState =
        if (accessState == StorageAccessState.FROZEN && freezeUntil != null && !now.isBefore(freezeUntil)) {
            if (hasOverflowSlots) StorageAccessState.WITHDRAW_ONLY else StorageAccessState.ACTIVE
        } else {
            accessState
        }
}

data class StorageEntryRecord(
    val entryId: UUID,
    val containerUuid: UUID,
    val slotIndex: Int,
    val resourceKind: StorageResourceKind,
    val resourceKey: String,
    val payloadBytes: ByteArray,
    val quantity: Int,
    val revision: Long,
    val createdAt: Instant,
    val updatedAt: Instant
)

data class StorageDeliveryRecord(
    val deliveryId: UUID,
    val entryId: UUID?,
    val containerUuid: UUID,
    val actorUuid: UUID,
    val resourceKind: StorageResourceKind,
    val resourceKey: String,
    val payloadBytes: ByteArray,
    val initialQuantity: Int,
    val quantity: Int,
    val status: StorageDeliveryStatus,
    val deliveryToken: UUID?,
    val parentDeliveryId: UUID?,
    val idempotencyKey: UUID?,
    val reservedAt: Instant?,
    val deliveredAt: Instant?,
    val createdAt: Instant
)

data class StorageReservation(
    val deliveryId: UUID,
    val containerUuid: UUID,
    val actorUuid: UUID,
    val resourceKind: StorageResourceKind,
    val resourceKey: String,
    val payloadBytes: ByteArray,
    val quantity: Int,
    val deliveryToken: UUID
)

data class StorageDeliveryCompletion(
    val deliveryId: UUID,
    val deliveredQuantity: Int,
    val finalStatus: StorageDeliveryStatus,
    val remainderDeliveryId: UUID?,
    val remainderQuantity: Int
)

data class StorageSanctionAuditRecord(
    val sanctionId: UUID,
    val containerUuid: UUID,
    val targetUuid: UUID,
    val actorUuid: UUID,
    val actionType: StorageSanctionAction,
    val reason: String,
    val destinationRef: String?,
    val detailsJson: String,
    val createdAt: Instant
)
