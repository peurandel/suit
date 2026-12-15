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
    fun compareUuidsUnsigned(a: UUID, b: UUID): Int {
        val msb = java.lang.Long.compareUnsigned(a.mostSignificantBits, b.mostSignificantBits)
        return if (msb != 0) msb else java.lang.Long.compareUnsigned(a.leastSignificantBits, b.leastSignificantBits)
    }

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

    fun ensureUsersCanonical(conn: Connection, userUuids: Collection<UUID>): List<UUID> {
        val ordered = userUuids.distinct().sortedWith(::compareUuidsUnsigned)
        for (u in ordered) {
            ensureUserRow(conn, u)
        }
        return ordered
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
     * Acquires `FOR NO KEY UPDATE` on `users` for [userUuid] and returns `true` if the row exists.
     */
    fun lockUserForNoKeyUpdate(conn: Connection, userUuid: UUID): Boolean =
        conn.prepareStatement("SELECT uuid FROM users WHERE uuid = ? FOR NO KEY UPDATE").use { stmt ->
            stmt.setObject(1, userUuid)
            stmt.executeQuery().use { it.next() }
        }

    /**
     * Acquires `FOR NO KEY UPDATE` on `users` for all distinct [userUuids] in canonical `ORDER BY uuid` order.
     * Returns `true` iff every distinct UUID exists in `users`.
     */
    fun lockUsersCanonical(conn: Connection, userUuids: Collection<UUID>): Boolean {
        val distinct = userUuids.distinct()
        if (distinct.isEmpty()) return true
        if (distinct.size == 1) return lockUserForNoKeyUpdate(conn, distinct[0])
        var count = 0
        val arr = conn.createArrayOf("uuid", distinct.toTypedArray())
        try {
            conn.prepareStatement(
                "SELECT uuid FROM users WHERE uuid = ANY(?) ORDER BY uuid FOR NO KEY UPDATE"
            ).use { stmt ->
                stmt.setArray(1, arr)
                stmt.executeQuery().use { rs ->
                    while (rs.next()) count++
                }
            }
        } finally {
            arr.free()
        }
        return count == distinct.size
    }

    fun lockUsersCanonical(conn: Connection, first: UUID, second: UUID): Boolean =
        lockUsersCanonical(conn, listOf(first, second))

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
