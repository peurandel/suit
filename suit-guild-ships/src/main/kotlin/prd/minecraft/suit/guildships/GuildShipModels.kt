package prd.minecraft.suit.guildships

import java.time.Instant
import java.util.UUID

enum class GuildShipStatus {
    ACTIVE,
    IN_DUEL,
    DISABLED
}

enum class GuildShipDuelStatus {
    PROPOSED,
    ACTIVE,
    COMPLETED,
    CANCELLED
}

data class GuildShipRecord(
    val shipUuid: UUID,
    val guildId: UUID,
    val zoneId: UUID,
    val shipName: String,
    val hullClass: String,
    val maxPassengers: Int,
    val boardingFeeCoins: Long,
    val status: GuildShipStatus,
    val createdAt: Instant,
    val updatedAt: Instant
)

data class GuildShipDuelContract(
    val duelId: UUID,
    val challengerGuildId: UUID,
    val defenderGuildId: UUID,
    val targetZoneId: UUID,
    val status: GuildShipDuelStatus,
    val proposedByUuid: UUID,
    val acceptedByUuid: UUID?,
    val startsAt: Instant?,
    val expiresAt: Instant,
    val createdAt: Instant,
    val updatedAt: Instant
)

data class GuildShipActionResult<T>(
    val success: Boolean,
    val data: T? = null,
    val message: String = ""
) {
    companion object {
        fun <T> ok(data: T, message: String = ""): GuildShipActionResult<T> = GuildShipActionResult(true, data, message)
        fun <T> fail(message: String): GuildShipActionResult<T> = GuildShipActionResult(false, null, message)
    }
}
