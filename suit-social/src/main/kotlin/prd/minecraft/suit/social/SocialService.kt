package prd.minecraft.suit.social

import org.slf4j.LoggerFactory
import prd.minecraft.suit.database.DatabaseHandle
import java.time.Duration

/**
 * PostgreSQL SSOT service for the unified social graph (`ADR-014` §3, `INV-SOC-001`, `INV-THR-001`).
 *
 * Global PostgreSQL lock hierarchy (eliminates AB-BA deadlocks across all methods):
 * 1. `users` (`ORDER BY uuid FOR NO KEY UPDATE` — serializes user mutations without conflicting with FK `FOR KEY SHARE`)
 * 2. `guilds` (`ORDER BY guild_id FOR UPDATE`)
 * 3. Child tables (`guild_members`, `guild_roles`, `guild_invitations`, `guild_diplomacy`, `guild_diplomacy_proposals`, `guild_mercenary_contracts`, `social_friends`)
 *
 * Operations are organized as extension functions across `SocialRelationService.kt`, `SocialGuildService.kt`,
 * `SocialDiplomacyService.kt`, and `SocialSqlSupport.kt`.
 */
class SocialService(
    internal val db: DatabaseHandle,
    internal val snapshotCache: SocialSnapshotCache,
    internal val disbandGuards: () -> Iterable<GuildDisbandGuard> = { emptyList() },
    internal val disbandListeners: () -> Iterable<GuildDisbandListener> = { emptyList() }
) {

    companion object {
        internal val logger = LoggerFactory.getLogger(SocialService::class.java)

        const val LEADER_ROLE_NAME: String = "Leader"
        const val LEADER_ROLE_PRIORITY: Int = 100
        const val MIN_CUSTOM_ROLE_PRIORITY: Int = 0
        const val MAX_CUSTOM_ROLE_PRIORITY: Int = 99
        val MIN_GUILD_INVITATION_TTL: Duration = Duration.ofSeconds(1)
        val DEFAULT_GUILD_INVITATION_TTL: Duration = Duration.ofHours(24)
        val MAX_GUILD_INVITATION_TTL: Duration = Duration.ofDays(7)
        val MIN_DIPLOMACY_PROPOSAL_TTL: Duration = Duration.ofSeconds(1)
        val DEFAULT_DIPLOMACY_PROPOSAL_TTL: Duration = Duration.ofHours(24)
        val MAX_DIPLOMACY_PROPOSAL_TTL: Duration = Duration.ofDays(7)
        val MIN_MERCENARY_DURATION: Duration = Duration.ofSeconds(1)
        val MAX_MERCENARY_DURATION: Duration = Duration.ofDays(30)
    }
}
