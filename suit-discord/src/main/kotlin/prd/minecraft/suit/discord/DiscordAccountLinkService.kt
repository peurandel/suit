package prd.minecraft.suit.discord

import prd.minecraft.suit.core.economy.SuitEconomyApi
import prd.minecraft.suit.database.DatabaseHandle
import prd.minecraft.suit.database.fetchDbNow
import prd.minecraft.suit.database.isPostgresUniqueViolation
import prd.minecraft.suit.database.jdbcConnection
import java.security.SecureRandom
import java.sql.Timestamp
import java.time.Duration
import java.time.Instant
import java.util.UUID

data class OtpChallengeResult(
    val success: Boolean,
    val message: String,
    val code: String? = null,
    val expiresAt: Instant? = null
)

/**
 * 1:1 CSPRNG OTP account linking (`Minecraft UUID <-> Discord User ID`) with relink cooldown (`REQ-DSC-002`, `INV-DSC-001`).
 */
class DiscordAccountLinkService(
    private val db: DatabaseHandle,
    private val otpTtl: Duration = Duration.ofMinutes(5),
    private val relinkCooldown: Duration = Duration.ofHours(24)
) {
    private val random = SecureRandom()
    private val alphabet = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"

    suspend fun issueOtpChallenge(minecraftUuid: UUID): OtpChallengeResult = db.dbQuery {
        val jdbc = jdbcConnection()
        SuitEconomyApi.ensureUserRow(jdbc, minecraftUuid)
        SuitEconomyApi.lockUserForNoKeyUpdate(jdbc, minecraftUuid)

        val now = jdbc.fetchDbNow()
        val existing = jdbc.prepareStatement(
            "SELECT discord_user_id, relink_cooldown_until FROM discord_account_links WHERE minecraft_uuid = ?"
        ).use { st ->
            st.setObject(1, minecraftUuid)
            st.executeQuery().use { rs ->
                if (!rs.next()) null else rs.getString("discord_user_id") to rs.getTimestamp("relink_cooldown_until")?.toInstant()
            }
        }
        if (existing?.first != null) {
            return@dbQuery OtpChallengeResult(false, "이미 Discord 계정(${existing.first})과 연동되어 있습니다.")
        }
        val cooldownUntil = existing?.second
        if (cooldownUntil != null && now.isBefore(cooldownUntil)) {
            val remainingMin = Duration.between(now, cooldownUntil).toMinutes().coerceAtLeast(1L)
            val hours = remainingMin / 60L
            val mins = remainingMin % 60L
            val remainLabel = if (hours > 0L) "${hours}시간 ${mins}분" else "${mins}분"
            return@dbQuery OtpChallengeResult(false, "연동 해제 후 재연동 쿨다운 중입니다 (${remainLabel} 남음).")
        }

        val code = generateOtpCode()
        val expiresAt = now.plus(otpTtl)
        // Opportunistically purge expired or already-consumed OTP rows.
        jdbc.prepareStatement(
            "DELETE FROM discord_link_challenges WHERE expires_at < ? OR consumed_at IS NOT NULL"
        ).use { st ->
            st.setTimestamp(1, Timestamp.from(now))
            st.executeUpdate()
        }
        jdbc.prepareStatement(
            "INSERT INTO discord_link_challenges (code, minecraft_uuid, created_at, expires_at) VALUES (?, ?, ?, ?)"
        ).use { st ->
            st.setString(1, code)
            st.setObject(2, minecraftUuid)
            st.setTimestamp(3, Timestamp.from(now))
            st.setTimestamp(4, Timestamp.from(expiresAt))
            st.executeUpdate()
        }
        OtpChallengeResult(true, "5분간 유효한 연동 코드가 발급되었습니다: $code", code, expiresAt)
    }

    suspend fun completeLink(discordUserId: String, rawCode: String): Pair<Boolean, String> {
        val cleanDiscordId = discordUserId.trim()
        val code = rawCode.trim().uppercase()
        if (cleanDiscordId.isEmpty() || code.isEmpty()) {
            return false to "유효한 Discord ID와 인증 코드를 입력해야 합니다."
        }
        return try {
            db.dbQuery {
                val jdbc = jdbcConnection()
                val now = jdbc.fetchDbNow()

                // Read owner UUID unlocked first, then lock users -> discord_link_challenges -> discord_account_links (global lock DAG).
                val preMcUuid = jdbc.prepareStatement(
                    "SELECT minecraft_uuid FROM discord_link_challenges WHERE code = ?"
                ).use { st ->
                    st.setString(1, code)
                    st.executeQuery().use { rs ->
                        if (!rs.next()) null else rs.getObject("minecraft_uuid", UUID::class.java)
                    }
                } ?: return@dbQuery false to "존재하지 않는 인증 코드입니다."

                SuitEconomyApi.ensureUserRow(jdbc, preMcUuid)
                SuitEconomyApi.lockUserForNoKeyUpdate(jdbc, preMcUuid)

                val challenge = jdbc.prepareStatement(
                    "SELECT minecraft_uuid, expires_at, consumed_at FROM discord_link_challenges WHERE code = ? FOR UPDATE"
                ).use { st ->
                    st.setString(1, code)
                    st.executeQuery().use { rs ->
                        if (!rs.next()) null else Triple(
                            rs.getObject("minecraft_uuid", UUID::class.java),
                            rs.getTimestamp("expires_at").toInstant(),
                            rs.getTimestamp("consumed_at")?.toInstant()
                        )
                    }
                } ?: return@dbQuery false to "존재하지 않는 인증 코드입니다."

                val (mcUuid, expiresAt, consumedAt) = challenge
                if (consumedAt != null) {
                    return@dbQuery false to "이미 사용된 일회용 인증 코드입니다."
                }
                if (!now.isBefore(expiresAt)) {
                    return@dbQuery false to "만료된 인증 코드입니다. 인게임에서 /discord link를 다시 실행하세요."
                }

                // Check cooldown & existing link
                val existing = jdbc.prepareStatement(
                    "SELECT discord_user_id, relink_cooldown_until FROM discord_account_links WHERE minecraft_uuid = ? FOR UPDATE"
                ).use { st ->
                    st.setObject(1, mcUuid)
                    st.executeQuery().use { rs ->
                        if (!rs.next()) null else rs.getString("discord_user_id") to rs.getTimestamp("relink_cooldown_until")?.toInstant()
                    }
                }
                if (existing?.first != null) {
                    return@dbQuery false to "해당 Minecraft 계정은 이미 다른 Discord 계정에 연동되어 있습니다."
                }
                if (existing?.second != null && now.isBefore(existing.second)) {
                    return@dbQuery false to "재연동 쿨다운 기간 중입니다."
                }

                jdbc.prepareStatement(
                    "UPDATE discord_link_challenges SET consumed_at = ? WHERE code = ?"
                ).use { st ->
                    st.setTimestamp(1, Timestamp.from(now))
                    st.setString(2, code)
                    st.executeUpdate()
                }

                jdbc.prepareStatement(
                    """
                    INSERT INTO discord_account_links (minecraft_uuid, discord_user_id, linked_at, relink_cooldown_until, updated_at)
                    VALUES (?, ?, ?, NULL, ?)
                    ON CONFLICT (minecraft_uuid) DO UPDATE SET
                        discord_user_id = EXCLUDED.discord_user_id,
                        linked_at = EXCLUDED.linked_at,
                        relink_cooldown_until = NULL,
                        updated_at = EXCLUDED.updated_at
                    """.trimIndent()
                ).use { st ->
                    st.setObject(1, mcUuid)
                    st.setString(2, cleanDiscordId)
                    st.setTimestamp(3, Timestamp.from(now))
                    st.setTimestamp(4, Timestamp.from(now))
                    st.executeUpdate()
                }
                true to "계정 연동이 완료되었습니다 (Minecraft UUID=$mcUuid ↔ Discord=$cleanDiscordId)."
            }
        } catch (ex: Exception) {
            if (isPostgresUniqueViolation(ex)) {
                false to "해당 Discord 계정은 이미 다른 Minecraft 계정과 1:1 연동되어 있습니다."
            } else {
                throw ex
            }
        }
    }

    suspend fun unlinkAccount(minecraftUuid: UUID): Pair<Boolean, String> = db.dbQuery {
        val jdbc = jdbcConnection()
        val now = jdbc.fetchDbNow()
        val cooldownUntil = now.plus(relinkCooldown)
        val updated = jdbc.prepareStatement(
            """
            UPDATE discord_account_links
            SET discord_user_id = NULL, linked_at = NULL, relink_cooldown_until = ?, updated_at = ?
            WHERE minecraft_uuid = ? AND discord_user_id IS NOT NULL
            """.trimIndent()
        ).use { st ->
            st.setTimestamp(1, Timestamp.from(cooldownUntil))
            st.setTimestamp(2, Timestamp.from(now))
            st.setObject(3, minecraftUuid)
            st.executeUpdate()
        }
        if (updated == 0) {
            false to "연동된 Discord 계정이 없습니다."
        } else {
            true to "Discord 연동을 해제했습니다 (재연동 가능 시각: $cooldownUntil)."
        }
    }

    suspend fun findMinecraftUuidByDiscordId(discordUserId: String): UUID? = db.readOnlyJdbc { conn ->
        conn.prepareStatement(
            "SELECT minecraft_uuid FROM discord_account_links WHERE discord_user_id = ?"
        ).use { st ->
            st.setString(1, discordUserId.trim())
            st.executeQuery().use { rs ->
                if (rs.next()) rs.getObject("minecraft_uuid", UUID::class.java) else null
            }
        }
    }

    suspend fun findDiscordIdByMinecraftUuid(minecraftUuid: UUID): String? = db.readOnlyJdbc { conn ->
        conn.prepareStatement(
            "SELECT discord_user_id FROM discord_account_links WHERE minecraft_uuid = ?"
        ).use { st ->
            st.setObject(1, minecraftUuid)
            st.executeQuery().use { rs -> if (rs.next()) rs.getString("discord_user_id") else null }
        }
    }

    private fun generateOtpCode(): String {
        val sb = StringBuilder(8)
        repeat(8) { sb.append(alphabet[random.nextInt(alphabet.length)]) }
        return sb.toString()
    }
}
