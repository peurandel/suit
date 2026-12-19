package prd.minecraft.suit.discord

import kotlinx.coroutines.CancellationException
import prd.minecraft.suit.database.DatabaseHandle
import prd.minecraft.suit.database.fetchDbNow
import prd.minecraft.suit.database.jdbcConnection
import java.sql.Timestamp
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

data class OutboxRow(
    val id: Long,
    val routeBucket: String,
    val httpMethod: String,
    val endpointPath: String,
    val payloadJson: String,
    val attemptCount: Int,
    val maxAttempts: Int
)

data class OutboxDrainSummary(
    val sent: Int,
    val retried: Int,
    val deadLettered: Int
)

/**
 * Crash-safe PostgreSQL `discord_outbox` dispatcher using `FOR UPDATE SKIP LOCKED`,
 * per-route rate-limit backoff, `429 Retry-After`, and `DEAD_LETTER` isolation (`REQ-DSC-001`, `INV-DSC-001`).
 */
class DiscordOutboxWorker(
    private val db: DatabaseHandle,
    private val restClient: DiscordRestClient
) {
    private val routeBlockedUntil = ConcurrentHashMap<String, Instant>()

    suspend fun enqueue(
        routeBucket: String,
        httpMethod: String,
        endpointPath: String,
        payloadJson: String = "{}",
        maxAttempts: Int = 5
    ): Long = Companion.enqueue(db, routeBucket, httpMethod, endpointPath, payloadJson, maxAttempts)

    /**
     * Recovers rows stuck in `SENDING` across server crash/restart back to `PENDING`.
     */
    suspend fun recoverStuckSending(staleTimeout: Duration = Duration.ofMinutes(2)): Int {
        val hasStuck = db.readOnlyJdbc { conn ->
            val cutoff = conn.fetchDbNow().minus(staleTimeout)
            conn.prepareStatement(
                "SELECT 1 FROM discord_outbox WHERE status = 'SENDING' AND updated_at < ? LIMIT 1"
            ).use { st ->
                st.setTimestamp(1, Timestamp.from(cutoff))
                st.executeQuery().use { rs -> rs.next() }
            }
        }
        if (!hasStuck) return 0
        return db.dbQuery {
            val jdbc = jdbcConnection()
            val cutoff = jdbc.fetchDbNow().minus(staleTimeout)
            jdbc.prepareStatement(
                """
                UPDATE discord_outbox
                SET status = 'PENDING', updated_at = NOW()
                WHERE status = 'SENDING' AND updated_at < ?
                """.trimIndent()
            ).use { st ->
                st.setTimestamp(1, Timestamp.from(cutoff))
                st.executeUpdate()
            }
        }
    }

    /**
     * Claims up to [batchSize] ready rows using `FOR UPDATE SKIP LOCKED` so multiple workers
     * never send duplicate Discord requests (`INV-DSC-001`).
     */
    suspend fun drainBatch(batchSize: Int = 10, now: Instant): OutboxDrainSummary =
        drainBatch(batchSize) { now }

    suspend fun drainBatch(batchSize: Int = 10, nowProvider: () -> Instant = Instant::now): OutboxDrainSummary {
        val batchStart = nowProvider()
        routeBlockedUntil.entries.removeIf { !batchStart.isBefore(it.value) }
        val hasPending = db.readOnlyJdbc { conn ->
            conn.prepareStatement(
                "SELECT 1 FROM discord_outbox WHERE status = 'PENDING' AND next_attempt_at <= ? LIMIT 1"
            ).use { st ->
                st.setTimestamp(1, Timestamp.from(batchStart))
                st.executeQuery().use { rs -> rs.next() }
            }
        }
        if (!hasPending) {
            return OutboxDrainSummary(sent = 0, retried = 0, deadLettered = 0)
        }
        val claimed = db.dbQuery {
            val jdbc = jdbcConnection()
            val rows = jdbc.prepareStatement(
                """
                SELECT id, route_bucket, http_method, endpoint_path, payload_json, attempt_count, max_attempts
                FROM discord_outbox
                WHERE status = 'PENDING' AND next_attempt_at <= ?
                ORDER BY id ASC
                LIMIT ?
                FOR UPDATE SKIP LOCKED
                """.trimIndent()
            ).use { st ->
                st.setTimestamp(1, Timestamp.from(batchStart))
                st.setInt(2, batchSize.coerceIn(1, 100))
                st.executeQuery().use { rs ->
                    buildList {
                        while (rs.next()) {
                            add(
                                OutboxRow(
                                    id = rs.getLong("id"),
                                    routeBucket = rs.getString("route_bucket"),
                                    httpMethod = rs.getString("http_method"),
                                    endpointPath = rs.getString("endpoint_path"),
                                    payloadJson = rs.getString("payload_json"),
                                    attemptCount = rs.getInt("attempt_count"),
                                    maxAttempts = rs.getInt("max_attempts")
                                )
                            )
                        }
                    }
                }
            }
            if (rows.isNotEmpty()) {
                val idArray = jdbc.createArrayOf("bigint", rows.map { it.id }.toTypedArray())
                try {
                    jdbc.prepareStatement(
                        "UPDATE discord_outbox SET status = 'SENDING', updated_at = NOW() WHERE id = ANY(?)"
                    ).use { st ->
                        st.setArray(1, idArray)
                        st.executeUpdate()
                    }
                } finally {
                    runCatching { idArray.free() }
                }
            }
            rows
        }

        var sent = 0
        var retried = 0
        var deadLettered = 0

        for (row in claimed) {
            val preCheckNow = nowProvider()
            val blockedUntil = routeBlockedUntil[row.routeBucket]
            if (blockedUntil != null && preCheckNow.isBefore(blockedUntil)) {
                markRetry(row.id, row.attemptCount, blockedUntil, "rate-limit bucket deferred")
                retried++
                continue
            }

            val resp = try {
                restClient.execute(row.httpMethod, row.endpointPath, row.payloadJson)
            } catch (ce: CancellationException) {
                throw ce
            } catch (ex: Exception) {
                DiscordHttpResponse(statusCode = 599, body = ex.message.orEmpty())
            }
            val afterHttpNow = nowProvider()

            if (resp.isSuccess) {
                db.dbQuery {
                    val jdbc = jdbcConnection()
                    jdbc.prepareStatement(
                        "UPDATE discord_outbox SET status = 'SENT', attempt_count = attempt_count + 1, last_error = NULL, updated_at = NOW() WHERE id = ?"
                    ).use { st ->
                        st.setLong(1, row.id)
                        st.executeUpdate()
                    }
                }
                sent++
            } else {
                val nextAttempts = row.attemptCount + 1
                val errorText = "HTTP ${resp.statusCode}: ${resp.body}".take(255)
                if (resp.isRateLimited && resp.retryAfterSeconds != null) {
                    val clampedRetrySec = resp.retryAfterSeconds.coerceIn(1L, MAX_RETRY_AFTER_SECONDS)
                    val resumeAt = afterHttpNow.plusSeconds(clampedRetrySec)
                    routeBlockedUntil[row.routeBucket] = resumeAt
                    if (nextAttempts >= row.maxAttempts) {
                        markDeadLetter(row.id, nextAttempts, errorText)
                        deadLettered++
                    } else {
                        markRetry(row.id, nextAttempts, resumeAt, errorText)
                        retried++
                    }
                } else if (nextAttempts >= row.maxAttempts || (resp.statusCode in 400..499 && !resp.isRateLimited)) {
                    markDeadLetter(row.id, nextAttempts, errorText)
                    deadLettered++
                } else {
                    val backoffSec = (1L shl nextAttempts.coerceAtMost(6)) * 2L
                    markRetry(row.id, nextAttempts, afterHttpNow.plusSeconds(backoffSec), errorText)
                    retried++
                }
            }
        }
        return OutboxDrainSummary(sent, retried, deadLettered)
    }

    private suspend fun markRetry(id: Long, attempts: Int, nextAttemptAt: Instant, error: String) {
        db.dbQuery {
            val jdbc = jdbcConnection()
            jdbc.prepareStatement(
                """
                UPDATE discord_outbox
                SET status = 'PENDING', attempt_count = ?, next_attempt_at = ?, last_error = ?, updated_at = NOW()
                WHERE id = ?
                """.trimIndent()
            ).use { st ->
                st.setInt(1, attempts)
                st.setTimestamp(2, Timestamp.from(nextAttemptAt))
                st.setString(3, error.take(255))
                st.setLong(4, id)
                st.executeUpdate()
            }
        }
    }

    private suspend fun markDeadLetter(id: Long, attempts: Int, error: String) {
        db.dbQuery {
            val jdbc = jdbcConnection()
            jdbc.prepareStatement(
                """
                UPDATE discord_outbox
                SET status = 'DEAD_LETTER', attempt_count = ?, last_error = ?, updated_at = NOW()
                WHERE id = ?
                """.trimIndent()
            ).use { st ->
                st.setInt(1, attempts)
                st.setString(2, error.take(255))
                st.setLong(3, id)
                st.executeUpdate()
            }
        }
    }

    companion object {
        const val MAX_RETRY_AFTER_SECONDS: Long = 300L

        /**
         * Enqueues an outbound Discord REST request without allocating a [DiscordRestClient] or HTTP selector thread.
         */
        suspend fun enqueue(
            db: DatabaseHandle,
            routeBucket: String,
            httpMethod: String,
            endpointPath: String,
            payloadJson: String = "{}",
            maxAttempts: Int = 5
        ): Long = db.dbQuery {
            val jdbc = jdbcConnection()
            jdbc.prepareStatement(
                """
                INSERT INTO discord_outbox (route_bucket, http_method, endpoint_path, payload_json, status, max_attempts)
                VALUES (?, ?, ?, ?, 'PENDING', ?)
                RETURNING id
                """.trimIndent()
            ).use { st ->
                st.setString(1, routeBucket.take(64))
                st.setString(2, httpMethod.uppercase())
                st.setString(3, endpointPath.take(255))
                st.setString(4, payloadJson)
                st.setInt(5, maxAttempts.coerceAtLeast(1))
                st.executeQuery().use { rs -> rs.next(); rs.getLong(1) }
            }
        }
    }
}
