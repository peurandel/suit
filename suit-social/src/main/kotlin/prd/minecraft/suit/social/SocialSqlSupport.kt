package prd.minecraft.suit.social

import java.sql.Connection
import java.sql.Timestamp
import java.time.Instant
import java.util.UUID

/**
 * Shared PostgreSQL JDBC and lock-DAG helpers for [SocialService] domain delegates (`ADR-020` M1).
 */
internal object SocialSqlSupport {
    data class Quad<A, B, C, D>(val first: A, val second: B, val third: C, val fourth: D)

    fun validateDisplayText(value: String, min: Int, max: Int, label: String): String? {
        if (value.length !in min..max) {
            return "${label}은(는) ${min}~${max}자여야 합니다."
        }
        if (value.any { it == '§' || it.isISOControl() }) {
            return "${label}에 제어 문자나 색상 코드(§)를 포함할 수 없습니다."
        }
        return null
    }

    fun isBlockedEitherWay(jdbc: Connection, a: UUID, b: UUID): Boolean =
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

    fun lockGuildLeader(jdbc: Connection, guildId: UUID): UUID? =
        jdbc.prepareStatement("SELECT leader_uuid FROM guilds WHERE guild_id = ? FOR UPDATE").use { stmt ->
            stmt.setObject(1, guildId)
            stmt.executeQuery().use { rs ->
                if (rs.next()) rs.getObject("leader_uuid", UUID::class.java) else null
            }
        }

    fun lockTwoGuildsCanonical(jdbc: Connection, first: UUID, second: UUID): Map<UUID, UUID> =
        lockGuildsCanonical(jdbc, listOf(first, second))

    fun lockGuildsCanonical(jdbc: Connection, guildIds: List<UUID>): Map<UUID, UUID> {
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

    fun findActiveMercenaryEmployerGuildIds(jdbc: Connection, userUuid: UUID): List<UUID> {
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

    fun findActiveAcceptedMercenaryEmployerGuildIds(jdbc: Connection, userUuid: UUID): List<UUID> {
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

    fun revokeMercenaryContractsForUserAndGuild(jdbc: Connection, userUuid: UUID, employerGuildId: UUID) {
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

    fun revokeCrossGuildMercenaryContracts(jdbc: Connection, guildA: UUID, guildB: UUID) {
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

    fun findDiplomacyStatusLocked(jdbc: Connection, pair: CanonicalUuidPair): DiplomacyStatus =
        jdbc.prepareStatement(
            "SELECT status FROM guild_diplomacy WHERE guild_a = ? AND guild_b = ?"
        ).use { stmt ->
            stmt.setObject(1, pair.first)
            stmt.setObject(2, pair.second)
            stmt.executeQuery().use { rs ->
                if (rs.next()) DiplomacyStatus.valueOf(rs.getString("status")) else DiplomacyStatus.NEUTRAL
            }
        }

    fun upsertDiplomacy(jdbc: Connection, pair: CanonicalUuidPair, status: DiplomacyStatus, actorUuid: UUID) {
        jdbc.prepareStatement(
            """
            INSERT INTO guild_diplomacy (guild_a, guild_b, status, updated_by, updated_at)
            VALUES (?, ?, ?, ?, NOW())
            ON CONFLICT (guild_a, guild_b) DO UPDATE
                SET status = EXCLUDED.status,
                    updated_by = EXCLUDED.updated_by,
                    updated_at = CASE
                        WHEN guild_diplomacy.status = EXCLUDED.status THEN guild_diplomacy.updated_at
                        ELSE NOW()
                    END
            """.trimIndent()
        ).use { stmt ->
            stmt.setObject(1, pair.first)
            stmt.setObject(2, pair.second)
            stmt.setString(3, status.name)
            stmt.setObject(4, actorUuid)
            stmt.executeUpdate()
        }
    }

    fun deleteDiplomacyProposal(jdbc: Connection, pair: CanonicalUuidPair) {
        jdbc.prepareStatement(
            "DELETE FROM guild_diplomacy_proposals WHERE guild_a = ? AND guild_b = ?"
        ).use { stmt ->
            stmt.setObject(1, pair.first)
            stmt.setObject(2, pair.second)
            stmt.executeUpdate()
        }
    }

    fun findMemberGuildId(jdbc: Connection, userUuid: UUID): UUID? =
        jdbc.prepareStatement("SELECT guild_id FROM guild_members WHERE user_uuid = ?").use { stmt ->
            stmt.setObject(1, userUuid)
            stmt.executeQuery().use { rs ->
                if (rs.next()) rs.getObject("guild_id", UUID::class.java) else null
            }
        }

    fun hasPermissionInGuild(
        jdbc: Connection,
        actorUuid: UUID,
        guildId: UUID,
        leaderUuid: UUID,
        permission: GuildPermission
    ): Boolean {
        if (actorUuid == leaderUuid) return true
        return memberRolePriorityIfPermitted(jdbc, actorUuid, guildId, leaderUuid, permission) != null
    }

    fun memberRolePriorityIfPermitted(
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

    fun memberRolePriority(jdbc: Connection, userUuid: UUID, guildId: UUID): Int? =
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

    fun insertRole(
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

    fun findAssignableRole(jdbc: Connection, guildId: UUID, roleId: UUID): GuildRoleRecord? =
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
            stmt.setInt(3, SocialService.LEADER_ROLE_PRIORITY)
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

    fun findDefaultRole(jdbc: Connection, guildId: UUID): GuildRoleRecord? =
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

    fun findLeaderRoleId(jdbc: Connection, guildId: UUID): UUID? =
        jdbc.prepareStatement(
            "SELECT role_id FROM guild_roles WHERE guild_id = ? ORDER BY priority DESC, created_at ASC LIMIT 1"
        ).use { stmt ->
            stmt.setObject(1, guildId)
            stmt.executeQuery().use { rs ->
                if (rs.next()) rs.getObject("role_id", UUID::class.java) else null
            }
        }

}
