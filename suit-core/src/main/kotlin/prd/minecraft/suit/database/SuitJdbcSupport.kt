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

private fun hasPostgresSqlState(ex: Throwable, expectedState: String): Boolean {
    var cur: Throwable? = ex
    var hops = 0
    while (cur != null && hops < 64) {
        if (cur is SQLException) {
            var sqlEx: SQLException? = cur
            var sqlHops = 0
            while (sqlEx != null && sqlHops < 32) {
                if (sqlEx.sqlState == expectedState) return true
                sqlEx = sqlEx.nextException
                sqlHops++
            }
        }
        cur = cur.cause
        hops++
    }
    return false
}

/**
 * Returns `true` if [ex] or any cause in its chain is a PostgreSQL `23505` (`unique_violation`) error.
 */
fun isPostgresUniqueViolation(ex: Throwable): Boolean = hasPostgresSqlState(ex, "23505")

/**
 * Returns `true` if [ex] or any cause in its chain is a PostgreSQL `40P01` (`deadlock_detected`) error (`A-08`).
 */
fun isPostgresDeadlock(ex: Throwable): Boolean = hasPostgresSqlState(ex, "40P01")

/**
 * Returns `true` if [ex] or any cause in its chain is a PostgreSQL `57014` (`query_canceled` / `statement_timeout`) error (`A-08`).
 */
fun isPostgresQueryCanceled(ex: Throwable): Boolean = hasPostgresSqlState(ex, "57014")
