package prd.minecraft.suit.research

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.slf4j.LoggerFactory
import prd.minecraft.suit.core.module.ResearchGate
import prd.minecraft.suit.core.persistence.SuitMetricsRegistry
import prd.minecraft.suit.database.DatabaseHandle
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Lock-free immutable snapshot cache for `:suit-research` (`INV-THR-001`, `INV-RES-001`, `AUD-21`).
 *
 * Implements [ResearchGate] so server-thread checks are strict O(1) volatile reads without DB I/O.
 * Serializes and coalesces concurrent refreshes via single-flight [Mutex] + monotonic version counters
 * so concurrent commits can never regress `UNLOCKED -> ACTIVE` and failed post-commit refreshes are
 * retained as dirty for automatic reconciliation.
 */
class ResearchSnapshotCache : ResearchGate {
    companion object {
        private val logger = LoggerFactory.getLogger(ResearchSnapshotCache::class.java)
    }

    data class Snapshot(
        val nodesByKey: Map<String, ResearchNodeRecord>,
        val unlockedKeys: Set<String>,
        val version: Long = 0L
    ) {
        companion object {
            val EMPTY = Snapshot(emptyMap(), emptySet(), 0L)
        }
    }

    private val ref = AtomicReference(Snapshot.EMPTY)
    private val refreshMutex = Mutex()
    private val publishLock = Any()
    private val requestedVersion = AtomicLong(0L)
    private val loadedVersion = AtomicLong(0L)

    fun snapshot(): Snapshot = ref.get()

    fun isDirty(): Boolean = loadedVersion.get() < requestedVersion.get()

    fun markDirty() {
        requestedVersion.incrementAndGet()
    }

    override fun isUnlocked(nodeKey: String): Boolean = nodeKey in ref.get().unlockedKeys

    override fun unlockedNodeKeys(): Set<String> = ref.get().unlockedKeys

    fun publish(nodes: List<ResearchNodeRecord>): Snapshot {
        synchronized(publishLock) {
            val nextVersion = requestedVersion.incrementAndGet()
            val next = buildSnapshot(nodes, nextVersion)
            ref.set(next)
            loadedVersion.updateAndGet { maxOf(it, nextVersion) }
            SuitMetricsRegistry.recordSnapshotRefresh("research")
            return next
        }
    }

    private fun publishLoaded(nodes: List<ResearchNodeRecord>, versionAtStart: Long): Snapshot {
        synchronized(publishLock) {
            val prev = ref.get()
            if (versionAtStart < prev.version) {
                return prev
            }
            val next = buildSnapshot(nodes, versionAtStart)
            ref.set(next)
            loadedVersion.updateAndGet { maxOf(it, versionAtStart) }
            SuitMetricsRegistry.recordSnapshotRefresh("research")
            return next
        }
    }

    private fun buildSnapshot(nodes: List<ResearchNodeRecord>, version: Long): Snapshot {
        val byKey = nodes.associateBy { it.nodeKey }
        val unlocked = nodes.asSequence()
            .filter { it.status == ResearchNodeStatus.UNLOCKED }
            .map { it.nodeKey }
            .toSet()
        return Snapshot(byKey, unlocked, version)
    }

    suspend fun refresh(handle: DatabaseHandle): Snapshot {
        val targetVersion = requestedVersion.incrementAndGet()
        return drainRefresh(handle, targetVersion)
    }

    suspend fun refreshBestEffort(handle: DatabaseHandle): Boolean {
        val targetVersion = requestedVersion.incrementAndGet()
        return try {
            drainRefresh(handle, targetVersion)
            true
        } catch (ex: CancellationException) {
            throw ex
        } catch (ex: Exception) {
            logger.warn("Best-effort ResearchSnapshotCache refresh failed; snapshot remains dirty for retry", ex)
            false
        }
    }

    suspend fun reconcileIfDirty(handle: DatabaseHandle): Boolean {
        val target = requestedVersion.get()
        if (loadedVersion.get() >= target) return false
        return try {
            drainRefresh(handle, target)
            true
        } catch (ex: CancellationException) {
            throw ex
        } catch (ex: Exception) {
            logger.warn("ResearchSnapshotCache dirty reconciliation failed; will retry", ex)
            false
        }
    }

    private suspend fun drainRefresh(handle: DatabaseHandle, minTargetVersion: Long): Snapshot =
        refreshMutex.withLock {
            var latest = ref.get()
            while (loadedVersion.get() < maxOf(minTargetVersion, requestedVersion.get())) {
                val versionAtStart = requestedVersion.get()
                val nodes = ResearchService(handle).listNodes()
                latest = publishLoaded(nodes, versionAtStart)
            }
            latest
        }

    fun reset() {
        synchronized(publishLock) {
            val nextVersion = requestedVersion.incrementAndGet()
            ref.set(Snapshot.EMPTY.copy(version = nextVersion))
            loadedVersion.updateAndGet { maxOf(it, nextVersion) }
        }
    }
}
