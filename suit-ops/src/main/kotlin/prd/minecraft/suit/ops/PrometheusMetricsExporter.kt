package prd.minecraft.suit.ops

import com.sun.net.httpserver.HttpServer
import org.slf4j.LoggerFactory
import prd.minecraft.suit.core.persistence.SuitMetricsRegistry
import prd.minecraft.suit.core.persistence.SuitMetricsSink
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference

/**
 * Loopback-only Prometheus text exporter (`127.0.0.1:${SUIT_METRICS_PORT}`, disabled by default) (`REQ-OPS-004`).
 */
class PrometheusMetricsExporter(
    private val circuitBreakers: OpsCircuitBreakerRegistry
) : SuitMetricsSink {
    private val logger = LoggerFactory.getLogger(PrometheusMetricsExporter::class.java)
    private val serverRef = AtomicReference<HttpServer?>(null)
    private val executorRef = AtomicReference<ExecutorService?>(null)

    fun startIfConfigured(portEnv: String? = System.getenv("SUIT_METRICS_PORT")): Int? {
        val port = portEnv?.trim()?.toIntOrNull() ?: return null
        if (port !in 1..65535) {
            logger.warn("Ignoring invalid SUIT_METRICS_PORT='{}'", portEnv)
            return null
        }
        return startOnLoopbackPort(port)
    }

    internal fun startOnLoopbackPort(port: Int): Int {
        require(port in 0..65535) { "Port must be in 0..65535" }
        val http = HttpServer.create(InetSocketAddress("127.0.0.1", port), 0)
        http.createContext("/metrics") { exchange ->
            if (!exchange.requestMethod.equals("GET", ignoreCase = true)) {
                exchange.sendResponseHeaders(405, -1)
                exchange.close()
                return@createContext
            }
            val body = renderMetricsText().toByteArray(StandardCharsets.UTF_8)
            exchange.responseHeaders.set("Content-Type", "text/plain; version=0.0.4; charset=utf-8")
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        val executor = Executors.newSingleThreadExecutor { r ->
            Thread(r, "suit-ops-prometheus").apply { isDaemon = true }
        }
        http.executor = executor
        http.start()
        val prev = serverRef.getAndSet(http)
        prev?.stop(0)
        executorRef.getAndSet(executor)?.shutdownNow()
        val boundPort = http.address.port
        logger.info("Suit Prometheus metrics exporter listening on http://127.0.0.1:{}/metrics", boundPort)
        return boundPort
    }

    fun stop() {
        serverRef.getAndSet(null)?.stop(0)
        executorRef.getAndSet(null)?.shutdownNow()
    }

    fun renderMetricsText(): String {
        val snap = SuitMetricsRegistry.sample()
        val sb = StringBuilder(1024)
        sb.appendLine("# HELP suit_io_scope_active_jobs Active coroutines in SuitCoreRuntime.ioScope")
        sb.appendLine("# TYPE suit_io_scope_active_jobs gauge")
        sb.appendLine("suit_io_scope_active_jobs ${snap.ioScopeActiveJobs}")

        snap.dbPool?.let { pool ->
            sb.appendLine("# HELP suit_db_pool_active_connections Active HikariCP connections")
            sb.appendLine("# TYPE suit_db_pool_active_connections gauge")
            sb.appendLine("suit_db_pool_active_connections ${pool.activeConnections}")
            sb.appendLine("suit_db_pool_idle_connections ${pool.idleConnections}")
            sb.appendLine("suit_db_pool_total_connections ${pool.totalConnections}")
            sb.appendLine("suit_db_pool_waiting_threads ${pool.threadsAwaitingConnection}")
            sb.appendLine("suit_db_pool_max_size ${pool.maxPoolSize}")
        }

        snap.dbReadPool?.let { readPool ->
            sb.appendLine("# HELP suit_db_read_pool_active Active HikariCP read-bulkhead connections")
            sb.appendLine("# TYPE suit_db_read_pool_active gauge")
            sb.appendLine("suit_db_read_pool_active ${readPool.activeConnections}")
            sb.appendLine("suit_db_read_pool_idle ${readPool.idleConnections}")
            sb.appendLine("suit_db_read_pool_total ${readPool.totalConnections}")
            sb.appendLine("suit_db_read_pool_pending ${readPool.threadsAwaitingConnection}")
            sb.appendLine("suit_db_read_pool_max ${readPool.maxPoolSize}")
        }

        sb.appendLine("# HELP ${SuitMetricsRegistry.METRIC_DB_SLOW_QUERIES_TOTAL} Total PostgreSQL operations exceeding slow-query threshold")
        sb.appendLine("# TYPE ${SuitMetricsRegistry.METRIC_DB_SLOW_QUERIES_TOTAL} counter")
        sb.appendLine("${SuitMetricsRegistry.METRIC_DB_SLOW_QUERIES_TOTAL} ${snap.dbSlowQueriesTotal}")
        sb.appendLine("# HELP ${SuitMetricsRegistry.METRIC_DB_DEADLOCKS_TOTAL} Total PostgreSQL deadlocks (SQLSTATE 40P01)")
        sb.appendLine("# TYPE ${SuitMetricsRegistry.METRIC_DB_DEADLOCKS_TOTAL} counter")
        sb.appendLine("${SuitMetricsRegistry.METRIC_DB_DEADLOCKS_TOTAL} ${snap.dbDeadlocksTotal}")
        sb.appendLine("# HELP ${SuitMetricsRegistry.METRIC_DB_TIMEOUTS_TOTAL} Total PostgreSQL query cancellations/timeouts (SQLSTATE 57014)")
        sb.appendLine("# TYPE ${SuitMetricsRegistry.METRIC_DB_TIMEOUTS_TOTAL} counter")
        sb.appendLine("${SuitMetricsRegistry.METRIC_DB_TIMEOUTS_TOTAL} ${snap.dbTimeoutsTotal}")

        sb.appendLine("# HELP suit_snapshot_refreshes_total Total lock-free snapshot refreshes by domain")
        sb.appendLine("# TYPE suit_snapshot_refreshes_total counter")
        for ((domain, count) in snap.snapshotRefreshesByDomain.toSortedMap()) {
            sb.appendLine("""suit_snapshot_refreshes_total{domain="${escapeLabel(domain)}"} $count""")
        }

        sb.appendLine("# HELP suit_stale_deliveries_current Currently detected stale DELIVERING rows by domain")
        sb.appendLine("# TYPE suit_stale_deliveries_current gauge")
        for ((domain, count) in snap.staleDeliveryCountsByDomain.toSortedMap()) {
            sb.appendLine("""suit_stale_deliveries_current{domain="${escapeLabel(domain)}"} $count""")
        }

        sb.appendLine("# HELP suit_circuit_breaker_tripped Whether a domain circuit breaker is tripped (1=tripped, 0=closed)")
        sb.appendLine("# TYPE suit_circuit_breaker_tripped gauge")
        for ((gate, state) in circuitBreakers.snapshot().toSortedMap()) {
            val v = if (state.isTripped) 1 else 0
            sb.appendLine("""suit_circuit_breaker_tripped{gate="${escapeLabel(gate)}"} $v""")
        }
        return sb.toString()
    }

    private fun escapeLabel(raw: String): String =
        raw.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "")
}
