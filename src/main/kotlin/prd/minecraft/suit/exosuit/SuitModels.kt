package prd.minecraft.suit.exosuit

import prd.minecraft.suit.config.AtmosphereProfile
import java.time.Instant
import java.util.UUID

enum class SuitStatus { ACTIVE, DESTROYED }

enum class SuitDeliveryStatus { AVAILABLE, DELIVERING, DELIVERED }

enum class SuitEventType { MINTED, PURCHASED, DELIVERED, REFUELED, DESTROYED }

/**
 * Immutable physics/thermal spec baked into each suit carrier at mint time (Phase 2.5).
 * Atmospheric environment constants (`yBase`, `rho0`, `atmosphereHeight`) are intentionally
 * excluded because they belong to dimensions via [AtmosphereProfile].
 */
data class SuitBakedSpec(
    val maxFuel: Int = 1_000,
    val impulseFuelCost: Int = 40,
    val impulseHeatGain: Double = 18.0,
    val maxHeat: Double = 100.0,
    val passiveCoolingPerSecond: Double = 8.0,
    val maxImpulseCharges: Int = 2,
    val chargeRegenMs: Long = 4_000L,
    val alpha: Double = 0.3,
    val beta: Double = 0.5,
    val baseThrustSpeed: Double = 1.15,
    val verticalLift: Double = 0.65
) {
    init {
        require(maxFuel > 0) { "maxFuel must be positive" }
        require(impulseFuelCost > 0) { "impulseFuelCost must be positive" }
        require(impulseHeatGain >= 0.0 && impulseHeatGain.isFinite()) { "impulseHeatGain must be non-negative and finite" }
        require(maxHeat > 0.0 && maxHeat.isFinite()) { "maxHeat must be positive and finite" }
        require(passiveCoolingPerSecond >= 0.0 && passiveCoolingPerSecond.isFinite()) {
            "passiveCoolingPerSecond must be non-negative and finite"
        }
        require(maxImpulseCharges > 0) { "maxImpulseCharges must be positive" }
        require(chargeRegenMs > 0L) { "chargeRegenMs must be positive" }
        require(alpha in 0.0..1.0 && alpha.isFinite()) { "alpha must be in [0.0, 1.0]" }
        require(beta >= 0.0 && beta.isFinite()) { "beta must be non-negative and finite" }
        require(baseThrustSpeed > 0.0 && baseThrustSpeed.isFinite()) { "baseThrustSpeed must be positive and finite" }
        require(verticalLift >= 0.0 && verticalLift.isFinite()) { "verticalLift must be non-negative and finite" }
    }

    companion object {
        val STANDARD_MK1 = SuitBakedSpec()
    }
}

data class SuitCarrierIdentity(
    val suitUuid: UUID,
    val blueprintId: String,
    val blueprintRevision: Int = 1,
    val displayName: String,
    val projectionItemId: String = "minecraft:netherite_chestplate",
    val tintRgb: Int? = null,
    val trimPattern: String? = null,
    val trimMaterial: String? = null
) {
    init {
        require(blueprintId.isNotBlank()) { "blueprintId must not be blank" }
        require(blueprintRevision >= 1) { "blueprintRevision must be >= 1" }
        require(displayName.isNotBlank()) { "displayName must not be blank" }
        require(projectionItemId.isNotBlank()) { "projectionItemId must not be blank" }
    }
}

data class CipherCodeSpec(
    val encryptionUuid: UUID,
    val encryptionStrength: Long
) {
    init {
        require(encryptionStrength > 0L) { "encryptionStrength must be positive" }
    }
}

data class DecryptionCodeSpec(
    val codeId: String,
    val decryptionPower: Long
) {
    init {
        require(codeId.isNotBlank()) { "codeId must not be blank" }
        require(decryptionPower > 0L) { "decryptionPower must be positive" }
    }
}

data class SuitCipherSlot(
    val encryptionUuid: UUID? = null,
    val encryptionStrength: Long = 0L,
    val decryptionProgress: Long = 0L
) {
    init {
        if (encryptionUuid == null) {
            require(encryptionStrength == 0L) { "unencrypted suit must have encryptionStrength == 0" }
            require(decryptionProgress == 0L) { "unencrypted suit must have decryptionProgress == 0" }
        } else {
            require(encryptionStrength > 0L) { "encrypted suit must have positive encryptionStrength" }
            require(decryptionProgress in 0L..encryptionStrength) {
                "decryptionProgress ($decryptionProgress) must be in 0..$encryptionStrength"
            }
        }
    }

    val isEncrypted: Boolean
        get() = encryptionUuid != null

    val isDecrypted: Boolean
        get() = encryptionUuid != null && decryptionProgress >= encryptionStrength

    /**
     * Advances guild decryption progress using [code].
     * Rejects unencrypted or already-decrypted suits so a single suit cannot farm duplicate cipher keys.
     * Returns updated slot and whether decryption reached completion in this step.
     */
    fun applyDecryption(code: DecryptionCodeSpec): Pair<SuitCipherSlot, Boolean> {
        val uuid = encryptionUuid ?: throw IllegalStateException("Cannot decrypt an unencrypted suit")
        check(!isDecrypted) { "Suit cipher is already decrypted; rekey required before decrypting again" }
        val nextProgress = (decryptionProgress + code.decryptionPower).coerceAtMost(encryptionStrength)
        val updated = copy(decryptionProgress = nextProgress)
        return updated to (nextProgress >= encryptionStrength && uuid == encryptionUuid)
    }

    /**
     * Rotates or clears cipher lock (Rekey). Requires either an unencrypted suit or possession of the
     * currently active [encryptionUuid] key item to prevent unauthorized lock overwrite of captured suits.
     */
    fun rekey(newCipher: CipherCodeSpec?, heldKeyUuids: Set<UUID>): SuitCipherSlot {
        val currentUuid = encryptionUuid
        if (currentUuid != null) {
            require(currentUuid in heldKeyUuids) {
                "Rekey rejected: holder does not possess active cipher key $currentUuid"
            }
        }
        return if (newCipher == null) {
            UNENCRYPTED
        } else {
            SuitCipherSlot(
                encryptionUuid = newCipher.encryptionUuid,
                encryptionStrength = newCipher.encryptionStrength,
                decryptionProgress = 0L
            )
        }
    }

    companion object {
        val UNENCRYPTED = SuitCipherSlot()

        fun locked(spec: CipherCodeSpec): SuitCipherSlot = SuitCipherSlot(
            encryptionUuid = spec.encryptionUuid,
            encryptionStrength = spec.encryptionStrength,
            decryptionProgress = 0L
        )
    }
}

data class SuitCarrierData(
    val identity: SuitCarrierIdentity,
    val bakedSpec: SuitBakedSpec,
    val runtimeState: SuitFlightState,
    val cipher: SuitCipherSlot = SuitCipherSlot.UNENCRYPTED,
    val destroyed: Boolean = false
)

/**
 * Compatibility view for Standard Suit Mk.1 & legacy callers (including frozen `command/` package).
 * Dynamically pulls its default blueprint parameters from [SuitBlueprintRegistry].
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

    fun toBakedSpec(): SuitBakedSpec = SuitBakedSpec(
        maxFuel = maxFuel,
        impulseFuelCost = impulseFuelCost,
        impulseHeatGain = impulseHeatGain,
        maxHeat = maxHeat,
        passiveCoolingPerSecond = passiveCoolingPerSecond,
        maxImpulseCharges = maxImpulseCharges,
        chargeRegenMs = chargeRegenMs,
        alpha = alpha,
        beta = beta,
        baseThrustSpeed = baseThrustSpeed,
        verticalLift = verticalLift
    )

    fun toAtmosphereProfile(): AtmosphereProfile = AtmosphereProfile(
        yBase = yBase,
        rho0 = rho0,
        atmosphereHeight = atmosphereHeight
    )

    companion object {
        val DEFAULT: SuitMk1Spec
            get() = SuitBlueprintRegistry.defaultStandardMk1Spec()
    }
}

data class SuitRecord(
    val suitUuid: UUID,
    val ownerUuid: UUID,
    val modelId: String,
    val blueprintRevision: Int = 1,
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
    val blueprintRevision: Int = 1,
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
