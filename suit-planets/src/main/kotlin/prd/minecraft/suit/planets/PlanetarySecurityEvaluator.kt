package prd.minecraft.suit.planets

import prd.minecraft.suit.config.DynamicParameterRegistry
import prd.minecraft.suit.core.persistence.EffectiveSecuritySnapshot
import prd.minecraft.suit.core.persistence.PlanetarySecurityPolicyPort
import prd.minecraft.suit.core.persistence.PlayerSecuritySnapshot
import prd.minecraft.suit.core.persistence.SecurityAccessOutcome
import prd.minecraft.suit.core.persistence.SecurityAccessVerdict
import prd.minecraft.suit.core.persistence.SecurityPvpContext
import prd.minecraft.suit.core.persistence.SecurityPvpOutcome
import prd.minecraft.suit.core.persistence.SecurityPvpVerdict
import prd.minecraft.suit.core.persistence.SecurityTier
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

/**
 * Pure deterministic O(1) lock-free orbital security policy evaluator (`ADR-024`, `INV-SEC-001 ~ 002`, `INV-THR-001`).
 * Reads ONLY from [PlanetSecuritySnapshotCache], [SecurityLawConfig], and volatile server-thread windows (zero DB I/O).
 */
class PlanetarySecurityEvaluator(
    private val snapshotCache: PlanetSecuritySnapshotCache,
    private val lawProvider: () -> SecurityLawConfig = defaultLawProvider()
) : PlanetarySecurityPolicyPort {

    private data class ProtectedLootRecord(
        val victimUuid: UUID,
        val dimensionId: String,
        val expiresAtMs: Long
    )

    // Volatile server-thread self-defense windows: (victimUuid to attackerUuid) -> expiresAtMs
    private val selfDefenseWindows = ConcurrentHashMap<Pair<UUID, UUID>, Long>()
    // High-Sec victim loot protection against suicide-gank alt looting: victimUuid -> ProtectedLootRecord
    private val highSecProtectedLoot = ConcurrentHashMap<UUID, ProtectedLootRecord>()

    companion object {
        const val SELF_DEFENSE_WINDOW_MS: Long = 60_000L

        @Volatile
        private var cachedLawEntry: Pair<prd.minecraft.suit.config.SystemParameterSnapshot, SecurityLawConfig>? = null

        internal fun defaultLawProvider(): () -> SecurityLawConfig = {
            val params = DynamicParameterRegistry.snapshot()
            val existing = cachedLawEntry
            if (existing != null && existing.first === params) {
                existing.second
            } else {
                val built = SecurityLawConfig.from(params)
                cachedLawEntry = params to built
                built
            }
        }

        /**
         * Exact `ADR-024` forbidden security tier formula:
         * Every `-banStandingStepMilli` (default `-500` = `-0.5`) below `0.0` expands forbidden tier by `banSecurityStepMilli` (default `100` = `0.1`) downward from `1.0` (`1000`):
         * - `-500` (`-0.5`) -> `1000` (`1.0` banned, incl. Mothership interior)
         * - `-1000` (`-1.0`) -> `900` (`0.9+` banned)
         * - `-3000` (`-3.0`) -> `500` (`0.5+` High-Sec fully banned — matches Trooper enlistment cap)
         * - `-5500` (`-5.5`) -> `0` (`0.0+` all protected space banned)
         */
        fun computeForbiddenSecurityFromMilli(standingMilli: Int, law: SecurityLawConfig): Int? {
            if (standingMilli > -law.banStandingStepMilli) return null
            val steps = abs(standingMilli) / law.banStandingStepMilli
            val fromMilli = SecurityLawConfig.MOTHERSHIP_CORE_SECURITY_MILLI - (steps - 1) * law.banSecurityStepMilli
            return fromMilli.coerceAtLeast(law.lowSecMinMilli)
        }

        /**
         * Linearly interpolates High-Sec retaliation delay between `1.0` (`highSecDelay10Ms`) and `highSecMinMilli` (`highSecDelay05Ms`).
         */
        fun computeHighSecResponseDelayMs(effectiveSecurityMilli: Int, law: SecurityLawConfig): Long {
            val highMin = law.highSecMinMilli
            if (effectiveSecurityMilli >= SecurityLawConfig.MOTHERSHIP_CORE_SECURITY_MILLI) {
                return law.highSecDelay10Ms
            }
            if (effectiveSecurityMilli <= highMin) {
                return law.highSecDelay05Ms
            }
            val span = (SecurityLawConfig.MOTHERSHIP_CORE_SECURITY_MILLI - highMin).toDouble()
            val ratio = (SecurityLawConfig.MOTHERSHIP_CORE_SECURITY_MILLI - effectiveSecurityMilli) / span
            return (law.highSecDelay10Ms + ratio * (law.highSecDelay05Ms - law.highSecDelay10Ms)).toLong()
                .coerceAtLeast(0L)
        }
    }

    override fun isOrbitalSecurityActive(): Boolean = lawProvider().orbitalSecurityEnabled

    override fun resolveSecurityAt(
        dimensionId: String,
        x: Double,
        y: Double,
        z: Double,
        isMothershipInterior: Boolean
    ): EffectiveSecuritySnapshot {
        val law = lawProvider()
        val snap = snapshotCache.snapshot()

        // Mothership interior is ALWAYS fixed at 1.0 (1000 milli) regardless of where the Mothership orbits.
        if (isMothershipInterior) {
            return EffectiveSecuritySnapshot(
                dimensionId = dimensionId,
                planetKey = snap.orbitedPlanetKey,
                effectiveSecurityMilli = SecurityLawConfig.MOTHERSHIP_CORE_SECURITY_MILLI,
                tier = SecurityTier.MOTHERSHIP_CORE,
                isMothershipInterior = true,
                isOrbitedByMothership = true,
                isOrbitalSpace = false
            )
        }

        // Dedicated orbital space dimension -> ship-to-ship orbital combat is lawful across all security tiers.
        if (dimensionId in snap.orbitalDimensions) {
            return EffectiveSecuritySnapshot(
                dimensionId = dimensionId,
                planetKey = null,
                effectiveSecurityMilli = -1_000,
                tier = SecurityTier.NULL_SEC,
                isMothershipInterior = false,
                isOrbitedByMothership = false,
                isOrbitalSpace = true
            )
        }

        val planet = snap.planetsByDimension[dimensionId]
        val isOrbited = (snap.orbitedDimensionId != null && snap.orbitedDimensionId == dimensionId) ||
            (planet != null && snap.orbitedPlanetKey != null && snap.orbitedPlanetKey == planet.planetKey)

        // Altitude separation: above planetary orbital_altitude_y is orbital space (ship combat legal).
        val isOrbitalSpace = planet != null && y >= planet.orbitalAltitudeY
        val effectiveMilli = when {
            isOrbited -> SecurityLawConfig.MOTHERSHIP_CORE_SECURITY_MILLI
            planet != null -> planet.baseSecurityMilli
            else -> -1_000 // Unregistered dimensions default to lawless wild (Null-Sec)
        }

        val tier = when {
            isOrbitalSpace -> SecurityTier.NULL_SEC
            effectiveMilli >= law.highSecMinMilli -> SecurityTier.HIGH_SEC
            effectiveMilli >= law.lowSecMinMilli -> SecurityTier.LOW_SEC
            else -> SecurityTier.NULL_SEC
        }

        return EffectiveSecuritySnapshot(
            dimensionId = dimensionId,
            planetKey = planet?.planetKey,
            effectiveSecurityMilli = effectiveMilli,
            tier = tier,
            isMothershipInterior = false,
            isOrbitedByMothership = isOrbited,
            isOrbitalSpace = isOrbitalSpace
        )
    }

    override fun playerStanding(userUuid: UUID, now: Instant): PlayerSecuritySnapshot {
        val law = lawProvider()
        val snap = snapshotCache.snapshot()
        val rec = snap.standingsByUser[userUuid] ?: return PlayerSecuritySnapshot.clean(userUuid)
        val enlistment = snap.activeEnlistmentByUser[userUuid]
        val isCriminal = rec.criminalFlagUntil != null && now.isBefore(rec.criminalFlagUntil)
        val isOutlaw = rec.outlawSince != null || rec.standingMilli <= -law.banStandingStepMilli
        val isHostile = rec.standingMilli <= SecurityLawConfig.MOTHERSHIP_HOSTILE_CEILING_MILLI
        return PlayerSecuritySnapshot(
            userUuid = userUuid,
            standingMilli = rec.standingMilli,
            safetyPinEnabled = rec.safetyPinEnabled,
            isCriminalFlagged = isCriminal,
            isOutlaw = isOutlaw,
            isMothershipHostile = isHostile,
            hasActiveEnlistmentPass = enlistment != null,
            enlistmentTempPassMinSecurityMilli = enlistment?.tempPassMinSecurityMilli,
            tradeSanctioned = rec.standingMilli <= law.tradeSanctionStandingMilli
        )
    }

    override fun evaluatePvpLegality(context: SecurityPvpContext): SecurityPvpVerdict {
        val law = lawProvider()
        val sec = resolveSecurityAt(
            dimensionId = context.dimensionId,
            x = context.x,
            y = context.y,
            z = context.z,
            isMothershipInterior = context.isMothershipInterior
        )
        if (!law.orbitalSecurityEnabled) {
            return SecurityPvpVerdict(SecurityPvpOutcome.LEGAL_UNRESTRICTED, true, sec.effectiveSecurityMilli, sec.tier, "orbital_security_disabled")
        }
        if (context.attackerUuid == context.victimUuid) {
            return SecurityPvpVerdict(SecurityPvpOutcome.LEGAL_UNRESTRICTED, true, sec.effectiveSecurityMilli, sec.tier, "self")
        }
        // Orbital ship combat & Null-Sec surface are completely unrestricted.
        if (sec.isOrbitalSpace || sec.tier == SecurityTier.NULL_SEC) {
            return SecurityPvpVerdict(SecurityPvpOutcome.LEGAL_UNRESTRICTED, true, sec.effectiveSecurityMilli, sec.tier, "null_sec_or_orbit")
        }

        val attacker = playerStanding(context.attackerUuid, context.now)
        val victim = playerStanding(context.victimUuid, context.now)

        // 1. Self-defense counter-attack exception
        if (hasActiveSelfDefenseWindow(context.attackerUuid, context.victimUuid, context.now)) {
            return SecurityPvpVerdict(SecurityPvpOutcome.LEGAL_EXCEPTION, true, sec.effectiveSecurityMilli, sec.tier, "self_defense")
        }

        // 2. Hunting already-flagged criminals / global outlaws / Mothership-hostile targets is lawful everywhere
        if (victim.isCriminalFlagged || victim.isOutlaw || victim.isMothershipHostile) {
            return SecurityPvpVerdict(SecurityPvpOutcome.LEGAL_EXCEPTION, true, sec.effectiveSecurityMilli, sec.tier, "outlaw_hunt")
        }

        // 3. Low-Sec (0.4 ~ 0.0) legal exception: official guild WAR, DUEL, or GUILD_OUTPOST siege
        //    (Active 'Mothership Trooper' enlistees are forbidden from private guild wars!)
        if (sec.tier == SecurityTier.LOW_SEC && law.lowSecWarExempt &&
            (context.isFormalGuildWar || context.isFormalDuel || context.isGuildOutpostSiege)
        ) {
            if (attacker.hasActiveEnlistmentPass) {
                return if (attacker.safetyPinEnabled) {
                    SecurityPvpVerdict(SecurityPvpOutcome.BLOCKED_BY_SAFETY_PIN, false, sec.effectiveSecurityMilli, sec.tier, "enlistee_safety_pin")
                } else {
                    SecurityPvpVerdict(SecurityPvpOutcome.ENLISTEE_VIOLATION, true, sec.effectiveSecurityMilli, sec.tier, "enlistee_private_war_violation")
                }
            }
            return SecurityPvpVerdict(SecurityPvpOutcome.LEGAL_EXCEPTION, true, sec.effectiveSecurityMilli, sec.tier, "low_sec_war_or_siege")
        }

        // 4. Proactive unlawful attack in High-Sec (1.0 ~ 0.5) or Low-Sec (0.4 ~ 0.0):
        //    Default Safety Pin blocks accidental hits before any damage or crime penalty occurs!
        if (attacker.safetyPinEnabled) {
            return SecurityPvpVerdict(
                outcome = SecurityPvpOutcome.BLOCKED_BY_SAFETY_PIN,
                allowDamage = false,
                effectiveSecurityMilli = sec.effectiveSecurityMilli,
                tier = sec.tier,
                reason = "안전핀이 활성화되어 있어 보호 구역(${formatMilli(sec.effectiveSecurityMilli)})에서 선제 공격이 차단되었습니다 (/security safety off)."
            )
        }

        if (attacker.hasActiveEnlistmentPass) {
            return SecurityPvpVerdict(
                outcome = SecurityPvpOutcome.ENLISTEE_VIOLATION,
                allowDamage = true,
                effectiveSecurityMilli = sec.effectiveSecurityMilli,
                tier = sec.tier,
                reason = "모선의 전사 복무 중 불법 선제 공격 — 즉시 불명예 제대 및 가중 처벌 대상"
            )
        }

        return if (sec.tier == SecurityTier.HIGH_SEC || sec.tier == SecurityTier.MOTHERSHIP_CORE) {
            SecurityPvpVerdict(
                outcome = SecurityPvpOutcome.ILLEGAL_HIGH_SEC,
                allowDamage = true,
                effectiveSecurityMilli = sec.effectiveSecurityMilli,
                tier = sec.tier,
                reason = "고보안 구역(${formatMilli(sec.effectiveSecurityMilli)}) 불법 선제 공격 — 모선 즉각 응징 프로토콜 발동"
            )
        } else {
            SecurityPvpVerdict(
                outcome = SecurityPvpOutcome.ILLEGAL_LOW_SEC,
                allowDamage = true,
                effectiveSecurityMilli = sec.effectiveSecurityMilli,
                tier = sec.tier,
                reason = "저보안 구역(${formatMilli(sec.effectiveSecurityMilli)}) 불법 선제 공격 — 보안 등급 하락 및 전역 수배"
            )
        }
    }

    override fun evaluateAreaAccess(
        playerUuid: UUID,
        dimensionId: String,
        x: Double,
        y: Double,
        z: Double,
        isMothershipInterior: Boolean,
        now: Instant
    ): SecurityAccessVerdict {
        val law = lawProvider()
        val sec = resolveSecurityAt(dimensionId, x, y, z, isMothershipInterior)
        if (!law.orbitalSecurityEnabled || sec.isOrbitalSpace || sec.tier == SecurityTier.NULL_SEC) {
            return SecurityAccessVerdict(SecurityAccessOutcome.ALLOWED, sec.effectiveSecurityMilli, null, "allowed")
        }
        val standing = playerStanding(playerUuid, now)
        val forbiddenFrom = computeForbiddenSecurityFromMilli(standing.standingMilli, law)
            ?: return SecurityAccessVerdict(SecurityAccessOutcome.ALLOWED, sec.effectiveSecurityMilli, null, "clean_standing")

        if (sec.effectiveSecurityMilli < forbiddenFrom) {
            return SecurityAccessVerdict(SecurityAccessOutcome.ALLOWED, sec.effectiveSecurityMilli, forbiddenFrom, "below_ban_tier")
        }

        // 'Mothership Trooper' enlistee temporary pass grants restricted access during service
        val passMin = standing.enlistmentTempPassMinSecurityMilli
        if (standing.hasActiveEnlistmentPass &&
            passMin != null &&
            sec.effectiveSecurityMilli >= passMin
        ) {
            return SecurityAccessVerdict(
                SecurityAccessOutcome.ALLOWED_WITH_ENLISTMENT_PASS,
                sec.effectiveSecurityMilli,
                forbiddenFrom,
                "enlistment_temp_pass"
            )
        }

        // ADR-024: No hard warp block — issue warning + preemptive Mothership AI suit interception!
        return SecurityAccessVerdict(
            outcome = SecurityAccessOutcome.INTERCEPT_WARNING,
            effectiveSecurityMilli = sec.effectiveSecurityMilli,
            forbiddenFromMilli = forbiddenFrom,
            reason = "개인 보안 등급(${formatMilli(standing.standingMilli)})으로 인해 ${formatMilli(forbiddenFrom)}+ 금지 구역 진입 — 모선 방위군 선제 요격 경보!"
        )
    }

    override fun isTradeSanctioned(userUuid: UUID): Boolean {
        val law = lawProvider()
        if (!law.orbitalSecurityEnabled) return false
        return playerStanding(userUuid).tradeSanctioned
    }

    override fun isCataclysmSupplyOutpostVulnerable(zoneId: UUID): Boolean =
        snapshotCache.snapshot().vulnerableSabotageZoneIds.contains(zoneId)

    fun recordSelfDefense(victimUuid: UUID, attackerUuid: UUID, now: Instant = Instant.now()) {
        selfDefenseWindows[victimUuid to attackerUuid] = now.toEpochMilli() + SELF_DEFENSE_WINDOW_MS
    }

    fun hasActiveSelfDefenseWindow(defenderUuid: UUID, aggressorUuid: UUID, now: Instant = Instant.now()): Boolean {
        val expires = selfDefenseWindows[defenderUuid to aggressorUuid] ?: return false
        if (now.toEpochMilli() > expires) {
            selfDefenseWindows.remove(defenderUuid to aggressorUuid, expires)
            return false
        }
        return true
    }

    fun registerHighSecVictimLoot(victimUuid: UUID, dimensionId: String, now: Instant = Instant.now()) {
        val windowMs = lawProvider().lootTheftWindowSeconds * 1_000L
        highSecProtectedLoot[victimUuid] = ProtectedLootRecord(victimUuid, dimensionId, now.toEpochMilli() + windowMs)
    }

    override fun isProtectedHighSecLoot(
        victimUuid: UUID,
        looterUuid: UUID,
        dimensionId: String,
        now: Instant
    ): Boolean {
        if (victimUuid == looterUuid) return false
        val rec = highSecProtectedLoot[victimUuid] ?: return false
        if (now.toEpochMilli() > rec.expiresAtMs) {
            highSecProtectedLoot.remove(victimUuid, rec)
            return false
        }
        return rec.dimensionId == dimensionId
    }

    fun pruneVolatileWindows(now: Instant = Instant.now()) {
        val nowMs = now.toEpochMilli()
        selfDefenseWindows.entries.removeIf { it.value < nowMs }
        highSecProtectedLoot.entries.removeIf { it.value.expiresAtMs < nowMs }
    }

    private fun formatMilli(milli: Int): String = String.format("%.1f", milli / 1000.0)
}
