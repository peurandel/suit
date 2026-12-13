package prd.minecraft.suit.ops

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.slf4j.LoggerFactory
import prd.minecraft.suit.config.DynamicParameterRegistry
import prd.minecraft.suit.core.SuitCoreRuntime
import prd.minecraft.suit.core.module.CapabilityRegistry
import prd.minecraft.suit.core.module.getCapabilities
import prd.minecraft.suit.core.persistence.EconomyAnomalyAlert
import prd.minecraft.suit.core.persistence.OpsAnomalyDetectorPort
import prd.minecraft.suit.core.persistence.OpsEconomyAnomalySink
import prd.minecraft.suit.database.DatabaseHandle
import prd.minecraft.suit.database.DatabaseManager
import java.sql.Timestamp
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference

/**
 * Periodic read-only economy anomaly monitor (`ADR-027`).
 *
 * Polls `ops_system_faucet_ledger` + all module [OpsAnomalyDetectorPort] providers every 5 minutes,
 * applies a 60-minute deduplication cooldown per alertKey, and dispatches alerts to [OpsEconomyAnomalySink].
 *
 * Strictly ALERT-ONLY: NEVER auto-bans players and NEVER trips circuit breakers.
 */
class OpsEconomyAnomalyMonitor(
    private val capabilities: CapabilityRegistry = SuitCoreRuntime.capabilities,
    private val clockNow: () -> Instant = Instant::now,
    private val checkIntervalMs: Long = DEFAULT_CHECK_INTERVAL_MS,
    private val dedupCooldownMs: Long = DEFAULT_DEDUP_COOLDOWN_MS
) {
    private val logger = LoggerFactory.getLogger(OpsEconomyAnomalyMonitor::class.java)
    private val lifecycleLock = Any()
    private val activeJob = AtomicReference<Job?>(null)
    private val lastAlertedAtMs = ConcurrentHashMap<String, Long>()

    fun start(handleProvider: () -> DatabaseHandle? = DatabaseManager::handleOrNull) {
        synchronized(lifecycleLock) {
            val interval = checkIntervalMs.coerceAtLeast(MIN_CHECK_INTERVAL_MS)
            val job = SuitCoreRuntime.ioScope.launch {
                delay(15_000L)
                while (isActive && !SuitCoreRuntime.isShuttingDown) {
                    val handle = handleProvider()
                    if (handle != null && handle.isOpen) {
                        try {
                            runCheckOnce(handle)
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (ex: Exception) {
                            logger.warn("OpsEconomyAnomalyMonitor cycle error", ex)
                        }
                    }
                    delay(interval)
                }
            }
            activeJob.getAndSet(job)?.cancel()
        }
    }

    fun stop() {
        synchronized(lifecycleLock) {
            activeJob.getAndSet(null)?.cancel()
        }
    }

    fun clearDedupCache() {
        lastAlertedAtMs.clear()
    }

    suspend fun runCheckOnce(handle: DatabaseHandle): List<EconomyAnomalyAlert> {
        val now = clockNow()
        val nowMs = now.toEpochMilli()
        val detected = ArrayList<EconomyAnomalyAlert>()

        // Rule 3 (Built-in): System faucet 1h spike check (read-only).
        val faucetThreshold = DynamicParameterRegistry.snapshot()
            .longOr("ops.anomaly.faucet_hourly_threshold", DEFAULT_FAUCET_HOURLY_THRESHOLD)
            .coerceAtLeast(1L)
        try {
            detectSystemFaucetSpike(handle, now, faucetThreshold)?.let { detected.add(it) }
        } catch (ce: CancellationException) {
            throw ce
        } catch (ex: Exception) {
            logger.warn("Faucet spike check failed", ex)
        }

        // Module-contributed anomaly rules (e.g., Bazaar/Auction spikes in :suit-economy).
        val detectors = capabilities.getCapabilities<OpsAnomalyDetectorPort>()
        for (detector in detectors) {
            try {
                detected.addAll(detector.detectAnomalies(handle, now))
            } catch (ce: CancellationException) {
                throw ce
            } catch (ex: Exception) {
                logger.warn("OpsAnomalyDetectorPort '{}' failed", detector.detectorId, ex)
            }
        }

        if (detected.isEmpty()) {
            return emptyList()
        }

        val dueAlerts = selectDueAlerts(detected, nowMs)
        if (dueAlerts.isEmpty()) {
            return emptyList()
        }

        val sinks = capabilities.getCapabilities<OpsEconomyAnomalySink>()
        var anySucceeded = false
        for (sink in sinks) {
            try {
                sink.onAnomaliesDetected(dueAlerts)
                anySucceeded = true
            } catch (ce: CancellationException) {
                throw ce
            } catch (ex: Exception) {
                logger.error("OpsEconomyAnomalySink {} failed", sink.javaClass.name, ex)
            }
        }
        if (anySucceeded) {
            recordAlerted(dueAlerts, nowMs)
        }
        return dueAlerts
    }

    private fun selectDueAlerts(alerts: List<EconomyAnomalyAlert>, nowMs: Long): List<EconomyAnomalyAlert> {
        // Evict stale entries older than 2x cooldown to keep memory strictly bounded.
        val staleCutoff = nowMs - (dedupCooldownMs * 2L)
        lastAlertedAtMs.entries.removeIf { it.value < staleCutoff }

        val due = ArrayList<EconomyAnomalyAlert>(alerts.size)
        val seenThisCycle = HashSet<String>()
        for (alert in alerts) {
            if (!seenThisCycle.add(alert.alertKey)) continue
            val prev = lastAlertedAtMs[alert.alertKey]
            val elapsed = if (prev == null) Long.MAX_VALUE else (nowMs - prev)
            if (prev == null || elapsed < 0L || elapsed >= dedupCooldownMs) {
                due.add(alert)
            }
        }
        return due
    }

    private fun recordAlerted(alerts: List<EconomyAnomalyAlert>, nowMs: Long) {
        for (alert in alerts) {
            lastAlertedAtMs[alert.alertKey] = nowMs
        }
    }

    private suspend fun detectSystemFaucetSpike(
        handle: DatabaseHandle,
        now: Instant,
        threshold: Long
    ): EconomyAnomalyAlert? {
        val windowStart = now.minusSeconds(3600L)
        val (totalCoins, entryCount) = handle.readOnlyJdbc { conn ->
            conn.prepareStatement(
                """
                SELECT COALESCE(SUM(amount), 0) AS total_amount, COUNT(*) AS cnt
                FROM ops_system_faucet_ledger
                WHERE created_at >= ?
                """.trimIndent()
            ).use { st ->
                st.setTimestamp(1, Timestamp.from(windowStart))
                st.executeQuery().use { rs ->
                    if (rs.next()) rs.getLong("total_amount") to rs.getInt("cnt") else 0L to 0
                }
            }
        }
        if (totalCoins < threshold) return null
        return EconomyAnomalyAlert(
            alertKey = "FAUCET_HOURLY_SPIKE",
            ruleId = "FAUCET_HOURLY_SPIKE",
            severity = "WARN",
            summary = "시스템 Faucet 1시간 발행량 급증: ${totalCoins} 코인 (${entryCount}건, 임계=${threshold})",
            details = "최근 1시간 ops_system_faucet_ledger 합계가 임계치(${threshold})를 초과했습니다. (경보 전용 — 자동 차단 없음)"
        )
    }

    companion object {
        const val DEFAULT_CHECK_INTERVAL_MS: Long = 5L * 60L * 1000L
        const val MIN_CHECK_INTERVAL_MS: Long = 10_000L
        const val DEFAULT_DEDUP_COOLDOWN_MS: Long = 60L * 60L * 1000L
        const val DEFAULT_FAUCET_HOURLY_THRESHOLD: Long = 500_000L
    }
}
