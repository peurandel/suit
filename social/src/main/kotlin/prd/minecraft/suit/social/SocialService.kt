package prd.minecraft.suit.social

import org.postgresql.util.PSQLException
import prd.minecraft.suit.database.DatabaseHandle
import java.sql.Connection
import java.sql.Timestamp
import java.time.Duration
import java.time.Instant
import java.util.UUID

/**
 * PostgreSQL SSOT service for the unified social graph (`ADR-014` §3, `INV-SOC-001`, `INV-THR-001`).
 *
 * Every mutation executes inside a PostgreSQL transaction on `Dispatchers.IO` with explicit
 * `SELECT ... FOR UPDATE` row locks, and refreshes [snapshotCache] after commit so server-thread
 * O(1) reads (`INV-SOC-002`) observe the committed state immediately.
 */
class SocialService(
    private val db: DatabaseHandle,
    private val snapshotCache: SocialSnapshotCache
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
        if (result.success) {
            snapshotCache.refreshFromDatabase(db)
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
            snapshotCache.refreshFromDatabase(db)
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
            snapshotCache.refreshFromDatabase(db)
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
            snapshotCache.refreshFromDatabase(db)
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
            snapshotCache.refreshFromDatabase(db)
        }
        return result
    }

    // -------------------------------------------------------------------------
    // Guilds, RBAC Roles & Membership (INV-SOC-001)
    // -------------------------------------------------------------------------

    suspend fun createGuild(leaderUuid: UUID, rawName: String, rawTag: String): SocialActionResult<GuildSummary> {
        val name = rawName.trim()
        val tag = rawTag.trim().uppercase()
        if (name.length !in 2..48) {
            return SocialActionResult.fail("길드 이름은 2~48자여야 합니다.")
        }
        if (tag.length !in 2..8 || !tag.all { it.isLetterOrDigit() || it == '_' }) {
            return SocialActionResult.fail("길드 태그는 영문/숫자/밑줄 2~8자여야 합니다.")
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
                val now = Instant.now()

                jdbc.prepareStatement(
                    """
                    INSERT INTO guilds (guild_id, name, tag, leader_uuid, created_at, updated_at)
                    VALUES (?, ?, ?, ?, ?, ?)
                    """.trimIndent()
                ).use { stmt ->
                    stmt.setObject(1, guildId)
                    stmt.setString(2, name)
                    stmt.setString(3, tag)
                    stmt.setObject(4, leaderUuid)
                    stmt.setTimestamp(5, Timestamp.from(now))
                    stmt.setTimestamp(6, Timestamp.from(now))
                    stmt.executeUpdate()
                }

                insertRole(jdbc, leaderRoleId, guildId, "Leader", GuildPermission.ALL_MASK, priority = 100, isDefault = false)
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
                    stmt.setTimestamp(4, Timestamp.from(now))
                    stmt.executeUpdate()
                }

                SocialActionResult.ok(
                    "길드 [$tag] $name 을(를) 창설했습니다.",
                    GuildSummary(guildId, name, tag, leaderUuid, now)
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
            snapshotCache.refreshFromDatabase(db)
        }
        return result
    }

    suspend fun addMember(
        recruiterUuid: UUID,
        guildId: UUID,
        targetUserUuid: UUID
    ): SocialActionResult<GuildMemberRecord> {
        val result = try {
            db.dbQuery {
                val jdbc = connection.connection as Connection
                // Lock target user first, then guild row (consistent lock ordering)
                if (!lockUser(jdbc, targetUserUuid)) {
                    return@dbQuery SocialActionResult.fail("대상 플레이어 계정을 찾을 수 없습니다.")
                }
                val leaderUuid = lockGuildLeader(jdbc, guildId)
                    ?: return@dbQuery SocialActionResult.fail("존재하지 않는 길드입니다.")
                if (!hasPermissionInGuild(jdbc, recruiterUuid, guildId, leaderUuid, GuildPermission.RECRUIT)) {
                    return@dbQuery SocialActionResult.fail("길드원 영입(RECRUIT) 권한이 없습니다.")
                }
                if (findMemberGuildId(jdbc, targetUserUuid) != null) {
                    return@dbQuery SocialActionResult.fail("대상 플레이어가 이미 다른 길드에 소속되어 있습니다 (INV-SOC-001).")
                }

                val defaultRole = findDefaultRole(jdbc, guildId)
                    ?: return@dbQuery SocialActionResult.fail("길드 기본 역할이 존재하지 않습니다.")
                val now = Instant.now()

                jdbc.prepareStatement(
                    """
                    INSERT INTO guild_members (user_uuid, guild_id, role_id, joined_at)
                    VALUES (?, ?, ?, ?)
                    """.trimIndent()
                ).use { stmt ->
                    stmt.setObject(1, targetUserUuid)
                    stmt.setObject(2, guildId)
                    stmt.setObject(3, defaultRole.roleId)
                    stmt.setTimestamp(4, Timestamp.from(now))
                    stmt.executeUpdate()
                }

                SocialActionResult.ok(
                    "플레이어를 길드에 가입시켰습니다.",
                    GuildMemberRecord(
                        userUuid = targetUserUuid,
                        guildId = guildId,
                        roleId = defaultRole.roleId,
                        roleName = defaultRole.name,
                        permissionsMask = defaultRole.permissionsMask,
                        isLeader = false,
                        joinedAt = now
                    )
                )
            }
        } catch (ex: Exception) {
            if (isUniqueViolation(ex)) {
                SocialActionResult.fail("대상 플레이어가 이미 길드에 소속되어 있습니다 (INV-SOC-001).")
            } else {
                throw ex
            }
        }

        if (result.success) {
            snapshotCache.refreshFromDatabase(db)
        }
        return result
    }

    suspend fun createRole(
        actorUuid: UUID,
        guildId: UUID,
        rawRoleName: String,
        permissionsMask: Long,
        priority: Int
    ): SocialActionResult<GuildRoleRecord> {
        val roleName = rawRoleName.trim()
        if (roleName.length !in 2..32) {
            return SocialActionResult.fail("역할 이름은 2~32자여야 합니다.")
        }
        if (permissionsMask < 0L) {
            return SocialActionResult.fail("권한 비트마스크가 유효하지 않습니다.")
        }
        val result = try {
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
        if (result.success) {
            snapshotCache.refreshFromDatabase(db)
        }
        return result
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
            val roleExists = jdbc.prepareStatement(
                "SELECT 1 FROM guild_roles WHERE guild_id = ? AND role_id = ?"
            ).use { stmt ->
                stmt.setObject(1, guildId)
                stmt.setObject(2, roleId)
                stmt.executeQuery().use { it.next() }
            }
            if (!roleExists) {
                return@dbQuery SocialActionResult.fail("해당 길드에 존재하지 않는 역할입니다.")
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
            snapshotCache.refreshFromDatabase(db)
        }
        return result
    }

    suspend fun leaveGuild(memberUuid: UUID): SocialActionResult<Unit> {
        val result: SocialActionResult<Unit> = db.dbQuery {
            val jdbc = connection.connection as Connection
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
            jdbc.prepareStatement(
                "DELETE FROM guild_members WHERE user_uuid = ? AND guild_id = ?"
            ).use { stmt ->
                stmt.setObject(1, memberUuid)
                stmt.setObject(2, guildId)
                stmt.executeUpdate()
            }
            SocialActionResult.ok("길드에서 탈퇴했습니다.")
        }
        if (result.success) {
            snapshotCache.refreshFromDatabase(db)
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
            jdbc.prepareStatement(
                "DELETE FROM guild_members WHERE guild_id = ? AND user_uuid = ?"
            ).use { stmt ->
                stmt.setObject(1, guildId)
                stmt.setObject(2, targetUuid)
                stmt.executeUpdate()
            }
            SocialActionResult.ok("길드원을 추방했습니다.")
        }
        if (result.success) {
            snapshotCache.refreshFromDatabase(db)
        }
        return result
    }

    /**
     * Atomically transfers guild leadership under `SELECT ... FOR UPDATE` on `guilds` (`INV-SOC-001`).
     * Competing [disbandGuild] calls serialize on the same guild row lock so only one succeeds.
     */
    suspend fun transferLeadership(
        currentLeaderUuid: UUID,
        guildId: UUID,
        newLeaderUuid: UUID
    ): SocialActionResult<UUID> {
        if (currentLeaderUuid == newLeaderUuid) {
            return SocialActionResult.fail("이미 해당 길드의 길드장입니다.")
        }
        val result = db.dbQuery {
            val jdbc = connection.connection as Connection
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

            val leaderRoleId = findHighestPriorityRoleId(jdbc, guildId)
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
            snapshotCache.refreshFromDatabase(db)
        }
        return result
    }

    /**
     * Atomically disbands a guild under `SELECT ... FOR UPDATE` on `guilds` (`INV-SOC-001`).
     */
    suspend fun disbandGuild(leaderUuid: UUID, guildId: UUID): SocialActionResult<Unit> {
        val result: SocialActionResult<Unit> = db.dbQuery {
            val jdbc = connection.connection as Connection
            val actualLeader = lockGuildLeader(jdbc, guildId)
                ?: return@dbQuery SocialActionResult.fail("존재하지 않는 길드입니다.")
            if (actualLeader != leaderUuid) {
                return@dbQuery SocialActionResult.fail("길드장만 길드를 해산할 수 있습니다.")
            }
            jdbc.prepareStatement("DELETE FROM guilds WHERE guild_id = ?").use { stmt ->
                stmt.setObject(1, guildId)
                stmt.executeUpdate()
            }
            SocialActionResult.ok("길드를 해산했습니다.")
        }
        if (result.success) {
            snapshotCache.refreshFromDatabase(db)
        }
        return result
    }

    // -------------------------------------------------------------------------
    // Guild Diplomacy & Mercenary Contracts
    // -------------------------------------------------------------------------

    suspend fun setDiplomacy(
        actorUuid: UUID,
        actorGuildId: UUID,
        otherGuildId: UUID,
        status: DiplomacyStatus
    ): SocialActionResult<DiplomacyStatus> {
        if (actorGuildId == otherGuildId) {
            return SocialActionResult.fail("자기 길드와 외교 관계를 설정할 수 없습니다.")
        }
        val pair = CanonicalUuidPair.of(actorGuildId, otherGuildId)
        val result = db.dbQuery {
            val jdbc = connection.connection as Connection
            // Lock both guilds in canonical UUID order to eliminate deadlocks
            val leaders = lockTwoGuildsCanonical(jdbc, pair.first, pair.second)
            val actorLeader = leaders[actorGuildId]
                ?: return@dbQuery SocialActionResult.fail("소속 길드가 존재하지 않습니다.")
            if (!leaders.containsKey(otherGuildId)) {
                return@dbQuery SocialActionResult.fail("상대 길드가 존재하지 않습니다.")
            }
            if (!hasPermissionInGuild(jdbc, actorUuid, actorGuildId, actorLeader, GuildPermission.DIPLOMACY)) {
                return@dbQuery SocialActionResult.fail("외교(DIPLOMACY) 권한이 없습니다.")
            }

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
            SocialActionResult.ok("외교 상태를 ${status.name}(으)로 변경했습니다.", status)
        }
        if (result.success) {
            snapshotCache.refreshFromDatabase(db)
        }
        return result
    }

    suspend fun hireMercenary(
        actorUuid: UUID,
        employerGuildId: UUID,
        mercenaryUuid: UUID,
        duration: Duration
    ): SocialActionResult<MercenaryContractRecord> {
        if (duration.isZero || duration.isNegative) {
            return SocialActionResult.fail("용병 계약 기간은 0보다 커야 합니다.")
        }
        val result = db.dbQuery {
            val jdbc = connection.connection as Connection
            if (!lockUser(jdbc, mercenaryUuid)) {
                return@dbQuery SocialActionResult.fail("용병 대상 플레이어를 찾을 수 없습니다.")
            }
            val leaderUuid = lockGuildLeader(jdbc, employerGuildId)
                ?: return@dbQuery SocialActionResult.fail("고용 길드가 존재하지 않습니다.")
            val allowed = hasPermissionInGuild(jdbc, actorUuid, employerGuildId, leaderUuid, GuildPermission.DIPLOMACY) ||
                hasPermissionInGuild(jdbc, actorUuid, employerGuildId, leaderUuid, GuildPermission.RECRUIT)
            if (!allowed) {
                return@dbQuery SocialActionResult.fail("용병 계약 권한(DIPLOMACY 또는 RECRUIT)이 없습니다.")
            }
            if (findMemberGuildId(jdbc, mercenaryUuid) == employerGuildId) {
                return@dbQuery SocialActionResult.fail("이미 같은 길드원은 용병으로 고용할 수 없습니다.")
            }

            val contractId = UUID.randomUUID()
            val now = Instant.now()
            val expiresAt = now.plus(duration)
            jdbc.prepareStatement(
                """
                INSERT INTO guild_mercenary_contracts
                    (contract_id, employer_guild_id, mercenary_uuid, created_by, created_at, expires_at, revoked_at)
                VALUES (?, ?, ?, ?, ?, ?, NULL)
                """.trimIndent()
            ).use { stmt ->
                stmt.setObject(1, contractId)
                stmt.setObject(2, employerGuildId)
                stmt.setObject(3, mercenaryUuid)
                stmt.setObject(4, actorUuid)
                stmt.setTimestamp(5, Timestamp.from(now))
                stmt.setTimestamp(6, Timestamp.from(expiresAt))
                stmt.executeUpdate()
            }

            SocialActionResult.ok(
                "용병 계약을 체결했습니다.",
                MercenaryContractRecord(contractId, employerGuildId, mercenaryUuid, actorUuid, now, expiresAt, null)
            )
        }
        if (result.success) {
            snapshotCache.refreshFromDatabase(db)
        }
        return result
    }

    suspend fun revokeMercenaryContract(
        actorUuid: UUID,
        contractId: UUID
    ): SocialActionResult<Unit> {
        val result: SocialActionResult<Unit> = db.dbQuery {
            val jdbc = connection.connection as Connection
            val employerGuildId = jdbc.prepareStatement(
                "SELECT employer_guild_id FROM guild_mercenary_contracts WHERE contract_id = ? AND revoked_at IS NULL FOR UPDATE"
            ).use { stmt ->
                stmt.setObject(1, contractId)
                stmt.executeQuery().use { rs ->
                    if (rs.next()) rs.getObject("employer_guild_id", UUID::class.java) else null
                }
            } ?: return@dbQuery SocialActionResult.fail("활성 용병 계약을 찾을 수 없습니다.")

            val leaderUuid = lockGuildLeader(jdbc, employerGuildId)
                ?: return@dbQuery SocialActionResult.fail("고용 길드가 존재하지 않습니다.")
            val allowed = hasPermissionInGuild(jdbc, actorUuid, employerGuildId, leaderUuid, GuildPermission.DIPLOMACY) ||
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
            SocialActionResult.ok("용병 계약을 해지했습니다.")
        }
        if (result.success) {
            snapshotCache.refreshFromDatabase(db)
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

    private fun lockUser(jdbc: Connection, userUuid: UUID): Boolean =
        jdbc.prepareStatement("SELECT uuid FROM users WHERE uuid = ? FOR UPDATE").use { stmt ->
            stmt.setObject(1, userUuid)
            stmt.executeQuery().use { it.next() }
        }

    private fun lockUsersCanonical(jdbc: Connection, first: UUID, second: UUID): Boolean {
        var count = 0
        jdbc.prepareStatement(
            "SELECT uuid FROM users WHERE uuid IN (?, ?) ORDER BY uuid FOR UPDATE"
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

    private fun lockTwoGuildsCanonical(jdbc: Connection, first: UUID, second: UUID): Map<UUID, UUID> {
        val result = HashMap<UUID, UUID>(2)
        jdbc.prepareStatement(
            "SELECT guild_id, leader_uuid FROM guilds WHERE guild_id IN (?, ?) ORDER BY guild_id FOR UPDATE"
        ).use { stmt ->
            stmt.setObject(1, first)
            stmt.setObject(2, second)
            stmt.executeQuery().use { rs ->
                while (rs.next()) {
                    result[rs.getObject("guild_id", UUID::class.java)] = rs.getObject("leader_uuid", UUID::class.java)
                }
            }
        }
        return result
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

    private fun findHighestPriorityRoleId(jdbc: Connection, guildId: UUID): UUID? =
        jdbc.prepareStatement(
            "SELECT role_id FROM guild_roles WHERE guild_id = ? ORDER BY priority DESC LIMIT 1"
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
}
