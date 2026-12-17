package prd.minecraft.suit.planets

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import prd.minecraft.suit.config.DynamicParameterRegistry
import prd.minecraft.suit.config.ParameterValueType
import prd.minecraft.suit.core.persistence.SecurityAccessOutcome
import prd.minecraft.suit.core.persistence.SecurityPvpContext
import prd.minecraft.suit.core.persistence.SecurityPvpOutcome
import prd.minecraft.suit.core.persistence.SecurityTier
import java.time.Instant
import java.util.UUID

class PlanetarySecurityPolicyUnitTest {

    private fun samplePlanet(
        key: String,
        dim: String,
        tier: PlanetResourceTier,
        baseMilli: Int,
        orbitalY: Double = 320.0
    ): PlanetRecord = PlanetRecord(
        planetKey = key,
        dimensionId = dim,
        displayName = key,
        resourceTier = tier,
        baseSecurityMilli = baseMilli,
        minSecurityMilli = -1_000,
        maxSecurityMilli = 900,
        orbitalAltitudeY = orbitalY,
        orbitalDimensionId = null,
        warpX = 0.0,
        warpY = 192.0,
        warpZ = 0.0,
        enabled = true,
        updatedByProposalId = null,
        updatedAt = Instant.EPOCH
    )

    @Test
    fun `INV-SEC-001 resolves Mothership interior 1_0, orbited auto 1_0, non-orbited base rating, and orbital space separation`() {
        val cache = PlanetSecuritySnapshotCache()
        val alpha = samplePlanet("alpha", "suit:alpha", PlanetResourceTier.LOW_TIER, 500)
        val beta = samplePlanet("beta", "suit:beta", PlanetResourceTier.MID_TIER, 200)
        val omega = samplePlanet("omega", "suit:omega", PlanetResourceTier.HIGH_TIER_CATALYST, -500)
        cache.publish(
            PlanetSecuritySnapshot(
                planetsByKey = mapOf("alpha" to alpha, "beta" to beta, "omega" to omega),
                planetsByDimension = mapOf(alpha.dimensionId to alpha, beta.dimensionId to beta, omega.dimensionId to omega),
                orbitedPlanetKey = "beta",
                orbitedDimensionId = "suit:beta"
            )
        )
        val evaluator = PlanetarySecurityEvaluator(cache) { SecurityLawConfig(orbitalSecurityEnabled = true) }

        // Mothership interior is ALWAYS 1.0 regardless of planet
        val core = evaluator.resolveSecurityAt("suit:omega", 0.0, 64.0, 0.0, isMothershipInterior = true)
        assertEquals(1_000, core.effectiveSecurityMilli)
        assertEquals(SecurityTier.MOTHERSHIP_CORE, core.tier)

        // Orbited planet beta auto-elevates from 0.2 -> 1.0
        val betaSurface = evaluator.resolveSecurityAt("suit:beta", 10.0, 70.0, 10.0)
        assertEquals(1_000, betaSurface.effectiveSecurityMilli)
        assertEquals(SecurityTier.HIGH_SEC, betaSurface.tier)
        assertTrue(betaSurface.isOrbitedByMothership)

        // Above orbital_altitude_y on beta -> orbital space (ship combat lawful)
        val betaOrbit = evaluator.resolveSecurityAt("suit:beta", 10.0, 350.0, 10.0)
        assertTrue(betaOrbit.isOrbitalSpace)
        assertEquals(SecurityTier.NULL_SEC, betaOrbit.tier)

        // Non-orbited alpha uses baseSecurityMilli (0.5 -> HIGH_SEC)
        val alphaSurface = evaluator.resolveSecurityAt("suit:alpha", 0.0, 64.0, 0.0)
        assertEquals(500, alphaSurface.effectiveSecurityMilli)
        assertEquals(SecurityTier.HIGH_SEC, alphaSurface.tier)

        // Omega is Null-Sec (-0.5)
        val omegaSurface = evaluator.resolveSecurityAt("suit:omega", 0.0, 64.0, 0.0)
        assertEquals(-500, omegaSurface.effectiveSecurityMilli)
        assertEquals(SecurityTier.NULL_SEC, omegaSurface.tier)
    }

    @Test
    fun `INV-SEC-001 and INV-SEC-002 enforce Safety Pin, Low-Sec WAR exception, High-Sec WAR prohibition, and -0_5 access ban formula`() {
        val law = SecurityLawConfig(orbitalSecurityEnabled = true)
        // Formula check: -0.5 -> 1.0, -1.0 -> 0.9, -3.0 -> 0.5, -5.5 -> 0.0
        assertNull(PlanetarySecurityEvaluator.computeForbiddenSecurityFromMilli(0, law))
        assertNull(PlanetarySecurityEvaluator.computeForbiddenSecurityFromMilli(-499, law))
        assertEquals(1_000, PlanetarySecurityEvaluator.computeForbiddenSecurityFromMilli(-500, law))
        assertEquals(900, PlanetarySecurityEvaluator.computeForbiddenSecurityFromMilli(-1_000, law))
        assertEquals(500, PlanetarySecurityEvaluator.computeForbiddenSecurityFromMilli(-3_000, law))
        assertEquals(0, PlanetarySecurityEvaluator.computeForbiddenSecurityFromMilli(-5_500, law))

        val attacker = UUID.randomUUID()
        val victim = UUID.randomUUID()
        val highPlanet = samplePlanet("high", "suit:high", PlanetResourceTier.LOW_TIER, 700)
        val lowPlanet = samplePlanet("low", "suit:low", PlanetResourceTier.MID_TIER, 300)
        val cache = PlanetSecuritySnapshotCache()
        cache.publish(
            PlanetSecuritySnapshot(
                planetsByKey = mapOf("high" to highPlanet, "low" to lowPlanet),
                planetsByDimension = mapOf(highPlanet.dimensionId to highPlanet, lowPlanet.dimensionId to lowPlanet),
                standingsByUser = mapOf(
                    attacker to PlayerSecurityRecord(
                        userUuid = attacker,
                        standingMilli = -3_000,
                        safetyPinEnabled = true,
                        criminalFlagUntil = null,
                        outlawSince = Instant.EPOCH,
                        fineCountToday = 0,
                        fineWindowStartedAt = null,
                        lastFineAt = null,
                        totalFineRecoveries = 0,
                        enlistmentPermanentlyBanned = false,
                        updatedAt = Instant.EPOCH
                    )
                )
            )
        )
        val evaluator = PlanetarySecurityEvaluator(cache) { law }

        // Default Safety Pin blocks accidental hit in High-Sec
        val safeHit = evaluator.evaluatePvpLegality(
            SecurityPvpContext(attacker, victim, "suit:high", 0.0, 64.0, 0.0, isFormalGuildWar = true)
        )
        assertEquals(SecurityPvpOutcome.BLOCKED_BY_SAFETY_PIN, safeHit.outcome)
        assertFalse(safeHit.allowDamage)

        // Low-Sec official WAR is a legal exception even with Safety Pin enabled
        val lowWarHit = evaluator.evaluatePvpLegality(
            SecurityPvpContext(attacker, victim, "suit:low", 0.0, 64.0, 0.0, isFormalGuildWar = true)
        )
        assertEquals(SecurityPvpOutcome.LEGAL_EXCEPTION, lowWarHit.outcome)
        assertTrue(lowWarHit.allowDamage)

        // Standing -3.0 triggers INTERCEPT_WARNING in 0.7 High-Sec, ALLOWED in 0.3 Low-Sec
        val highAccess = evaluator.evaluateAreaAccess(attacker, "suit:high", 0.0, 64.0, 0.0)
        assertEquals(SecurityAccessOutcome.INTERCEPT_WARNING, highAccess.outcome)
        val lowAccess = evaluator.evaluateAreaAccess(attacker, "suit:low", 0.0, 64.0, 0.0)
        assertEquals(SecurityAccessOutcome.ALLOWED, lowAccess.outcome)
    }

    @Test
    fun `INV-SEC-004 OrbitalEnforcementRuntime scales delay from 1_0 to 0_5, escalates Stage 1 to Stage 2, and enforces concurrency cap`() {
        var now = 1_000L
        val law = SecurityLawConfig(
            orbitalSecurityEnabled = true,
            highSecDelay10Ms = 1_000L,
            highSecDelay05Ms = 18_000L,
            maxConcurrentInterceptions = 2
        )
        assertEquals(1_000L, PlanetarySecurityEvaluator.computeHighSecResponseDelayMs(1_000, law))
        assertEquals(18_000L, PlanetarySecurityEvaluator.computeHighSecResponseDelayMs(500, law))
        assertEquals(9_500L, PlanetarySecurityEvaluator.computeHighSecResponseDelayMs(750, law))

        val runtime = OrbitalEnforcementRuntime(lawProvider = { law }, clockMs = { now })
        val u1 = UUID.randomUUID()
        val u2 = UUID.randomUUID()
        val u3 = UUID.randomUUID()

        assertTrue(runtime.dispatchHighSecInterception(u1, "suit:high", 0.0, 64.0, 0.0, 1_000, "test1"))
        assertTrue(runtime.dispatchHighSecInterception(u2, "suit:high", 0.0, 64.0, 0.0, 500, "test2"))
        // 3rd concurrent offender throttled by maxConcurrentInterceptions=2 (20 TPS guard)
        assertFalse(runtime.dispatchHighSecInterception(u3, "suit:high", 0.0, 64.0, 0.0, 1_000, "test3"))
        assertEquals(2, runtime.activeInterceptionCount())

        // At +1000ms: u1 transitions to STAGE1_AI_SUIT, u2 still PENDING_DELAY
        now += 1_000L
        val t1 = runtime.advanceSessions(now)
        assertEquals(listOf(u1), t1.map { it.targetUuid })
        assertEquals(InterceptionStage.STAGE1_AI_SUIT, runtime.sessionOf(u1)?.stage)
        assertEquals(InterceptionStage.PENDING_DELAY, runtime.sessionOf(u2)?.stage)

        // At +12000ms more: u1 survives Stage 1 -> escalates to STAGE2_ORBITAL_WEAPON
        now += OrbitalEnforcementRuntime.STAGE1_DURATION_MS
        val t2 = runtime.advanceSessions(now)
        assertTrue(t2.any { it.targetUuid == u1 && it.stage == InterceptionStage.STAGE2_ORBITAL_WEAPON })
    }

    @Test
    fun `INV-SEC-003 and INV-CNC-002 PlanetsCommand gate defaults closed and decree adapter extracts AMNESTY_DEAL lock targets`() {
        assertFalse(PlanetsCommand.isOrbitalSecurityMutationAllowed(SecurityLawConfig(orbitalSecurityEnabled = false)))
        assertTrue(PlanetsCommand.isOrbitalSecurityMutationAllowed(SecurityLawConfig(orbitalSecurityEnabled = true)))

        val adapter = PlanetsCouncilDecreeAdapter(dbProvider = { null })
        val target = UUID.randomUUID()
        assertEquals(
            setOf(target),
            adapter.extractLockUserUuids(
                "AMNESTY_DEAL",
                """{"targetUserUuid":"$target","indemnityCoins":500,"probationHours":12}"""
            )
        )
        assertEquals(
            emptySet<UUID>(),
            adapter.extractLockUserUuids("SET_PLANET_SECURITY", """{"planetKey":"alpha","baseSecurityMilli":800}""")
        )
        assertEquals(
            emptySet<UUID>(),
            adapter.extractLockUserUuids("AMNESTY_DEAL", """{"targetUserUuid":"not-a-uuid"}""")
        )
        assertFalse(
            adapter.validateProposalPayload(
                "AMNESTY_DEAL",
                """{"targetUserUuid":"$target","indemnityCoins":0,"probationHours":0}"""
            ).first
        )
        assertTrue(
            adapter.validateProposalPayload(
                "AMNESTY_DEAL",
                """{"targetUserUuid":"$target","indemnityCoins":0,"probationHours":24}"""
            ).first
        )
    }

    @Test
    fun `PlanetsModuleBootstrap preload defaults fail-open in CBT and PlanetsCommand cooldown throttles rapid spam`() {
        prd.minecraft.suit.config.DynamicParameterRegistry.resetToDefaults()
        PlanetsCommand.cooldown.reset()
        try {
            assertFalse(PlanetsModuleBootstrap().failClosedInProdOnPreloadFailure)

            val player = UUID.randomUUID()
            assertEquals(0L, PlanetsCommand.cooldown.tryAcquire(player, nowMs = 10_000L))
            val wait = PlanetsCommand.cooldown.tryAcquire(player, nowMs = 10_250L)
            assertTrue(wait > 0L, "Expected cooldown wait > 0ms within 1s window")
            assertEquals(0L, PlanetsCommand.cooldown.tryAcquire(player, nowMs = 11_000L))
        } finally {
            PlanetsCommand.cooldown.reset()
            prd.minecraft.suit.config.DynamicParameterRegistry.resetToDefaults()
        }
    }

    @Test
    fun `INV-SEC-004 OrbitalEnforcementRuntime matches target dimension strictly and retains sessions until expiry`() {
        var now = 10_000L
        val law = SecurityLawConfig(
            orbitalSecurityEnabled = true,
            highSecDelay10Ms = 1_000L,
            highSecDelay05Ms = 10_000L,
            maxConcurrentInterceptions = 4
        )
        val runtime = OrbitalEnforcementRuntime(lawProvider = { law }, clockMs = { now })
        val offender = UUID.randomUUID()
        assertTrue(runtime.dispatchHighSecInterception(offender, "suit:high_alpha", 0.0, 64.0, 0.0, 1_000, "gank"))

        assertTrue(runtime.isPlayerInTargetDimension("suit:high_alpha", "suit:high_alpha"))
        assertFalse(runtime.isPlayerInTargetDimension("suit:high_alpha", "minecraft:overworld"))
        assertFalse(runtime.isPlayerInTargetDimension("suit:high_alpha", "minecraft:the_nether"))

        now += 1_000L
        runtime.advanceSessions(now)
        assertEquals(InterceptionStage.STAGE1_AI_SUIT, runtime.sessionOf(offender)?.stage)
        // Session stays retained prior to full stage expiration (not wiped on disconnect)
        assertEquals(1, runtime.activeInterceptionCount())
    }

    @Test
    fun `S4-01 OrbitalEnforcementRuntime preserves escalated stage and earliest deadlines across dimension hops`() {
        var now = 10_000L
        val law = SecurityLawConfig(
            orbitalSecurityEnabled = true,
            highSecDelay10Ms = 1_000L,
            highSecDelay05Ms = 18_000L,
            maxConcurrentInterceptions = 4
        )
        val runtime = OrbitalEnforcementRuntime(lawProvider = { law }, clockMs = { now })
        val offender = UUID.randomUUID()

        // 1. Dispatch slow High-Sec (0.5 -> +18,000ms)
        assertTrue(runtime.dispatchHighSecInterception(offender, "suit:high_a", 0.0, 64.0, 0.0, 500, "slow"))
        assertEquals("suit:high_a", runtime.sessionOf(offender)?.dimensionId)
        assertEquals(28_000L, runtime.sessionOf(offender)?.stage1StartsAtMs)

        // 2. Same dimension but faster response (1.0 -> +1,000ms) shortens stage1At instead of keeping slow timer
        now += 500L
        assertTrue(runtime.dispatchHighSecInterception(offender, "suit:high_a", 0.0, 64.0, 0.0, 1_000, "fast"))
        assertEquals(11_500L, runtime.sessionOf(offender)?.stage1StartsAtMs)

        // 3. Hopping to another 0.5 High-Sec dimension updates dimensionId WITHOUT resetting stage1At back to 29,000L
        now += 500L
        assertTrue(runtime.dispatchHighSecInterception(offender, "suit:high_b", 0.0, 64.0, 0.0, 500, "dim-hop"))
        assertEquals("suit:high_b", runtime.sessionOf(offender)?.dimensionId)
        assertEquals(11_500L, runtime.sessionOf(offender)?.stage1StartsAtMs)
        assertEquals(23_500L, runtime.sessionOf(offender)?.stage2StartsAtMs)

        // 4. Advance into STAGE1_AI_SUIT, then hop back to suit:high_a: stage MUST stay STAGE1_AI_SUIT (no regression)
        now = 12_000L
        runtime.advanceSessions(now)
        assertEquals(InterceptionStage.STAGE1_AI_SUIT, runtime.sessionOf(offender)?.stage)
        assertTrue(runtime.dispatchHighSecInterception(offender, "suit:high_a", 0.0, 64.0, 0.0, 500, "dim-hop-stage1"))
        assertEquals("suit:high_a", runtime.sessionOf(offender)?.dimensionId)
        assertEquals(InterceptionStage.STAGE1_AI_SUIT, runtime.sessionOf(offender)?.stage)
        assertEquals(23_500L, runtime.sessionOf(offender)?.stage2StartsAtMs)

        // 5. Advance into STAGE2_ORBITAL_WEAPON, then hop dimension again: stage MUST stay STAGE2_ORBITAL_WEAPON
        now = 23_500L
        val transitions = runtime.advanceSessions(now)
        assertTrue(transitions.any { it.targetUuid == offender && it.stage == InterceptionStage.STAGE2_ORBITAL_WEAPON })
        assertTrue(runtime.dispatchHighSecInterception(offender, "suit:high_b", 0.0, 64.0, 0.0, 500, "dim-hop-stage2"))
        assertEquals("suit:high_b", runtime.sessionOf(offender)?.dimensionId)
        assertEquals(InterceptionStage.STAGE2_ORBITAL_WEAPON, runtime.sessionOf(offender)?.stage)
    }

    @Test
    fun `INV-SEC-004 OrbitalEnforcementRuntime issues temporary execution warrant and alert on Stage 2 evasion`() {
        var now = 50_000L
        val law = SecurityLawConfig(
            orbitalSecurityEnabled = true,
            highSecDelay10Ms = 1_000L,
            highSecDelay05Ms = 18_000L,
            maxConcurrentInterceptions = 4,
            orbitalExecutionWarrantTtlMs = 120_000L
        )
        val alerts = mutableListOf<Triple<UUID, String, Long>>()
        val runtime = OrbitalEnforcementRuntime(
            lawProvider = { law },
            clockMs = { now },
            onEvasionDetected = { uuid, dim, _, expiresAt -> alerts.add(Triple(uuid, dim, expiresAt)) }
        )
        val evader = UUID.randomUUID()
        val killedTarget = UUID.randomUUID()

        assertTrue(runtime.dispatchHighSecInterception(evader, "suit:high_a", 0.0, 64.0, 0.0, 1_000, "gank"))
        now += 1_000L
        runtime.advanceSessions(now) // STAGE1
        now += OrbitalEnforcementRuntime.STAGE1_DURATION_MS
        runtime.advanceSessions(now) // STAGE2

        // Stage 2 window expires unexecuted (e.g., player logged out for 7s) -> issues warrant & fires alert once
        now += OrbitalEnforcementRuntime.STAGE2_DURATION_MS
        runtime.advanceSessions(now)
        assertNull(runtime.sessionOf(evader))
        val warrant = runtime.pendingWarrantOf(evader)
        assertNotNull(warrant)
        assertEquals(now + 120_000L, warrant!!.expiresAtMs)
        assertEquals(1, alerts.size)
        assertEquals(evader, alerts[0].first)
        assertEquals("suit:high_a", alerts[0].second)

        // Subsequent ticks while warrant is active do NOT duplicate alerts; warrant expires cleanly after TTL
        now += 60_000L
        runtime.advanceSessions(now)
        assertNotNull(runtime.pendingWarrantOf(evader))
        assertEquals(1, alerts.size)
        now += 60_000L
        runtime.advanceSessions(now)
        assertNull(runtime.pendingWarrantOf(evader))
        assertEquals(0, runtime.activeWarrantCount())

        // Clearing target on death removes active session & never issues an evasion warrant
        assertTrue(runtime.dispatchHighSecInterception(killedTarget, "suit:high_a", 0.0, 64.0, 0.0, 1_000, "gank"))
        now += 1_000L
        runtime.advanceSessions(now)
        runtime.clearTarget(killedTarget)
        now += 30_000L
        runtime.advanceSessions(now)
        assertNull(runtime.pendingWarrantOf(killedTarget))
        assertEquals(1, alerts.size)
    }

    @Test
    fun `S4-05 PlanetSecuritySnapshotCache reset preserves monotonic version and never drops subsequent dirty state`() {
        val cache = PlanetSecuritySnapshotCache()
        val alpha = samplePlanet("alpha", "suit:alpha", PlanetResourceTier.LOW_TIER, 500)
        cache.publish(
            PlanetSecuritySnapshot(
                planetsByKey = mapOf("alpha" to alpha),
                planetsByDimension = mapOf(alpha.dimensionId to alpha)
            )
        )
        val vPublished = cache.snapshot().version
        assertTrue(vPublished > 0L)

        cache.reset()
        val vReset = cache.snapshot().version
        assertTrue(vReset > vPublished, "reset() must monotonically advance snapshot version instead of resetting to 0")
        assertTrue(cache.snapshot().planetsByKey.isEmpty())

        cache.markDirty()
        assertTrue(cache.isDirty())

        cache.publish(
            PlanetSecuritySnapshot(
                planetsByKey = mapOf("alpha" to alpha),
                planetsByDimension = mapOf(alpha.dimensionId to alpha)
            )
        )
        assertTrue(cache.snapshot().version > vReset)
        assertFalse(cache.isDirty())
    }

    @Test
    fun `C-02 accomplice repair support applies only on High or Low-Sec planetary surface for criminal, outlaw, or hostile targets`() {
        val cache = PlanetSecuritySnapshotCache()
        val high = samplePlanet("high", "suit:high", PlanetResourceTier.LOW_TIER, 700, orbitalY = 300.0)
        val low = samplePlanet("low", "suit:low", PlanetResourceTier.MID_TIER, 200, orbitalY = 300.0)
        val nul = samplePlanet("nul", "suit:null", PlanetResourceTier.HIGH_TIER_CATALYST, -500, orbitalY = 300.0)
        val criminal = UUID.randomUUID()
        val outlaw = UUID.randomUUID()
        val clean = UUID.randomUUID()
        cache.publish(
            PlanetSecuritySnapshot(
                planetsByKey = mapOf("high" to high, "low" to low, "nul" to nul),
                planetsByDimension = mapOf(high.dimensionId to high, low.dimensionId to low, nul.dimensionId to nul),
                standingsByUser = mapOf(
                    criminal to PlayerSecurityRecord(
                        userUuid = criminal,
                        standingMilli = 0,
                        safetyPinEnabled = true,
                        criminalFlagUntil = Instant.now().plusSeconds(120),
                        outlawSince = null,
                        fineCountToday = 0,
                        fineWindowStartedAt = null,
                        lastFineAt = null,
                        totalFineRecoveries = 0,
                        enlistmentPermanentlyBanned = false,
                        updatedAt = Instant.EPOCH
                    ),
                    outlaw to PlayerSecurityRecord(
                        userUuid = outlaw,
                        standingMilli = -2_000,
                        safetyPinEnabled = true,
                        criminalFlagUntil = null,
                        outlawSince = Instant.EPOCH,
                        fineCountToday = 0,
                        fineWindowStartedAt = null,
                        lastFineAt = null,
                        totalFineRecoveries = 0,
                        enlistmentPermanentlyBanned = false,
                        updatedAt = Instant.EPOCH
                    )
                )
            )
        )
        val evaluator = PlanetarySecurityEvaluator(cache) { SecurityLawConfig(orbitalSecurityEnabled = true) }

        fun isAccompliceEligible(dim: String, y: Double, isMothership: Boolean, target: UUID): Boolean {
            val sec = evaluator.resolveSecurityAt(dim, 0.0, y, 0.0, isMothershipInterior = isMothership)
            val st = evaluator.playerStanding(target)
            return !sec.isMothershipInterior &&
                !sec.isOrbitalSpace &&
                (sec.tier == SecurityTier.HIGH_SEC || sec.tier == SecurityTier.LOW_SEC) &&
                (st.isCriminalFlagged || st.isOutlaw || st.isMothershipHostile)
        }

        // High-Sec & Low-Sec surface supporting criminal/outlaw -> triggers accomplice
        assertTrue(isAccompliceEligible("suit:high", 64.0, false, criminal))
        assertTrue(isAccompliceEligible("suit:low", 64.0, false, outlaw))

        // Clean target, Null-Sec, Orbital Space above orbitalY, or Mothership interior -> excluded
        assertFalse(isAccompliceEligible("suit:high", 64.0, false, clean))
        assertFalse(isAccompliceEligible("suit:null", 64.0, false, criminal))
        assertFalse(isAccompliceEligible("suit:high", 350.0, false, criminal))
        assertFalse(isAccompliceEligible("suit:high", 64.0, true, criminal))
    }

    @Test
    fun `fine_sink_mode custom validator and council AMEND_SECURITY_LAW accept TREASURY or BURN and reject invalid values`() {
        PlanetsModule.registerDynamicParameterValidators()

        for (valid in listOf("TREASURY", "BURN", "burn", "treasury")) {
            DynamicParameterRegistry.validateValueAgainstConstraints(
                paramKey = PlanetsModule.PARAM_FINE_SINK_MODE,
                valueType = ParameterValueType.STRING,
                rawValue = valid,
                minValue = null,
                maxValue = null
            )
        }
        for (invalid in listOf("", " ", "INVALID", " TREASURY ", "BURN ")) {
            assertThrows(IllegalArgumentException::class.java) {
                DynamicParameterRegistry.validateValueAgainstConstraints(
                    paramKey = PlanetsModule.PARAM_FINE_SINK_MODE,
                    valueType = ParameterValueType.STRING,
                    rawValue = invalid,
                    minValue = null,
                    maxValue = null
                )
            }
        }

        val adapter = PlanetsCouncilDecreeAdapter(dbProvider = { null })
        assertTrue(
            adapter.validateProposalPayload(
                "AMEND_SECURITY_LAW",
                """{"parameters":{"planets.law.fine_sink_mode":"BURN"}}"""
            ).first
        )
        assertFalse(
            adapter.validateProposalPayload(
                "AMEND_SECURITY_LAW",
                """{"parameters":{"planets.law.fine_sink_mode":"VOID_SINK"}}"""
            ).first
        )
        assertFalse(
            adapter.validateProposalPayload(
                "AMEND_SECURITY_LAW",
                """{"parameters":{"planets.law.fine_sink_mode":123}}"""
            ).first
        )
    }
}
