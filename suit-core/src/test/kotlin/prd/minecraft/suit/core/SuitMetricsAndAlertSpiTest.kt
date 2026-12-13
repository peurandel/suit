package prd.minecraft.suit.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import prd.minecraft.suit.core.module.registerCapability
import prd.minecraft.suit.core.persistence.StaleDeliveryAlertSink
import prd.minecraft.suit.core.persistence.StaleDeliveryAuditor
import prd.minecraft.suit.core.persistence.StaleDeliveryEntry
import prd.minecraft.suit.core.persistence.StaleDeliveryMonitor
import prd.minecraft.suit.core.persistence.SuitMetricsRegistry
import prd.minecraft.suit.core.persistence.SuitMetricsSink
import prd.minecraft.suit.core.persistence.SuitMetricsSnapshot
import prd.minecraft.suit.database.DatabaseConfig
import prd.minecraft.suit.database.DatabaseHandle
import prd.minecraft.suit.database.DatabaseManager
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * Verifies `ADR-020` M2 minimal SRE hooks:
 * 1. [SuitMetricsRegistry] / [SuitMetricsSink] (HikariCP pool, ioScope depth, snapshot refreshes, stale counts)
 * 2. [StaleDeliveryAlertSink] external alert webhook SPI with exception isolation & CancellationException propagation
 */
class SuitMetricsAndAlertSpiTest {

    @Test
    fun `ADR-020 M2 SuitMetricsRegistry tracks counters, ioScope jobs, and isolates failing sinks`() = runBlocking {
        SuitMetricsRegistry.resetForTest()
        SuitCoreRuntime.capabilities.clear()

        val observedRefreshes = CopyOnWriteArrayList<Pair<String, Long>>()
        val observedStale = CopyOnWriteArrayList<Pair<String, Int>>()
        val observedSamples = CopyOnWriteArrayList<SuitMetricsSnapshot>()

        // Register a failing sink BEFORE a healthy sink to prove exception isolation
        SuitCoreRuntime.capabilities.registerCapability<SuitMetricsSink>(object : SuitMetricsSink {
            override fun onSnapshotRefresh(domain: String, totalCount: Long) {
                throw IllegalStateException("simulated metrics exporter failure")
            }

            override fun onStaleAudit(domain: String, staleCount: Int) {
                throw IllegalStateException("simulated stale metric failure")
            }

            override fun onMetricsSampled(snapshot: SuitMetricsSnapshot) {
                throw IllegalStateException("simulated sample failure")
            }
        })
        SuitCoreRuntime.capabilities.registerCapability<SuitMetricsSink>(object : SuitMetricsSink {
            override fun onSnapshotRefresh(domain: String, totalCount: Long) {
                observedRefreshes += domain to totalCount
            }

            override fun onStaleAudit(domain: String, staleCount: Int) {
                observedStale += domain to staleCount
            }

            override fun onMetricsSampled(snapshot: SuitMetricsSnapshot) {
                observedSamples += snapshot
            }
        })

        try {
            assertEquals(1L, SuitMetricsRegistry.recordSnapshotRefresh("social"))
            assertEquals(2L, SuitMetricsRegistry.recordSnapshotRefresh("social"))
            assertEquals(1L, SuitMetricsRegistry.recordSnapshotRefresh("zone"))
            SuitMetricsRegistry.recordStaleAudit("economy", 3)
            SuitMetricsRegistry.recordStaleAudit("exosuit", -5) // clamped to 0

            val gate = CompletableDeferred<Unit>()
            val bgJob = SuitCoreRuntime.ioScope.launch { gate.await() }
            try {
                val snap = SuitMetricsRegistry.sample()
                assertTrue(snap.ioScopeActiveJobs >= 1, "Expected at least 1 active ioScope job")
                assertEquals(2L, snap.snapshotRefreshesByDomain["social"])
                assertEquals(1L, snap.snapshotRefreshesByDomain["zone"])
                assertEquals(3, snap.staleDeliveryCountsByDomain["economy"])
                assertEquals(0, snap.staleDeliveryCountsByDomain["exosuit"])
                if (!DatabaseManager.isReady) {
                    assertNull(snap.dbPool)
                }
            } finally {
                gate.complete(Unit)
                bgJob.join()
            }

            assertEquals(listOf("social" to 1L, "social" to 2L, "zone" to 1L), observedRefreshes)
            assertEquals(listOf("economy" to 3, "exosuit" to 0), observedStale)
            assertEquals(1, observedSamples.size)
        } finally {
            SuitCoreRuntime.capabilities.clear()
            SuitMetricsRegistry.resetForTest()
        }
    }

    @Test
    fun `ADR-020 M2 StaleDeliveryMonitor invokes alert webhook SPI, records pool metrics, and isolates failing sinks`() { runBlocking {
        val cfg = DatabaseConfig.fromTestEnv()
        assumeTrue(cfg != null, "SUIT_TEST_DB_* is not set; skipping PostgreSQL integration test (unverified)")
        val db = DatabaseHandle.connect(cfg!!, runMigrations = false)
        SuitMetricsRegistry.resetForTest()
        SuitCoreRuntime.capabilities.clear()

        val previousHandle = DatabaseManager.handleOrNull()
        DatabaseManager.publishHandle(db)

        val alerted = CopyOnWriteArrayList<Triple<String, Long, List<StaleDeliveryEntry>>>()
        val healthySinkCalls = AtomicInteger(0)

        SuitCoreRuntime.capabilities.registerCapability<StaleDeliveryAuditor>(object : StaleDeliveryAuditor {
            override val domainName: String = "test_empty"
            override suspend fun findStaleDeliveries(handle: DatabaseHandle, staleThresholdMinutes: Long): List<StaleDeliveryEntry> =
                emptyList()
        })
        SuitCoreRuntime.capabilities.registerCapability<StaleDeliveryAuditor>(object : StaleDeliveryAuditor {
            override val domainName: String = "test_stuck"
            override suspend fun findStaleDeliveries(handle: DatabaseHandle, staleThresholdMinutes: Long): List<StaleDeliveryEntry> =
                listOf(StaleDeliveryEntry("test_stuck", "row#42 stuck"))
        })
        // Failing alert sink must NOT prevent healthy sink from running
        SuitCoreRuntime.capabilities.registerCapability<StaleDeliveryAlertSink>(object : StaleDeliveryAlertSink {
            override suspend fun onStaleDeliveriesDetected(
                domain: String,
                thresholdMinutes: Long,
                entries: List<StaleDeliveryEntry>
            ) {
                throw RuntimeException("simulated webhook 503")
            }
        })
        SuitCoreRuntime.capabilities.registerCapability<StaleDeliveryAlertSink>(object : StaleDeliveryAlertSink {
            override suspend fun onStaleDeliveriesDetected(
                domain: String,
                thresholdMinutes: Long,
                entries: List<StaleDeliveryEntry>
            ) {
                healthySinkCalls.incrementAndGet()
                alerted += Triple(domain, thresholdMinutes, entries)
            }
        })

        try {
            val found = StaleDeliveryMonitor.runCheckOnce(staleThresholdMinutes = 15L)
            assertEquals(1, found.size)
            assertEquals(1, healthySinkCalls.get(), "Empty domain must not trigger alerts; stuck domain must alert once")
            assertEquals("test_stuck", alerted[0].first)
            assertEquals(15L, alerted[0].second)
            assertEquals("row#42 stuck", alerted[0].third.single().summary)

            val snap = SuitMetricsRegistry.sample()
            val pool = snap.dbPool
            assertTrue(pool != null && pool.maxPoolSize > 0, "Connected DB must report HikariCP pool metrics")
            assertEquals(0, snap.staleDeliveryCountsByDomain["test_empty"])
            assertEquals(1, snap.staleDeliveryCountsByDomain["test_stuck"])

            // CancellationException from alert sink MUST propagate (structured concurrency)
            SuitCoreRuntime.capabilities.registerCapability<StaleDeliveryAlertSink>(object : StaleDeliveryAlertSink {
                override suspend fun onStaleDeliveriesDetected(
                    domain: String,
                    thresholdMinutes: Long,
                    entries: List<StaleDeliveryEntry>
                ) {
                    throw CancellationException("cancelled")
                }
            })
            assertThrows(CancellationException::class.java) {
                runBlocking { StaleDeliveryMonitor.runCheckOnce(staleThresholdMinutes = 15L) }
            }
        } finally {
            SuitCoreRuntime.capabilities.clear()
            SuitMetricsRegistry.resetForTest()
            if (previousHandle != null && previousHandle.isOpen) {
                DatabaseManager.publishHandle(previousHandle)
            } else {
                DatabaseManager.shutdown()
            }
            db.close()
        }
    } }

    @Test
    fun `A-08 SuitJdbcSupport classifies 40P01 deadlock and 57014 query canceled across cause and nextException chains`() {
        val deadlock = java.sql.SQLException("deadlock detected", "40P01")
        val wrappedDeadlock = RuntimeException("outer", IllegalStateException("mid", deadlock))
        assertTrue(prd.minecraft.suit.database.isPostgresDeadlock(deadlock))
        assertTrue(prd.minecraft.suit.database.isPostgresDeadlock(wrappedDeadlock))
        assertTrue(!prd.minecraft.suit.database.isPostgresQueryCanceled(deadlock))

        val timeout = java.sql.SQLException("canceling statement due to statement timeout", "57014")
        val batch = java.sql.SQLException("batch error", "00000").apply { setNextException(timeout) }
        assertTrue(prd.minecraft.suit.database.isPostgresQueryCanceled(timeout))
        assertTrue(prd.minecraft.suit.database.isPostgresQueryCanceled(batch))
        assertTrue(!prd.minecraft.suit.database.isPostgresDeadlock(timeout))

        val unique = java.sql.SQLException("duplicate key", "23505")
        assertTrue(prd.minecraft.suit.database.isPostgresUniqueViolation(unique))
        assertTrue(!prd.minecraft.suit.database.isPostgresDeadlock(unique))
    }

    @Test
    fun `A-08 SuitMetricsRegistry counts slow queries, deadlocks, timeouts and throttles DbHealthAlertSink per kind`() {
        SuitMetricsRegistry.resetForTest()
        SuitCoreRuntime.capabilities.clear()
        val observed = CopyOnWriteArrayList<Triple<prd.minecraft.suit.core.persistence.DbHealthEventKind, String, Long>>()
        val failingSink = prd.minecraft.suit.core.persistence.DbHealthAlertSink { _, _, _, _, _ ->
            throw IllegalStateException("simulated alert sink error")
        }
        val healthySink = prd.minecraft.suit.core.persistence.DbHealthAlertSink { kind, op, _, total, _ ->
            observed += Triple(kind, op, total)
        }
        SuitMetricsRegistry.registerDbHealthAlertSink(failingSink)
        SuitMetricsRegistry.registerDbHealthAlertSink(healthySink)
        try {
            // First slow query at t=0 fires immediately; subsequent hits within 60s increment counter but suppress alert.
            assertEquals(1L, SuitMetricsRegistry.recordSlowQuery("dbQuery", elapsedMs = 750L, thresholdMs = 500L, nowMs = 0L))
            assertEquals(2L, SuitMetricsRegistry.recordSlowQuery("dbQuery", elapsedMs = 900L, thresholdMs = 500L, nowMs = 59_999L))
            assertEquals(1, observed.size)

            // Independent cooldown for deadlock and timeout fires even while slow query is cooled down.
            assertEquals(1L, SuitMetricsRegistry.recordDbDeadlock("dbQuery", elapsedMs = 45L, detail = "40P01", nowMs = 1_000L))
            assertEquals(2L, SuitMetricsRegistry.recordDbDeadlock("dbQuery", elapsedMs = 50L, detail = "40P01", nowMs = 50_000L))
            assertEquals(1L, SuitMetricsRegistry.recordDbTimeout("readOnlyJdbc", elapsedMs = 25_001L, detail = "57014", nowMs = 2_000L))
            assertEquals(3, observed.size)

            // After full 60s window, slow query alerts again with updated total count.
            assertEquals(3L, SuitMetricsRegistry.recordSlowQuery("readOnlyRepeatableReadJdbc", elapsedMs = 620L, thresholdMs = 500L, nowMs = 60_000L))
            assertEquals(4, observed.size)
            assertEquals(Triple(prd.minecraft.suit.core.persistence.DbHealthEventKind.SLOW_QUERY, "readOnlyRepeatableReadJdbc", 3L), observed[3])

            val snap = SuitMetricsRegistry.sample()
            assertEquals(3L, snap.dbSlowQueriesTotal)
            assertEquals(2L, snap.dbDeadlocksTotal)
            assertEquals(1L, snap.dbTimeoutsTotal)

            // CancellationException from DbHealthAlertSink propagates without being swallowed.
            val cancellingSink = prd.minecraft.suit.core.persistence.DbHealthAlertSink { _, _, _, _, _ ->
                throw CancellationException("cancel alert")
            }
            SuitMetricsRegistry.registerDbHealthAlertSink(cancellingSink)
            assertThrows(CancellationException::class.java) {
                SuitMetricsRegistry.recordDbTimeout("dbQuery", elapsedMs = 25_100L, nowMs = 62_000L)
            }

            // A-10 prep: StaleDeliveryEntry keeps 2-arg compatibility while exposing optional metadata.
            val legacy = StaleDeliveryEntry("bazaar", "row#1")
            assertNull(legacy.recordKey)
            assertNull(legacy.reservedAt)
            val now = java.time.Instant.parse("2026-12-08T00:00:00Z")
            val enriched = StaleDeliveryEntry("bazaar", "row#2", recordKey = "settlement:2", reservedAt = now)
            assertEquals("settlement:2", enriched.recordKey)
            assertEquals(now, enriched.reservedAt)
        } finally {
            SuitMetricsRegistry.unregisterDbHealthAlertSink(failingSink)
            SuitMetricsRegistry.unregisterDbHealthAlertSink(healthySink)
            SuitCoreRuntime.capabilities.clear()
            SuitMetricsRegistry.resetForTest()
        }
    }
}
