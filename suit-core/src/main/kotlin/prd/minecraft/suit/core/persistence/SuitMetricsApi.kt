package prd.minecraft.suit.core.persistence

import org.slf4j.LoggerFactory
import prd.minecraft.suit.core.SuitCoreRuntime
import prd.minecraft.suit.core.module.getCapabilities
import prd.minecraft.suit.database.DatabaseManager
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
 * Aggregated runtime SRE metrics snapshot across `:suit-core` and loaded modules (`ADR-020` M2).
 */
data class SuitMetricsSnapshot(
    val dbPool: DbPoolMetrics?,
    val ioScopeActiveJobs: Int,
    val snapshotRefreshesByDomain: Map<String, Long>,
    val staleDeliveryCountsByDomain: Map<String, Int>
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
 * Lock-free SRE runtime metrics collector for HikariCP pool, `ioScope` depth, snapshot refreshes,
 * and stale delivery counts (`ADR-020` M2).
 */
object SuitMetricsRegistry {
    private val logger = LoggerFactory.getLogger(SuitMetricsRegistry::class.java)
    private val snapshotRefreshes = ConcurrentHashMap<String, AtomicLong>()
    private val staleCounts = ConcurrentHashMap<String, AtomicInteger>()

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
        val snapshot = SuitMetricsSnapshot(
            dbPool = DatabaseManager.handleOrNull()?.poolMetrics(),
            ioScopeActiveJobs = SuitCoreRuntime.activeIoJobCount(),
            snapshotRefreshesByDomain = snapshotRefreshes.mapValues { it.value.get() },
            staleDeliveryCountsByDomain = staleCounts.mapValues { it.value.get() }
        )
        notifySinks("onMetricsSampled") { it.onMetricsSampled(snapshot) }
        return snapshot
    }

    fun resetForTest() {
        snapshotRefreshes.clear()
        staleCounts.clear()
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
