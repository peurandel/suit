package prd.minecraft.suit.exosuit

import prd.minecraft.suit.config.AtmosphereProfile
import prd.minecraft.suit.config.DynamicParameterRegistry
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

enum class ImpulseFailureReason {
    OVERHEATED,
    NO_CHARGES,
    INSUFFICIENT_FUEL,
    CIPHER_LOCKED
}

data class SuitFlightState(
    val fuel: Int,
    val heat: Double,
    val charges: Int,
    val lastUpdatedMs: Long,
    val lastChargeRegenMs: Long,
    val overheated: Boolean = false
) {
    /**
     * Clamps a persisted runtime state to [bakedSpec] bounds (used when re-tuning an existing suit
     * whose maxFuel/maxHeat/maxImpulseCharges changed, H-1).
     */
    fun clampedTo(bakedSpec: SuitBakedSpec): SuitFlightState {
        val clampedHeat = heat.coerceIn(0.0, bakedSpec.maxHeat)
        val clampedOverheated = if (overheated) {
            clampedHeat > bakedSpec.maxHeat * ImpulseThrusterPhysics.OVERHEAT_RECOVERY_RATIO
        } else {
            clampedHeat >= bakedSpec.maxHeat - 1e-6
        }
        return copy(
            fuel = fuel.coerceIn(0, bakedSpec.maxFuel),
            heat = clampedHeat,
            charges = charges.coerceIn(0, bakedSpec.maxImpulseCharges),
            overheated = clampedOverheated
        )
    }

    companion object {
        fun initial(bakedSpec: SuitBakedSpec, nowMs: Long): SuitFlightState = SuitFlightState(
            fuel = bakedSpec.maxFuel,
            heat = 0.0,
            charges = bakedSpec.maxImpulseCharges,
            lastUpdatedMs = nowMs,
            lastChargeRegenMs = nowMs,
            overheated = false
        )

        fun initial(spec: SuitMk1Spec, nowMs: Long): SuitFlightState =
            initial(spec.toBakedSpec(), nowMs)
    }
}

data class ImpulseEvaluation(
    val succeeded: Boolean,
    val failureReason: ImpulseFailureReason?,
    val state: SuitFlightState,
    val effectiveThrustMultiplier: Double,
    val costMultiplier: Double,
    val fuelConsumed: Int,
    val heatAdded: Double
)

/**
 * Pure, allocation-free flight physics & lazy thermal dissipation model (Phase 2.5 data-driven).
 * Atmospheric constants ([AtmosphereProfile]) are decoupled from suit [SuitBakedSpec], and
 * density thrust cap is supplied via [DynamicParameterRegistry.snapshot].
 */
object ImpulseThrusterPhysics {
    /**
     * Hysteresis recovery ratio (`H-4`): once a suit enters overheat lockout (reaching 100% `maxHeat`),
     * thrusters and weapons remain locked until passive cooling reduces heat to `<= 70%` of `maxHeat`.
     */
    const val OVERHEAT_RECOVERY_RATIO: Double = 0.70

    /**
     * Local atmospheric density: rho(y) = rho_0 * max(0, 1 - max(0, y - Y_base) / H)
     */
    fun atmosphericDensity(altitudeY: Double, atmosphere: AtmosphereProfile): Double {
        val heightAboveBase = max(0.0, altitudeY - atmosphere.yBase)
        return atmosphere.rho0 * max(0.0, 1.0 - heightAboveBase / atmosphere.atmosphereHeight)
    }

    fun atmosphericDensity(altitudeY: Double, spec: SuitMk1Spec = SuitMk1Spec.DEFAULT): Double =
        atmosphericDensity(altitudeY, spec.toAtmosphereProfile())

    /**
     * Effective thrust multiplier: E_thrust(y) = (1 - alpha) + alpha * min(densityCap, rho(y))
     */
    fun effectiveThrustMultiplier(
        altitudeY: Double,
        bakedSpec: SuitBakedSpec,
        atmosphere: AtmosphereProfile,
        maxThrustDensityCap: Double = DynamicParameterRegistry.snapshot().maxThrustDensityCap
    ): Double {
        val rho = atmosphericDensity(altitudeY, atmosphere)
        return (1.0 - bakedSpec.alpha) + bakedSpec.alpha * min(maxThrustDensityCap, rho)
    }

    fun effectiveThrustMultiplier(altitudeY: Double, spec: SuitMk1Spec = SuitMk1Spec.DEFAULT): Double =
        effectiveThrustMultiplier(altitudeY, spec.toBakedSpec(), spec.toAtmosphereProfile())

    /**
     * Fuel/heat cost multiplier: M_cost(y) = 1 + beta * max(0, 1 - rho(y))
     */
    fun costMultiplier(
        altitudeY: Double,
        bakedSpec: SuitBakedSpec,
        atmosphere: AtmosphereProfile
    ): Double {
        val rho = atmosphericDensity(altitudeY, atmosphere)
        return 1.0 + bakedSpec.beta * max(0.0, 1.0 - rho)
    }

    fun costMultiplier(altitudeY: Double, spec: SuitMk1Spec = SuitMk1Spec.DEFAULT): Double =
        costMultiplier(altitudeY, spec.toBakedSpec(), spec.toAtmosphereProfile())

    /**
     * Advances lazy cooling and Impulse charge regeneration using elapsed timestamps.
     */
    fun advanceState(state: SuitFlightState, nowMs: Long, bakedSpec: SuitBakedSpec): SuitFlightState {
        val elapsedMs = max(0L, nowMs - state.lastUpdatedMs)
        val sanitizedHeat = if (state.heat.isFinite()) state.heat.coerceIn(0.0, bakedSpec.maxHeat) else bakedSpec.maxHeat
        val cooledHeat = max(0.0, sanitizedHeat - (elapsedMs / 1000.0) * bakedSpec.passiveCoolingPerSecond)

        var charges = state.charges.coerceIn(0, bakedSpec.maxImpulseCharges)
        var lastRegen = state.lastChargeRegenMs
        if (charges < bakedSpec.maxImpulseCharges && nowMs > lastRegen) {
            val regenElapsed = nowMs - lastRegen
            val needed = (bakedSpec.maxImpulseCharges - charges).toLong()
            val gainedLong = minOf(needed, regenElapsed / bakedSpec.chargeRegenMs)
            if (gainedLong > 0L) {
                charges = min(bakedSpec.maxImpulseCharges, charges + gainedLong.toInt())
                lastRegen = if (charges >= bakedSpec.maxImpulseCharges) {
                    nowMs
                } else {
                    lastRegen + gainedLong * bakedSpec.chargeRegenMs
                }
            }
        } else if (charges >= bakedSpec.maxImpulseCharges) {
            lastRegen = nowMs
        }

        val wasOverheated = state.overheated || !state.heat.isFinite() || sanitizedHeat >= bakedSpec.maxHeat - 1e-6
        val recoveryThreshold = bakedSpec.maxHeat * OVERHEAT_RECOVERY_RATIO
        val nextOverheated = if (wasOverheated) {
            cooledHeat > recoveryThreshold
        } else {
            cooledHeat >= bakedSpec.maxHeat - 1e-6
        }

        return state.copy(
            heat = cooledHeat,
            charges = charges,
            lastUpdatedMs = max(nowMs, state.lastUpdatedMs),
            lastChargeRegenMs = lastRegen,
            overheated = nextOverheated
        )
    }

    fun advanceState(state: SuitFlightState, nowMs: Long, spec: SuitMk1Spec = SuitMk1Spec.DEFAULT): SuitFlightState =
        advanceState(state, nowMs, spec.toBakedSpec())

    /**
     * Evaluates a single Impulse thruster firing attempt with explicit [SuitBakedSpec] and [AtmosphereProfile].
     */
    fun tryImpulse(
        current: SuitFlightState,
        altitudeY: Double,
        nowMs: Long,
        bakedSpec: SuitBakedSpec,
        atmosphere: AtmosphereProfile,
        maxThrustDensityCap: Double = DynamicParameterRegistry.snapshot().maxThrustDensityCap
    ): ImpulseEvaluation {
        val advanced = advanceState(current, nowMs, bakedSpec)
        val thrustMult = effectiveThrustMultiplier(altitudeY, bakedSpec, atmosphere, maxThrustDensityCap)
        val costMult = costMultiplier(altitudeY, bakedSpec, atmosphere)
        val fuelCost = ceil(bakedSpec.impulseFuelCost * costMult).toInt().coerceAtLeast(1)
        val heatGain = bakedSpec.impulseHeatGain * costMult

        // H-4: Block firing when locked in overheat hysteresis OR when this impulse would exceed maxHeat.
        if (advanced.overheated || advanced.heat >= bakedSpec.maxHeat || (advanced.heat + heatGain) > bakedSpec.maxHeat) {
            return ImpulseEvaluation(
                succeeded = false,
                failureReason = ImpulseFailureReason.OVERHEATED,
                state = advanced,
                effectiveThrustMultiplier = thrustMult,
                costMultiplier = costMult,
                fuelConsumed = 0,
                heatAdded = 0.0
            )
        }
        if (advanced.charges <= 0) {
            return ImpulseEvaluation(
                succeeded = false,
                failureReason = ImpulseFailureReason.NO_CHARGES,
                state = advanced,
                effectiveThrustMultiplier = thrustMult,
                costMultiplier = costMult,
                fuelConsumed = 0,
                heatAdded = 0.0
            )
        }
        if (advanced.fuel < fuelCost) {
            return ImpulseEvaluation(
                succeeded = false,
                failureReason = ImpulseFailureReason.INSUFFICIENT_FUEL,
                state = advanced,
                effectiveThrustMultiplier = thrustMult,
                costMultiplier = costMult,
                fuelConsumed = 0,
                heatAdded = 0.0
            )
        }

        val nextHeat = (advanced.heat + heatGain).coerceAtMost(bakedSpec.maxHeat)
        val nextOverheated = nextHeat >= bakedSpec.maxHeat - 1e-6
        val nextState = advanced.copy(
            fuel = advanced.fuel - fuelCost,
            heat = nextHeat,
            charges = advanced.charges - 1,
            lastUpdatedMs = nowMs,
            lastChargeRegenMs = if (advanced.charges == bakedSpec.maxImpulseCharges) nowMs else advanced.lastChargeRegenMs,
            overheated = nextOverheated
        )
        return ImpulseEvaluation(
            succeeded = true,
            failureReason = null,
            state = nextState,
            effectiveThrustMultiplier = thrustMult,
            costMultiplier = costMult,
            fuelConsumed = fuelCost,
            heatAdded = heatGain
        )
    }

    fun tryImpulse(
        current: SuitFlightState,
        altitudeY: Double,
        nowMs: Long,
        spec: SuitMk1Spec = SuitMk1Spec.DEFAULT
    ): ImpulseEvaluation = tryImpulse(
        current = current,
        altitudeY = altitudeY,
        nowMs = nowMs,
        bakedSpec = spec.toBakedSpec(),
        atmosphere = spec.toAtmosphereProfile()
    )
}
