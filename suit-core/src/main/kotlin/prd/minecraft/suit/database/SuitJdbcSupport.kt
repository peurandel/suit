package prd.minecraft.suit.database

import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import java.sql.Connection
import java.sql.SQLException
import java.time.Instant

/**
 * Lightweight shared JDBC helpers used across Service and Feature modules (`ADR-017`, `ADR-020` M1).
 */
fun JdbcTransaction.jdbcConnection(): Connection = connection.connection as Connection

/**
 * Fetches PostgreSQL transaction/statement timestamp (`NOW()`) for deterministic DB-clock comparisons.
 */
fun Connection.fetchDbNow(): Instant =
    prepareStatement("SELECT NOW() AS db_now").use { stmt ->
        stmt.executeQuery().use { rs ->
            rs.next()
            rs.getTimestamp("db_now").toInstant()
        }
    }

/**
 * Returns `true` if [ex] or any cause in its chain is a PostgreSQL `23505` (`unique_violation`) error.
 */
fun isPostgresUniqueViolation(ex: Throwable): Boolean {
    var cur: Throwable? = ex
    while (cur != null) {
        if (cur is SQLException && cur.sqlState == "23505") return true
        cur = cur.cause
    }
    return false
}
