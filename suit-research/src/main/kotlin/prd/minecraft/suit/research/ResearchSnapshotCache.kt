package prd.minecraft.suit.research

import prd.minecraft.suit.core.module.ResearchGate
import prd.minecraft.suit.core.persistence.SuitMetricsRegistry
import prd.minecraft.suit.database.DatabaseHandle
import java.util.concurrent.atomic.AtomicReference

/**
 * Lock-free immutable snapshot cache for `:suit-research` (`INV-THR-001`, `INV-RES-001`).
 *
 * Implements [ResearchGate] so server-thread checks are strict O(1) volatile reads without DB I/O.
 */
class ResearchSnapshotCache : ResearchGate {

    data class Snapshot(
        val nodesByKey: Map<String, ResearchNodeRecord>,
        val unlockedKeys: Set<String>
    ) {
        companion object {
            val EMPTY = Snapshot(emptyMap(), emptySet())
        }
    }

    private val ref = AtomicReference(Snapshot.EMPTY)

    fun snapshot(): Snapshot = ref.get()

    override fun isUnlocked(nodeKey: String): Boolean = nodeKey in ref.get().unlockedKeys

    override fun unlockedNodeKeys(): Set<String> = ref.get().unlockedKeys

    fun publish(nodes: List<ResearchNodeRecord>): Snapshot {
        val byKey = nodes.associateBy { it.nodeKey }
        val unlocked = nodes.asSequence()
            .filter { it.status == ResearchNodeStatus.UNLOCKED }
            .map { it.nodeKey }
            .toSet()
        val next = Snapshot(byKey, unlocked)
        ref.set(next)
        SuitMetricsRegistry.recordSnapshotRefresh("research")
        return next
    }

    suspend fun refresh(handle: DatabaseHandle): Snapshot {
        val nodes = ResearchService(handle).listNodes()
        return publish(nodes)
    }

    fun reset() {
        ref.set(Snapshot.EMPTY)
    }
}
