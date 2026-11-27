package prd.minecraft.suit.exosuit

import java.time.Instant
import java.util.UUID

enum class SuitStatus { ACTIVE, DESTROYED }

enum class SuitDeliveryStatus { AVAILABLE, DELIVERING, DELIVERED }

enum class SuitEventType { MINTED, PURCHASED, DELIVERED, REFUELED, DESTROYED }

/**
 * Data-driven specification for Standard Suit Mk.1 (Phase 2 Vertical Slice).
 * Keeps propulsion, thermal, and economy parameters outside hardcoded logic.
 */
data class SuitMk1Spec(
    val modelId: String = "standard_mk1",
    val displayName: String = "표준 슈트 Mk.1",
    val purchasePrice: Long = 10_000L,
    val maxFuel: Int = 1_000,
    val impulseFuelCost: Int = 40,
    val impulseHeatGain: Double = 18.0,
    val maxHeat: Double = 100.0,
    val passiveCoolingPerSecond: Double = 8.0,
    val maxImpulseCharges: Int = 2,
    val chargeRegenMs: Long = 4_000L,
    val alpha: Double = 0.3,
    val beta: Double = 0.5,
    val yBase: Double = 64.0,
    val rho0: Double = 1.0,
    val atmosphereHeight: Double = 256.0,
    val baseThrustSpeed: Double = 1.15,
    val verticalLift: Double = 0.65
) {
    init {
        require(modelId.isNotBlank()) { "modelId must not be blank" }
        require(purchasePrice > 0L) { "purchasePrice must be positive" }
        require(maxFuel > 0) { "maxFuel must be positive" }
        require(impulseFuelCost > 0) { "impulseFuelCost must be positive" }
        require(maxHeat > 0.0) { "maxHeat must be positive" }
        require(maxImpulseCharges > 0) { "maxImpulseCharges must be positive" }
        require(atmosphereHeight > 0.0) { "atmosphereHeight must be positive" }
    }

    companion object {
        val DEFAULT = SuitMk1Spec()
    }
}

data class SuitRecord(
    val suitUuid: UUID,
    val ownerUuid: UUID,
    val modelId: String,
    val status: SuitStatus,
    val deliveryStatus: SuitDeliveryStatus,
    val deliveryToken: UUID?,
    val deliveryReservedAt: Instant?,
    val deliveredAt: Instant?,
    val fuel: Int,
    val maxFuel: Int,
    val heat: Double,
    val maxHeat: Double,
    val createdAt: Instant,
    val destroyedAt: Instant?,
    val destructionCause: String?
)

data class SuitDeliveryReservation(
    val suitUuid: UUID,
    val ownerUuid: UUID,
    val modelId: String,
    val deliveryToken: UUID
)

data class SuitEventRecord(
    val id: Long,
    val suitUuid: UUID,
    val actorUuid: UUID,
    val eventType: SuitEventType,
    val detail: String?,
    val createdAt: Instant
)
