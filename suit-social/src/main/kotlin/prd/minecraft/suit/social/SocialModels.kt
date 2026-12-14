package prd.minecraft.suit.social

import java.time.Instant
import java.util.UUID

/**
 * RBAC permission bitmask flags for guild roles (`ADR-014` §3.1).
 */
enum class GuildPermission(val bit: Long) {
    ZONE_BUILD(1L shl 0),
    ZONE_CONTAINER(1L shl 1),
    ZONE_MANAGE(1L shl 2),
    SHIP_PILOT(1L shl 3),
    DIPLOMACY(1L shl 4),
    TREASURY(1L shl 5),
    RECRUIT(1L shl 6),
    KICK(1L shl 7);

    companion object {
        val ALL_MASK: Long = entries.fold(0L) { acc, perm -> acc or perm.bit }
        val DEFAULT_MEMBER_MASK: Long = ZONE_BUILD.bit or ZONE_CONTAINER.bit
        val DEFAULT_OFFICER_MASK: Long =
            ZONE_BUILD.bit or ZONE_CONTAINER.bit or ZONE_MANAGE.bit or SHIP_PILOT.bit or RECRUIT.bit or KICK.bit

        fun maskOf(vararg permissions: GuildPermission): Long =
            permissions.fold(0L) { acc, perm -> acc or perm.bit }

        fun hasPermission(mask: Long, permission: GuildPermission): Boolean =
            (mask and permission.bit) != 0L

        fun isValidMask(mask: Long): Boolean =
            mask >= 0L && (mask and ALL_MASK.inv()) == 0L
    }
}

enum class FriendStatus {
    PENDING,
    ACCEPTED
}

enum class DiplomacyStatus {
    ALLY,
    NEUTRAL,
    HOSTILE,
    WAR
}

data class DiplomacyProposalResult(
    val status: DiplomacyStatus,
    val accepted: Boolean,
    val expiresAt: Instant? = null
)

enum class MercenaryContractStatus {
    PENDING,
    ACCEPTED
}

data class GuildSummarySnapshot(
    val guildId: UUID,
    val name: String,
    val tag: String
)

object SocialLimits {
    /** Upper bound on concurrent active ACCEPTED mercenary contracts per player so IFF stays constant-bounded O(1). */
    const val MAX_ACTIVE_MERCENARY_CONTRACTS_PER_PLAYER: Int = 5
}

/**
 * Deterministic IFF relation priority classes (`ADR-014` §3.2):
 * 1. SAME_PARTY
 * 2. SAME_GUILD_OR_MERC
 * 3. ALLIED_GUILD
 * 4. WAR / HOSTILE (never masked by FRIEND in combat/zone contexts)
 * 5. FRIEND (social convenience ONLY — never bypasses combat IFF or zone protection)
 * 6. NEUTRAL
 */
enum class IffRelation {
    SELF,
    SAME_PARTY,
    SAME_GUILD_OR_MERC,
    ALLIED_GUILD,
    FRIEND,
    WAR,
    HOSTILE,
    NEUTRAL
}

enum class IffContext {
    COMBAT_DAMAGE,
    ZONE_ACCESS,
    SOCIAL_INTERACTION
}

data class IffResolution(
    val relation: IffRelation,
    val friendlyFireBlocked: Boolean,
    val guildZoneFriendly: Boolean,
    val detail: String
)

/**
 * Canonical unordered UUID pair ordered by **unsigned** 128-bit big-endian comparison so
 * Kotlin ordering matches PostgreSQL `uuid < uuid` (`CHECK (user_a < user_b)` / `CHECK (guild_a < guild_b)`).
 */
data class CanonicalUuidPair(val first: UUID, val second: UUID) {
    init {
        require(compareUnsigned(first, second) < 0) {
            "CanonicalUuidPair requires first < second in unsigned PostgreSQL UUID order"
        }
    }

    companion object {
        fun compareUnsigned(a: UUID, b: UUID): Int {
            val msb = java.lang.Long.compareUnsigned(a.mostSignificantBits, b.mostSignificantBits)
            if (msb != 0) return msb
            return java.lang.Long.compareUnsigned(a.leastSignificantBits, b.leastSignificantBits)
        }

        fun of(a: UUID, b: UUID): CanonicalUuidPair {
            require(a != b) { "CanonicalUuidPair requires two distinct UUIDs" }
            return if (compareUnsigned(a, b) < 0) CanonicalUuidPair(a, b) else CanonicalUuidPair(b, a)
        }
    }
}

data class GuildSummary(
    val guildId: UUID,
    val name: String,
    val tag: String,
    val leaderUuid: UUID,
    val createdAt: Instant
)

data class GuildRoleRecord(
    val roleId: UUID,
    val guildId: UUID,
    val name: String,
    val permissionsMask: Long,
    val priority: Int,
    val isDefault: Boolean
)

data class GuildMemberRecord(
    val userUuid: UUID,
    val guildId: UUID,
    val roleId: UUID,
    val roleName: String,
    val permissionsMask: Long,
    val isLeader: Boolean,
    val joinedAt: Instant
)

data class MercenaryContractRecord(
    val contractId: UUID,
    val employerGuildId: UUID,
    val mercenaryUuid: UUID,
    val createdBy: UUID,
    val status: MercenaryContractStatus,
    val createdAt: Instant,
    val acceptedAt: Instant?,
    val expiresAt: Instant,
    val revokedAt: Instant?
) {
    fun isActiveAt(now: Instant): Boolean =
        status == MercenaryContractStatus.ACCEPTED && revokedAt == null && now.isBefore(expiresAt)
}

data class GuildInvitationRecord(
    val invitationId: UUID,
    val guildId: UUID,
    val inviteeUuid: UUID,
    val inviterUuid: UUID,
    val roleId: UUID?,
    val createdAt: Instant,
    val expiresAt: Instant
)

/**
 * SPI guard executed inside [SocialService.disbandGuild]'s PostgreSQL transaction after
 * locking `guilds(guildId) FOR UPDATE` and before `DELETE FROM guilds` (`H-05`, `INV-ZONE-005`).
 *
 * Returning a non-null message aborts the guild disband; returning `null` permits disbanding
 * after any necessary dependent cleanup has been performed in the same transaction.
 */
fun interface GuildDisbandGuard {
    fun validateAndPrepareDisband(jdbc: java.sql.Connection, guildId: UUID): String?
}

/**
 * Post-commit SPI listener invoked after [SocialService.disbandGuild] commits so downstream
 * in-memory caches (e.g., `ZoneSnapshotCache`, `ZoneShieldCombatEngine`) synchronize immediately (`H-05`).
 */
fun interface GuildDisbandListener {
    suspend fun onGuildDisbanded(guildId: UUID)
}

data class SocialActionResult<T>(
    val success: Boolean,
    val message: String,
    val data: T? = null
) {
    companion object {
        fun <T> ok(message: String, data: T? = null): SocialActionResult<T> =
            SocialActionResult(true, message, data)

        fun <T> fail(message: String): SocialActionResult<T> =
            SocialActionResult(false, message, null)
    }
}
