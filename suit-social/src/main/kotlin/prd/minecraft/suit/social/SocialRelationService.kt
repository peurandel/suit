package prd.minecraft.suit.social

import prd.minecraft.suit.core.economy.SuitEconomyApi
import prd.minecraft.suit.database.jdbcConnection
import java.util.UUID

/**
 * Friend and block operations extensions for [SocialService].
 */
// -------------------------------------------------------------------------
// Friends & Blocks
// -------------------------------------------------------------------------

suspend fun SocialService.sendFriendRequest(requesterUuid: UUID, targetUuid: UUID): SocialActionResult<FriendStatus> {
    if (requesterUuid == targetUuid) {
        return SocialActionResult.fail("자기 자신에게 친구 요청을 보낼 수 없습니다.")
    }
    val pair = CanonicalUuidPair.of(requesterUuid, targetUuid)
    val result = db.dbQuery {
        val jdbc = jdbcConnection()
        if (!SuitEconomyApi.lockUsersCanonical(jdbc, pair.first, pair.second)) {
            return@dbQuery SocialActionResult.fail("대상 플레이어 정보를 찾을 수 없습니다.")
        }
        if (SocialSqlSupport.isBlockedEitherWay(jdbc, requesterUuid, targetUuid)) {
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

suspend fun SocialService.acceptFriendRequest(accepterUuid: UUID, requesterUuid: UUID): SocialActionResult<FriendStatus> {
    if (accepterUuid == requesterUuid) {
        return SocialActionResult.fail("잘못된 친구 수락 요청입니다.")
    }
    val pair = CanonicalUuidPair.of(accepterUuid, requesterUuid)
    val result = db.dbQuery {
        val jdbc = jdbcConnection()
        if (!SuitEconomyApi.lockUsersCanonical(jdbc, pair.first, pair.second)) {
            return@dbQuery SocialActionResult.fail("대상 플레이어 정보를 찾을 수 없습니다.")
        }
        if (SocialSqlSupport.isBlockedEitherWay(jdbc, accepterUuid, requesterUuid)) {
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

suspend fun SocialService.removeFriend(actorUuid: UUID, targetUuid: UUID): SocialActionResult<Unit> {
    if (actorUuid == targetUuid) {
        return SocialActionResult.fail("자기 자신을 삭제할 수 없습니다.")
    }
    val pair = CanonicalUuidPair.of(actorUuid, targetUuid)
    val result: SocialActionResult<Unit> = db.dbQuery {
        val jdbc = jdbcConnection()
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

data class FriendOverviewEntry(
    val peerUuid: UUID,
    val peerName: String?,
    val status: FriendStatus,
    val requesterUuid: UUID
)

data class SocialFriendOverview(
    val accepted: List<FriendOverviewEntry>,
    val incomingPending: List<FriendOverviewEntry>,
    val outgoingPending: List<FriendOverviewEntry>
)

suspend fun SocialService.declineFriendRequest(declinerUuid: UUID, requesterUuid: UUID): SocialActionResult<Unit> {
    if (declinerUuid == requesterUuid) {
        return SocialActionResult.fail("잘못된 친구 거절 요청입니다.")
    }
    val pair = CanonicalUuidPair.of(declinerUuid, requesterUuid)
    return db.dbQuery {
        val jdbc = jdbcConnection()
        val deleted = jdbc.prepareStatement(
            """
            DELETE FROM social_friends
            WHERE user_a = ? AND user_b = ? AND status = 'PENDING' AND requester_uuid = ?
            """.trimIndent()
        ).use { stmt ->
            stmt.setObject(1, pair.first)
            stmt.setObject(2, pair.second)
            stmt.setObject(3, requesterUuid)
            stmt.executeUpdate()
        }
        if (deleted == 0) {
            SocialActionResult.fail("거절할 대기 중인 친구 요청이 없습니다.")
        } else {
            SocialActionResult.ok("친구 요청을 거절했습니다.")
        }
    }
}

suspend fun SocialService.listFriendOverview(userUuid: UUID): SocialFriendOverview = db.readOnlyJdbc { jdbc ->
    val accepted = mutableListOf<FriendOverviewEntry>()
    val incoming = mutableListOf<FriendOverviewEntry>()
    val outgoing = mutableListOf<FriendOverviewEntry>()

    fun queryByStatus(status: FriendStatus) {
        jdbc.prepareStatement(
            """
            SELECT f.user_a, f.user_b, f.requester_uuid, f.status, u.username AS peer_name
            FROM social_friends f
            LEFT JOIN users u
              ON u.uuid = CASE WHEN f.user_a = ? THEN f.user_b ELSE f.user_a END
            WHERE (f.user_a = ? OR f.user_b = ?) AND f.status = ?
            ORDER BY f.updated_at DESC
            LIMIT 60
            """.trimIndent()
        ).use { stmt ->
            stmt.setObject(1, userUuid)
            stmt.setObject(2, userUuid)
            stmt.setObject(3, userUuid)
            stmt.setString(4, status.name)
            stmt.executeQuery().use { rs ->
                while (rs.next()) {
                    val userA = rs.getObject("user_a", UUID::class.java)
                    val userB = rs.getObject("user_b", UUID::class.java)
                    val peerUuid = if (userA == userUuid) userB else userA
                    val requesterUuid = rs.getObject("requester_uuid", UUID::class.java)
                    val parsedStatus = FriendStatus.valueOf(rs.getString("status"))
                    val peerName = rs.getString("peer_name")
                    val entry = FriendOverviewEntry(
                        peerUuid = peerUuid,
                        peerName = peerName,
                        status = parsedStatus,
                        requesterUuid = requesterUuid
                    )
                    when (parsedStatus) {
                        FriendStatus.ACCEPTED -> accepted += entry
                        FriendStatus.PENDING -> if (requesterUuid == userUuid) outgoing += entry else incoming += entry
                    }
                }
            }
        }
    }

    queryByStatus(FriendStatus.ACCEPTED)
    queryByStatus(FriendStatus.PENDING)
    SocialFriendOverview(accepted = accepted, incomingPending = incoming, outgoingPending = outgoing)
}

suspend fun SocialService.listBlockedUsers(blockerUuid: UUID): List<Pair<UUID, String?>> = db.readOnlyJdbc { jdbc ->
    jdbc.prepareStatement(
        """
        SELECT b.blocked_uuid, u.username AS blocked_name
        FROM social_blocks b
        LEFT JOIN users u ON u.uuid = b.blocked_uuid
        WHERE b.blocker_uuid = ?
        ORDER BY b.created_at DESC
        LIMIT 60
        """.trimIndent()
    ).use { stmt ->
        stmt.setObject(1, blockerUuid)
        stmt.executeQuery().use { rs ->
            buildList {
                while (rs.next()) {
                    add(rs.getObject("blocked_uuid", UUID::class.java) to rs.getString("blocked_name"))
                }
            }
        }
    }
}

suspend fun SocialService.blockPlayer(blockerUuid: UUID, blockedUuid: UUID): SocialActionResult<Unit> {
    if (blockerUuid == blockedUuid) {
        return SocialActionResult.fail("자기 자신을 차단할 수 없습니다.")
    }
    val pair = CanonicalUuidPair.of(blockerUuid, blockedUuid)
    val result: SocialActionResult<Unit> = db.dbQuery {
        val jdbc = jdbcConnection()
        if (!SuitEconomyApi.lockUsersCanonical(jdbc, pair.first, pair.second)) {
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

suspend fun SocialService.unblockPlayer(blockerUuid: UUID, blockedUuid: UUID): SocialActionResult<Unit> {
    val result: SocialActionResult<Unit> = db.dbQuery {
        val jdbc = jdbcConnection()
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
