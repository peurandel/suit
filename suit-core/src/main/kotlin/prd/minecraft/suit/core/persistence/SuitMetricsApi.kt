package prd.minecraft.suit.core.persistence

import kotlinx.coroutines.CancellationException
import org.slf4j.LoggerFactory
import prd.minecraft.suit.core.SuitCoreRuntime
import prd.minecraft.suit.core.combat.CombatTagTracker
import prd.minecraft.suit.core.module.getCapabilities
import prd.minecraft.suit.core.module.registerCapability
import prd.minecraft.suit.database.DatabaseManager
import java.util.EnumMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Point-in-time HikariCP pool utilization snapshot (`ADR-020` M2 minimal SRE hook #1).
 */
data class DbPoolMetrics(
    val activeConnections: Int,
    val idleConnections: Int,
    val totalConnections: Int,
    val threadsAwaitingConnection: Int,
    val maxPoolSize: Int
)

/**
 * PostgreSQL runtime health alert categories tracked by [SuitMetricsRegistry] (`A-08`).
 */
enum class DbHealthEventKind(val metricName: String) {
    SLOW_QUERY(SuitMetricsRegistry.METRIC_DB_SLOW_QUERIES_TOTAL),
    DEADLOCK(SuitMetricsRegistry.METRIC_DB_DEADLOCKS_TOTAL),
    TIMEOUT(SuitMetricsRegistry.METRIC_DB_TIMEOUTS_TOTAL)
}

/**
 * Non-blocking alert callback SPI for slow queries, deadlocks (`40P01`), and query timeouts (`57014`) (`A-08`).
 *
 * Implementations MUST NOT execute SQL inside [onDbHealthAlert] to avoid recursive `discord_outbox`
 * amplification while PostgreSQL is under distress.
 */
fun interface DbHealthAlertSink {
    fun onDbHealthAlert(
        kind: DbHealthEventKind,
        operation: String,
        elapsedMs: Long,
        totalCount: Long,
        detail: String?
    )
}

/**
 * Aggregated runtime SRE metrics snapshot across `:suit-core` and loaded modules (`ADR-020` M2, `A-04`, `A-08`).
 */
data class SuitMetricsSnapshot(
    val dbPool: DbPoolMetrics?,
    val ioScopeActiveJobs: Int,
    val snapshotRefreshesByDomain: Map<String, Long>,
    val staleDeliveryCountsByDomain: Map<String, Int>,
    val dbReadPool: DbPoolMetrics? = null,
    val dbSlowQueriesTotal: Long = 0L,
    val dbDeadlocksTotal: Long = 0L,
    val dbTimeoutsTotal: Long = 0L
)

/**
 * Pluggable SRE metrics exporter SPI registered via [SuitCoreRuntime.capabilities] (`ADR-020` M2).
 * Implementations (e.g., Prometheus/Micrometer/OTel exporters) are strictly optional; default is no-op.
 */
interface SuitMetricsSink {
    fun onSnapshotRefresh(domain: String, totalCount: Long) {}
    fun onStaleAudit(domain: String, staleCount: Int) {}
    fun onMetricsSampled(snapshot: SuitMetricsSnapshot) {}
}

/**
 * Lock-free SRE runtime metrics collector for HikariCP pools, `ioScope` depth, snapshot refreshes,
 * stale delivery counts, and PostgreSQL slow-query / deadlock / timeout counters (`ADR-020` M2, `A-04`, `A-08`).
 */
object SuitMetricsRegistry {
    const val METRIC_DB_SLOW_QUERIES_TOTAL: String = "suit_db_slow_queries_total"
    const val METRIC_DB_DEADLOCKS_TOTAL: String = "suit_db_deadlocks_total"
    const val METRIC_DB_TIMEOUTS_TOTAL: String = "suit_db_timeouts_total"
    const val DB_HEALTH_ALERT_COOLDOWN_MS: Long = 60_000L

    private val logger = LoggerFactory.getLogger(SuitMetricsRegistry::class.java)
    private val snapshotRefreshes = ConcurrentHashMap<String, AtomicLong>()
    private val staleCounts = ConcurrentHashMap<String, AtomicInteger>()
    private val slowQueriesTotal = AtomicLong(0L)
    private val deadlocksTotal = AtomicLong(0L)
    private val timeoutsTotal = AtomicLong(0L)
    private val lastDbAlertAtMs: Map<DbHealthEventKind, AtomicLong> = EnumMap<DbHealthEventKind, AtomicLong>(
        DbHealthEventKind::class.java
    ).apply {
        for (kind in DbHealthEventKind.entries) {
            put(kind, AtomicLong(Long.MIN_VALUE))
        }
    }

    fun registerDbHealthAlertSink(sink: DbHealthAlertSink) {
        SuitCoreRuntime.capabilities.registerCapability(sink)
    }

    fun unregisterDbHealthAlertSink(sink: DbHealthAlertSink) {
        SuitCoreRuntime.capabilities.unregister(DbHealthAlertSink::class.java, sink)
    }

    fun recordSlowQuery(
        operation: String,
        elapsedMs: Long,
        thresholdMs: Long = 0L,
        nowMs: Long = CombatTagTracker.monotonicMillis()
    ): Long {
        val total = slowQueriesTotal.incrementAndGet()
        val detail = if (thresholdMs > 0L) "thresholdMs=$thresholdMs" else null
        emitDbHealthAlert(DbHealthEventKind.SLOW_QUERY, operation, elapsedMs, total, detail, nowMs)
        return total
    }

    fun recordDbDeadlock(
        operation: String,
        elapsedMs: Long,
        detail: String? = null,
        nowMs: Long = CombatTagTracker.monotonicMillis()
    ): Long {
        val total = deadlocksTotal.incrementAndGet()
        emitDbHealthAlert(DbHealthEventKind.DEADLOCK, operation, elapsedMs, total, detail, nowMs)
        return total
    }

    fun recordDbTimeout(
        operation: String,
        elapsedMs: Long,
        detail: String? = null,
        nowMs: Long = CombatTagTracker.monotonicMillis()
    ): Long {
        val total = timeoutsTotal.incrementAndGet()
        emitDbHealthAlert(DbHealthEventKind.TIMEOUT, operation, elapsedMs, total, detail, nowMs)
        return total
    }

    fun recordSnapshotRefresh(domain: String): Long {
        val total = snapshotRefreshes.computeIfAbsent(domain) { AtomicLong(0L) }.incrementAndGet()
        notifySinks("onSnapshotRefresh($domain)") { it.onSnapshotRefresh(domain, total) }
        return total
    }

    fun recordStaleAudit(domain: String, staleCount: Int) {
        val safeCount = staleCount.coerceAtLeast(0)
        staleCounts.computeIfAbsent(domain) { AtomicInteger(0) }.set(safeCount)
        notifySinks("onStaleAudit($domain)") { it.onStaleAudit(domain, safeCount) }
    }

    fun sample(): SuitMetricsSnapshot {
        val handle = DatabaseManager.handleOrNull()
        val snapshot = SuitMetricsSnapshot(
            dbPool = handle?.poolMetrics(),
            ioScopeActiveJobs = SuitCoreRuntime.activeIoJobCount(),
            snapshotRefreshesByDomain = snapshotRefreshes.mapValues { it.value.get() },
            staleDeliveryCountsByDomain = staleCounts.mapValues { it.value.get() },
            dbReadPool = handle?.readPoolMetrics(),
            dbSlowQueriesTotal = slowQueriesTotal.get(),
            dbDeadlocksTotal = deadlocksTotal.get(),
            dbTimeoutsTotal = timeoutsTotal.get()
        )
        notifySinks("onMetricsSampled") { it.onMetricsSampled(snapshot) }
        return snapshot
    }

    fun resetForTest() {
        snapshotRefreshes.clear()
        staleCounts.clear()
        slowQueriesTotal.set(0L)
        deadlocksTotal.set(0L)
        timeoutsTotal.set(0L)
        lastDbAlertAtMs.values.forEach { it.set(Long.MIN_VALUE) }
    }

    private fun tryAcquireAlertCooldown(kind: DbHealthEventKind, nowMs: Long): Boolean {
        val slot = lastDbAlertAtMs.getValue(kind)
        while (true) {
            val prev = slot.get()
            if (prev != Long.MIN_VALUE && nowMs - prev < DB_HEALTH_ALERT_COOLDOWN_MS) {
                return false
            }
            if (slot.compareAndSet(prev, nowMs)) {
                return true
            }
        }
    }

    private fun emitDbHealthAlert(
        kind: DbHealthEventKind,
        operation: String,
        elapsedMs: Long,
        totalCount: Long,
        detail: String?,
        nowMs: Long
    ) {
        if (!tryAcquireAlertCooldown(kind, nowMs)) return
        val sinks = SuitCoreRuntime.capabilities.getCapabilities<DbHealthAlertSink>()
        if (sinks.isEmpty()) {
            logger.warn(
                "PostgreSQL health alert [{}] op={} elapsedMs={} total={} detail={}",
                kind.metricName,
                operation,
                elapsedMs,
                totalCount,
                detail ?: "-"
            )
            return
        }
        for (sink in sinks) {
            try {
                sink.onDbHealthAlert(kind, operation, elapsedMs, totalCount, detail)
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: Exception) {
                logger.warn("DbHealthAlertSink {} failed for {}", sink.javaClass.name, kind.metricName, ex)
            }
        }
    }

    private inline fun notifySinks(opName: String, block: (SuitMetricsSink) -> Unit) {
        for (sink in SuitCoreRuntime.capabilities.getCapabilities<SuitMetricsSink>()) {
            try {
                block(sink)
            } catch (ex: Exception) {
                logger.warn("SuitMetricsSink {} failed during {}", sink.javaClass.name, opName, ex)
            }
        }
    }
}
