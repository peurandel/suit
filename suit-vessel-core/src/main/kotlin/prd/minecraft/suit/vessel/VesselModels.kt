package prd.minecraft.suit.vessel

import java.time.Instant
import java.util.UUID

enum class VesselClass {
    MOTHERSHIP,
    GUILD_SHIP,
    PERSONAL_CRAFT
}

enum class VesselOwnerType {
    PUBLIC,
    GUILD,
    PLAYER
}

enum class VesselStatus {
    DOCKED,
    IN_TRANSIT,
    DEPLOYED,
    DECOMMISSIONED
}

data class VesselCoordinates(
    val dimensionId: String,
    val x: Double,
    val y: Double,
    val z: Double
) {
    init {
        require(dimensionId.isNotBlank() && dimensionId.length <= 128) { "Invalid dimensionId" }
        require(x.isFinite() && y.isFinite() && z.isFinite()) { "Coordinates must be finite" }
    }
}

data class VesselRecord(
    val vesselUuid: UUID,
    val vesselClass: VesselClass,
    val ownerType: VesselOwnerType,
    val ownerId: UUID,
    val zoneId: UUID?,
    val displayName: String,
    val hullTier: Int,
    val fuel: Long,
    val maxFuel: Long,
    val coordinates: VesselCoordinates,
    val warpCooldownUntil: Instant?,
    val status: VesselStatus,
    val createdAt: Instant,
    val updatedAt: Instant
)

data class VesselWarpWaveRecord(
    val waveId: UUID,
    val vesselUuid: UUID,
    val origin: VesselCoordinates,
    val destination: VesselCoordinates,
    val fuelSpent: Long,
    val signatureExpiresAt: Instant,
    val createdAt: Instant
)

data class VesselWarpResult(
    val vessel: VesselRecord,
    val warpWave: VesselWarpWaveRecord
)

data class VesselActionResult<T>(
    val success: Boolean,
    val data: T? = null,
    val message: String = ""
) {
    companion object {
        fun <T> ok(data: T, message: String = ""): VesselActionResult<T> = VesselActionResult(true, data, message)
        fun <T> fail(message: String): VesselActionResult<T> = VesselActionResult(false, null, message)
    }
}
