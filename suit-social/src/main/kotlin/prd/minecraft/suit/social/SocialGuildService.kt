package prd.minecraft.suit.social

import kotlinx.coroutines.CancellationException
import prd.minecraft.suit.core.economy.SuitEconomyApi
import prd.minecraft.suit.database.DatabaseHandle
import prd.minecraft.suit.database.isPostgresUniqueViolation
import prd.minecraft.suit.database.jdbcConnection
import java.sql.Timestamp
import java.time.Duration
import java.time.Instant
import java.util.UUID

/**
 * Guild lifecycle, invitation, RBAC role, membership, and read-query operations extracted from [SocialService] (`ADR-020` M1).
 */
internal class SocialGuildService(
    private val db: DatabaseHandle,
    private val snapshotCache: SocialSnapshotCache,
    private val disbandGuards: () -> Iterable<GuildDisbandGuard>,
    private val disbandListeners: () -> Iterable<GuildDisbandListener>
) {

    suspend fun createGuild(leaderUuid: UUID, rawName: String, rawTag: String): SocialActionResult<GuildSummary> {
        val name = rawName.trim()
        val tag = rawTag.trim().uppercase()
        SocialSqlSupport.validateDisplayText(name, 2, 48, "길드 이름")?.let { return SocialActionResult.fail(it) }
        if (tag.length !in 2..8 || !tag.all { it in 'A'..'Z' || it in '0'..'9' || it == '_' }) {
            return SocialActionResult.fail("길드 태그는 ASCII 영문/숫자/밑줄 2~8자여야 합니다.")
        }

        val result = try {
            db.dbQuery {
                val jdbc = jdbcConnection()
                if (!SuitEconomyApi.lockUserForNoKeyUpdate(jdbc, leaderUuid)) {
                    return@dbQuery SocialActionResult.fail("플레이어 계정이 등록되어 있지 않습니다.")
                }
                if (SocialSqlSupport.findMemberGuildId(jdbc, leaderUuid) != null) {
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

                SocialSqlSupport.insertRole(jdbc, leaderRoleId, guildId, SocialService.LEADER_ROLE_NAME, GuildPermission.ALL_MASK, priority = SocialService.LEADER_ROLE_PRIORITY, isDefault = false)
                SocialSqlSupport.insertRole(jdbc, officerRoleId, guildId, "Officer", GuildPermission.DEFAULT_OFFICER_MASK, priority = 50, isDefault = false)
                SocialSqlSupport.insertRole(jdbc, memberRoleId, guildId, "Member", GuildPermission.DEFAULT_MEMBER_MASK, priority = 10, isDefault = true)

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
            if (isPostgresUniqueViolation(ex)) {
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
        invitationTtl: Duration = SocialService.DEFAULT_GUILD_INVITATION_TTL
    ): SocialActionResult<GuildInvitationRecord> {
        if (recruiterUuid == targetUserUuid) {
            return SocialActionResult.fail("자기 자신을 길드에 초대할 수 없습니다.")
        }
        if (invitationTtl < SocialService.MIN_GUILD_INVITATION_TTL || invitationTtl > SocialService.MAX_GUILD_INVITATION_TTL) {
            return SocialActionResult.fail("길드 초대 유효시간은 1초 이상 ${SocialService.MAX_GUILD_INVITATION_TTL.toDays()}일 이하여야 합니다.")
        }
        val pair = CanonicalUuidPair.of(recruiterUuid, targetUserUuid)
        return db.dbQuery {
            val jdbc = jdbcConnection()
            // Global lock order: users (FOR NO KEY UPDATE) -> guilds (FOR UPDATE) -> guild_invitations
            if (!SuitEconomyApi.lockUsersCanonical(jdbc, pair.first, pair.second)) {
                return@dbQuery SocialActionResult.fail("대상 플레이어 계정을 찾을 수 없습니다.")
            }
            val leaderUuid = SocialSqlSupport.lockGuildLeader(jdbc, guildId)
                ?: return@dbQuery SocialActionResult.fail("존재하지 않는 길드입니다.")
            if (!SocialSqlSupport.hasPermissionInGuild(jdbc, recruiterUuid, guildId, leaderUuid, GuildPermission.RECRUIT)) {
                return@dbQuery SocialActionResult.fail("길드원 영입(RECRUIT) 권한이 없습니다.")
            }
            if (SocialSqlSupport.isBlockedEitherWay(jdbc, recruiterUuid, targetUserUuid) ||
                SocialSqlSupport.isBlockedEitherWay(jdbc, leaderUuid, targetUserUuid)
            ) {
                return@dbQuery SocialActionResult.fail("차단 상태에서는 길드 초대를 보낼 수 없습니다.")
            }
            if (SocialSqlSupport.findMemberGuildId(jdbc, targetUserUuid) != null) {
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
                val jdbc = jdbcConnection()
                // Global lock order: users (FOR NO KEY UPDATE) -> guilds (canonical FOR UPDATE) -> child tables
                if (!SuitEconomyApi.lockUserForNoKeyUpdate(jdbc, inviteeUuid)) {
                    return@dbQuery SocialActionResult.fail("플레이어 계정을 찾을 수 없습니다.")
                }
                val employerGuildIds = SocialSqlSupport.findActiveMercenaryEmployerGuildIds(jdbc, inviteeUuid)
                val guildsToLock = (employerGuildIds + guildId).distinct()
                val leaders = SocialSqlSupport.lockGuildsCanonical(jdbc, guildsToLock)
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
                if (SocialSqlSupport.isBlockedEitherWay(jdbc, inviterUuid, inviteeUuid) ||
                    SocialSqlSupport.isBlockedEitherWay(jdbc, leaderUuid, inviteeUuid)
                ) {
                    return@dbQuery SocialActionResult.fail("차단 상태에서는 길드 초대를 수락할 수 없습니다.")
                }
                if (SocialSqlSupport.findMemberGuildId(jdbc, inviteeUuid) != null) {
                    return@dbQuery SocialActionResult.fail("이미 다른 길드에 소속되어 있습니다 (INV-SOC-001).")
                }

                val targetRole = (requestedRoleId?.let { SocialSqlSupport.findAssignableRole(jdbc, guildId, it) })
                    ?: SocialSqlSupport.findDefaultRole(jdbc, guildId)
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
                        val dip = SocialSqlSupport.findDiplomacyStatusLocked(jdbc, CanonicalUuidPair.of(guildId, employerId))
                        dip == DiplomacyStatus.WAR || dip == DiplomacyStatus.HOSTILE
                    }
                    if (conflicting) {
                        SocialSqlSupport.revokeMercenaryContractsForUserAndGuild(jdbc, inviteeUuid, employerId)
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
            if (isPostgresUniqueViolation(ex)) {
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
        val jdbc = jdbcConnection()
        if (actorUuid != inviteeUuid) {
            val leaderUuid = SocialSqlSupport.lockGuildLeader(jdbc, guildId)
                ?: return@dbQuery SocialActionResult.fail("존재하지 않는 길드입니다.")
            if (!SocialSqlSupport.hasPermissionInGuild(jdbc, actorUuid, guildId, leaderUuid, GuildPermission.RECRUIT)) {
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
        SocialSqlSupport.validateDisplayText(roleName, 2, 32, "역할 이름")?.let { return SocialActionResult.fail(it) }
        if (!GuildPermission.isValidMask(permissionsMask)) {
            return SocialActionResult.fail("권한 비트마스크가 유효하지 않습니다.")
        }
        if (priority !in SocialService.MIN_CUSTOM_ROLE_PRIORITY..SocialService.MAX_CUSTOM_ROLE_PRIORITY) {
            return SocialActionResult.fail("커스텀 역할 우선순위는 ${SocialService.MIN_CUSTOM_ROLE_PRIORITY}~${SocialService.MAX_CUSTOM_ROLE_PRIORITY} 사이여야 합니다.")
        }
        return try {
            db.dbQuery {
                val jdbc = jdbcConnection()
                val leaderUuid = SocialSqlSupport.lockGuildLeader(jdbc, guildId)
                    ?: return@dbQuery SocialActionResult.fail("존재하지 않는 길드입니다.")
                if (leaderUuid != actorUuid) {
                    return@dbQuery SocialActionResult.fail("길드장만 역할을 생성할 수 있습니다.")
                }
                val roleId = UUID.randomUUID()
                SocialSqlSupport.insertRole(jdbc, roleId, guildId, roleName, permissionsMask, priority, isDefault = false)
                SocialActionResult.ok(
                    "역할 '$roleName'을(를) 생성했습니다.",
                    GuildRoleRecord(roleId, guildId, roleName, permissionsMask, priority, false)
                )
            }
        } catch (ex: Exception) {
            if (isPostgresUniqueViolation(ex)) {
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
            val jdbc = jdbcConnection()
            val leaderUuid = SocialSqlSupport.lockGuildLeader(jdbc, guildId)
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

            if (rolePriority >= SocialService.LEADER_ROLE_PRIORITY) {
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
            val jdbc = jdbcConnection()
            // Global lock order: users (FOR NO KEY UPDATE) -> guilds (FOR UPDATE)
            if (!SuitEconomyApi.lockUserForNoKeyUpdate(jdbc, memberUuid)) {
                return@dbQuery SocialActionResult.fail("플레이어 계정을 찾을 수 없습니다.")
            }
            val guildId = SocialSqlSupport.findMemberGuildId(jdbc, memberUuid)
                ?: return@dbQuery SocialActionResult.fail("소속된 길드가 없습니다.")
            val leaderUuid = SocialSqlSupport.lockGuildLeader(jdbc, guildId)
                ?: return@dbQuery SocialActionResult.fail("길드가 이미 해산되었습니다.")
            if (leaderUuid == memberUuid) {
                return@dbQuery SocialActionResult.fail("길드장은 탈퇴하기 전에 길드장을 위임하거나 길드를 해산해야 합니다 (INV-SOC-001).")
            }
            recordMemberHistoryBeforeDelete(jdbc, guildId, memberUuid, leaderUuid, "LEFT")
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
            val jdbc = jdbcConnection()
            val leaderUuid = SocialSqlSupport.lockGuildLeader(jdbc, guildId)
                ?: return@dbQuery SocialActionResult.fail("존재하지 않는 길드입니다.")
            if (targetUuid == leaderUuid) {
                return@dbQuery SocialActionResult.fail("길드장은 추방할 수 없습니다.")
            }
            if (actorUuid == targetUuid) {
                return@dbQuery SocialActionResult.fail("자기 자신은 추방할 수 없습니다.")
            }
            val actorPriority = SocialSqlSupport.memberRolePriorityIfPermitted(jdbc, actorUuid, guildId, leaderUuid, GuildPermission.KICK)
                ?: return@dbQuery SocialActionResult.fail("길드원 추방(KICK) 권한이 없습니다.")
            val targetPriority = SocialSqlSupport.memberRolePriority(jdbc, targetUuid, guildId)
                ?: return@dbQuery SocialActionResult.fail("대상 플레이어가 해당 길드 소속이 아닙니다.")
            if (actorUuid != leaderUuid && actorPriority <= targetPriority) {
                return@dbQuery SocialActionResult.fail("자신보다 높거나 같은 등급의 길드원은 추방할 수 없습니다.")
            }
            recordMemberHistoryBeforeDelete(jdbc, guildId, targetUuid, leaderUuid, "KICKED")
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
            val jdbc = jdbcConnection()
            // H-01: Global lock DAG users -> guilds -> child tables
            if (!SuitEconomyApi.lockUsersCanonical(jdbc, userPair.first, userPair.second)) {
                return@dbQuery SocialActionResult.fail("대상 플레이어 계정을 찾을 수 없습니다.")
            }
            val leaderUuid = SocialSqlSupport.lockGuildLeader(jdbc, guildId)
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

            val leaderRoleId = SocialSqlSupport.findLeaderRoleId(jdbc, guildId)
            val fallbackRoleId = SocialSqlSupport.findDefaultRole(jdbc, guildId)?.roleId ?: leaderRoleId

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
            val jdbc = jdbcConnection()
            if (!SuitEconomyApi.lockUserForNoKeyUpdate(jdbc, leaderUuid)) {
                return@dbQuery SocialActionResult.fail("플레이어 계정을 찾을 수 없습니다.")
            }
            val actualLeader = SocialSqlSupport.lockGuildLeader(jdbc, guildId)
                ?: return@dbQuery SocialActionResult.fail("존재하지 않는 길드입니다.")
            if (actualLeader != leaderUuid) {
                return@dbQuery SocialActionResult.fail("길드장만 길드를 해산할 수 있습니다.")
            }
            for (guard in disbandGuards()) {
                val rejection = guard.validateAndPrepareDisband(jdbc, guildId)
                if (rejection != null) {
                    rollback()
                    return@dbQuery SocialActionResult.fail(rejection)
                }
            }
            recordDisbandHistoryBeforeDelete(jdbc, guildId, actualLeader)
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
                    SocialService.logger.warn("GuildDisbandListener failed after disbanding guild {}", guildId, ex)
                }
            }
        }
        return result
    }

    private fun recordMemberHistoryBeforeDelete(
        jdbc: java.sql.Connection,
        guildId: UUID,
        userUuid: UUID,
        leaderUuid: UUID,
        eventType: String
    ) {
        jdbc.prepareStatement(
            """
            INSERT INTO guild_membership_history (guild_id, user_uuid, role_name, permissions_mask, was_leader, event_type, occurred_at)
            SELECT gm.guild_id, gm.user_uuid, gr.name, gr.permissions_mask, (gm.user_uuid = ?), ?, NOW()
            FROM guild_members gm
            JOIN guild_roles gr ON gr.guild_id = gm.guild_id AND gr.role_id = gm.role_id
            WHERE gm.guild_id = ? AND gm.user_uuid = ?
            """.trimIndent()
        ).use { stmt ->
            stmt.setObject(1, leaderUuid)
            stmt.setString(2, eventType)
            stmt.setObject(3, guildId)
            stmt.setObject(4, userUuid)
            stmt.executeUpdate()
        }
    }

    private fun recordDisbandHistoryBeforeDelete(
        jdbc: java.sql.Connection,
        guildId: UUID,
        leaderUuid: UUID
    ) {
        jdbc.prepareStatement(
            """
            INSERT INTO guild_membership_history (guild_id, user_uuid, role_name, permissions_mask, was_leader, event_type, occurred_at)
            SELECT gm.guild_id, gm.user_uuid, gr.name, gr.permissions_mask, (gm.user_uuid = ?), 'DISBANDED', NOW()
            FROM guild_members gm
            JOIN guild_roles gr ON gr.guild_id = gm.guild_id AND gr.role_id = gm.role_id
            WHERE gm.guild_id = ?
            """.trimIndent()
        ).use { stmt ->
            stmt.setObject(1, leaderUuid)
            stmt.setObject(2, guildId)
            stmt.executeUpdate()
        }
    }

    // -------------------------------------------------------------------------
    // Read Queries
    // -------------------------------------------------------------------------

    suspend fun findGuildById(guildId: UUID): GuildSummary? = db.dbQuery {
        val jdbc = jdbcConnection()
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
        val jdbc = jdbcConnection()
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
}
