package prd.minecraft.suit.core.persistence

import java.sql.Connection
import java.time.Instant
import java.util.UUID

/**
 * Coarse planetary security tier derived from milli-scale security rating (`[-1000, +1000]`, `ADR-024`).
 */
enum class SecurityTier {
    /** Mothership interior — always fixed at 1.0 (1000 milli) regardless of current orbit. */
    MOTHERSHIP_CORE,
    /** High-security planetary surface (`>= high_sec_min_milli`, default 0.5 ~ 1.0). */
    HIGH_SEC,
    /** Low-security frontier surface (`low_sec_min_milli .. high_sec_min_milli - 1`, default 0.0 ~ 0.4). */
    LOW_SEC,
    /** Lawless null-sec surface (`< low_sec_min_milli`, default < 0.0). */
    NULL_SEC
}

/**
 * Result of O(1) lock-free security resolution for a world coordinate (`INV-SEC-001`).
 */
data class EffectiveSecuritySnapshot(
    val dimensionId: String,
    val planetKey: String?,
    val effectiveSecurityMilli: Int,
    val tier: SecurityTier,
    val isMothershipInterior: Boolean,
    val isOrbitedByMothership: Boolean,
    val isOrbitalSpace: Boolean
)

/**
 * Lightweight immutable personal security standing view for lock-free server-thread checks (`INV-SEC-002`).
 */
data class PlayerSecuritySnapshot(
    val userUuid: UUID,
    val standingMilli: Int,
    val safetyPinEnabled: Boolean,
    val isCriminalFlagged: Boolean,
    val isOutlaw: Boolean,
    val isMothershipHostile: Boolean,
    val hasActiveEnlistmentPass: Boolean,
    val enlistmentTempPassMinSecurityMilli: Int?,
    val tradeSanctioned: Boolean
) {
    companion object {
        fun clean(userUuid: UUID): PlayerSecuritySnapshot = PlayerSecuritySnapshot(
            userUuid = userUuid,
            standingMilli = 0,
            safetyPinEnabled = true,
            isCriminalFlagged = false,
            isOutlaw = false,
            isMothershipHostile = false,
            hasActiveEnlistmentPass = false,
            enlistmentTempPassMinSecurityMilli = null,
            tradeSanctioned = false
        )
    }
}

/**
 * Context passed from `:suit-combat` / `:suit-zone` to evaluate PvP legality without DB I/O (`INV-SEC-001`).
 */
data class SecurityPvpContext(
    val attackerUuid: UUID,
    val victimUuid: UUID,
    val dimensionId: String,
    val x: Double,
    val y: Double,
    val z: Double,
    val isMothershipInterior: Boolean = false,
    val isFormalGuildWar: Boolean = false,
    val isFormalDuel: Boolean = false,
    val isGuildOutpostSiege: Boolean = false,
    val now: Instant = Instant.now()
)

enum class SecurityPvpOutcome {
    /** Orbital security system is disabled (CBT / Season 1) or completely lawful in Null-Sec / Orbit. */
    LEGAL_UNRESTRICTED,
    /** Lawful exception (self-defense, hunting flagged outlaw/criminal, or Low-Sec WAR/DUEL/Outpost siege). */
    LEGAL_EXCEPTION,
    /** Proactive unlawful hit prevented by player's default Safety Pin (zero damage, zero crime). */
    BLOCKED_BY_SAFETY_PIN,
    /** Proactive unlawful PvP on High-Sec surface (triggers immediate 2-stage Mothership punishment). */
    ILLEGAL_HIGH_SEC,
    /** Proactive unlawful PvP on Low-Sec surface (standing drop + global penalty-free outlaw flag). */
    ILLEGAL_LOW_SEC,
    /** Active 'Mothership Trooper' enlistee attempted unlawful/proactive attack (triggers dishonorable discharge). */
    ENLISTEE_VIOLATION
}

data class SecurityPvpVerdict(
    val outcome: SecurityPvpOutcome,
    val allowDamage: Boolean,
    val effectiveSecurityMilli: Int,
    val tier: SecurityTier,
    val reason: String
)

enum class SecurityAccessOutcome {
    ALLOWED,
    ALLOWED_WITH_ENLISTMENT_PASS,
    INTERCEPT_WARNING
}

data class SecurityAccessVerdict(
    val outcome: SecurityAccessOutcome,
    val effectiveSecurityMilli: Int,
    val forbiddenFromMilli: Int?,
    val reason: String
)

/**
 * Lock-free 20 TPS policy port implemented by `:suit-planets` and consumed by
 * `:suit-combat`, `:suit-zone`, `:suit-economy`, and `:suit-storage` (`ADR-024`, `INV-SEC-001`).
 *
 * When `:suit-planets` is absent, callers default to legacy Season-1 behavior (`INV-MOD-001`).
 */
interface PlanetarySecurityPolicyPort {
    fun isOrbitalSecurityActive(): Boolean

    fun resolveSecurityAt(
        dimensionId: String,
        x: Double,
        y: Double,
        z: Double,
        isMothershipInterior: Boolean = false
    ): EffectiveSecuritySnapshot

    fun playerStanding(userUuid: UUID, now: Instant = Instant.now()): PlayerSecuritySnapshot

    fun evaluatePvpLegality(context: SecurityPvpContext): SecurityPvpVerdict

    fun evaluateAreaAccess(
        playerUuid: UUID,
        dimensionId: String,
        x: Double,
        y: Double,
        z: Double,
        isMothershipInterior: Boolean = false,
        now: Instant = Instant.now()
    ): SecurityAccessVerdict

    fun isTradeSanctioned(userUuid: UUID): Boolean

    fun isCataclysmSupplyOutpostVulnerable(zoneId: UUID): Boolean

    fun isProtectedHighSecLoot(victimUuid: UUID, looterUuid: UUID, dimensionId: String, now: Instant = Instant.now()): Boolean
}

/**
 * Asynchronous crime / combat-event reporting port implemented by `:suit-planets` (`INV-THR-001`).
 */
interface SecurityCrimeReportPort {
    fun recordSelfDefenseWindow(victimUuid: UUID, attackerUuid: UUID, now: Instant = Instant.now())

    fun recordIllegalPvpAssaultAsync(
        attackerUuid: UUID,
        victimUuid: UUID,
        dimensionId: String,
        effectiveSecurityMilli: Int,
        isHighSec: Boolean,
        isEnlisteeViolation: Boolean
    )

    fun recordAccompliceSupportAsync(
        helperUuid: UUID,
        criminalUuid: UUID,
        dimensionId: String,
        effectiveSecurityMilli: Int
    )

    fun recordHighSecLootTheftAsync(
        looterUuid: UUID,
        victimUuid: UUID,
        dimensionId: String,
        effectiveSecurityMilli: Int
    )

    fun recordOutlawKillAsync(
        killerUuid: UUID,
        victimUuid: UUID,
        victimGearValueEstimate: Long,
        dimensionId: String
    )

    fun recordHighSecVictimDeath(victimUuid: UUID, killerUuid: UUID, dimensionId: String, now: Instant = Instant.now())
}

/**
 * Enforcement SPI for High-Sec 2-stage retaliation (Stage 1 AI Suit -> Stage 2 Orbital Weapon)
 * and forbidden-zone interception (`INV-SEC-004`).
 * Implemented with a 20 TPS-safe default runtime by `:suit-planets`, swappable by future `:suit-robotics`.
 */
interface OrbitalEnforcementPort {
    fun dispatchHighSecInterception(
        targetUuid: UUID,
        dimensionId: String,
        x: Double,
        y: Double,
        z: Double,
        effectiveSecurityMilli: Int,
        reason: String
    ): Boolean

    fun activeInterceptionCount(): Int
}

/**
 * Result of executing or validating a `:suit-planets`-owned Council decree inside `:suit-mothership`'s transaction.
 */
data class CouncilDecreeOutcome(
    val success: Boolean,
    val message: String,
    val deferred: Boolean = false
)

/**
 * Cross-module SPI implemented by `:suit-planets` so `:suit-mothership` can validate and atomically execute
 * planet-security, plenary-amnesty, and ops-reviewed security-law decrees within the same JDBC transaction (`INV-MSH-002`).
 */
interface CouncilDecreeExecutionPort {
    fun validateProposalPayload(proposalType: String, payloadJson: String): Pair<Boolean, String>

    /**
     * Returns any user UUIDs embedded inside [payloadJson] that `:suit-mothership` must lock in the
     * global lock DAG step 1 (`users FOR NO KEY UPDATE`) before locking the proposal row (`INV-CNC-002`).
     * Keeps payload schema ownership encapsulated inside `:suit-planets`.
     */
    fun extractLockUserUuids(proposalType: String, payloadJson: String): Set<UUID> = emptySet()

    /**
     * Executes an AUTO_ENACT planetary decree (`SET_PLANET_SECURITY`, `AMNESTY_DEAL`) inside the caller's transaction.
     * On `success = false, deferred = false`, the caller rolls back the entire transaction; on `deferred = true`,
     * the caller rolls back to a JDBC Savepoint taken right before this call before recording the deferred reason.
     */
    fun executePassedDecreeInTx(
        conn: Connection,
        proposalId: UUID,
        proposalType: String,
        payloadJson: String,
        actorUuid: UUID?
    ): CouncilDecreeOutcome

    /**
     * Executes an OPS_MANUAL_REVIEW law amendment (`AMEND_SECURITY_LAW`) after explicit operator approval inside the caller's transaction.
     */
    fun applyReviewedSecurityLawInTx(
        conn: Connection,
        proposalId: UUID,
        effectivePayloadJson: String,
        reviewerUuid: UUID?,
        reason: String
    ): CouncilDecreeOutcome

    /**
     * Called by `:suit-mothership` inside the `MOVE_MOTHERSHIP` transaction to verify destination planet exists
     * and resolve its warp coordinates without hardcoding planets in `:suit-mothership`.
     */
    fun resolvePlanetWarpTargetInTx(
        conn: Connection,
        planetKey: String
    ): PlanetWarpTarget?

    /**
     * Refreshes `:suit-planets` lock-free snapshot caches after a Council decree or Mothership move commits.
     */
    suspend fun refreshSecurityCachesAfterCommit()
}

data class PlanetWarpTarget(
    val planetKey: String,
    val dimensionId: String,
    val warpX: Double,
    val warpY: Double,
    val warpZ: Double
)

/**
 * Summary of a Council proposal waiting in the operator manual review queue (`AWAITING_OPS_REVIEW`, `INV-MSH-002`).
 */
data class CouncilPendingReviewSummary(
    val proposalId: UUID,
    val proposalType: String,
    val title: String,
    val description: String,
    val proposerUuid: UUID,
    val payloadJson: String,
    val yesVotes: Int,
    val noVotes: Int,
    val finalizedAt: Instant?
)

/**
 * Admin review SPI implemented by `:suit-mothership` and consumed by `:suit-ops` (`/ops council ...`).
 */
interface CouncilOpsReviewPort {
    suspend fun listPendingOpsReviews(): List<CouncilPendingReviewSummary>

    suspend fun approveReviewedProposal(
        proposalId: UUID,
        reviewerUuid: UUID?,
        overridePayloadJson: String?,
        reason: String
    ): Pair<Boolean, String>

    suspend fun vetoProposal(
        proposalId: UUID,
        reviewerUuid: UUID?,
        reason: String
    ): Pair<Boolean, String>
}

/**
 * Guild member or recent leaver record used for organizational collective liability (`INV-SEC-003`).
 */
data class GuildLiabilityMember(
    val userUuid: UUID,
    val isOfficerOrLeader: Boolean,
    val currentlyInGuild: Boolean
)

data class GuildLiabilityRoster(
    val guildId: UUID,
    val membersAndRecentLeavers: List<GuildLiabilityMember>
)

/**
 * Cross-module SPI implemented by `:suit-social` so `:suit-planets` can evaluate organizational guild
 * collective liability including recent leave/kick/disband history inside the same JDBC transaction (`INV-SEC-003`).
 */
interface GuildMembershipHistoryPort {
    fun isOfficerOrLeaderLockFree(userUuid: UUID, guildId: UUID): Boolean

    fun areSamePartyOrGuildLockFree(userA: UUID, userB: UUID): Boolean

    fun snapshotGuildMembersAndRecentLeaversInTx(
        conn: Connection,
        guildId: UUID,
        lookbackHours: Int
    ): GuildLiabilityRoster

    fun findRecentGuildForUserInTx(
        conn: Connection,
        userUuid: UUID,
        lookbackHours: Int
    ): UUID? = null
}

/**
 * Summary of active Cataclysm campaign state (`INV-SEC-004`).
 */
data class CataclysmCampaignSummary(
    val campaignId: UUID,
    val seasonKey: String,
    val status: String,
    val selectedRouteKey: String?,
    val rebelEscrowCoins: Long,
    val totalNodes: Int,
    val destroyedNodes: Int,
    val eligibleAt: Instant?,
    val declaredAt: Instant?,
    val activatedAt: Instant?
)

/**
 * Operator control SPI implemented by `:suit-planets` and consumed by `:suit-ops` (`/ops cataclysm ...`, `/ops security ...`).
 */
interface CataclysmOpsPort {
    suspend fun getActiveCampaignSummary(): CataclysmCampaignSummary?

    suspend fun declareCataclysmPrep(actorUuid: UUID, reason: String): Pair<Boolean, String>

    suspend fun selectCataclysmAttackRoute(actorUuid: UUID, routeKey: String, reason: String): Pair<Boolean, String>

    suspend fun activateCataclysm(actorUuid: UUID, reason: String): Pair<Boolean, String>

    suspend fun concludeCataclysm(actorUuid: UUID, outcome: String, reason: String): Pair<Boolean, String>

    suspend fun abortCataclysm(actorUuid: UUID, reason: String): Pair<Boolean, String>

    suspend fun registerPlanet(
        actorUuid: UUID,
        planetKey: String,
        dimensionId: String,
        displayName: String,
        resourceTier: String,
        baseSecurityMilli: Int,
        minSecurityMilli: Int,
        maxSecurityMilli: Int,
        orbitalAltitudeY: Double
    ): Pair<Boolean, String>

    suspend fun adminAdjustStanding(
        actorUuid: UUID,
        targetUuid: UUID,
        newStandingMilli: Int,
        reason: String
    ): Pair<Boolean, String>

    suspend fun setOrbitalSecurityEnabled(
        actorUuid: UUID,
        enabled: Boolean,
        reason: String
    ): Pair<Boolean, String>

    suspend fun listPlanetsSummary(): List<String> = emptyList()

    suspend fun setPlanetSecurityByOps(
        actorUuid: UUID,
        planetKey: String,
        baseSecurityMilli: Int,
        reason: String
    ): Pair<Boolean, String> = false to "행성 보안 조정 기능이 초기화되지 않았습니다."
}
