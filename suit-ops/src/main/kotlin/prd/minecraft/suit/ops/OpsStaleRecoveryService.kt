package prd.minecraft.suit.ops

import org.slf4j.LoggerFactory
import prd.minecraft.suit.core.SuitCoreRuntime
import prd.minecraft.suit.core.authz.AuthzSubject
import prd.minecraft.suit.core.authz.SuitAuthzEngine
import prd.minecraft.suit.core.module.CapabilityRegistry
import prd.minecraft.suit.core.module.getCapabilities
import prd.minecraft.suit.core.persistence.StaleDeliveryAdminPort
import prd.minecraft.suit.core.persistence.StaleDeliveryAuditor
import prd.minecraft.suit.core.persistence.StaleDeliveryEntry
import prd.minecraft.suit.core.persistence.StaleResolutionAction
import prd.minecraft.suit.core.persistence.StaleResolutionOutcome
import prd.minecraft.suit.database.DatabaseHandle
import java.util.UUID

/**
 * Unified 4-domain stale `DELIVERING` inspection and manual operator resolution (`REQ-OPS-002`, `INV-CNC-005`).
 *
 * Strictly requires `server:global#staff_admin`, a non-blank audit reason, and NEVER auto-reissues items.
 */
class OpsStaleRecoveryService(
    private val capabilities: CapabilityRegistry = SuitCoreRuntime.capabilities
) {
    private val logger = LoggerFactory.getLogger(OpsStaleRecoveryService::class.java)

    suspend fun listAllStaleDeliveries(
        handle: DatabaseHandle,
        thresholdMinutes: Long
    ): List<StaleDeliveryEntry> {
        val auditors = capabilities.getCapabilities<StaleDeliveryAuditor>()
        val results = ArrayList<StaleDeliveryEntry>()
        for (auditor in auditors) {
            results.addAll(auditor.findStaleDeliveries(handle, thresholdMinutes))
        }
        return results
    }

    suspend fun resolveStaleDelivery(
        handle: DatabaseHandle,
        actorUuid: UUID?,
        domain: String,
        recordId: String,
        action: StaleResolutionAction,
        rawReason: String,
        minAgeMinutes: Long,
        bypassAuthCheckForConsole: Boolean = false
    ): StaleResolutionOutcome {
        if (!bypassAuthCheckForConsole && (actorUuid == null || !SuitAuthzEngine.check(AuthzSubject.user(actorUuid), "server", "global", "staff_admin"))) {
            return StaleResolutionOutcome(false, "Stale DELIVERING 수동 복구는 staff_admin 이상만 가능합니다 (INV-OPS-001).")
        }
        val reason = rawReason.trim()
        if (reason.isEmpty() || reason.length > 255) {
            return StaleResolutionOutcome(false, "수동 복구 사유를 1~255자로 입력해야 합니다 (INV-CNC-005).")
        }
        val port = capabilities.getCapabilities<StaleDeliveryAdminPort>()
            .firstOrNull { it.domainName.equals(domain.trim(), ignoreCase = true) }
            ?: return StaleResolutionOutcome(false, "도메인 '$domain'의 수동 복구 어댑터가 등록되어 있지 않습니다.")

        val outcome = port.resolveStale(handle, recordId.trim(), action, actorUuid, reason, minAgeMinutes)
        logger.info(
            "Manual stale DELIVERING resolution: domain={} recordId={} action={} actor={} success={} reason='{}'",
            port.domainName,
            recordId,
            action,
            actorUuid,
            outcome.success,
            reason
        )
        return outcome
    }
}
