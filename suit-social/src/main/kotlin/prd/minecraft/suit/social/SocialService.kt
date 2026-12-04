package prd.minecraft.suit.social

import kotlinx.coroutines.CancellationException
import org.postgresql.util.PSQLException
import org.slf4j.LoggerFactory
import prd.minecraft.suit.database.DatabaseHandle
import java.sql.Connection
import java.sql.Timestamp
import java.time.Duration
import java.time.Instant
import java.util.UUID

/**
 * PostgreSQL SSOT service for the unified social graph (`ADR-014` §3, `INV-SOC-001`, `INV-THR-001`).
 *
 * Global PostgreSQL lock hierarchy (eliminates AB-BA deadlocks across all methods):
 * 1. `users` (`ORDER BY uuid FOR NO KEY UPDATE` — serializes user mutations without conflicting with FK `FOR KEY SHARE`)
 * 2. `guilds` (`ORDER BY guild_id FOR UPDATE`)
 * 3. Child tables (`guild_members`, `guild_roles`, `guild_invitations`, `guild_diplomacy`, `guild_diplomacy_proposals`, `guild_mercenary_contracts`, `social_friends`)
 *
 * Every snapshot-visible mutation refreshes [snapshotCache] via best-effort dirty-flag reconciliation
 * after commit so server-thread O(1) reads (`INV-SOC-002`) observe committed state immediately (`M-01`).
 */
class SocialService(
    private val db: DatabaseHandle,
    private val snapshotCache: SocialSnapshotCache,
    private val disbandGuards: () -> Iterable<GuildDisbandGuard> = { emptyList() },
    private val disbandListeners: () -> Iterable<GuildDisbandListener> = { emptyList() }
) {
    // -------------------------------------------------------------------------
    // Friends & Blocks
    // -------------------------------------------------------------------------

    suspend fun sendFriendRequest(requesterUuid: UUID, targetUuid: UUID): SocialActionResult<FriendStatus> {
        if (requesterUuid == targetUuid) {
            return SocialActionResult.fail("자기 자신에게 친구 요청을 보낼 수 없습니다.")
        }
        val pair = CanonicalUuidPair.of(requesterUuid, targetUuid)
        val result = db.dbQuery {
            val jdbc = connection.connection as Connection
            if (!lockUsersCanonical(jdbc, pair.first, pair.second)) {
                return@dbQuery SocialActionResult.fail("대상 플레이어 정보를 찾을 수 없습니다.")
            }
            if (isBlockedEitherWay(jdbc, requesterUuid, targetUuid)) {
                return@dbQuery SocialActionResult.fail("차단 상태에서는 친구 요청을 보낼 수 없습니다.")
            }

            val existing = jdbc.prepareStatement(
                "SELECT requester_uuid, status FROM social_friends WHERE user_a = ? AND user_b = ? FOR UPDATE"
            ).use { stmt ->
                stmt.setObject(1, pair.first)
                stmt.setObject(2, pair.second)
                stmt.executeQuery().use { rs ->
                    if (rs.next()) {
                        rs.getObject("requester_uuid", UUID::class.java) to FriendStatus.valueOf(rs.getString("status"))
                    } else {
                        null
                    }
                }
            }

            if (existing != null) {
                val (existingRequester, status) = existing
                if (status == FriendStatus.ACCEPTED) {
                    return@dbQuery SocialActionResult.fail("이미 친구 상태입니다.")
                }
                if (existingRequester == requesterUuid) {
                    return@dbQuery SocialActionResult.fail("이미 친구 요청을 보냈습니다.")
                }
                // Reverse request already pending -> auto-accept!
                jdbc.prepareStatement(
                    "UPDATE social_friends SET status = 'ACCEPTED', updated_at = NOW() WHERE user_a = ? AND user_b = ?"
                ).use { stmt ->
                    stmt.setObject(1, pair.first)
                    stmt.setObject(2, pair.second)
                    stmt.executeUpdate()
                }
                return@dbQuery SocialActionResult.ok("상대방의 친구 요청을 수락해 친구가 되었습니다.", FriendStatus.ACCEPTED)
            }

            jdbc.prepareStatement(
                """
                INSERT INTO social_friends (user_a, user_b, requester_uuid, status, created_at, updated_at)
                VALUES (?, ?, ?, 'PENDING', NOW(), NOW())
                """.trimIndent()
            ).use { stmt ->
                stmt.setObject(1, pair.first)
                stmt.setObject(2, pair.second)
                stmt.setObject(3, requesterUuid)
                stmt.executeUpdate()
            }
            SocialActionResult.ok("친구 요청을 보냈습니다.", FriendStatus.PENDING)
        }
        // Only ACCEPTED friendships appear in SocialSnapshot
        if (result.success && result.data == FriendStatus.ACCEPTED) {
            snapshotCache.refreshBestEffort(db)
        }
        return result
    }

    suspend fun acceptFriendRequest(accepterUuid: UUID, requesterUuid: UUID): SocialActionResult<FriendStatus> {
        if (accepterUuid == requesterUuid) {
            return SocialActionResult.fail("잘못된 친구 수락 요청입니다.")
        }
        val pair = CanonicalUuidPair.of(accepterUuid, requesterUuid)
        val result = db.dbQuery {
            val jdbc = connection.connection as Connection
            if (!lockUsersCanonical(jdbc, pair.first, pair.second)) {
                return@dbQuery SocialActionResult.fail("대상 플레이어 정보를 찾을 수 없습니다.")
            }
            if (isBlockedEitherWay(jdbc, accepterUuid, requesterUuid)) {
                return@dbQuery SocialActionResult.fail("차단 상태에서는 친구 요청을 수락할 수 없습니다.")
            }
            val updated = jdbc.prepareStatement(
                """
                UPDATE social_friends
                SET status = 'ACCEPTED', updated_at = NOW()
                WHERE user_a = ? AND user_b = ? AND status = 'PENDING' AND requester_uuid = ?
                """.trimIndent()
            ).use { stmt ->
                stmt.setObject(1, pair.first)
                stmt.setObject(2, pair.second)
                stmt.setObject(3, requesterUuid)
                stmt.executeUpdate()
            }
            if (updated == 0) {
                SocialActionResult.fail("수락할 대기 중인 친구 요청이 없습니다.")
            } else {
                SocialActionResult.ok("친구 요청을 수락했습니다.", FriendStatus.ACCEPTED)
            }
        }
        if (result.success) {
            snapshotCache.refreshBestEffort(db)
        }
        return result
    }

    suspend fun removeFriend(actorUuid: UUID, targetUuid: UUID): SocialActionResult<Unit> {
        if (actorUuid == targetUuid) {
            return SocialActionResult.fail("자기 자신을 삭제할 수 없습니다.")
        }
        val pair = CanonicalUuidPair.of(actorUuid, targetUuid)
        val result: SocialActionResult<Unit> = db.dbQuery {
            val jdbc = connection.connection as Connection
            val deleted = jdbc.prepareStatement(
                "DELETE FROM social_friends WHERE user_a = ? AND user_b = ?"
            ).use { stmt ->
                stmt.setObject(1, pair.first)
                stmt.setObject(2, pair.second)
                stmt.executeUpdate()
            }
            if (deleted == 0) {
                SocialActionResult.fail("친구 또는 대기 중인 요청이 존재하지 않습니다.")
            } else {
                SocialActionResult.ok("친구 관계를 해제했습니다.")
            }
        }
        if (result.success) {
            snapshotCache.refreshBestEffort(db)
        }
        return result
    }

    suspend fun blockPlayer(blockerUuid: UUID, blockedUuid: UUID): SocialActionResult<Unit> {
        if (blockerUuid == blockedUuid) {
            return SocialActionResult.fail("자기 자신을 차단할 수 없습니다.")
        }
        val pair = CanonicalUuidPair.of(blockerUuid, blockedUuid)
        val result: SocialActionResult<Unit> = db.dbQuery {
            val jdbc = connection.connection as Connection
            if (!lockUsersCanonical(jdbc, pair.first, pair.second)) {
                return@dbQuery SocialActionResult.fail("대상 플레이어 정보를 찾을 수 없습니다.")
            }
            jdbc.prepareStatement(
                """
                INSERT INTO social_blocks (blocker_uuid, blocked_uuid, created_at)
                VALUES (?, ?, NOW())
                ON CONFLICT (blocker_uuid, blocked_uuid) DO NOTHING
                """.trimIndent()
            ).use { stmt ->
                stmt.setObject(1, blockerUuid)
                stmt.setObject(2, blockedUuid)
                stmt.executeUpdate()
            }
            // Blocking clears any existing friendship or pending request between the pair
            jdbc.prepareStatement(
                "DELETE FROM social_friends WHERE user_a = ? AND user_b = ?"
            ).use { stmt ->
                stmt.setObject(1, pair.first)
                stmt.setObject(2, pair.second)
                stmt.executeUpdate()
            }
            SocialActionResult.ok("플레이어를 차단했습니다.")
        }
        if (result.success) {
            snapshotCache.refreshBestEffort(db)
        }
        return result
    }

    suspend fun unblockPlayer(blockerUuid: UUID, blockedUuid: UUID): SocialActionResult<Unit> {
        val result: SocialActionResult<Unit> = db.dbQuery {
            val jdbc = connection.connection as Connection
            val deleted = jdbc.prepareStatement(
                "DELETE FROM social_blocks WHERE blocker_uuid = ? AND blocked_uuid = ?"
            ).use { stmt ->
                stmt.setObject(1, blockerUuid)
                stmt.setObject(2, blockedUuid)
                stmt.executeUpdate()
            }
            if (deleted == 0) {
                SocialActionResult.fail("차단 목록에 해당 플레이어가 없습니다.")
            } else {
                SocialActionResult.ok("차단을 해제했습니다.")
            }
        }
        if (result.success) {
            snapshotCache.refreshBestEffort(db)
        }
        return result
    }

    // -------------------------------------------------------------------------
    // Guilds, RBAC Roles & Membership (INV-SOC-001)
    // -------------------------------------------------------------------------

    suspend fun createGuild(leaderUuid: UUID, rawName: String, rawTag: String): SocialActionResult<GuildSummary> {
        val name = rawName.trim()
        val tag = rawTag.trim().uppercase()
        validateDisplayText(name, 2, 48, "길드 이름")?.let { return SocialActionResult.fail(it) }
        if (tag.length !in 2..8 || !tag.all { it in 'A'..'Z' || it in '0'..'9' || it == '_' }) {
            return SocialActionResult.fail("길드 태그는 ASCII 영문/숫자/밑줄 2~8자여야 합니다.")
        }

        val result = try {
            db.dbQuery {
                val jdbc = connection.connection as Connection
                if (!lockUser(jdbc, leaderUuid)) {
                    return@dbQuery SocialActionResult.fail("플레이어 계정이 등록되어 있지 않습니다.")
                }
                if (findMemberGuildId(jdbc, leaderUuid) != null) {
                    return@dbQuery SocialActionResult.fail("이미 다른 길드에 소속되어 있습니다 (INV-SOC-001).")
                }

                val guildId = UUID.randomUUID()
                val leaderRoleId = UUID.randomUUID()
                val officerRoleId = UUID.randomUUID()
                val memberRoleId = UUID.randomUUID()

                val createdAt = jdbc.prepareStatement(
                    """
                    INSERT INTO guilds (guild_id, name, tag, leader_uuid, created_at, updated_at)
                    VALUES (?, ?, ?, ?, NOW(), NOW())
                    RETURNING created_at
                    """.trimIndent()
                ).use { stmt ->
                    stmt.setObject(1, guildId)
                    stmt.setString(2, name)
                    stmt.setString(3, tag)
                    stmt.setObject(4, leaderUuid)
                    stmt.executeQuery().use { rs ->
                        rs.next()
                        rs.getTimestamp("created_at").toInstant()
                    }
                }

                insertRole(jdbc, leaderRoleId, guildId, LEADER_ROLE_NAME, GuildPermission.ALL_MASK, priority = LEADER_ROLE_PRIORITY, isDefault = false)
                insertRole(jdbc, officerRoleId, guildId, "Officer", GuildPermission.DEFAULT_OFFICER_MASK, priority = 50, isDefault = false)
                insertRole(jdbc, memberRoleId, guildId, "Member", GuildPermission.DEFAULT_MEMBER_MASK, priority = 10, isDefault = true)

                jdbc.prepareStatement(
                    """
                    INSERT INTO guild_members (user_uuid, guild_id, role_id, joined_at)
                    VALUES (?, ?, ?, ?)
                    """.trimIndent()
                ).use { stmt ->
                    stmt.setObject(1, leaderUuid)
                    stmt.setObject(2, guildId)
                    stmt.setObject(3, leaderRoleId)
                    stmt.setTimestamp(4, Timestamp.from(createdAt))
                    stmt.executeUpdate()
                }

                SocialActionResult.ok(
                    "길드 [$tag] $name 을(를) 창설했습니다.",
                    GuildSummary(guildId, name, tag, leaderUuid, createdAt)
                )
            }
        } catch (ex: Exception) {
            if (isUniqueViolation(ex)) {
                SocialActionResult.fail("이미 사용 중인 길드 이름/태그이거나 이미 길드에 소속되어 있습니다.")
            } else {
                throw ex
            }
        }

        if (result.success) {
            snapshotCache.refreshBestEffort(db)
        }
        return result
    }

    /**
     * Two-step guild recruitment (`M-05`): sends a pending invitation to [targetUserUuid]
     * with `isBlockedEitherWay` validation. Membership does not change until the invitee
     * explicitly calls [acceptGuildInvite].
     */
    suspend fun inviteToGuild(
        recruiterUuid: UUID,
        guildId: UUID,
        targetUserUuid: UUID,
        invitationTtl: Duration = DEFAULT_GUILD_INVITATION_TTL
    ): SocialActionResult<GuildInvitationRecord> {
        if (recruiterUuid == targetUserUuid) {
            return SocialActionResult.fail("자기 자신을 길드에 초대할 수 없습니다.")
        }
        if (invitationTtl < MIN_GUILD_INVITATION_TTL || invitationTtl > MAX_GUILD_INVITATION_TTL) {
            return SocialActionResult.fail("길드 초대 유효시간은 1초 이상 ${MAX_GUILD_INVITATION_TTL.toDays()}일 이하여야 합니다.")
        }
        val pair = CanonicalUuidPair.of(recruiterUuid, targetUserUuid)
        return db.dbQuery {
            val jdbc = connection.connection as Connection
            // Global lock order: users (FOR NO KEY UPDATE) -> guilds (FOR UPDATE) -> guild_invitations
            if (!lockUsersCanonical(jdbc, pair.first, pair.second)) {
                return@dbQuery SocialActionResult.fail("대상 플레이어 계정을 찾을 수 없습니다.")
            }
            val leaderUuid = lockGuildLeader(jdbc, guildId)
                ?: return@dbQuery SocialActionResult.fail("존재하지 않는 길드입니다.")
            if (!hasPermissionInGuild(jdbc, recruiterUuid, guildId, leaderUuid, GuildPermission.RECRUIT)) {
                return@dbQuery SocialActionResult.fail("길드원 영입(RECRUIT) 권한이 없습니다.")
            }
            if (isBlockedEitherWay(jdbc, recruiterUuid, targetUserUuid) ||
                isBlockedEitherWay(jdbc, leaderUuid, targetUserUuid)
            ) {
                return@dbQuery SocialActionResult.fail("차단 상태에서는 길드 초대를 보낼 수 없습니다.")
            }
            if (findMemberGuildId(jdbc, targetUserUuid) != null) {
                return@dbQuery SocialActionResult.fail("대상 플레이어가 이미 다른 길드에 소속되어 있습니다 (INV-SOC-001).")
            }

            val invitationId = UUID.randomUUID()
            val (savedId, createdAt, expiresAt) = jdbc.prepareStatement(
                """
                INSERT INTO guild_invitations
                    (invitation_id, guild_id, invitee_uuid, inviter_uuid, role_id, created_at, expires_at)
                VALUES (?, ?, ?, ?, NULL, NOW(), NOW() + (? * INTERVAL '1 millisecond'))
                ON CONFLICT (guild_id, invitee_uuid) DO UPDATE
                    SET inviter_uuid = EXCLUDED.inviter_uuid,
                        role_id = NULL,
                        created_at = NOW(),
                        expires_at = EXCLUDED.expires_at
                RETURNING invitation_id, created_at, expires_at
                """.trimIndent()
            ).use { stmt ->
                stmt.setObject(1, invitationId)
                stmt.setObject(2, guildId)
                stmt.setObject(3, targetUserUuid)
                stmt.setObject(4, recruiterUuid)
                stmt.setLong(5, invitationTtl.toMillis())
                stmt.executeQuery().use { rs ->
                    rs.next()
                    Triple(
                        rs.getObject("invitation_id", UUID::class.java),
                        rs.getTimestamp("created_at").toInstant(),
                        rs.getTimestamp("expires_at").toInstant()
                    )
                }
            }

            SocialActionResult.ok(
                "길드 초대를 보냈습니다. 대상의 수락 후 가입이 완료됩니다.",
                GuildInvitationRecord(
                    invitationId = savedId,
                    guildId = guildId,
                    inviteeUuid = targetUserUuid,
                    inviterUuid = recruiterUuid,
                    roleId = null,
                    createdAt = createdAt,
                    expiresAt = expiresAt
                )
            )
        }
    }

    /**
     * Accepts a pending [guild_invitations] record (`M-05`, `INV-SOC-001`).
     * Re-validates block lists, single-guild membership, and revokes any conflicting mercenary contracts.
     */
    suspend fun acceptGuildInvite(
        inviteeUuid: UUID,
        guildId: UUID
    ): SocialActionResult<GuildMemberRecord> {
        val result = try {
            db.dbQuery {
                val jdbc = connection.connection as Connection
                // Global lock order: users (FOR NO KEY UPDATE) -> guilds (canonical FOR UPDATE) -> child tables
                if (!lockUser(jdbc, inviteeUuid)) {
                    return@dbQuery SocialActionResult.fail("플레이어 계정을 찾을 수 없습니다.")
                }
                val employerGuildIds = findActiveMercenaryEmployerGuildIds(jdbc, inviteeUuid)
                val guildsToLock = (employerGuildIds + guildId).distinct()
                val leaders = lockGuildsCanonical(jdbc, guildsToLock)
                val leaderUuid = leaders[guildId]
                    ?: return@dbQuery SocialActionResult.fail("존재하지 않는 길드입니다.")

                val inviterAndRole = jdbc.prepareStatement(
                    """
                    SELECT inviter_uuid, role_id
                    FROM guild_invitations
                    WHERE guild_id = ? AND invitee_uuid = ? AND expires_at > NOW()
                    FOR UPDATE
                    """.trimIndent()
                ).use { stmt ->
                    stmt.setObject(1, guildId)
                    stmt.setObject(2, inviteeUuid)
                    stmt.executeQuery().use { rs ->
                        if (rs.next()) {
                            rs.getObject("inviter_uuid", UUID::class.java) to rs.getObject("role_id", UUID::class.java)
                        } else {
                            null
                        }
                    }
                } ?: return@dbQuery SocialActionResult.fail("수락할 유효한 길드 초대가 없습니다.")

                val (inviterUuid, requestedRoleId) = inviterAndRole
                if (isBlockedEitherWay(jdbc, inviterUuid, inviteeUuid) ||
                    isBlockedEitherWay(jdbc, leaderUuid, inviteeUuid)
                ) {
                    return@dbQuery SocialActionResult.fail("차단 상태에서는 길드 초대를 수락할 수 없습니다.")
                }
                if (findMemberGuildId(jdbc, inviteeUuid) != null) {
                    return@dbQuery SocialActionResult.fail("이미 다른 길드에 소속되어 있습니다 (INV-SOC-001).")
                }

                val targetRole = (requestedRoleId?.let { findAssignableRole(jdbc, guildId, it) })
                    ?: findDefaultRole(jdbc, guildId)
                    ?: return@dbQuery SocialActionResult.fail("길드 기본 역할이 존재하지 않습니다.")

                val joinedAt = jdbc.prepareStatement(
                    """
                    INSERT INTO guild_members (user_uuid, guild_id, role_id, joined_at)
                    VALUES (?, ?, ?, NOW())
                    RETURNING joined_at
                    """.trimIndent()
                ).use { stmt ->
                    stmt.setObject(1, inviteeUuid)
                    stmt.setObject(2, guildId)
                    stmt.setObject(3, targetRole.roleId)
                    stmt.executeQuery().use { rs ->
                        rs.next()
                        rs.getTimestamp("joined_at").toInstant()
                    }
                }

                // Consume all pending invitations for this player upon joining a guild.
                jdbc.prepareStatement("DELETE FROM guild_invitations WHERE invitee_uuid = ?").use { stmt ->
                    stmt.setObject(1, inviteeUuid)
                    stmt.executeUpdate()
                }

                // Revoke any active/pending mercenary contracts with the joined guild itself or WAR/HOSTILE guilds.
                for (employerId in employerGuildIds) {
                    val conflicting = employerId == guildId || run {
                        val dip = findDiplomacyStatusLocked(jdbc, CanonicalUuidPair.of(guildId, employerId))
                        dip == DiplomacyStatus.WAR || dip == DiplomacyStatus.HOSTILE
                    }
                    if (conflicting) {
                        revokeMercenaryContractsForUserAndGuild(jdbc, inviteeUuid, employerId)
                    }
                }

                SocialActionResult.ok(
                    "길드 초대를 수락해 가입했습니다.",
                    GuildMemberRecord(
                        userUuid = inviteeUuid,
                        guildId = guildId,
                        roleId = targetRole.roleId,
                        roleName = targetRole.name,
                        permissionsMask = targetRole.permissionsMask,
                        isLeader = false,
                        joinedAt = joinedAt
                    )
                )
            }
        } catch (ex: Exception) {
            if (isUniqueViolation(ex)) {
                SocialActionResult.fail("이미 길드에 소속되어 있습니다 (INV-SOC-001).")
            } else {
                throw ex
            }
        }

        if (result.success) {
            snapshotCache.refreshBestEffort(db)
        }
        return result
    }

    suspend fun declineGuildInvite(
        actorUuid: UUID,
        guildId: UUID,
        inviteeUuid: UUID = actorUuid
    ): SocialActionResult<Unit> = db.dbQuery {
        val jdbc = connection.connection as Connection
        if (actorUuid != inviteeUuid) {
            val leaderUuid = lockGuildLeader(jdbc, guildId)
                ?: return@dbQuery SocialActionResult.fail("존재하지 않는 길드입니다.")
            if (!hasPermissionInGuild(jdbc, actorUuid, guildId, leaderUuid, GuildPermission.RECRUIT)) {
                return@dbQuery SocialActionResult.fail("길드 초대를 취소할 권한이 없습니다.")
            }
        }
        val deleted = jdbc.prepareStatement(
            "DELETE FROM guild_invitations WHERE guild_id = ? AND invitee_uuid = ?"
        ).use { stmt ->
            stmt.setObject(1, guildId)
            stmt.setObject(2, inviteeUuid)
            stmt.executeUpdate()
        }
        if (deleted == 0) {
            SocialActionResult.fail("취소하거나 거절할 길드 초대가 없습니다.")
        } else {
            SocialActionResult.ok("길드 초대를 취소했습니다.")
        }
    }

    suspend fun createRole(
        actorUuid: UUID,
        guildId: UUID,
        rawRoleName: String,
        permissionsMask: Long,
        priority: Int
    ): SocialActionResult<GuildRoleRecord> {
        val roleName = rawRoleName.trim()
        validateDisplayText(roleName, 2, 32, "역할 이름")?.let { return SocialActionResult.fail(it) }
        if (!GuildPermission.isValidMask(permissionsMask)) {
            return SocialActionResult.fail("권한 비트마스크가 유효하지 않습니다.")
        }
        if (priority !in MIN_CUSTOM_ROLE_PRIORITY..MAX_CUSTOM_ROLE_PRIORITY) {
            return SocialActionResult.fail("커스텀 역할 우선순위는 ${MIN_CUSTOM_ROLE_PRIORITY}~${MAX_CUSTOM_ROLE_PRIORITY} 사이여야 합니다.")
        }
        return try {
            db.dbQuery {
                val jdbc = connection.connection as Connection
                val leaderUuid = lockGuildLeader(jdbc, guildId)
                    ?: return@dbQuery SocialActionResult.fail("존재하지 않는 길드입니다.")
                if (leaderUuid != actorUuid) {
                    return@dbQuery SocialActionResult.fail("길드장만 역할을 생성할 수 있습니다.")
                }
                val roleId = UUID.randomUUID()
                insertRole(jdbc, roleId, guildId, roleName, permissionsMask, priority, isDefault = false)
                SocialActionResult.ok(
                    "역할 '$roleName'을(를) 생성했습니다.",
                    GuildRoleRecord(roleId, guildId, roleName, permissionsMask, priority, false)
                )
            }
        } catch (ex: Exception) {
            if (isUniqueViolation(ex)) {
                SocialActionResult.fail("이미 동일한 이름의 역할이 존재합니다.")
            } else {
                throw ex
            }
        }
    }

    suspend fun assignRole(
        actorUuid: UUID,
        guildId: UUID,
        targetUuid: UUID,
        roleId: UUID
    ): SocialActionResult<Unit> {
        val result: SocialActionResult<Unit> = db.dbQuery {
            val jdbc = connection.connection as Connection
            val leaderUuid = lockGuildLeader(jdbc, guildId)
                ?: return@dbQuery SocialActionResult.fail("존재하지 않는 길드입니다.")
            if (leaderUuid != actorUuid) {
                return@dbQuery SocialActionResult.fail("길드장만 멤버 역할을 변경할 수 있습니다.")
            }
            if (targetUuid == leaderUuid) {
                return@dbQuery SocialActionResult.fail("길드장의 역할은 위임을 통해서만 변경할 수 있습니다.")
            }
            val rolePriority = jdbc.prepareStatement(
                "SELECT priority FROM guild_roles WHERE guild_id = ? AND role_id = ?"
            ).use { stmt ->
                stmt.setObject(1, guildId)
                stmt.setObject(2, roleId)
                stmt.executeQuery().use { rs ->
                    if (rs.next()) rs.getInt("priority") else null
                }
            } ?: return@dbQuery SocialActionResult.fail("해당 길드에 존재하지 않는 역할입니다.")

            if (rolePriority >= LEADER_ROLE_PRIORITY) {
                return@dbQuery SocialActionResult.fail("길드장 전용 역할은 일반 멤버에게 부여할 수 없습니다.")
            }

            val updated = jdbc.prepareStatement(
                "UPDATE guild_members SET role_id = ? WHERE guild_id = ? AND user_uuid = ?"
            ).use { stmt ->
                stmt.setObject(1, roleId)
                stmt.setObject(2, guildId)
                stmt.setObject(3, targetUuid)
                stmt.executeUpdate()
            }
            if (updated == 0) {
                SocialActionResult.fail("대상 플레이어가 해당 길드 소속이 아닙니다.")
            } else {
                SocialActionResult.ok("멤버 역할을 변경했습니다.")
            }
        }
        if (result.success) {
            snapshotCache.refreshBestEffort(db)
        }
        return result
    }

    suspend fun leaveGuild(memberUuid: UUID): SocialActionResult<Unit> {
        val result: SocialActionResult<Unit> = db.dbQuery {
            val jdbc = connection.connection as Connection
            // Global lock order: users (FOR NO KEY UPDATE) -> guilds (FOR UPDATE)
            if (!lockUser(jdbc, memberUuid)) {
                return@dbQuery SocialActionResult.fail("플레이어 계정을 찾을 수 없습니다.")
            }
            val guildId = findMemberGuildId(jdbc, memberUuid)
                ?: return@dbQuery SocialActionResult.fail("소속된 길드가 없습니다.")
            val leaderUuid = lockGuildLeader(jdbc, guildId)
                ?: return@dbQuery SocialActionResult.fail("길드가 이미 해산되었습니다.")
            if (leaderUuid == memberUuid) {
                return@dbQuery SocialActionResult.fail("길드장은 탈퇴하기 전에 길드장을 위임하거나 길드를 해산해야 합니다 (INV-SOC-001).")
            }
            val deleted = jdbc.prepareStatement(
                "DELETE FROM guild_members WHERE user_uuid = ? AND guild_id = ?"
            ).use { stmt ->
                stmt.setObject(1, memberUuid)
                stmt.setObject(2, guildId)
                stmt.executeUpdate()
            }
            if (deleted == 0) {
                SocialActionResult.fail("이미 길드에서 탈퇴되었거나 추방되었습니다.")
            } else {
                SocialActionResult.ok("길드에서 탈퇴했습니다.")
            }
        }
        if (result.success) {
            snapshotCache.refreshBestEffort(db)
        }
        return result
    }

    suspend fun kickMember(actorUuid: UUID, guildId: UUID, targetUuid: UUID): SocialActionResult<Unit> {
        val result: SocialActionResult<Unit> = db.dbQuery {
            val jdbc = connection.connection as Connection
            val leaderUuid = lockGuildLeader(jdbc, guildId)
                ?: return@dbQuery SocialActionResult.fail("존재하지 않는 길드입니다.")
            if (targetUuid == leaderUuid) {
                return@dbQuery SocialActionResult.fail("길드장은 추방할 수 없습니다.")
            }
            if (actorUuid == targetUuid) {
                return@dbQuery SocialActionResult.fail("자기 자신은 추방할 수 없습니다.")
            }
            val actorPriority = memberRolePriorityIfPermitted(jdbc, actorUuid, guildId, leaderUuid, GuildPermission.KICK)
                ?: return@dbQuery SocialActionResult.fail("길드원 추방(KICK) 권한이 없습니다.")
            val targetPriority = memberRolePriority(jdbc, targetUuid, guildId)
                ?: return@dbQuery SocialActionResult.fail("대상 플레이어가 해당 길드 소속이 아닙니다.")
            if (actorUuid != leaderUuid && actorPriority <= targetPriority) {
                return@dbQuery SocialActionResult.fail("자신보다 높거나 같은 등급의 길드원은 추방할 수 없습니다.")
            }
            val deleted = jdbc.prepareStatement(
                "DELETE FROM guild_members WHERE guild_id = ? AND user_uuid = ?"
            ).use { stmt ->
                stmt.setObject(1, guildId)
                stmt.setObject(2, targetUuid)
                stmt.executeUpdate()
            }
            if (deleted == 0) {
                SocialActionResult.fail("대상 플레이어가 이미 길드를 떠났습니다.")
            } else {
                SocialActionResult.ok("길드원을 추방했습니다.")
            }
        }
        if (result.success) {
            snapshotCache.refreshBestEffort(db)
        }
        return result
    }

    /**
     * Atomically transfers guild leadership under `users (FOR NO KEY UPDATE) -> guilds (FOR UPDATE)` (`INV-SOC-001`, `H-01`).
     * Competing [disbandGuild] and [leaveGuild] calls serialize cleanly without deadlocks.
     */
    suspend fun transferLeadership(
        currentLeaderUuid: UUID,
        guildId: UUID,
        newLeaderUuid: UUID
    ): SocialActionResult<UUID> {
        if (currentLeaderUuid == newLeaderUuid) {
            return SocialActionResult.fail("이미 해당 길드의 길드장입니다.")
        }
        val userPair = CanonicalUuidPair.of(currentLeaderUuid, newLeaderUuid)
        val result = db.dbQuery {
            val jdbc = connection.connection as Connection
            // H-01: Global lock DAG users -> guilds -> child tables
            if (!lockUsersCanonical(jdbc, userPair.first, userPair.second)) {
                return@dbQuery SocialActionResult.fail("대상 플레이어 계정을 찾을 수 없습니다.")
            }
            val leaderUuid = lockGuildLeader(jdbc, guildId)
                ?: return@dbQuery SocialActionResult.fail("존재하지 않는 길드입니다.")
            if (leaderUuid != currentLeaderUuid) {
                return@dbQuery SocialActionResult.fail("현재 길드장만 위임할 수 있습니다.")
            }
            val targetExists = jdbc.prepareStatement(
                "SELECT 1 FROM guild_members WHERE guild_id = ? AND user_uuid = ? FOR UPDATE"
            ).use { stmt ->
                stmt.setObject(1, guildId)
                stmt.setObject(2, newLeaderUuid)
                stmt.executeQuery().use { it.next() }
            }
            if (!targetExists) {
                return@dbQuery SocialActionResult.fail("위임 대상이 길드원이 아닙니다.")
            }

            val leaderRoleId = findLeaderRoleId(jdbc, guildId)
            val fallbackRoleId = findDefaultRole(jdbc, guildId)?.roleId ?: leaderRoleId

            jdbc.prepareStatement(
                "UPDATE guilds SET leader_uuid = ?, updated_at = NOW() WHERE guild_id = ?"
            ).use { stmt ->
                stmt.setObject(1, newLeaderUuid)
                stmt.setObject(2, guildId)
                stmt.executeUpdate()
            }
            if (leaderRoleId != null) {
                jdbc.prepareStatement(
                    "UPDATE guild_members SET role_id = ? WHERE guild_id = ? AND user_uuid = ?"
                ).use { stmt ->
                    stmt.setObject(1, leaderRoleId)
                    stmt.setObject(2, guildId)
                    stmt.setObject(3, newLeaderUuid)
                    stmt.executeUpdate()
                }
            }
            if (fallbackRoleId != null) {
                jdbc.prepareStatement(
                    "UPDATE guild_members SET role_id = ? WHERE guild_id = ? AND user_uuid = ?"
                ).use { stmt ->
                    stmt.setObject(1, fallbackRoleId)
                    stmt.setObject(2, guildId)
                    stmt.setObject(3, currentLeaderUuid)
                    stmt.executeUpdate()
                }
            }

            SocialActionResult.ok("길드장을 위임했습니다.", newLeaderUuid)
        }
        if (result.success) {
            snapshotCache.refreshBestEffort(db)
        }
        return result
    }

    /**
     * Atomically disbands a guild under `users -> guilds (FOR UPDATE)` (`INV-SOC-001`, `H-05`).
     * Invokes registered [GuildDisbandGuard] SPI hooks inside the transaction before `DELETE FROM guilds`,
     * and notifies [GuildDisbandListener] hooks after commit.
     */
    suspend fun disbandGuild(leaderUuid: UUID, guildId: UUID): SocialActionResult<Unit> {
        val result: SocialActionResult<Unit> = db.dbQuery {
            val jdbc = connection.connection as Connection
            if (!lockUser(jdbc, leaderUuid)) {
                return@dbQuery SocialActionResult.fail("플레이어 계정을 찾을 수 없습니다.")
            }
            val actualLeader = lockGuildLeader(jdbc, guildId)
                ?: return@dbQuery SocialActionResult.fail("존재하지 않는 길드입니다.")
            if (actualLeader != leaderUuid) {
                return@dbQuery SocialActionResult.fail("길드장만 길드를 해산할 수 있습니다.")
            }
            for (guard in disbandGuards()) {
                val rejection = guard.validateAndPrepareDisband(jdbc, guildId)
                if (rejection != null) {
                    return@dbQuery SocialActionResult.fail(rejection)
                }
            }
            jdbc.prepareStatement("DELETE FROM guilds WHERE guild_id = ?").use { stmt ->
                stmt.setObject(1, guildId)
                stmt.executeUpdate()
            }
            SocialActionResult.ok("길드를 해산했습니다.")
        }
        if (result.success) {
            snapshotCache.refreshBestEffort(db)
            for (listener in disbandListeners()) {
                try {
                    listener.onGuildDisbanded(guildId)
                } catch (ex: CancellationException) {
                    throw ex
                } catch (ex: Exception) {
                    logger.warn("GuildDisbandListener failed after disbanding guild {}", guildId, ex)
                }
            }
        }
        return result
    }

    // -------------------------------------------------------------------------
    // Guild Diplomacy (Unilateral escalation / Mutual ALLY & peace)
    // -------------------------------------------------------------------------

    /**
     * Applies unilateral diplomacy transitions (`HOSTILE`, `WAR`, or breaking an existing `ALLY`/`HOSTILE` to `NEUTRAL`).
     * Forming an alliance (`-> ALLY`) and ending a war (`WAR -> NEUTRAL/HOSTILE`) require mutual consent
     * via [proposeDiplomacy] and [acceptDiplomacyProposal].
     */
    suspend fun setDiplomacy(
        actorUuid: UUID,
        actorGuildId: UUID,
        otherGuildId: UUID,
        status: DiplomacyStatus
    ): SocialActionResult<DiplomacyStatus> {
        if (actorGuildId == otherGuildId) {
            return SocialActionResult.fail("자기 길드와 외교 관계를 설정할 수 없습니다.")
        }
        if (status == DiplomacyStatus.ALLY) {
            return SocialActionResult.fail("동맹(ALLY) 체결은 상호 제안 및 수락(proposeDiplomacy / acceptDiplomacyProposal)이 필요합니다.")
        }
        val pair = CanonicalUuidPair.of(actorGuildId, otherGuildId)
        val result = db.dbQuery {
            val jdbc = connection.connection as Connection
            // H-01: Lock FK-referenced actor user BEFORE guilds
            if (!lockUser(jdbc, actorUuid)) {
                return@dbQuery SocialActionResult.fail("플레이어 계정을 찾을 수 없습니다.")
            }
            val leaders = lockTwoGuildsCanonical(jdbc, pair.first, pair.second)
            val actorLeader = leaders[actorGuildId]
                ?: return@dbQuery SocialActionResult.fail("소속 길드가 존재하지 않습니다.")
            if (!leaders.containsKey(otherGuildId)) {
                return@dbQuery SocialActionResult.fail("상대 길드가 존재하지 않습니다.")
            }
            if (!hasPermissionInGuild(jdbc, actorUuid, actorGuildId, actorLeader, GuildPermission.DIPLOMACY)) {
                return@dbQuery SocialActionResult.fail("외교(DIPLOMACY) 권한이 없습니다.")
            }

            val currentStatus = findDiplomacyStatusLocked(jdbc, pair)
            if (currentStatus == DiplomacyStatus.WAR && status != DiplomacyStatus.WAR) {
                return@dbQuery SocialActionResult.fail("전쟁(WAR) 종료는 양 길드의 상호 평화 제안 및 수락이 필요합니다.")
            }
            if (currentStatus == DiplomacyStatus.HOSTILE && status == DiplomacyStatus.NEUTRAL) {
                return@dbQuery SocialActionResult.fail("적대(HOSTILE) 해제는 양 길드의 상호 평화 제안 및 수락(proposeDiplomacy / acceptDiplomacyProposal)이 필요합니다.")
            }

            deleteDiplomacyProposal(jdbc, pair)
            upsertDiplomacy(jdbc, pair, status, actorUuid)
            if (status == DiplomacyStatus.WAR || status == DiplomacyStatus.HOSTILE) {
                revokeCrossGuildMercenaryContracts(jdbc, pair.first, pair.second)
            }
            SocialActionResult.ok("외교 상태를 ${status.name}(으)로 변경했습니다.", status)
        }
        if (result.success) {
            snapshotCache.refreshBestEffort(db)
        }
        return result
    }

    /**
     * Proposes a mutual diplomacy change (`ALLY` or peace `NEUTRAL`).
     * If the opposite guild already has an active proposal for the same [proposedStatus], auto-accepts immediately.
     */
    suspend fun proposeDiplomacy(
        actorUuid: UUID,
        actorGuildId: UUID,
        otherGuildId: UUID,
        proposedStatus: DiplomacyStatus,
        proposalTtl: Duration = DEFAULT_DIPLOMACY_PROPOSAL_TTL
    ): SocialActionResult<DiplomacyProposalResult> {
        if (actorGuildId == otherGuildId) {
            return SocialActionResult.fail("자기 길드와 외교 제안을 할 수 없습니다.")
        }
        if (proposedStatus != DiplomacyStatus.ALLY && proposedStatus != DiplomacyStatus.NEUTRAL) {
            return SocialActionResult.fail("상호 외교 제안은 ALLY 또는 NEUTRAL(종전/평화)만 가능합니다.")
        }
        if (proposalTtl < MIN_DIPLOMACY_PROPOSAL_TTL || proposalTtl > MAX_DIPLOMACY_PROPOSAL_TTL) {
            return SocialActionResult.fail("외교 제안 유효시간은 1초 이상 ${MAX_DIPLOMACY_PROPOSAL_TTL.toDays()}일 이하여야 합니다.")
        }
        val pair = CanonicalUuidPair.of(actorGuildId, otherGuildId)
        val result = db.dbQuery {
            val jdbc = connection.connection as Connection
            // H-01: Lock FK-referenced actor user BEFORE guilds
            if (!lockUser(jdbc, actorUuid)) {
                return@dbQuery SocialActionResult.fail("플레이어 계정을 찾을 수 없습니다.")
            }
            val leaders = lockTwoGuildsCanonical(jdbc, pair.first, pair.second)
            val actorLeader = leaders[actorGuildId]
                ?: return@dbQuery SocialActionResult.fail("소속 길드가 존재하지 않습니다.")
            if (!leaders.containsKey(otherGuildId)) {
                return@dbQuery SocialActionResult.fail("상대 길드가 존재하지 않습니다.")
            }
            if (!hasPermissionInGuild(jdbc, actorUuid, actorGuildId, actorLeader, GuildPermission.DIPLOMACY)) {
                return@dbQuery SocialActionResult.fail("외교(DIPLOMACY) 권한이 없습니다.")
            }

            val currentStatus = findDiplomacyStatusLocked(jdbc, pair)
            if (currentStatus == proposedStatus) {
                return@dbQuery SocialActionResult.fail("이미 외교 상태가 ${proposedStatus.name}입니다.")
            }

            val existing = jdbc.prepareStatement(
                """
                SELECT proposer_guild_id, proposed_status, (expires_at > NOW()) AS active
                FROM guild_diplomacy_proposals
                WHERE guild_a = ? AND guild_b = ?
                FOR UPDATE
                """.trimIndent()
            ).use { stmt ->
                stmt.setObject(1, pair.first)
                stmt.setObject(2, pair.second)
                stmt.executeQuery().use { rs ->
                    if (rs.next()) {
                        Triple(
                            rs.getObject("proposer_guild_id", UUID::class.java),
                            DiplomacyStatus.valueOf(rs.getString("proposed_status")),
                            rs.getBoolean("active")
                        )
                    } else {
                        null
                    }
                }
            }

            if (existing != null && existing.third && existing.first == otherGuildId && existing.second == proposedStatus) {
                // Reverse proposal matches -> auto-accept!
                deleteDiplomacyProposal(jdbc, pair)
                upsertDiplomacy(jdbc, pair, proposedStatus, actorUuid)
                return@dbQuery SocialActionResult.ok(
                    "상대 길드의 ${proposedStatus.name} 제안을 수락해 외교 관계가 체결되었습니다.",
                    DiplomacyProposalResult(proposedStatus, accepted = true, expiresAt = null)
                )
            }

            val expiresAt = jdbc.prepareStatement(
                """
                INSERT INTO guild_diplomacy_proposals
                    (guild_a, guild_b, proposer_guild_id, proposed_status, proposed_by, created_at, expires_at)
                VALUES (?, ?, ?, ?, ?, NOW(), NOW() + (? * INTERVAL '1 millisecond'))
                ON CONFLICT (guild_a, guild_b) DO UPDATE
                    SET proposer_guild_id = EXCLUDED.proposer_guild_id,
                        proposed_status = EXCLUDED.proposed_status,
                        proposed_by = EXCLUDED.proposed_by,
                        created_at = NOW(),
                        expires_at = EXCLUDED.expires_at
                RETURNING expires_at
                """.trimIndent()
            ).use { stmt ->
                stmt.setObject(1, pair.first)
                stmt.setObject(2, pair.second)
                stmt.setObject(3, actorGuildId)
                stmt.setString(4, proposedStatus.name)
                stmt.setObject(5, actorUuid)
                stmt.setLong(6, proposalTtl.toMillis())
                stmt.executeQuery().use { rs ->
                    rs.next()
                    rs.getTimestamp("expires_at").toInstant()
                }
            }

            SocialActionResult.ok(
                "상대 길드에 ${proposedStatus.name} 외교 제안을 보냈습니다.",
                DiplomacyProposalResult(proposedStatus, accepted = false, expiresAt = expiresAt)
            )
        }
        if (result.success && result.data?.accepted == true) {
            snapshotCache.refreshBestEffort(db)
        }
        return result
    }

    suspend fun acceptDiplomacyProposal(
        actorUuid: UUID,
        actorGuildId: UUID,
        proposerGuildId: UUID
    ): SocialActionResult<DiplomacyStatus> {
        if (actorGuildId == proposerGuildId) {
            return SocialActionResult.fail("잘못된 외교 수락 요청입니다.")
        }
        val pair = CanonicalUuidPair.of(actorGuildId, proposerGuildId)
        val result = db.dbQuery {
            val jdbc = connection.connection as Connection
            // H-01: Lock FK-referenced actor user BEFORE guilds
            if (!lockUser(jdbc, actorUuid)) {
                return@dbQuery SocialActionResult.fail("플레이어 계정을 찾을 수 없습니다.")
            }
            val leaders = lockTwoGuildsCanonical(jdbc, pair.first, pair.second)
            val actorLeader = leaders[actorGuildId]
                ?: return@dbQuery SocialActionResult.fail("소속 길드가 존재하지 않습니다.")
            if (!leaders.containsKey(proposerGuildId)) {
                return@dbQuery SocialActionResult.fail("제안한 길드가 존재하지 않습니다.")
            }
            if (!hasPermissionInGuild(jdbc, actorUuid, actorGuildId, actorLeader, GuildPermission.DIPLOMACY)) {
                return@dbQuery SocialActionResult.fail("외교(DIPLOMACY) 권한이 없습니다.")
            }

            val proposedStatus = jdbc.prepareStatement(
                """
                SELECT proposed_status
                FROM guild_diplomacy_proposals
                WHERE guild_a = ? AND guild_b = ? AND proposer_guild_id = ? AND expires_at > NOW()
                FOR UPDATE
                """.trimIndent()
            ).use { stmt ->
                stmt.setObject(1, pair.first)
                stmt.setObject(2, pair.second)
                stmt.setObject(3, proposerGuildId)
                stmt.executeQuery().use { rs ->
                    if (rs.next()) DiplomacyStatus.valueOf(rs.getString("proposed_status")) else null
                }
            } ?: return@dbQuery SocialActionResult.fail("수락할 유효한 외교 제안이 없습니다.")

            deleteDiplomacyProposal(jdbc, pair)
            upsertDiplomacy(jdbc, pair, proposedStatus, actorUuid)
            SocialActionResult.ok("외교 제안을 수락해 상태를 ${proposedStatus.name}(으)로 변경했습니다.", proposedStatus)
        }
        if (result.success) {
            snapshotCache.refreshBestEffort(db)
        }
        return result
    }

    // -------------------------------------------------------------------------
    // Mercenary Contracts (Two-step Offer & Accept Consent)
    // -------------------------------------------------------------------------

    suspend fun offerMercenaryContract(
        actorUuid: UUID,
        employerGuildId: UUID,
        mercenaryUuid: UUID,
        duration: Duration
    ): SocialActionResult<MercenaryContractRecord> {
        if (duration < MIN_MERCENARY_DURATION || duration > MAX_MERCENARY_DURATION) {
            return SocialActionResult.fail("용병 계약 기간은 1초 이상 ${MAX_MERCENARY_DURATION.toDays()}일 이하여야 합니다.")
        }
        return db.dbQuery {
            val jdbc = connection.connection as Connection
            // H-01: Global lock order: users (actor + mercenary, FOR NO KEY UPDATE) -> guilds (canonical FOR UPDATE)
            val usersLocked = if (actorUuid == mercenaryUuid) {
                lockUser(jdbc, mercenaryUuid)
            } else {
                val userPair = CanonicalUuidPair.of(actorUuid, mercenaryUuid)
                lockUsersCanonical(jdbc, userPair.first, userPair.second)
            }
            if (!usersLocked) {
                return@dbQuery SocialActionResult.fail("용병 대상 또는 요청자 플레이어를 찾을 수 없습니다.")
            }

            // H-04: Lock all guilds relevant to diplomacy validation (employer + own guild + active mercenary employers)
            val preMercenaryGuildId = findMemberGuildId(jdbc, mercenaryUuid)
            val activeEmployerGuildIds = findActiveAcceptedMercenaryEmployerGuildIds(jdbc, mercenaryUuid)
            val guildsToLock = buildList {
                add(employerGuildId)
                if (preMercenaryGuildId != null) add(preMercenaryGuildId)
                addAll(activeEmployerGuildIds)
            }.distinct()
            val leaders = lockGuildsCanonical(jdbc, guildsToLock)
            val leaderUuid = leaders[employerGuildId]
                ?: return@dbQuery SocialActionResult.fail("고용 길드가 존재하지 않습니다.")

            val allowed = hasPermissionInGuild(jdbc, actorUuid, employerGuildId, leaderUuid, GuildPermission.DIPLOMACY) ||
                hasPermissionInGuild(jdbc, actorUuid, employerGuildId, leaderUuid, GuildPermission.RECRUIT)
            if (!allowed) {
                return@dbQuery SocialActionResult.fail("용병 계약 권한(DIPLOMACY 또는 RECRUIT)이 없습니다.")
            }
            if (isBlockedEitherWay(jdbc, actorUuid, mercenaryUuid) ||
                isBlockedEitherWay(jdbc, leaderUuid, mercenaryUuid)
            ) {
                return@dbQuery SocialActionResult.fail("차단 상태에서는 용병 계약을 제안할 수 없습니다.")
            }
            val mercenaryGuildId = findMemberGuildId(jdbc, mercenaryUuid)
            if (mercenaryGuildId == employerGuildId) {
                return@dbQuery SocialActionResult.fail("이미 같은 길드원은 용병으로 고용할 수 없습니다.")
            }
            if (mercenaryGuildId != null) {
                val dip = findDiplomacyStatusLocked(jdbc, CanonicalUuidPair.of(employerGuildId, mercenaryGuildId))
                if (dip == DiplomacyStatus.WAR || dip == DiplomacyStatus.HOSTILE) {
                    return@dbQuery SocialActionResult.fail("적대 또는 전쟁 중인 길드원은 용병으로 고용할 수 없습니다.")
                }
            }
            // H-04: Reject offering mercenary contract if candidate already serves a WAR/HOSTILE employer guild.
            for (existingEmployerId in activeEmployerGuildIds) {
                if (existingEmployerId == employerGuildId) continue
                val dip = findDiplomacyStatusLocked(jdbc, CanonicalUuidPair.of(employerGuildId, existingEmployerId))
                if (dip == DiplomacyStatus.WAR || dip == DiplomacyStatus.HOSTILE) {
                    return@dbQuery SocialActionResult.fail("적대 또는 전쟁 중인 길드의 활성 용병은 고용할 수 없습니다.")
                }
            }
            if (activeEmployerGuildIds.size >= SocialLimits.MAX_ACTIVE_MERCENARY_CONTRACTS_PER_PLAYER) {
                return@dbQuery SocialActionResult.fail(
                    "대상 플레이어가 동시 활성 용병 계약 상한(${SocialLimits.MAX_ACTIVE_MERCENARY_CONTRACTS_PER_PLAYER}건)에 도달했습니다."
                )
            }

            val duplicateExists = jdbc.prepareStatement(
                """
                SELECT 1 FROM guild_mercenary_contracts
                WHERE employer_guild_id = ? AND mercenary_uuid = ? AND revoked_at IS NULL AND expires_at > NOW()
                LIMIT 1
                """.trimIndent()
            ).use { stmt ->
                stmt.setObject(1, employerGuildId)
                stmt.setObject(2, mercenaryUuid)
                stmt.executeQuery().use { it.next() }
            }
            if (duplicateExists) {
                return@dbQuery SocialActionResult.fail("해당 플레이어와 이미 진행 중이거나 대기 중인 용병 계약이 있습니다.")
            }

            val contractId = UUID.randomUUID()
            val (createdAt, expiresAt) = jdbc.prepareStatement(
                """
                INSERT INTO guild_mercenary_contracts
                    (contract_id, employer_guild_id, mercenary_uuid, created_by, status, created_at, accepted_at, expires_at, revoked_at)
                VALUES (?, ?, ?, ?, 'PENDING', NOW(), NULL, NOW() + (? * INTERVAL '1 millisecond'), NULL)
                RETURNING created_at, expires_at
                """.trimIndent()
            ).use { stmt ->
                stmt.setObject(1, contractId)
                stmt.setObject(2, employerGuildId)
                stmt.setObject(3, mercenaryUuid)
                stmt.setObject(4, actorUuid)
                stmt.setLong(5, duration.toMillis())
                stmt.executeQuery().use { rs ->
                    rs.next()
                    rs.getTimestamp("created_at").toInstant() to rs.getTimestamp("expires_at").toInstant()
                }
            }

            SocialActionResult.ok(
                "용병 계약 제안을 보냈습니다. 대상의 수락 후 효력이 발생합니다.",
                MercenaryContractRecord(
                    contractId = contractId,
                    employerGuildId = employerGuildId,
                    mercenaryUuid = mercenaryUuid,
                    createdBy = actorUuid,
                    status = MercenaryContractStatus.PENDING,
                    createdAt = createdAt,
                    acceptedAt = null,
                    expiresAt = expiresAt,
                    revokedAt = null
                )
            )
        }
    }

    suspend fun acceptMercenaryContract(
        mercenaryUuid: UUID,
        contractId: UUID
    ): SocialActionResult<MercenaryContractRecord> {
        val result = db.dbQuery {
            val jdbc = connection.connection as Connection
            // Non-locking pre-read to discover employer_guild_id so we obey global lock order
            val preRead = jdbc.prepareStatement(
                "SELECT employer_guild_id, mercenary_uuid FROM guild_mercenary_contracts WHERE contract_id = ?"
            ).use { stmt ->
                stmt.setObject(1, contractId)
                stmt.executeQuery().use { rs ->
                    if (rs.next()) {
                        rs.getObject("employer_guild_id", UUID::class.java) to rs.getObject("mercenary_uuid", UUID::class.java)
                    } else {
                        null
                    }
                }
            } ?: return@dbQuery SocialActionResult.fail("용병 계약을 찾을 수 없습니다.")

            val (employerGuildId, targetMercenaryUuid) = preRead
            if (targetMercenaryUuid != mercenaryUuid) {
                return@dbQuery SocialActionResult.fail("본인에게 온 용병 계약만 수락할 수 있습니다.")
            }

            // Global lock order: users (FOR NO KEY UPDATE) -> guilds (canonical FOR UPDATE) -> guild_mercenary_contracts (FOR UPDATE)
            if (!lockUser(jdbc, mercenaryUuid)) {
                return@dbQuery SocialActionResult.fail("플레이어 계정을 찾을 수 없습니다.")
            }
            val preMercenaryGuildId = findMemberGuildId(jdbc, mercenaryUuid)
            val activeEmployerGuildIds = findActiveAcceptedMercenaryEmployerGuildIds(jdbc, mercenaryUuid)
            val guildsToLock = buildList {
                add(employerGuildId)
                if (preMercenaryGuildId != null) add(preMercenaryGuildId)
                addAll(activeEmployerGuildIds)
            }.distinct()
            val leaders = lockGuildsCanonical(jdbc, guildsToLock)
            val leaderUuid = leaders[employerGuildId]
                ?: return@dbQuery SocialActionResult.fail("고용 길드가 이미 해산되었습니다.")

            val contractRow = jdbc.prepareStatement(
                """
                SELECT created_by, status, created_at, expires_at
                FROM guild_mercenary_contracts
                WHERE contract_id = ? AND employer_guild_id = ? AND mercenary_uuid = ?
                  AND revoked_at IS NULL AND expires_at > NOW()
                FOR UPDATE
                """.trimIndent()
            ).use { stmt ->
                stmt.setObject(1, contractId)
                stmt.setObject(2, employerGuildId)
                stmt.setObject(3, mercenaryUuid)
                stmt.executeQuery().use { rs ->
                    if (rs.next()) {
                        Quad(
                            rs.getObject("created_by", UUID::class.java),
                            MercenaryContractStatus.valueOf(rs.getString("status")),
                            rs.getTimestamp("created_at").toInstant(),
                            rs.getTimestamp("expires_at").toInstant()
                        )
                    } else {
                        null
                    }
                }
            } ?: return@dbQuery SocialActionResult.fail("유효한 대기 중 용병 계약이 없습니다.")

            if (contractRow.second != MercenaryContractStatus.PENDING) {
                return@dbQuery SocialActionResult.fail("이미 수락된 용병 계약입니다.")
            }

            // M-04: Reject acceptance if either the contract creator or current guild leader is blocked either way.
            if (isBlockedEitherWay(jdbc, contractRow.first, mercenaryUuid) ||
                isBlockedEitherWay(jdbc, leaderUuid, mercenaryUuid)
            ) {
                return@dbQuery SocialActionResult.fail("차단 상태에서는 용병 계약을 수락할 수 없습니다.")
            }

            val mercenaryGuildId = findMemberGuildId(jdbc, mercenaryUuid)
            if (mercenaryGuildId == employerGuildId) {
                return@dbQuery SocialActionResult.fail("이미 같은 길드원은 용병 계약을 수락할 수 없습니다.")
            }
            if (mercenaryGuildId != null) {
                val dip = findDiplomacyStatusLocked(jdbc, CanonicalUuidPair.of(employerGuildId, mercenaryGuildId))
                if (dip == DiplomacyStatus.WAR || dip == DiplomacyStatus.HOSTILE) {
                    return@dbQuery SocialActionResult.fail("적대 또는 전쟁 중인 길드의 용병 계약은 수락할 수 없습니다.")
                }
            }
            // H-04: Reject accepting a mercenary contract from a guild at WAR/HOSTILE with any existing active employer.
            for (existingEmployerId in activeEmployerGuildIds) {
                if (existingEmployerId == employerGuildId) continue
                val dip = findDiplomacyStatusLocked(jdbc, CanonicalUuidPair.of(employerGuildId, existingEmployerId))
                if (dip == DiplomacyStatus.WAR || dip == DiplomacyStatus.HOSTILE) {
                    return@dbQuery SocialActionResult.fail("이미 적대 또는 전쟁 중인 길드의 용병으로 활동 중이므로 수락할 수 없습니다.")
                }
            }
            if (activeEmployerGuildIds.size >= SocialLimits.MAX_ACTIVE_MERCENARY_CONTRACTS_PER_PLAYER) {
                return@dbQuery SocialActionResult.fail(
                    "동시 활성 용병 계약 상한(${SocialLimits.MAX_ACTIVE_MERCENARY_CONTRACTS_PER_PLAYER}건)을 초과하여 수락할 수 없습니다."
                )
            }

            val acceptedAt = jdbc.prepareStatement(
                """
                UPDATE guild_mercenary_contracts
                SET status = 'ACCEPTED', accepted_at = NOW()
                WHERE contract_id = ?
                RETURNING accepted_at
                """.trimIndent()
            ).use { stmt ->
                stmt.setObject(1, contractId)
                stmt.executeQuery().use { rs ->
                    rs.next()
                    rs.getTimestamp("accepted_at").toInstant()
                }
            }

            SocialActionResult.ok(
                "용병 계약을 수락했습니다.",
                MercenaryContractRecord(
                    contractId = contractId,
                    employerGuildId = employerGuildId,
                    mercenaryUuid = mercenaryUuid,
                    createdBy = contractRow.first,
                    status = MercenaryContractStatus.ACCEPTED,
                    createdAt = contractRow.third,
                    acceptedAt = acceptedAt,
                    expiresAt = contractRow.fourth,
                    revokedAt = null
                )
            )
        }
        if (result.success) {
            snapshotCache.refreshBestEffort(db)
        }
        return result
    }

    /**
     * Revokes an active mercenary contract or cancels/declines a pending offer.
     * Permitted for both the employer guild (`DIPLOMACY`/`RECRUIT`) AND the mercenary themselves.
     * Locks `guilds` before `guild_mercenary_contracts` to eliminate AB-BA deadlocks with [disbandGuild].
     */
    suspend fun revokeMercenaryContract(
        actorUuid: UUID,
        contractId: UUID
    ): SocialActionResult<Unit> {
        var wasAccepted = false
        val result: SocialActionResult<Unit> = db.dbQuery {
            val jdbc = connection.connection as Connection
            // Step 1: non-locking lookup of employer_guild_id
            val employerGuildId = jdbc.prepareStatement(
                "SELECT employer_guild_id FROM guild_mercenary_contracts WHERE contract_id = ?"
            ).use { stmt ->
                stmt.setObject(1, contractId)
                stmt.executeQuery().use { rs ->
                    if (rs.next()) rs.getObject("employer_guild_id", UUID::class.java) else null
                }
            } ?: return@dbQuery SocialActionResult.fail("활성 용병 계약을 찾을 수 없습니다.")

            // Step 2: lock parent guild BEFORE child contract (matches disbandGuild lock order)
            val leaderUuid = lockGuildLeader(jdbc, employerGuildId)
                ?: return@dbQuery SocialActionResult.fail("고용 길드가 존재하지 않습니다.")

            // Step 3: lock child contract row and verify active & unexpired
            val contractInfo = jdbc.prepareStatement(
                """
                SELECT mercenary_uuid, status
                FROM guild_mercenary_contracts
                WHERE contract_id = ? AND employer_guild_id = ? AND revoked_at IS NULL AND expires_at > NOW()
                FOR UPDATE
                """.trimIndent()
            ).use { stmt ->
                stmt.setObject(1, contractId)
                stmt.setObject(2, employerGuildId)
                stmt.executeQuery().use { rs ->
                    if (rs.next()) {
                        rs.getObject("mercenary_uuid", UUID::class.java) to MercenaryContractStatus.valueOf(rs.getString("status"))
                    } else {
                        null
                    }
                }
            } ?: return@dbQuery SocialActionResult.fail("활성 용병 계약을 찾을 수 없습니다.")

            val (mercenaryUuid, status) = contractInfo
            val allowed = actorUuid == mercenaryUuid ||
                hasPermissionInGuild(jdbc, actorUuid, employerGuildId, leaderUuid, GuildPermission.DIPLOMACY) ||
                hasPermissionInGuild(jdbc, actorUuid, employerGuildId, leaderUuid, GuildPermission.RECRUIT)
            if (!allowed) {
                return@dbQuery SocialActionResult.fail("용병 계약 해지 권한이 없습니다.")
            }

            jdbc.prepareStatement(
                "UPDATE guild_mercenary_contracts SET revoked_at = NOW() WHERE contract_id = ?"
            ).use { stmt ->
                stmt.setObject(1, contractId)
                stmt.executeUpdate()
            }
            wasAccepted = (status == MercenaryContractStatus.ACCEPTED)
            SocialActionResult.ok("용병 계약을 해지했습니다.")
        }
        if (result.success && wasAccepted) {
            snapshotCache.refreshBestEffort(db)
        }
        return result
    }

    // -------------------------------------------------------------------------
    // Read Queries
    // -------------------------------------------------------------------------

    suspend fun findGuildById(guildId: UUID): GuildSummary? = db.dbQuery {
        val jdbc = connection.connection as Connection
        jdbc.prepareStatement(
            "SELECT guild_id, name, tag, leader_uuid, created_at FROM guilds WHERE guild_id = ?"
        ).use { stmt ->
            stmt.setObject(1, guildId)
            stmt.executeQuery().use { rs ->
                if (!rs.next()) return@dbQuery null
                GuildSummary(
                    guildId = rs.getObject("guild_id", UUID::class.java),
                    name = rs.getString("name"),
                    tag = rs.getString("tag"),
                    leaderUuid = rs.getObject("leader_uuid", UUID::class.java),
                    createdAt = rs.getTimestamp("created_at").toInstant()
                )
            }
        }
    }

    suspend fun listGuildMembers(guildId: UUID): List<GuildMemberRecord> = db.dbQuery {
        val jdbc = connection.connection as Connection
        jdbc.prepareStatement(
            """
            SELECT gm.user_uuid, gm.guild_id, gm.role_id, gr.name AS role_name,
                   gr.permissions_mask, (g.leader_uuid = gm.user_uuid) AS is_leader, gm.joined_at
            FROM guild_members gm
            JOIN guild_roles gr ON gr.guild_id = gm.guild_id AND gr.role_id = gm.role_id
            JOIN guilds g ON g.guild_id = gm.guild_id
            WHERE gm.guild_id = ?
            ORDER BY gr.priority DESC, gm.joined_at ASC
            """.trimIndent()
        ).use { stmt ->
            stmt.setObject(1, guildId)
            stmt.executeQuery().use { rs ->
                val list = ArrayList<GuildMemberRecord>()
                while (rs.next()) {
                    list.add(
                        GuildMemberRecord(
                            userUuid = rs.getObject("user_uuid", UUID::class.java),
                            guildId = rs.getObject("guild_id", UUID::class.java),
                            roleId = rs.getObject("role_id", UUID::class.java),
                            roleName = rs.getString("role_name"),
                            permissionsMask = rs.getLong("permissions_mask"),
                            isLeader = rs.getBoolean("is_leader"),
                            joinedAt = rs.getTimestamp("joined_at").toInstant()
                        )
                    )
                }
                list
            }
        }
    }

    // -------------------------------------------------------------------------
    // Internal JDBC Helpers
    // -------------------------------------------------------------------------

    private data class Quad<A, B, C, D>(val first: A, val second: B, val third: C, val fourth: D)

    private fun validateDisplayText(value: String, min: Int, max: Int, label: String): String? {
        if (value.length !in min..max) {
            return "${label}은(는) ${min}~${max}자여야 합니다."
        }
        if (value.any { it == '§' || it.isISOControl() }) {
            return "${label}에 제어 문자나 색상 코드(§)를 포함할 수 없습니다."
        }
        return null
    }

    /**
     * Uses `FOR NO KEY UPDATE` so concurrent user-level social mutations serialize cleanly
     * without conflicting with PostgreSQL foreign-key `FOR KEY SHARE` locks (prevents AB-BA deadlocks).
     */
    private fun lockUser(jdbc: Connection, userUuid: UUID): Boolean =
        jdbc.prepareStatement("SELECT uuid FROM users WHERE uuid = ? FOR NO KEY UPDATE").use { stmt ->
            stmt.setObject(1, userUuid)
            stmt.executeQuery().use { it.next() }
        }

    private fun lockUsersCanonical(jdbc: Connection, first: UUID, second: UUID): Boolean {
        var count = 0
        jdbc.prepareStatement(
            "SELECT uuid FROM users WHERE uuid IN (?, ?) ORDER BY uuid FOR NO KEY UPDATE"
        ).use { stmt ->
            stmt.setObject(1, first)
            stmt.setObject(2, second)
            stmt.executeQuery().use { rs ->
                while (rs.next()) count++
            }
        }
        return count == 2
    }

    private fun isBlockedEitherWay(jdbc: Connection, a: UUID, b: UUID): Boolean =
        jdbc.prepareStatement(
            """
            SELECT 1 FROM social_blocks
            WHERE (blocker_uuid = ? AND blocked_uuid = ?)
               OR (blocker_uuid = ? AND blocked_uuid = ?)
            LIMIT 1
            """.trimIndent()
        ).use { stmt ->
            stmt.setObject(1, a)
            stmt.setObject(2, b)
            stmt.setObject(3, b)
            stmt.setObject(4, a)
            stmt.executeQuery().use { it.next() }
        }

    private fun lockGuildLeader(jdbc: Connection, guildId: UUID): UUID? =
        jdbc.prepareStatement("SELECT leader_uuid FROM guilds WHERE guild_id = ? FOR UPDATE").use { stmt ->
            stmt.setObject(1, guildId)
            stmt.executeQuery().use { rs ->
                if (rs.next()) rs.getObject("leader_uuid", UUID::class.java) else null
            }
        }

    private fun lockTwoGuildsCanonical(jdbc: Connection, first: UUID, second: UUID): Map<UUID, UUID> =
        lockGuildsCanonical(jdbc, listOf(first, second))

    private fun lockGuildsCanonical(jdbc: Connection, guildIds: List<UUID>): Map<UUID, UUID> {
        if (guildIds.isEmpty()) return emptyMap()
        val result = HashMap<UUID, UUID>(guildIds.size)
        val sqlArray = jdbc.createArrayOf("uuid", guildIds.toTypedArray())
        try {
            jdbc.prepareStatement(
                "SELECT guild_id, leader_uuid FROM guilds WHERE guild_id = ANY(?) ORDER BY guild_id FOR UPDATE"
            ).use { stmt ->
                stmt.setArray(1, sqlArray)
                stmt.executeQuery().use { rs ->
                    while (rs.next()) {
                        result[rs.getObject("guild_id", UUID::class.java)] = rs.getObject("leader_uuid", UUID::class.java)
                    }
                }
            }
        } finally {
            sqlArray.free()
        }
        return result
    }

    private fun findActiveMercenaryEmployerGuildIds(jdbc: Connection, userUuid: UUID): List<UUID> {
        val list = ArrayList<UUID>()
        jdbc.prepareStatement(
            """
            SELECT DISTINCT employer_guild_id
            FROM guild_mercenary_contracts
            WHERE mercenary_uuid = ? AND revoked_at IS NULL AND expires_at > NOW()
            """.trimIndent()
        ).use { stmt ->
            stmt.setObject(1, userUuid)
            stmt.executeQuery().use { rs ->
                while (rs.next()) {
                    list.add(rs.getObject("employer_guild_id", UUID::class.java))
                }
            }
        }
        return list
    }

    private fun findActiveAcceptedMercenaryEmployerGuildIds(jdbc: Connection, userUuid: UUID): List<UUID> {
        val list = ArrayList<UUID>()
        jdbc.prepareStatement(
            """
            SELECT DISTINCT employer_guild_id
            FROM guild_mercenary_contracts
            WHERE mercenary_uuid = ? AND status = 'ACCEPTED' AND revoked_at IS NULL AND expires_at > NOW()
            """.trimIndent()
        ).use { stmt ->
            stmt.setObject(1, userUuid)
            stmt.executeQuery().use { rs ->
                while (rs.next()) {
                    list.add(rs.getObject("employer_guild_id", UUID::class.java))
                }
            }
        }
        return list
    }

    private fun revokeMercenaryContractsForUserAndGuild(jdbc: Connection, userUuid: UUID, employerGuildId: UUID) {
        jdbc.prepareStatement(
            """
            UPDATE guild_mercenary_contracts
            SET revoked_at = NOW()
            WHERE mercenary_uuid = ? AND employer_guild_id = ? AND revoked_at IS NULL AND expires_at > NOW()
            """.trimIndent()
        ).use { stmt ->
            stmt.setObject(1, userUuid)
            stmt.setObject(2, employerGuildId)
            stmt.executeUpdate()
        }
    }

    private fun revokeCrossGuildMercenaryContracts(jdbc: Connection, guildA: UUID, guildB: UUID) {
        // 1. Revoke contracts where a member of guildA is hired by guildB (or vice versa)
        jdbc.prepareStatement(
            """
            UPDATE guild_mercenary_contracts gmc
            SET revoked_at = NOW()
            FROM guild_members gm
            WHERE gmc.mercenary_uuid = gm.user_uuid
              AND gmc.revoked_at IS NULL
              AND gmc.expires_at > NOW()
              AND (
                  (gmc.employer_guild_id = ? AND gm.guild_id = ?) OR
                  (gmc.employer_guild_id = ? AND gm.guild_id = ?)
              )
            """.trimIndent()
        ).use { stmt ->
            stmt.setObject(1, guildA)
            stmt.setObject(2, guildB)
            stmt.setObject(3, guildB)
            stmt.setObject(4, guildA)
            stmt.executeUpdate()
        }

        // 2. H-04: Revoke dual-ACCEPTED contracts where one mercenary serves BOTH warring/hostile guilds
        jdbc.prepareStatement(
            """
            UPDATE guild_mercenary_contracts gmc
            SET revoked_at = NOW()
            WHERE gmc.revoked_at IS NULL
              AND gmc.expires_at > NOW()
              AND gmc.employer_guild_id IN (?, ?)
              AND gmc.mercenary_uuid IN (
                  SELECT a.mercenary_uuid
                  FROM guild_mercenary_contracts a
                  JOIN guild_mercenary_contracts b ON a.mercenary_uuid = b.mercenary_uuid
                  WHERE a.employer_guild_id = ?
                    AND b.employer_guild_id = ?
                    AND a.status = 'ACCEPTED' AND a.revoked_at IS NULL AND a.expires_at > NOW()
                    AND b.status = 'ACCEPTED' AND b.revoked_at IS NULL AND b.expires_at > NOW()
              )
            """.trimIndent()
        ).use { stmt ->
            stmt.setObject(1, guildA)
            stmt.setObject(2, guildB)
            stmt.setObject(3, guildA)
            stmt.setObject(4, guildB)
            stmt.executeUpdate()
        }

        // 3. H-04: Cancel conflicting PENDING offers from the rival guild without disturbing an existing ACCEPTED contract
        jdbc.prepareStatement(
            """
            UPDATE guild_mercenary_contracts p
            SET revoked_at = NOW()
            WHERE p.status = 'PENDING'
              AND p.revoked_at IS NULL
              AND p.expires_at > NOW()
              AND (
                  (p.employer_guild_id = ? AND EXISTS (
                      SELECT 1 FROM guild_mercenary_contracts a
                      WHERE a.mercenary_uuid = p.mercenary_uuid
                        AND a.employer_guild_id = ?
                        AND a.status = 'ACCEPTED' AND a.revoked_at IS NULL AND a.expires_at > NOW()
                  ))
                  OR
                  (p.employer_guild_id = ? AND EXISTS (
                      SELECT 1 FROM guild_mercenary_contracts a
                      WHERE a.mercenary_uuid = p.mercenary_uuid
                        AND a.employer_guild_id = ?
                        AND a.status = 'ACCEPTED' AND a.revoked_at IS NULL AND a.expires_at > NOW()
                  ))
              )
            """.trimIndent()
        ).use { stmt ->
            stmt.setObject(1, guildA)
            stmt.setObject(2, guildB)
            stmt.setObject(3, guildB)
            stmt.setObject(4, guildA)
            stmt.executeUpdate()
        }
    }

    private fun findDiplomacyStatusLocked(jdbc: Connection, pair: CanonicalUuidPair): DiplomacyStatus =
        jdbc.prepareStatement(
            "SELECT status FROM guild_diplomacy WHERE guild_a = ? AND guild_b = ?"
        ).use { stmt ->
            stmt.setObject(1, pair.first)
            stmt.setObject(2, pair.second)
            stmt.executeQuery().use { rs ->
                if (rs.next()) DiplomacyStatus.valueOf(rs.getString("status")) else DiplomacyStatus.NEUTRAL
            }
        }

    private fun upsertDiplomacy(jdbc: Connection, pair: CanonicalUuidPair, status: DiplomacyStatus, actorUuid: UUID) {
        jdbc.prepareStatement(
            """
            INSERT INTO guild_diplomacy (guild_a, guild_b, status, updated_by, updated_at)
            VALUES (?, ?, ?, ?, NOW())
            ON CONFLICT (guild_a, guild_b) DO UPDATE
                SET status = EXCLUDED.status,
                    updated_by = EXCLUDED.updated_by,
                    updated_at = NOW()
            """.trimIndent()
        ).use { stmt ->
            stmt.setObject(1, pair.first)
            stmt.setObject(2, pair.second)
            stmt.setString(3, status.name)
            stmt.setObject(4, actorUuid)
            stmt.executeUpdate()
        }
    }

    private fun deleteDiplomacyProposal(jdbc: Connection, pair: CanonicalUuidPair) {
        jdbc.prepareStatement(
            "DELETE FROM guild_diplomacy_proposals WHERE guild_a = ? AND guild_b = ?"
        ).use { stmt ->
            stmt.setObject(1, pair.first)
            stmt.setObject(2, pair.second)
            stmt.executeUpdate()
        }
    }

    private fun findMemberGuildId(jdbc: Connection, userUuid: UUID): UUID? =
        jdbc.prepareStatement("SELECT guild_id FROM guild_members WHERE user_uuid = ?").use { stmt ->
            stmt.setObject(1, userUuid)
            stmt.executeQuery().use { rs ->
                if (rs.next()) rs.getObject("guild_id", UUID::class.java) else null
            }
        }

    private fun hasPermissionInGuild(
        jdbc: Connection,
        actorUuid: UUID,
        guildId: UUID,
        leaderUuid: UUID,
        permission: GuildPermission
    ): Boolean {
        if (actorUuid == leaderUuid) return true
        return memberRolePriorityIfPermitted(jdbc, actorUuid, guildId, leaderUuid, permission) != null
    }

    private fun memberRolePriorityIfPermitted(
        jdbc: Connection,
        actorUuid: UUID,
        guildId: UUID,
        leaderUuid: UUID,
        permission: GuildPermission
    ): Int? {
        if (actorUuid == leaderUuid) return Int.MAX_VALUE
        return jdbc.prepareStatement(
            """
            SELECT gr.permissions_mask, gr.priority
            FROM guild_members gm
            JOIN guild_roles gr ON gr.guild_id = gm.guild_id AND gr.role_id = gm.role_id
            WHERE gm.guild_id = ? AND gm.user_uuid = ?
            """.trimIndent()
        ).use { stmt ->
            stmt.setObject(1, guildId)
            stmt.setObject(2, actorUuid)
            stmt.executeQuery().use { rs ->
                if (!rs.next()) return null
                val mask = rs.getLong("permissions_mask")
                if (!GuildPermission.hasPermission(mask, permission)) return null
                rs.getInt("priority")
            }
        }
    }

    private fun memberRolePriority(jdbc: Connection, userUuid: UUID, guildId: UUID): Int? =
        jdbc.prepareStatement(
            """
            SELECT gr.priority
            FROM guild_members gm
            JOIN guild_roles gr ON gr.guild_id = gm.guild_id AND gr.role_id = gm.role_id
            WHERE gm.guild_id = ? AND gm.user_uuid = ?
            """.trimIndent()
        ).use { stmt ->
            stmt.setObject(1, guildId)
            stmt.setObject(2, userUuid)
            stmt.executeQuery().use { rs ->
                if (rs.next()) rs.getInt("priority") else null
            }
        }

    private fun insertRole(
        jdbc: Connection,
        roleId: UUID,
        guildId: UUID,
        name: String,
        permissionsMask: Long,
        priority: Int,
        isDefault: Boolean
    ) {
        jdbc.prepareStatement(
            """
            INSERT INTO guild_roles (role_id, guild_id, name, permissions_mask, priority, is_default, created_at)
            VALUES (?, ?, ?, ?, ?, ?, NOW())
            """.trimIndent()
        ).use { stmt ->
            stmt.setObject(1, roleId)
            stmt.setObject(2, guildId)
            stmt.setString(3, name)
            stmt.setLong(4, permissionsMask)
            stmt.setInt(5, priority)
            stmt.setBoolean(6, isDefault)
            stmt.executeUpdate()
        }
    }

    private fun findAssignableRole(jdbc: Connection, guildId: UUID, roleId: UUID): GuildRoleRecord? =
        jdbc.prepareStatement(
            """
            SELECT role_id, guild_id, name, permissions_mask, priority, is_default
            FROM guild_roles
            WHERE guild_id = ? AND role_id = ? AND priority < ?
            LIMIT 1
            """.trimIndent()
        ).use { stmt ->
            stmt.setObject(1, guildId)
            stmt.setObject(2, roleId)
            stmt.setInt(3, LEADER_ROLE_PRIORITY)
            stmt.executeQuery().use { rs ->
                if (!rs.next()) return null
                GuildRoleRecord(
                    roleId = rs.getObject("role_id", UUID::class.java),
                    guildId = rs.getObject("guild_id", UUID::class.java),
                    name = rs.getString("name"),
                    permissionsMask = rs.getLong("permissions_mask"),
                    priority = rs.getInt("priority"),
                    isDefault = rs.getBoolean("is_default")
                )
            }
        }

    private fun findDefaultRole(jdbc: Connection, guildId: UUID): GuildRoleRecord? =
        jdbc.prepareStatement(
            """
            SELECT role_id, guild_id, name, permissions_mask, priority, is_default
            FROM guild_roles
            WHERE guild_id = ?
            ORDER BY is_default DESC, priority ASC
            LIMIT 1
            """.trimIndent()
        ).use { stmt ->
            stmt.setObject(1, guildId)
            stmt.executeQuery().use { rs ->
                if (!rs.next()) return null
                GuildRoleRecord(
                    roleId = rs.getObject("role_id", UUID::class.java),
                    guildId = rs.getObject("guild_id", UUID::class.java),
                    name = rs.getString("name"),
                    permissionsMask = rs.getLong("permissions_mask"),
                    priority = rs.getInt("priority"),
                    isDefault = rs.getBoolean("is_default")
                )
            }
        }

    private fun findLeaderRoleId(jdbc: Connection, guildId: UUID): UUID? =
        jdbc.prepareStatement(
            "SELECT role_id FROM guild_roles WHERE guild_id = ? ORDER BY priority DESC, created_at ASC LIMIT 1"
        ).use { stmt ->
            stmt.setObject(1, guildId)
            stmt.executeQuery().use { rs ->
                if (rs.next()) rs.getObject("role_id", UUID::class.java) else null
            }
        }

    private fun isUniqueViolation(ex: Throwable): Boolean {
        var cur: Throwable? = ex
        while (cur != null) {
            if (cur is PSQLException && cur.sqlState == "23505") return true
            cur = cur.cause
        }
        return false
    }

    companion object {
        private val logger = LoggerFactory.getLogger(SocialService::class.java)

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
