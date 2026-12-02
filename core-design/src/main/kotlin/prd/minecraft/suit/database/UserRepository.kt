package prd.minecraft.suit.database

import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.selectAll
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

        val jdbcConnection = connection.connection as java.sql.Connection
        jdbcConnection.prepareStatement(sql).use { stmt ->
            stmt.setObject(1, playerUuid)
            stmt.setString(2, username.take(32))
            stmt.executeQuery().use { rs ->
                check(rs.next()) { "Expected RETURNING row from users upsert for $playerUuid" }
                UserRecord(
                    uuid = rs.getObject("uuid", UUID::class.java),
                    username = rs.getString("username"),
                    balance = rs.getLong("balance"),
                    firstJoinedAt = rs.getTimestamp("first_joined_at").toInstant(),
                    lastSeenAt = rs.getTimestamp("last_seen_at").toInstant(),
                    isFirstJoin = rs.getBoolean("is_first_join")
                )
            }
        }
    }

    suspend fun findByUuid(playerUuid: UUID): UserRecord? = db.dbQuery {
        UsersTable.selectAll()
            .where { UsersTable.uuid eq playerUuid }
            .singleOrNull()
            ?.let { row ->
                UserRecord(
                    uuid = row[UsersTable.uuid],
                    username = row[UsersTable.username],
                    balance = row[UsersTable.balance],
                    firstJoinedAt = row[UsersTable.firstJoinedAt],
                    lastSeenAt = row[UsersTable.lastSeenAt],
                    isFirstJoin = false
                )
            }
    }
}

