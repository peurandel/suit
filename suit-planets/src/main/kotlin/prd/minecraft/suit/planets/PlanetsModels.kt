package prd.minecraft.suit.planets

import prd.minecraft.suit.config.SystemParameterSnapshot
import java.time.Instant
import java.util.UUID

enum class PlanetResourceTier {
    LOW_TIER,
    MID_TIER,
    HIGH_TIER_CATALYST,
    HUB;

    companion object {
        fun fromNameOrNull(raw: String): PlanetResourceTier? =
            entries.firstOrNull { it.name.equals(raw.trim(), ignoreCase = true) }
    }
}

data class PlanetRecord(
    val planetKey: String,
    val dimensionId: String,
    val displayName: String,
    val resourceTier: PlanetResourceTier,
    val baseSecurityMilli: Int,
    val minSecurityMilli: Int,
    val maxSecurityMilli: Int,
    val orbitalAltitudeY: Double,
    val orbitalDimensionId: String?,
    val warpX: Double,
    val warpY: Double,
    val warpZ: Double,
    val enabled: Boolean,
    val updatedByProposalId: UUID?,
    val updatedAt: Instant
)

data class PlayerSecurityRecord(
    val userUuid: UUID,
    val standingMilli: Int,
    val safetyPinEnabled: Boolean,
    val criminalFlagUntil: Instant?,
    val outlawSince: Instant?,
    val fineCountToday: Int,
    val fineWindowStartedAt: Instant?,
    val lastFineAt: Instant?,
    val totalFineRecoveries: Int,
    val enlistmentPermanentlyBanned: Boolean,
    val updatedAt: Instant
)

enum class EnlistmentStatus {
    ACTIVE,
    COMPLETED,
    DISHONORABLY_DISCHARGED
}

data class SecurityEnlistmentRecord(
    val enlistmentId: UUID,
    val userUuid: UUID,
    val status: EnlistmentStatus,
    val startingStandingMilli: Int,
    val minServiceEndsAt: Instant,
    val quotaRequired: Int,
    val quotaCompleted: Int,
    val tempPassMinSecurityMilli: Int,
    val createdAt: Instant,
    val completedAt: Instant?,
    val dischargedReason: String
)

enum class AmnestyDealTrack {
    STANDARD_STATUTORY,
    COUNCIL_PLENARY,
    STATUTORY_FALLBACK
}

enum class AmnestyDealStatus {
    PENDING_PAYMENT,
    PROBATION,
    COMPLETED,
    REVOKED,
    EXPIRED
}

data class SecurityAmnestyDealRecord(
    val dealId: UUID,
    val userUuid: UUID,
    val dealTrack: AmnestyDealTrack,
    val proposalId: UUID?,
    val status: AmnestyDealStatus,
    val indemnityCoins: Long,
    val paidCoins: Long,
    val materialQuotaJson: String,
    val materialDeliveredJson: String,
    val probationHours: Int,
    val probationEndsAt: Instant?,
    val targetStandingMilli: Int,
    val createdAt: Instant,
    val completedAt: Instant?
)

enum class CataclysmStatus {
    PEACETIME,
    ELIGIBLE,
    CATACLYSM_PREP,
    CATACLYSM_ACTIVE,
    CONCLUDED,
    ABORTED
}

enum class SabotageNodeStatus {
    INVULNERABLE_PEACETIME,
    VULNERABLE,
    DESTROYED,
    REPAIRED
}

data class CataclysmCampaignRecord(
    val campaignId: UUID,
    val seasonKey: String,
    val status: CataclysmStatus,
    val unlockCriteriaJson: String,
    val selectedRouteKey: String?,
    val rebelEscrowCoins: Long,
    val requiredRebelEscrowCoins: Long,
    val antiMothershipGearReady: Boolean,
    val eligibleAt: Instant?,
    val declaredBy: UUID?,
    val declaredAt: Instant?,
    val activatedAt: Instant?,
    val concludedAt: Instant?,
    val outcome: String
)

data class CataclysmSabotageNodeRecord(
    val nodeId: UUID,
    val campaignId: UUID,
    val routeKey: String,
    val zoneId: UUID?,
    val nodeKind: String,
    val displayName: String,
    val maxHp: Long,
    val currentHp: Long,
    val status: SabotageNodeStatus,
    val suppressionEffectBps: Int
)

/**
 * Data-driven Security Law view parsed lock-free from [SystemParameterSnapshot.rawValues] (`INV-SEC-001`, `INV-MSH-002`).
 * Never hardcodes mutable law constants inside business logic.
 */
data class SecurityLawConfig(
    val orbitalSecurityEnabled: Boolean = false,
    val highSecMinMilli: Int = 500,
    val lowSecMinMilli: Int = 0,
    val lowSecWarExempt: Boolean = true,
    val highSecDelay10Ms: Long = 1_000L,
    val highSecDelay05Ms: Long = 18_000L,
    val ordinaryPvpPenaltyMilli: Int = -500,
    val ordinaryPvpFloorMilli: Int = -10_000,
    val mothershipAttackPenaltyMilli: Int = -3_000,
    val banStandingStepMilli: Int = 500,
    val banSecurityStepMilli: Int = 100,
    val fineBaseCoinsPer100Milli: Long = 5_000L,
    val fineEscalationFactor: Double = 1.5,
    val fineDailyCapMilli: Int = 2_000,
    val fineCooldownSeconds: Long = 300L,
    val fineSinkMode: String = "TREASURY",
    val outlawKillRecoveryMilli: Int = 250,
    val outlawKillRepeatCooldownSec: Long = 3_600L,
    val outlawKillMinGearValue: Long = 10_000L,
    val enlistmentMinStandingMilli: Int = -3_000,
    val enlistmentMinHours: Int = 24,
    val enlistmentDefaultQuota: Int = 10,
    val enlistmentDesertionStandingMilli: Int = -5_500,
    val guildCollectiveMinAttackers: Int = 3,
    val guildCollectiveWindowMinutes: Int = 30,
    val guildLeaveLookbackHours: Int = 24,
    val tradeSanctionStandingMilli: Int = -5_500,
    val lootTheftWindowSeconds: Int = 120,
    val maxConcurrentInterceptions: Int = 16,
    val orbitalExecutionWarrantTtlMs: Long = 600_000L
) {
    companion object {
        const val MIN_STANDING_MILLI: Int = -20_000
        const val MAX_STANDING_MILLI: Int = 5_000
        const val MOTHERSHIP_HOSTILE_CEILING_MILLI: Int = -10_001
        const val MOTHERSHIP_CORE_SECURITY_MILLI: Int = 1_000

        fun from(snapshot: SystemParameterSnapshot): SecurityLawConfig = SecurityLawConfig(
            orbitalSecurityEnabled = snapshot.booleanOr("planets.orbital_security_enabled", false),
            highSecMinMilli = snapshot.intOr("planets.law.high_sec_min_milli", 500).coerceIn(100, 900),
            lowSecMinMilli = snapshot.intOr("planets.law.low_sec_min_milli", 0).coerceIn(-500, 400),
            lowSecWarExempt = snapshot.booleanOr("planets.law.low_sec_war_exempt", true),
            highSecDelay10Ms = snapshot.longOr("planets.law.high_sec_delay_1_0_ms", 1_000L).coerceIn(0L, 10_000L),
            highSecDelay05Ms = snapshot.longOr("planets.law.high_sec_delay_0_5_ms", 18_000L).coerceIn(3_000L, 60_000L),
            ordinaryPvpPenaltyMilli = snapshot.intOr("planets.law.ordinary_pvp_penalty_milli", -500).coerceIn(-5_000, -50),
            ordinaryPvpFloorMilli = snapshot.intOr("planets.law.ordinary_pvp_floor_milli", -10_000).coerceIn(-10_000, -5_000),
            mothershipAttackPenaltyMilli = snapshot.intOr("planets.law.mothership_attack_penalty_milli", -3_000).coerceIn(-10_000, -500),
            banStandingStepMilli = snapshot.intOr("planets.law.ban_standing_step_milli", 500).coerceIn(100, 2_000),
            banSecurityStepMilli = snapshot.intOr("planets.law.ban_security_step_milli", 100).coerceIn(50, 500),
            fineBaseCoinsPer100Milli = snapshot.longOr("planets.law.fine_base_coins_per_100milli", 5_000L).coerceAtLeast(100L),
            fineEscalationFactor = snapshot.doubleOr("planets.law.fine_escalation_factor", 1.5).coerceIn(1.0, 5.0),
            fineDailyCapMilli = snapshot.intOr("planets.law.fine_daily_cap_milli", 2_000).coerceIn(100, 10_000),
            fineCooldownSeconds = snapshot.longOr("planets.law.fine_cooldown_seconds", 300L).coerceIn(0L, 86_400L),
            fineSinkMode = snapshot.stringOr("planets.law.fine_sink_mode", "TREASURY").uppercase(),
            outlawKillRecoveryMilli = snapshot.intOr("planets.law.outlaw_kill_recovery_milli", 250).coerceIn(50, 2_000),
            outlawKillRepeatCooldownSec = snapshot.longOr("planets.law.outlaw_kill_repeat_cooldown_sec", 3_600L).coerceIn(60L, 604_800L),
            outlawKillMinGearValue = snapshot.longOr("planets.law.outlaw_kill_min_gear_value", 10_000L).coerceAtLeast(0L),
            enlistmentMinStandingMilli = snapshot.intOr("planets.law.enlistment_min_standing_milli", -3_000).coerceIn(-5_000, -500),
            enlistmentMinHours = snapshot.intOr("planets.law.enlistment_min_hours", 24).coerceIn(1, 720),
            enlistmentDefaultQuota = snapshot.intOr("planets.law.enlistment_default_quota", 10).coerceIn(1, 500),
            enlistmentDesertionStandingMilli = snapshot.intOr("planets.law.enlistment_desertion_standing_milli", -5_500).coerceIn(-10_000, -5_000),
            guildCollectiveMinAttackers = snapshot.intOr("planets.law.guild_collective_min_attackers", 3).coerceIn(2, 50),
            guildCollectiveWindowMinutes = snapshot.intOr("planets.law.guild_collective_window_minutes", 30).coerceIn(1, 1_440),
            guildLeaveLookbackHours = snapshot.intOr("planets.law.guild_leave_lookback_hours", 24).coerceIn(1, 168),
            tradeSanctionStandingMilli = snapshot.intOr("planets.law.trade_sanction_standing_milli", -5_500).coerceIn(-10_000, -500),
            lootTheftWindowSeconds = snapshot.intOr("planets.law.loot_theft_window_seconds", 120).coerceIn(10, 600),
            maxConcurrentInterceptions = snapshot.intOr("planets.law.max_concurrent_interceptions", 16).coerceIn(1, 64),
            orbitalExecutionWarrantTtlMs = snapshot.longOr("planets.law.orbital_execution_warrant_ttl_ms", 600_000L).coerceIn(30_000L, 86_400_000L)
        )
    }
}

data class PlanetsActionResult<T>(
    val success: Boolean,
    val data: T? = null,
    val message: String = ""
) {
    companion object {
        fun <T> ok(data: T, message: String = ""): PlanetsActionResult<T> = PlanetsActionResult(true, data, message)
        fun <T> fail(message: String): PlanetsActionResult<T> = PlanetsActionResult(false, null, message)
    }
}
