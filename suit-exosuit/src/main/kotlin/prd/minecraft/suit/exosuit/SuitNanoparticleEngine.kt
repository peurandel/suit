package prd.minecraft.suit.exosuit

import kotlin.math.ceil
import kotlin.math.floor

/**
 * Armor slot enum for nanoparticle durability-vs-cost dial (`REQ-3A2-002`, `mk61` `armorcost`).
 */
enum class NanoArmorPiece {
    HEAD,
    CHEST,
    LEGS,
    FEET
}

/**
 * Per-piece nanoparticle allocation dial (`10..100` in steps of 10).
 * Higher allocation increases deployed piece durability budget and deploy ticks proportionally.
 */
data class ArmorDurabilityDial(
    val headCost: Int = DEFAULT_PIECE_COST,
    val chestCost: Int = DEFAULT_PIECE_COST,
    val legsCost: Int = DEFAULT_PIECE_COST,
    val feetCost: Int = DEFAULT_PIECE_COST
) {
    init {
        require(headCost in MIN_PIECE_COST..MAX_PIECE_COST) { "headCost must be in $MIN_PIECE_COST..$MAX_PIECE_COST" }
        require(chestCost in MIN_PIECE_COST..MAX_PIECE_COST) { "chestCost must be in $MIN_PIECE_COST..$MAX_PIECE_COST" }
        require(legsCost in MIN_PIECE_COST..MAX_PIECE_COST) { "legsCost must be in $MIN_PIECE_COST..$MAX_PIECE_COST" }
        require(feetCost in MIN_PIECE_COST..MAX_PIECE_COST) { "feetCost must be in $MIN_PIECE_COST..$MAX_PIECE_COST" }
    }

    val totalDeployCost: Int
        get() = headCost + chestCost + legsCost + feetCost

    fun costFor(piece: NanoArmorPiece): Int = when (piece) {
        NanoArmorPiece.HEAD -> headCost
        NanoArmorPiece.CHEST -> chestCost
        NanoArmorPiece.LEGS -> legsCost
        NanoArmorPiece.FEET -> feetCost
    }

    /**
     * Deployed durability points per piece (linearly scaled from nano cost).
     */
    fun durabilityFor(piece: NanoArmorPiece): Int = costFor(piece) * DURABILITY_PER_NANO

    /**
     * Sequential deployment delay in server ticks (minimum 4 ticks, scales with total nano cost).
     */
    val deployDelayTicks: Int
        get() = (totalDeployCost / 20).coerceAtLeast(4)

    companion object {
        const val MIN_PIECE_COST: Int = 10
        const val MAX_PIECE_COST: Int = 100
        const val DEFAULT_PIECE_COST: Int = 50
        const val DIAL_STEP: Int = 10
        const val DURABILITY_PER_NANO: Int = 6
    }
}

/**
 * Runtime nanoparticle gauge for `uses_nanoparticles = true` cores (`REQ-3A2-001`, `REQ-3A2-002`).
 */
data class SuitNanoparticleState(
    val nano: Int = DEFAULT_MAX_NANO,
    val maxNano: Int = DEFAULT_MAX_NANO,
    val dial: ArmorDurabilityDial = ArmorDurabilityDial(),
    val deployed: Boolean = false,
    val deployedDial: ArmorDurabilityDial? = null
) {
    init {
        require(maxNano in 1..MAX_ALLOWED_NANO) { "maxNano must be in 1..$MAX_ALLOWED_NANO" }
        require(nano in 0..maxNano) { "nano ($nano) must be in 0..$maxNano" }
    }

    companion object {
        const val DEFAULT_MAX_NANO: Int = 1_000
        const val MAX_ALLOWED_NANO: Int = 100_000
    }
}

enum class NanoOpFailure {
    CORE_NOT_NANOPARTICLE_CAPABLE,
    ALREADY_DEPLOYED,
    NOT_DEPLOYED,
    INSUFFICIENT_NANO,
    ALREADY_FULL,
    INVALID_AMOUNT
}

data class NanoCartridgeResult(
    val success: Boolean,
    val nextState: SuitNanoparticleState,
    val addedNano: Int = 0,
    val failure: NanoOpFailure? = null
)

data class NanoDeployResult(
    val success: Boolean,
    val nextState: SuitNanoparticleState,
    val spentNano: Int = 0,
    val deployDelayTicks: Int = 0,
    val pieceDurabilities: Map<NanoArmorPiece, Int> = emptyMap(),
    val failure: NanoOpFailure? = null
)

data class NanoRetractResult(
    val success: Boolean,
    val nextState: SuitNanoparticleState,
    val refundedNano: Int = 0,
    val failure: NanoOpFailure? = null
)

data class NanoFieldRepairResult(
    val success: Boolean,
    val nextState: SuitNanoparticleState,
    val spentNano: Int = 0,
    val restoredRatio: Double = 0.0,
    val failure: NanoOpFailure? = null
)

/**
 * Pure deterministic engine for the third resource (Nanoparticles) on nano-capable exosuit cores
 * (`REQ-3A2-001`, `REQ-3A2-002`, `INV-NANO-001`). Enforces strict conservation: retract refunds
 * are computed strictly against the `deployedDial` snapshot paid at deployment time.
 */
object SuitNanoparticleEngine {

    fun adjustDial(dial: ArmorDurabilityDial, piece: NanoArmorPiece, delta: Int): ArmorDurabilityDial {
        val clamp = { current: Int ->
            (current.toLong() + delta.toLong())
                .coerceIn(ArmorDurabilityDial.MIN_PIECE_COST.toLong(), ArmorDurabilityDial.MAX_PIECE_COST.toLong())
                .toInt()
        }
        return when (piece) {
            NanoArmorPiece.HEAD -> dial.copy(headCost = clamp(dial.headCost))
            NanoArmorPiece.CHEST -> dial.copy(chestCost = clamp(dial.chestCost))
            NanoArmorPiece.LEGS -> dial.copy(legsCost = clamp(dial.legsCost))
            NanoArmorPiece.FEET -> dial.copy(feetCost = clamp(dial.feetCost))
        }
    }

    fun rechargeFromCartridge(
        state: SuitNanoparticleState,
        usesNanoparticles: Boolean,
        cartridgeNano: Int
    ): NanoCartridgeResult {
        if (!usesNanoparticles) {
            return NanoCartridgeResult(false, state, failure = NanoOpFailure.CORE_NOT_NANOPARTICLE_CAPABLE)
        }
        if (cartridgeNano <= 0) {
            return NanoCartridgeResult(false, state, failure = NanoOpFailure.INVALID_AMOUNT)
        }
        if (state.nano >= state.maxNano) {
            return NanoCartridgeResult(false, state, failure = NanoOpFailure.ALREADY_FULL)
        }
        val room = state.maxNano - state.nano
        val added = minOf(room, cartridgeNano)
        return NanoCartridgeResult(
            success = true,
            nextState = state.copy(nano = state.nano + added),
            addedNano = added
        )
    }

    fun deployNanoArmor(
        state: SuitNanoparticleState,
        usesNanoparticles: Boolean
    ): NanoDeployResult {
        if (!usesNanoparticles) {
            return NanoDeployResult(false, state, failure = NanoOpFailure.CORE_NOT_NANOPARTICLE_CAPABLE)
        }
        if (state.deployed) {
            return NanoDeployResult(false, state, failure = NanoOpFailure.ALREADY_DEPLOYED)
        }
        val cost = state.dial.totalDeployCost
        if (state.nano < cost) {
            return NanoDeployResult(false, state, failure = NanoOpFailure.INSUFFICIENT_NANO)
        }
        val durabilities = NanoArmorPiece.entries.associateWith { state.dial.durabilityFor(it) }
        return NanoDeployResult(
            success = true,
            nextState = state.copy(nano = state.nano - cost, deployed = true, deployedDial = state.dial),
            spentNano = cost,
            deployDelayTicks = state.dial.deployDelayTicks,
            pieceDurabilities = durabilities
        )
    }

    /**
     * Retracts deployed 4-piece nano armor back into the single core carrier, refunding
     * `floor(deployedPieceCost * remainingDurabilityRatio)` per piece (strictly bounded by
     * `deployedDial.totalDeployCost` and `state.maxNano` to prevent any nanoparticle duplication).
     */
    fun retractNanoArmor(
        state: SuitNanoparticleState,
        usesNanoparticles: Boolean,
        remainingDurabilityRatios: Map<NanoArmorPiece, Double>
    ): NanoRetractResult {
        if (!usesNanoparticles) {
            return NanoRetractResult(false, state, failure = NanoOpFailure.CORE_NOT_NANOPARTICLE_CAPABLE)
        }
        if (!state.deployed) {
            return NanoRetractResult(false, state, failure = NanoOpFailure.NOT_DEPLOYED)
        }
        val effectiveDial = state.deployedDial ?: state.dial
        var rawRefund = 0
        for (piece in NanoArmorPiece.entries) {
            val ratio = (remainingDurabilityRatios[piece] ?: 0.0)
                .takeIf { it.isFinite() }
                ?.coerceIn(0.0, 1.0)
                ?: 0.0
            rawRefund += floor(effectiveDial.costFor(piece) * ratio).toInt()
        }
        val boundedRefund = rawRefund.coerceIn(0, effectiveDial.totalDeployCost)
        val nextNano = (state.nano.toLong() + boundedRefund.toLong())
            .coerceAtMost(state.maxNano.toLong())
            .toInt()
        val actualRefund = nextNano - state.nano
        return NanoRetractResult(
            success = true,
            nextState = state.copy(nano = nextNano, deployed = false, deployedDial = null),
            refundedNano = actualRefund
        )
    }

    /**
     * Field-repairs a damaged deployed armor piece by spending nano proportional to missing durability
     * against the active `deployedDial`.
     */
    fun fieldRepairPiece(
        state: SuitNanoparticleState,
        usesNanoparticles: Boolean,
        piece: NanoArmorPiece,
        currentDurabilityRatio: Double
    ): NanoFieldRepairResult {
        if (!usesNanoparticles) {
            return NanoFieldRepairResult(false, state, failure = NanoOpFailure.CORE_NOT_NANOPARTICLE_CAPABLE)
        }
        if (!state.deployed) {
            return NanoFieldRepairResult(false, state, failure = NanoOpFailure.NOT_DEPLOYED)
        }
        val safeRatio = currentDurabilityRatio.takeIf { it.isFinite() }?.coerceIn(0.0, 1.0) ?: 1.0
        val missingRatio = 1.0 - safeRatio
        if (missingRatio <= 1e-6) {
            return NanoFieldRepairResult(false, state, failure = NanoOpFailure.ALREADY_FULL)
        }
        val effectiveDial = state.deployedDial ?: state.dial
        val pieceCost = effectiveDial.costFor(piece)
        val fullRepairCost = ceil(pieceCost * missingRatio).toInt().coerceAtLeast(1)
        if (state.nano <= 0) {
            return NanoFieldRepairResult(false, state, failure = NanoOpFailure.INSUFFICIENT_NANO)
        }
        val spend = minOf(state.nano, fullRepairCost)
        val restoredRatio = if (spend >= fullRepairCost) missingRatio else (spend.toDouble() / pieceCost.toDouble()).coerceAtMost(missingRatio)
        return NanoFieldRepairResult(
            success = true,
            nextState = state.copy(nano = state.nano - spend),
            spentNano = spend,
            restoredRatio = restoredRatio
        )
    }
}
