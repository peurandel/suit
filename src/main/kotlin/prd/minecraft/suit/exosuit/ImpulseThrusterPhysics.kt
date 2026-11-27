package prd.minecraft.suit.exosuit

import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

enum class ImpulseFailureReason {
    OVERHEATED,
    NO_CHARGES,
    INSUFFICIENT_FUEL
}

data class SuitFlightState(
    val fuel: Int,
    val heat: Double,
    val charges: Int,
    val lastUpdatedMs: Long,
    val lastChargeRegenMs: Long
) {
    companion object {
        fun initial(spec: SuitMk1Spec, nowMs: Long): SuitFlightState = SuitFlightState(
            fuel = spec.maxFuel,
            heat = 0.0,
            charges = spec.maxImpulseCharges,
            lastUpdatedMs = nowMs,
            lastChargeRegenMs = nowMs
        )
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
 * Pure, allocation-free flight physics & lazy thermal dissipation model for Standard Suit Mk.1
 * (`.agent/specs/suit_and_weapon_design_v1.1.md` §2.3 & §7).
 */
object ImpulseThrusterPhysics {
    /**
     * Local atmospheric density: rho(y) = rho_0 * max(0, 1 - max(0, y - Y_base) / H)
     */
    fun atmosphericDensity(altitudeY: Double, spec: SuitMk1Spec = SuitMk1Spec.DEFAULT): Double {
        val heightAboveBase = max(0.0, altitudeY - spec.yBase)
        return spec.rho0 * max(0.0, 1.0 - heightAboveBase / spec.atmosphereHeight)
    }

    /**
     * Effective thrust multiplier: E_thrust(y) = (1 - alpha) + alpha * min(1.5, rho(y))
     */
    fun effectiveThrustMultiplier(altitudeY: Double, spec: SuitMk1Spec = SuitMk1Spec.DEFAULT): Double {
        val rho = atmosphericDensity(altitudeY, spec)
        return (1.0 - spec.alpha) + spec.alpha * min(1.5, rho)
    }

    /**
     * Fuel/heat cost multiplier: M_cost(y) = 1 + beta * max(0, 1 - rho(y))
     */
    fun costMultiplier(altitudeY: Double, spec: SuitMk1Spec = SuitMk1Spec.DEFAULT): Double {
        val rho = atmosphericDensity(altitudeY, spec)
        return 1.0 + spec.beta * max(0.0, 1.0 - rho)
    }

    /**
     * Advances lazy cooling and Impulse charge regeneration using elapsed timestamps.
     */
    fun advanceState(state: SuitFlightState, nowMs: Long, spec: SuitMk1Spec = SuitMk1Spec.DEFAULT): SuitFlightState {
        val elapsedMs = max(0L, nowMs - state.lastUpdatedMs)
        val cooledHeat = max(0.0, state.heat - (elapsedMs / 1000.0) * spec.passiveCoolingPerSecond)

        var charges = state.charges
        var lastRegen = state.lastChargeRegenMs
        if (charges < spec.maxImpulseCharges && nowMs > lastRegen) {
            val regenElapsed = nowMs - lastRegen
            val gained = (regenElapsed / spec.chargeRegenMs).toInt()
            if (gained > 0) {
                charges = min(spec.maxImpulseCharges, charges + gained)
                lastRegen = if (charges >= spec.maxImpulseCharges) {
                    nowMs
                } else {
                    lastRegen + gained.toLong() * spec.chargeRegenMs
                }
            }
        } else if (charges >= spec.maxImpulseCharges) {
            lastRegen = nowMs
        }

        return state.copy(
            heat = cooledHeat,
            charges = charges,
            lastUpdatedMs = max(nowMs, state.lastUpdatedMs),
            lastChargeRegenMs = lastRegen
        )
    }

    /**
     * Evaluates a single Impulse thruster firing attempt.
     */
    fun tryImpulse(
        current: SuitFlightState,
        altitudeY: Double,
        nowMs: Long,
        spec: SuitMk1Spec = SuitMk1Spec.DEFAULT
    ): ImpulseEvaluation {
        val advanced = advanceState(current, nowMs, spec)
        val thrustMult = effectiveThrustMultiplier(altitudeY, spec)
        val costMult = costMultiplier(altitudeY, spec)
        val fuelCost = ceil(spec.impulseFuelCost * costMult).toInt().coerceAtLeast(1)
        val heatGain = spec.impulseHeatGain * costMult

        if (advanced.heat >= spec.maxHeat) {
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

        val nextState = advanced.copy(
            fuel = advanced.fuel - fuelCost,
            heat = (advanced.heat + heatGain).coerceAtMost(spec.maxHeat),
            charges = advanced.charges - 1,
            lastUpdatedMs = nowMs,
            lastChargeRegenMs = if (advanced.charges == spec.maxImpulseCharges) nowMs else advanced.lastChargeRegenMs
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
}
