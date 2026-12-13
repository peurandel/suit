package prd.minecraft.suit.storage

import net.minecraft.server.level.ServerPlayer
import prd.minecraft.suit.core.module.CapabilityRegistry
import prd.minecraft.suit.core.module.registerCapability
import prd.minecraft.suit.core.persistence.OpsAuditContributorPort
import prd.minecraft.suit.core.persistence.OpsAuditSection
import prd.minecraft.suit.core.persistence.UnifiedClaimPort
import prd.minecraft.suit.core.persistence.UnifiedClaimSummary
import prd.minecraft.suit.database.DatabaseHandle
import java.sql.Timestamp
import java.time.Instant
import java.util.UUID

/**
 * Registers `:suit-storage` cross-module capability bridges (`ADR-027`, `INV-CLM-001`, `INV-STR-001`).
 */
internal fun registerStorageCrossModuleBridges(capabilities: CapabilityRegistry) {
    capabilities.registerCapability<UnifiedClaimPort>(object : UnifiedClaimPort {
        override val domainId: String = "cargo"
        override val displayName: String = "모선 카고 수령함"
        override val order: Int = 30

        override suspend fun summarize(handle: DatabaseHandle, playerUuid: UUID): UnifiedClaimSummary {
            val (availCnt, staleCnt) = handle.readOnlyJdbc { conn ->
                conn.prepareStatement(
                    """
                    SELECT
                        COUNT(*) FILTER (WHERE status = 'AVAILABLE') AS avail_cnt,
                        COUNT(*) FILTER (WHERE status = 'DELIVERING') AS stale_cnt
                    FROM storage_deliveries
                    WHERE actor_uuid = ?
                    """.trimIndent()
                ).use { st ->
                    st.setObject(1, playerUuid)
                    st.executeQuery().use { rs ->
                        if (rs.next()) rs.getInt("avail_cnt") to rs.getInt("stale_cnt") else 0 to 0
                    }
                }
            }
            return UnifiedClaimSummary(
                domainId = domainId,
                displayName = displayName,
                availableItemCount = availCnt,
                availableCoinAmount = 0L,
                staleDeliveringCount = staleCnt
            )
        }

        override fun triggerClaim(player: ServerPlayer, onComplete: () -> Unit) {
            StorageDeliveryClaimer.triggerClaimAll(player, onComplete)
        }
    })

    capabilities.registerCapability<OpsAuditContributorPort>(object : OpsAuditContributorPort {
        override val domainId: String = "storage"
        override val order: Int = 20

        override suspend fun collectPlayerAudit(handle: DatabaseHandle, targetUuid: UUID, since: Instant): OpsAuditSection {
            val lines = handle.readOnlyJdbc { conn ->
                val out = ArrayList<String>()
                conn.prepareStatement(
                    """
                    SELECT COUNT(*) AS cnt, COALESCE(SUM(max_slots), 0) AS slots
                    FROM storage_containers
                    WHERE owner_type = 'PLAYER' AND owner_id = ?
                    """.trimIndent()
                ).use { st ->
                    st.setObject(1, targetUuid)
                    st.executeQuery().use { rs ->
                        if (rs.next()) {
                            out.add("개인 스토리지 컨테이너: ${rs.getInt("cnt")}개 (총 ${rs.getInt("slots")}슬롯)")
                        }
                    }
                }
                conn.prepareStatement(
                    """
                    SELECT action_type, reason, created_at
                    FROM storage_sanction_audit
                    WHERE (target_uuid = ? OR actor_uuid = ?) AND created_at >= ?
                    ORDER BY created_at DESC
                    LIMIT 8
                    """.trimIndent()
                ).use { st ->
                    st.setObject(1, targetUuid)
                    st.setObject(2, targetUuid)
                    st.setTimestamp(3, Timestamp.from(since))
                    st.executeQuery().use { rs ->
                        while (rs.next()) {
                            out.add(
                                " - [${rs.getTimestamp("created_at").toInstant()}] ${rs.getString("action_type")}: ${rs.getString("reason").take(80)}"
                            )
                        }
                    }
                }
                out
            }
            return OpsAuditSection(domainId = domainId, title = "모선 카고 · 스토리지 감사", lines = lines)
        }
    })
}
