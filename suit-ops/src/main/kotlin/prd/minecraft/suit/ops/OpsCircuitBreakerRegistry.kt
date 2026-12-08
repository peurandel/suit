package prd.minecraft.suit.ops

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.slf4j.LoggerFactory
import prd.minecraft.suit.core.authz.AuthzSubject
import prd.minecraft.suit.core.authz.SuitAuthzEngine
import prd.minecraft.suit.core.economy.SuitEconomyApi
import prd.minecraft.suit.core.persistence.OpsCircuitBreakerGate
import prd.minecraft.suit.core.persistence.SuitMetricsRegistry
import prd.minecraft.suit.database.DatabaseHandle
import prd.minecraft.suit.database.jdbcConnection
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Lock-free 6-domain circuit breaker registry backed by `ops_circuit_breakers` (`REQ-OPS-003`, `INV-OPS-001`).
 */
class OpsCircuitBreakerRegistry : OpsCircuitBreakerGate {
    private val statesRef = AtomicReference<Map<String, CircuitBreakerState>>(defaultClosedMap())
    private val refreshMutex = Mutex()
    private val requestedVersion = AtomicLong(0L)
    private val loadedVersion = AtomicLong(0L)

    override fun isTripped(gateKey: String): Boolean =
        statesRef.get()[gateKey.uppercase()]?.isTripped == true

    override fun reasonOf(gateKey: String): String? =
        statesRef.get()[gateKey.uppercase()]?.takeIf { it.isTripped }?.reason

    fun snapshot(): Map<String, CircuitBreakerState> = statesRef.get()

    fun isDirty(): Boolean = loadedVersion.get() < requestedVersion.get()

    fun markDirty() {
        requestedVersion.incrementAndGet()
    }

    fun resetForTest() {
        statesRef.set(defaultClosedMap())
        val v = requestedVersion.incrementAndGet()
        loadedVersion.updateAndGet { maxOf(it, v) }
    }

    suspend fun preloadFromDatabase(db: DatabaseHandle): Map<String, CircuitBreakerState> {
        val targetVersion = requestedVersion.incrementAndGet()
        return refreshMutex.withLock {
            var latest = statesRef.get()
            while (loadedVersion.get() < maxOf(targetVersion, requestedVersion.get())) {
                val versionAtStart = requestedVersion.get()
                latest = loadStatesFromDatabase(db)
                statesRef.set(latest)
                loadedVersion.updateAndGet { maxOf(it, versionAtStart) }
                SuitMetricsRegistry.recordSnapshotRefresh("ops_circuit_breakers")
            }
            latest
        }
    }

    suspend fun reconcileIfDirty(db: DatabaseHandle): Boolean {
        if (!isDirty()) return false
        return try {
            preloadFromDatabase(db)
            true
        } catch (ce: CancellationException) {
            markDirty()
            throw ce
        } catch (ex: Exception) {
            markDirty()
            logger.warn("OpsCircuitBreakerRegistry refresh failed; kept dirty for periodic reconciliation", ex)
            false
        }
    }

    private suspend fun loadStatesFromDatabase(db: DatabaseHandle): Map<String, CircuitBreakerState> =
        db.readOnlyJdbc { conn ->
            val map = LinkedHashMap<String, CircuitBreakerState>(defaultClosedMap())
            conn.prepareStatement(
                "SELECT gate_key, is_tripped, reason, updated_by, updated_at FROM ops_circuit_breakers"
            ).use { st ->
                st.executeQuery().use { rs ->
                    while (rs.next()) {
                        val key = rs.getString("gate_key").uppercase()
                        map[key] = CircuitBreakerState(
                            gateKey = key,
                            isTripped = rs.getBoolean("is_tripped"),
                            reason = rs.getString("reason"),
                            updatedBy = rs.getObject("updated_by") as UUID?,
                            updatedAt = rs.getTimestamp("updated_at")?.toInstant()
                        )
                    }
                }
            }
            map.toMap()
        }

    private suspend fun isStaffAdminFresh(db: DatabaseHandle, actorUuid: UUID): Boolean {
        val latestSeq = db.readOnlyJdbc { conn ->
            conn.prepareStatement("SELECT COALESCE(MAX(zookie_seq), 0) FROM authz_changelog").use { st ->
                st.executeQuery().use { rs -> if (rs.next()) rs.getLong(1) else 0L }
            }
        }
        val cur = SuitAuthzEngine.snapshotCache.snapshot()
        val snap = if (cur.zookie.seq < latestSeq || SuitAuthzEngine.snapshotCache.isDirty()) {
            SuitAuthzEngine.snapshotCache.refreshFromDatabase(db)
        } else {
            cur
        }
        return snap.check(AuthzSubject.user(actorUuid), "server", "global", "staff_admin", SuitAuthzEngine.registry)
    }

    suspend fun setGate(
        db: DatabaseHandle,
        actorUuid: UUID?,
        rawGateKey: String,
        tripped: Boolean,
        rawReason: String,
        bypassAuthCheckForConsole: Boolean = false
    ): OpsActionResult<CircuitBreakerState> {
        val gateKey = rawGateKey.trim().uppercase()
        if (gateKey !in OpsCircuitBreakerGate.ALL_GATES) {
            return OpsActionResult.fail("알 수 없는 서킷 브레이커 키: $gateKey (허용: ${OpsCircuitBreakerGate.ALL_GATES.joinToString()})")
        }
        if (!bypassAuthCheckForConsole && (actorUuid == null || !isStaffAdminFresh(db, actorUuid))) {
            return OpsActionResult.fail("서킷 브레이커 제어는 staff_admin 이상만 가능합니다 (INV-OPS-001).")
        }
        val reason = rawReason.trim().take(255)
        if (tripped && reason.isEmpty()) {
            return OpsActionResult.fail("서킷 브레이커 동결 시 사유를 반드시 입력해야 합니다.")
        }

        db.dbQuery {
            val jdbc = jdbcConnection()
            if (actorUuid != null) SuitEconomyApi.ensureUserRow(jdbc, actorUuid)
            jdbc.prepareStatement(
                """
                INSERT INTO ops_circuit_breakers (gate_key, is_tripped, reason, updated_by, updated_at)
                VALUES (?, ?, ?, ?, NOW())
                ON CONFLICT (gate_key) DO UPDATE SET
                    is_tripped = EXCLUDED.is_tripped,
                    reason = EXCLUDED.reason,
                    updated_by = EXCLUDED.updated_by,
                    updated_at = NOW()
                """.trimIndent()
            ).use { st ->
                st.setString(1, gateKey)
                st.setBoolean(2, tripped)
                st.setString(3, if (tripped) reason else "")
                st.setObject(4, actorUuid)
                st.executeUpdate()
            }
        }
        val refreshed = try {
            preloadFromDatabase(db)
        } catch (ce: CancellationException) {
            markDirty()
            throw ce
        } catch (ex: Exception) {
            markDirty()
            logger.warn("OpsCircuitBreakerRegistry post-commit refresh failed for '{}'; marked dirty for periodic reconciliation", gateKey, ex)
            throw ex
        }
        val state = refreshed.getValue(gateKey)
        val label = if (tripped) "동결(TRIPPED)" else "해제(CLOSED)"
        return OpsActionResult.ok("서킷 브레이커 '$gateKey' -> $label", state)
    }

    companion object {
        private val logger = LoggerFactory.getLogger(OpsCircuitBreakerRegistry::class.java)

        private fun defaultClosedMap(): Map<String, CircuitBreakerState> =
            OpsCircuitBreakerGate.ALL_GATES.associateWith {
                CircuitBreakerState(it, isTripped = false, reason = "", updatedBy = null, updatedAt = null)
            }
    }
}
