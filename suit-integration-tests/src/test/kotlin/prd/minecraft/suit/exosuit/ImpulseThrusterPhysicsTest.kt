package prd.minecraft.suit.exosuit

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import prd.minecraft.suit.mothership.MothershipSafezone
import prd.minecraft.suit.mothership.MothershipSafezoneConfig

class ImpulseThrusterPhysicsTest {
    private val spec = SuitMk1Spec.DEFAULT

    @Test
    fun `atmospheric density, thrust multiplier, and vacuum penalty follow generalized flight formula`() {
        // Sea level (Y = 64): rho = 1.0, E_thrust = 1.0, M_cost = 1.0
        assertEquals(1.0, ImpulseThrusterPhysics.atmosphericDensity(64.0, spec), 1e-6)
        assertEquals(1.0, ImpulseThrusterPhysics.effectiveThrustMultiplier(64.0, spec), 1e-6)
        assertEquals(1.0, ImpulseThrusterPhysics.costMultiplier(64.0, spec), 1e-6)

        // Vacuum (Y = 64 + 256 = 320): rho = 0.0, E_thrust = 1 - alpha = 0.7, M_cost = 1 + beta = 1.5
        assertEquals(0.0, ImpulseThrusterPhysics.atmosphericDensity(320.0, spec), 1e-6)
        assertEquals(1.0 - spec.alpha, ImpulseThrusterPhysics.effectiveThrustMultiplier(320.0, spec), 1e-6)
        assertEquals(1.0 + spec.beta, ImpulseThrusterPhysics.costMultiplier(320.0, spec), 1e-6)
    }

    @Test
    fun `impulse consumes 2 charges, regenerates over time, and applies lazy cooling`() {
        val t0 = 1_000_000L
        val initial = SuitFlightState.initial(spec, t0)

        val first = ImpulseThrusterPhysics.tryImpulse(initial, 64.0, t0, spec)
        assertTrue(first.succeeded)
        assertEquals(1, first.state.charges)
        assertEquals(spec.maxFuel - spec.impulseFuelCost, first.state.fuel)
        assertEquals(spec.impulseHeatGain, first.state.heat, 1e-6)

        val second = ImpulseThrusterPhysics.tryImpulse(first.state, 64.0, t0 + 100L, spec)
        assertTrue(second.succeeded)
        assertEquals(0, second.state.charges)

        // Third immediate firing fails with NO_CHARGES
        val third = ImpulseThrusterPhysics.tryImpulse(second.state, 64.0, t0 + 200L, spec)
        assertFalse(third.succeeded)
        assertEquals(ImpulseFailureReason.NO_CHARGES, third.failureReason)

        // After 1 chargeRegenMs (4s), 1 charge regenerates and lazy cooling reduces heat
        val afterRegen = ImpulseThrusterPhysics.tryImpulse(second.state, 64.0, t0 + spec.chargeRegenMs + 100L, spec)
        assertTrue(afterRegen.succeeded)
        assertTrue(afterRegen.state.heat < second.state.heat + spec.impulseHeatGain)
    }

    @Test
    fun `impulse rejects when overheated or out of fuel`() {
        val t0 = 2_000_000L
        val overheated = SuitFlightState.initial(spec, t0).copy(heat = spec.maxHeat)
        val heatRes = ImpulseThrusterPhysics.tryImpulse(overheated, 64.0, t0, spec)
        assertFalse(heatRes.succeeded)
        assertEquals(ImpulseFailureReason.OVERHEATED, heatRes.failureReason)

        val dry = SuitFlightState.initial(spec, t0).copy(fuel = spec.impulseFuelCost - 1)
        val fuelRes = ImpulseThrusterPhysics.tryImpulse(dry, 64.0, t0, spec)
        assertFalse(fuelRes.succeeded)
        assertEquals(ImpulseFailureReason.INSUFFICIENT_FUEL, fuelRes.failureReason)
    }

    @Test
    fun `mothership safezone evaluates dimension and squared radius boundary`() {
        val cfg = MothershipSafezoneConfig(
            dimensionId = "minecraft:overworld",
            centerX = 10.0,
            centerZ = -20.0,
            radius = 50.0
        )
        assertTrue(MothershipSafezone.isInside("minecraft:overworld", 10.0, -20.0, cfg))
        assertTrue(MothershipSafezone.isInside("minecraft:overworld", 60.0, -20.0, cfg)) // exact boundary (d=50)
        assertFalse(MothershipSafezone.isInside("minecraft:overworld", 60.1, -20.0, cfg))
        assertFalse(MothershipSafezone.isInside("minecraft:the_nether", 10.0, -20.0, cfg))
    }
}
