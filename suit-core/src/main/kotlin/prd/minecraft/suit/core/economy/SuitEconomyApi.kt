package prd.minecraft.suit.core.economy

import java.sql.Connection
import java.util.UUID

/**
 * Core Economy ledger primitives (`ADR-017` Core API #6).
 *
 * Enforces the global deadlock-free lock DAG (`users FOR NO KEY UPDATE` first, `INV-CNC-002`, `H-01/H-02`)
 * and non-negative balance invariants (`INV-CONS-004`) uniformly across all Service and Feature modules.
 */
object SuitEconomyApi {
    fun ensureUserRow(conn: Connection, userUuid: UUID, username: String? = null) {
        val safeName = (username?.takeIf { it.isNotBlank() } ?: "u_${userUuid.toString().replace("-", "").take(16)}").take(32)
        conn.prepareStatement(
            """
            INSERT INTO users (uuid, username, balance, first_joined_at, last_seen_at)
            VALUES (?, ?, 0, NOW(), NOW())
            ON CONFLICT (uuid) DO NOTHING
            """.trimIndent()
        ).use { stmt ->
            stmt.setObject(1, userUuid)
            stmt.setString(2, safeName)
            stmt.executeUpdate()
        }
    }

    /**
     * Acquires `FOR NO KEY UPDATE` on `users` for [userUuid] (top of global lock DAG, avoids FK `FOR KEY SHARE` deadlocks).
     */
    fun lockBalanceForNoKeyUpdate(conn: Connection, userUuid: UUID): Long? =
        conn.prepareStatement("SELECT balance FROM users WHERE uuid = ? FOR NO KEY UPDATE").use { stmt ->
            stmt.setObject(1, userUuid)
            stmt.executeQuery().use { rs ->
                if (rs.next()) rs.getLong("balance") else null
            }
        }

    /**
     * Atomically debits [amount] from [userUuid] assuming the caller has already locked `users` with `FOR NO KEY UPDATE`
     * (or acquires the lock and updates atomically with `balance >= ?`). Returns the remaining balance or `null` if insufficient.
     */
    fun tryDebitLocked(conn: Connection, userUuid: UUID, amount: Long): Long? {
        require(amount >= 0L) { "Debit amount must be non-negative, got $amount" }
        if (amount == 0L) {
            return lockBalanceForNoKeyUpdate(conn, userUuid)
        }
        return conn.prepareStatement(
            """
            UPDATE users
            SET balance = balance - ?
            WHERE uuid = ? AND balance >= ?
            RETURNING balance
            """.trimIndent()
        ).use { stmt ->
            stmt.setLong(1, amount)
            stmt.setObject(2, userUuid)
            stmt.setLong(3, amount)
            stmt.executeQuery().use { rs ->
                if (rs.next()) rs.getLong("balance") else null
            }
        }
    }

    /**
     * Atomically credits [amount] to [userUuid]. Returns the updated balance or `null` if user row does not exist.
     */
    fun creditLocked(conn: Connection, userUuid: UUID, amount: Long): Long? {
        require(amount >= 0L) { "Credit amount must be non-negative, got $amount" }
        return conn.prepareStatement(
            """
            UPDATE users
            SET balance = balance + ?
            WHERE uuid = ?
            RETURNING balance
            """.trimIndent()
        ).use { stmt ->
            stmt.setLong(1, amount)
            stmt.setObject(2, userUuid)
            stmt.executeQuery().use { rs ->
                if (rs.next()) rs.getLong("balance") else null
            }
        }
    }
}
