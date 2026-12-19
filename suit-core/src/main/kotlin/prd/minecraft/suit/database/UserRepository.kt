package prd.minecraft.suit.database

import java.sql.ResultSet
import java.time.Instant
import java.util.UUID

data class UserRecord(
    val uuid: UUID,
    val username: String,
    val balance: Long,
    val firstJoinedAt: Instant,
    val lastSeenAt: Instant,
    val isFirstJoin: Boolean
)

class UserRepository(private val db: DatabaseHandle) {
    /**
     * Atomically inserts a new user or updates username and last_seen_at for a returning user.
     * Safe under concurrent join attempts for the same UUID.
     */
    suspend fun upsertOnJoin(playerUuid: UUID, username: String): UserRecord = db.dbQuery {
        val sql = """
            INSERT INTO users (uuid, username, balance, first_joined_at, last_seen_at)
            VALUES (?, ?, 0, NOW(), NOW())
            ON CONFLICT (uuid) DO UPDATE
                SET username = EXCLUDED.username,
                    last_seen_at = NOW()
            RETURNING uuid, username, balance, first_joined_at, last_seen_at, (xmax = 0) AS is_first_join
        """.trimIndent()

        val jdbcConnection = connection
        jdbcConnection.prepareStatement(sql).use { stmt ->
            stmt.setObject(1, playerUuid)
            stmt.setString(2, username.take(32))
            stmt.executeQuery().use { rs ->
                check(rs.next()) { "Expected RETURNING row from users upsert for $playerUuid" }
                readUserRecord(rs, isFirstJoin = rs.getBoolean("is_first_join"))
            }
        }
    }

    suspend fun findByUuid(playerUuid: UUID): UserRecord? = db.readOnlyJdbc { conn ->
        val sql = """
            SELECT uuid, username, balance, first_joined_at, last_seen_at
            FROM users
            WHERE uuid = ?
        """.trimIndent()
        conn.prepareStatement(sql).use { stmt ->
            stmt.setObject(1, playerUuid)
            stmt.executeQuery().use { rs ->
                if (!rs.next()) null else readUserRecord(rs, isFirstJoin = false)
            }
        }
    }

    /**
     * Ensures a headless system account row exists without updating `last_seen_at` on every cycle.
     * Avoids periodic idle WAL amplification under `archive_timeout` (`ADR-029`, `D-2`).
     */
    suspend fun ensureSystemUserExists(playerUuid: UUID, username: String) {
        if (findByUuid(playerUuid) != null) return
        db.dbQuery {
            val sql = """
                INSERT INTO users (uuid, username, balance, first_joined_at, last_seen_at)
                VALUES (?, ?, 0, NOW(), NOW())
                ON CONFLICT (uuid) DO NOTHING
            """.trimIndent()
            connection.prepareStatement(sql).use { stmt ->
                stmt.setObject(1, playerUuid)
                stmt.setString(2, username.take(32))
                stmt.executeUpdate()
            }
        }
    }

    private fun readUserRecord(rs: ResultSet, isFirstJoin: Boolean): UserRecord = UserRecord(
        uuid = rs.getObject("uuid", UUID::class.java),
        username = rs.getString("username"),
        balance = rs.getLong("balance"),
        firstJoinedAt = rs.getTimestamp("first_joined_at").toInstant(),
        lastSeenAt = rs.getTimestamp("last_seen_at").toInstant(),
        isFirstJoin = isFirstJoin
    )
}
