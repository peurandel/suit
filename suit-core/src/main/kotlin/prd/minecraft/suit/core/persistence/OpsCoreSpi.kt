package prd.minecraft.suit.core.persistence

import prd.minecraft.suit.core.SuitCoreRuntime
import prd.minecraft.suit.core.module.getCapability
import prd.minecraft.suit.database.DatabaseHandle
import java.time.Duration
import java.util.UUID

/**
 * Lock-free domain circuit breaker gate SPI (`ADR-021` `REQ-OPS-003`).
 * Implemented by `:suit-ops`; when `:suit-ops` is not installed, defaults to closed (allowed).
 */
interface OpsCircuitBreakerGate {
    fun isTripped(gateKey: String): Boolean
    fun reasonOf(gateKey: String): String?

    companion object {
        const val GATE_BAZAAR_TRADING = "BAZAAR_TRADING"
        const val GATE_VESSEL_WARP = "VESSEL_WARP"
        const val GATE_ARMORY_COMMIT = "ARMORY_COMMIT"
        const val GATE_QUEST_PUBLISH = "QUEST_PUBLISH"
        const val GATE_STORAGE_WITHDRAW = "STORAGE_WITHDRAW"
        const val GATE_EVENT_SCHEDULER = "EVENT_SCHEDULER"

        val ALL_GATES: List<String> = listOf(
            GATE_BAZAAR_TRADING,
            GATE_VESSEL_WARP,
            GATE_ARMORY_COMMIT,
            GATE_QUEST_PUBLISH,
            GATE_STORAGE_WITHDRAW,
            GATE_EVENT_SCHEDULER
        )

        fun isTrippedGlobal(gateKey: String): Boolean =
            SuitCoreRuntime.capabilities.getCapability<OpsCircuitBreakerGate>()?.isTripped(gateKey) == true

        fun reasonGlobal(gateKey: String): String? =
            SuitCoreRuntime.capabilities.getCapability<OpsCircuitBreakerGate>()?.reasonOf(gateKey)
    }
}

/**
 * Optional manual stale-resolution SPI registered by domain modules (`bazaar`, `suits`, `armory`, `storage`)
 * so `:suit-ops` can manually confirm `DELIVERED` or reopen `AVAILABLE` with audit reason (`INV-CNC-005`).
 */
interface StaleDeliveryAdminPort {
    val domainName: String

    suspend fun resolveStale(
        handle: DatabaseHandle,
        recordId: String,
        action: StaleResolutionAction,
        actorUuid: UUID?,
        reason: String,
        minAgeMinutes: Long
    ): StaleResolutionOutcome
}

data class StaleResolutionOutcome(
    val success: Boolean,
    val message: String
)

/**
 * Modular remote control-plane SPI implemented by `:suit-ops` (`ADR-021`).
 * Initially consumed only by in-game `/ops` and `:suit-discord` (zero public HTTP port exposed).
 */
interface OpsControlPlanePort {
    suspend fun getHealthSummary(): Map<String, String>

    fun listCircuitBreakers(): Map<String, Pair<Boolean, String>>

    suspend fun setCircuitBreaker(
        actorUuid: UUID,
        gateKey: String,
        tripped: Boolean,
        reason: String
    ): Pair<Boolean, String>

    suspend fun issueSanction(
        actorUuid: UUID,
        targetUuid: UUID,
        sanctionType: String,
        duration: Duration?,
        reason: String,
        evidenceRef: String? = null
    ): Pair<Boolean, String>

    suspend fun revokeSanction(
        actorUuid: UUID,
        sanctionId: UUID,
        reason: String
    ): Pair<Boolean, String>

    suspend fun listStaleDeliveries(thresholdMinutes: Long): List<StaleDeliveryEntry>

    suspend fun resolveStaleDelivery(
        actorUuid: UUID,
        domain: String,
        recordId: String,
        action: StaleResolutionAction,
        reason: String,
        minAgeMinutes: Long
    ): StaleResolutionOutcome
}
