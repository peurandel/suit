package prd.minecraft.suit.social

import org.slf4j.LoggerFactory
import prd.minecraft.suit.database.DatabaseHandle
import java.time.Duration
import java.util.UUID

/**
 * PostgreSQL SSOT service for the unified social graph (`ADR-014` §3, `INV-SOC-001`, `INV-THR-001`).
 *
 * Global PostgreSQL lock hierarchy (eliminates AB-BA deadlocks across all methods):
 * 1. `users` (`ORDER BY uuid FOR NO KEY UPDATE` — serializes user mutations without conflicting with FK `FOR KEY SHARE`)
 * 2. `guilds` (`ORDER BY guild_id FOR UPDATE`)
 * 3. Child tables (`guild_members`, `guild_roles`, `guild_invitations`, `guild_diplomacy`, `guild_diplomacy_proposals`, `guild_mercenary_contracts`, `social_friends`)
 *
 * Domain implementations are decomposed into [SocialRelationService], [SocialGuildService],
 * [SocialDiplomacyService], and [SocialSqlSupport] (`ADR-020` M1).
 */
class SocialService(
    private val db: DatabaseHandle,
    private val snapshotCache: SocialSnapshotCache,
    private val disbandGuards: () -> Iterable<GuildDisbandGuard> = { emptyList() },
    private val disbandListeners: () -> Iterable<GuildDisbandListener> = { emptyList() }
) {
    private val relations = SocialRelationService(db, snapshotCache)
    private val guilds = SocialGuildService(db, snapshotCache, disbandGuards, disbandListeners)
    private val diplomacy = SocialDiplomacyService(db, snapshotCache)

    // Friends & Blocks
    suspend fun sendFriendRequest(requesterUuid: UUID, targetUuid: UUID): SocialActionResult<FriendStatus> =
        relations.sendFriendRequest(requesterUuid, targetUuid)

    suspend fun acceptFriendRequest(accepterUuid: UUID, requesterUuid: UUID): SocialActionResult<FriendStatus> =
        relations.acceptFriendRequest(accepterUuid, requesterUuid)

    suspend fun removeFriend(actorUuid: UUID, targetUuid: UUID): SocialActionResult<Unit> =
        relations.removeFriend(actorUuid, targetUuid)

    suspend fun blockPlayer(blockerUuid: UUID, blockedUuid: UUID): SocialActionResult<Unit> =
        relations.blockPlayer(blockerUuid, blockedUuid)

    suspend fun unblockPlayer(blockerUuid: UUID, blockedUuid: UUID): SocialActionResult<Unit> =
        relations.unblockPlayer(blockerUuid, blockedUuid)

    // Guild Lifecycle, Invitations, Roles & Queries
    suspend fun createGuild(leaderUuid: UUID, rawName: String, rawTag: String): SocialActionResult<GuildSummary> =
        guilds.createGuild(leaderUuid, rawName, rawTag)

    suspend fun inviteToGuild(
        recruiterUuid: UUID,
        guildId: UUID,
        targetUserUuid: UUID,
        invitationTtl: Duration = DEFAULT_GUILD_INVITATION_TTL
    ): SocialActionResult<GuildInvitationRecord> =
        guilds.inviteToGuild(recruiterUuid, guildId, targetUserUuid, invitationTtl)

    suspend fun acceptGuildInvite(inviteeUuid: UUID, guildId: UUID): SocialActionResult<GuildMemberRecord> =
        guilds.acceptGuildInvite(inviteeUuid, guildId)

    suspend fun declineGuildInvite(
        actorUuid: UUID,
        guildId: UUID,
        inviteeUuid: UUID = actorUuid
    ): SocialActionResult<Unit> =
        guilds.declineGuildInvite(actorUuid, guildId, inviteeUuid)

    suspend fun createRole(
        actorUuid: UUID,
        guildId: UUID,
        rawRoleName: String,
        permissionsMask: Long,
        priority: Int
    ): SocialActionResult<GuildRoleRecord> =
        guilds.createRole(actorUuid, guildId, rawRoleName, permissionsMask, priority)

    suspend fun assignRole(
        actorUuid: UUID,
        guildId: UUID,
        targetUuid: UUID,
        roleId: UUID
    ): SocialActionResult<Unit> =
        guilds.assignRole(actorUuid, guildId, targetUuid, roleId)

    suspend fun leaveGuild(memberUuid: UUID): SocialActionResult<Unit> =
        guilds.leaveGuild(memberUuid)

    suspend fun kickMember(actorUuid: UUID, guildId: UUID, targetUuid: UUID): SocialActionResult<Unit> =
        guilds.kickMember(actorUuid, guildId, targetUuid)

    suspend fun transferLeadership(
        currentLeaderUuid: UUID,
        guildId: UUID,
        newLeaderUuid: UUID
    ): SocialActionResult<UUID> =
        guilds.transferLeadership(currentLeaderUuid, guildId, newLeaderUuid)

    suspend fun disbandGuild(leaderUuid: UUID, guildId: UUID): SocialActionResult<Unit> =
        guilds.disbandGuild(leaderUuid, guildId)

    suspend fun findGuildById(guildId: UUID): GuildSummary? =
        guilds.findGuildById(guildId)

    suspend fun listGuildMembers(guildId: UUID): List<GuildMemberRecord> =
        guilds.listGuildMembers(guildId)

    // Diplomacy & Mercenary Contracts
    suspend fun setDiplomacy(
        actorUuid: UUID,
        actorGuildId: UUID,
        otherGuildId: UUID,
        status: DiplomacyStatus
    ): SocialActionResult<DiplomacyStatus> =
        diplomacy.setDiplomacy(actorUuid, actorGuildId, otherGuildId, status)

    suspend fun proposeDiplomacy(
        actorUuid: UUID,
        actorGuildId: UUID,
        otherGuildId: UUID,
        proposedStatus: DiplomacyStatus,
        proposalTtl: Duration = DEFAULT_DIPLOMACY_PROPOSAL_TTL
    ): SocialActionResult<DiplomacyProposalResult> =
        diplomacy.proposeDiplomacy(actorUuid, actorGuildId, otherGuildId, proposedStatus, proposalTtl)

    suspend fun acceptDiplomacyProposal(
        actorUuid: UUID,
        actorGuildId: UUID,
        proposerGuildId: UUID
    ): SocialActionResult<DiplomacyStatus> =
        diplomacy.acceptDiplomacyProposal(actorUuid, actorGuildId, proposerGuildId)

    suspend fun offerMercenaryContract(
        actorUuid: UUID,
        employerGuildId: UUID,
        mercenaryUuid: UUID,
        duration: Duration
    ): SocialActionResult<MercenaryContractRecord> =
        diplomacy.offerMercenaryContract(actorUuid, employerGuildId, mercenaryUuid, duration)

    suspend fun acceptMercenaryContract(
        mercenaryUuid: UUID,
        contractId: UUID
    ): SocialActionResult<MercenaryContractRecord> =
        diplomacy.acceptMercenaryContract(mercenaryUuid, contractId)

    suspend fun revokeMercenaryContract(
        actorUuid: UUID,
        contractId: UUID
    ): SocialActionResult<Unit> =
        diplomacy.revokeMercenaryContract(actorUuid, contractId)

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
