package prd.minecraft.suit.exosuit

import com.google.gson.GsonBuilder
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import prd.minecraft.suit.config.AtmosphereProfile
import java.time.Instant
import java.util.UUID

enum class SuitStatus { ACTIVE, DESTROYED }

enum class SuitDeliveryStatus { AVAILABLE, DELIVERING, DELIVERED }

enum class SuitEventType { MINTED, PURCHASED, ASSEMBLED, TUNED, SEALED, DELIVERED, REFUELED, DESTROYED }

enum class SuitCoreStatus { AVAILABLE, ASSEMBLED, DESTROYED }

enum class SuitDeploymentMode(val displayName: String) {
    DIRECT_CHEST("표준 흉갑 장착형"),
    ARMORY_GANTRY("무기고 거치대 전용형"),
    ARMOR_STAND_DOCK("아머스탠드 도킹형"),
    REMOTE_PARTS_SUMMON("원격 파츠 호출형 (Mk.42)"),
    NANO_DEPLOY("나노입자 전개형")
}

enum class SuitMutabilityPolicy(val displayName: String) {
    MUTABLE_AT_ARMORY("무기고 재튜닝 가능"),
    SEALED_ON_SHIP("출하 시 영구 봉인")
}

enum class PartDetachPolicy(val displayName: String) {
    RECOVERABLE("탈착 시 100% 회수"),
    DESTROY_ON_REMOVE("탈착 시 소각")
}

data class SuitCoreRecord(
    val coreUuid: UUID,
    val corePartId: String,
    val corePartRevision: Int,
    val mintedByUuid: UUID,
    val bakedCoreSpecJson: String,
    val status: SuitCoreStatus,
    val assembledSuitUuid: UUID?,
    val purchasePrice: Long,
    val createdAt: Instant,
    val assembledAt: Instant?,
    val destroyedAt: Instant? = null
)

/**
 * Immutable physics/thermal spec baked into each suit carrier at mint/ship time (Phase 2.5+).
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
        require(maxFuel in 1..1_000_000) { "maxFuel must be in 1..1_000_000" }
        require(impulseFuelCost in 1..1_000_000) { "impulseFuelCost must be in 1..1_000_000" }
        require(impulseHeatGain.isFinite() && impulseHeatGain in 0.0..10_000.0) { "impulseHeatGain must be in [0.0, 10000.0]" }
        require(maxHeat.isFinite() && maxHeat > 0.0 && maxHeat <= 10_000.0) { "maxHeat must be in (0.0, 10000.0]" }
        require(passiveCoolingPerSecond.isFinite() && passiveCoolingPerSecond in 0.0..1_000.0) {
            "passiveCoolingPerSecond must be in [0.0, 1000.0]"
        }
        require(maxImpulseCharges in 1..20) { "maxImpulseCharges must be in 1..20" }
        require(chargeRegenMs in 1L..3_600_000L) { "chargeRegenMs must be in 1..3_600_000" }
        require(alpha.isFinite() && alpha in 0.0..1.0) { "alpha must be in [0.0, 1.0]" }
        require(beta.isFinite() && beta in 0.0..10.0) { "beta must be in [0.0, 10.0]" }
        require(baseThrustSpeed.isFinite() && baseThrustSpeed > 0.0 && baseThrustSpeed <= 10.0) {
            "baseThrustSpeed must be in (0.0, 10.0]"
        }
        require(verticalLift.isFinite() && verticalLift in 0.0..10.0) { "verticalLift must be in [0.0, 10.0]" }
    }

    fun toJson(): String {
        val obj = JsonObject().apply {
            addProperty("max_fuel", maxFuel)
            addProperty("impulse_fuel_cost", impulseFuelCost)
            addProperty("impulse_heat_gain", impulseHeatGain)
            addProperty("max_heat", maxHeat)
            addProperty("passive_cooling_per_sec", passiveCoolingPerSecond)
            addProperty("max_impulse_charges", maxImpulseCharges)
            addProperty("charge_regen_ms", chargeRegenMs)
            addProperty("alpha", alpha)
            addProperty("beta", beta)
            addProperty("base_thrust_speed", baseThrustSpeed)
            addProperty("vertical_lift", verticalLift)
        }
        return GSON.toJson(obj)
    }

    companion object {
        val STANDARD_MK1 = SuitBakedSpec()
        private val GSON = GsonBuilder().disableHtmlEscaping().create()

        fun fromJson(json: String): SuitBakedSpec? = runCatching {
            val obj = JsonParser.parseString(json).asJsonObject
            SuitBakedSpec(
                maxFuel = obj.get("max_fuel").asInt,
                impulseFuelCost = obj.get("impulse_fuel_cost").asInt,
                impulseHeatGain = obj.get("impulse_heat_gain").asDouble,
                maxHeat = obj.get("max_heat").asDouble,
                passiveCoolingPerSecond = obj.get("passive_cooling_per_sec").asDouble,
                maxImpulseCharges = obj.get("max_impulse_charges").asInt,
                chargeRegenMs = obj.get("charge_regen_ms").asLong,
                alpha = obj.get("alpha").asDouble,
                beta = obj.get("beta").asDouble,
                baseThrustSpeed = obj.get("base_thrust_speed").asDouble,
                verticalLift = obj.get("vertical_lift").asDouble
            )
        }.getOrNull()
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

    fun applyDecryption(code: DecryptionCodeSpec): Pair<SuitCipherSlot, Boolean> {
        val uuid = encryptionUuid ?: throw IllegalStateException("Cannot decrypt an unencrypted suit")
        check(!isDecrypted) { "Suit cipher is already decrypted; rekey required before decrypting again" }
        // M-4: Saturating addition avoids Long overflow when decryptionPower is near Long.MAX_VALUE.
        val remaining = encryptionStrength - decryptionProgress
        val nextProgress = if (code.decryptionPower >= remaining) encryptionStrength else decryptionProgress + code.decryptionPower
        val updated = copy(decryptionProgress = nextProgress)
        return updated to (nextProgress >= encryptionStrength && uuid == encryptionUuid)
    }

    fun rekey(newCipher: CipherCodeSpec?, heldKeyUuids: Set<UUID>): SuitCipherSlot {
        val currentUuid = encryptionUuid
        if (currentUuid != null) {
            require(currentUuid in heldKeyUuids) {
                "Rekey rejected: holder does not possess active cipher key $currentUuid"
            }
            if (newCipher != null) {
                require(newCipher.encryptionUuid != currentUuid) {
                    "Rekey rejected: new encryptionUuid must differ from current encryptionUuid"
                }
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
    val destroyed: Boolean = false,
    val loadout: SuitPartLoadout? = null,
    val armorSnapshot: SuitArmorSnapshot? = null,
    val deploymentMode: SuitDeploymentMode = SuitDeploymentMode.DIRECT_CHEST,
    val sealed: Boolean = false,
    val tuningCount: Int = 0,
    val authorizedWearerUuid: UUID? = null,
    val nanoState: SuitNanoparticleState? = null
)

/**
 * Compatibility view for Standard Suit Mk.1 & legacy callers.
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
    val destructionCause: String?,
    val coreUuid: UUID? = null,
    val deploymentMode: SuitDeploymentMode = SuitDeploymentMode.DIRECT_CHEST,
    val sealed: Boolean = false,
    val tuningCount: Int = 0,
    val bakedSpecJson: String? = null,
    val loadoutJson: String? = null,
    val armorSnapshotJson: String? = null,
    val displayName: String? = null
)

data class SuitDeliveryReservation(
    val suitUuid: UUID,
    val ownerUuid: UUID,
    val modelId: String,
    val blueprintRevision: Int = 1,
    val deliveryToken: UUID,
    val deploymentMode: SuitDeploymentMode = SuitDeploymentMode.DIRECT_CHEST,
    val sealed: Boolean = false,
    val tuningCount: Int = 0,
    val bakedSpecJson: String? = null,
    val loadoutJson: String? = null,
    val armorSnapshotJson: String? = null,
    val displayName: String? = null
)

data class SuitEventRecord(
    val id: Long,
    val suitUuid: UUID,
    val actorUuid: UUID,
    val eventType: SuitEventType,
    val detail: String?,
    val createdAt: Instant
)
