package prd.minecraft.suit.core.module

import prd.minecraft.suit.core.SuitCoreRuntime

/**
 * Lock-free server-thread Research Gate SPI (`ADR-017`, `ADR-018`, `ADR-020` M3, `INV-RES-001`).
 *
 * Implemented and registered via [CapabilityRegistry] by `:suit-research`.
 * When `:suit-research` is not installed, [SuitResearchApi.isUnlocked] defaults to `true` (`UNLOCKED`)
 * so downstream modules remain fully operational (`INV-MOD-001`).
 */
interface ResearchGate {
    fun isUnlocked(nodeKey: String): Boolean
    fun unlockedNodeKeys(): Set<String>
}

object SuitResearchApi {
    /**
     * O(1) lock-free check whether [nodeKey] is unlocked for the active season.
     * Defaults to `true` (`UNLOCKED`) when `:suit-research` is absent (`INV-MOD-001`).
     */
    fun isUnlocked(
        nodeKey: String,
        capabilities: CapabilityRegistry = SuitCoreRuntime.capabilities
    ): Boolean {
        val gate = capabilities.getCapability<ResearchGate>() ?: return true
        return gate.isUnlocked(nodeKey)
    }
}
