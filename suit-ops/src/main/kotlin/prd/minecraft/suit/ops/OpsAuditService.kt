package prd.minecraft.suit.ops

import kotlinx.coroutines.CancellationException
import org.slf4j.LoggerFactory
import prd.minecraft.suit.core.SuitCoreRuntime
import prd.minecraft.suit.core.module.CapabilityRegistry
import prd.minecraft.suit.core.module.getCapabilities
import prd.minecraft.suit.core.persistence.OpsAuditContributorPort
import prd.minecraft.suit.core.persistence.OpsAuditSection
import prd.minecraft.suit.database.DatabaseHandle
import java.time.Instant
import java.util.UUID

data class OpsPlayerAuditReport(
    val targetUuid: UUID,
    val username: String?,
    val balance: Long,
    val days: Int,
    val sections: List<OpsAuditSection>
) {
    fun formatLines(): List<String> = buildList {
        val nameLabel = username ?: "(미가입/미접속)"
        add("[Ops Audit] 대상=$nameLabel ($targetUuid) | 최근 ${days}일 | 현재 잔고=${balance} 코인")
        for (sec in sections) {
            add("  [${sec.title}]")
            if (sec.lines.isEmpty()) {
                add("    - 이력 없음")
            } else {
                for (line in sec.lines) {
                    add("    - $line")
                }
            }
        }
    }
}

/**
 * Read-only player ledger audit aggregator for `/ops audit <player> [days]` (`ADR-027`).
 * Queries `users` + `ops_sanctions` and collects domain summaries via [OpsAuditContributorPort].
 */
class OpsAuditService(
    private val db: DatabaseHandle,
    private val capabilities: CapabilityRegistry = SuitCoreRuntime.capabilities
) {
    private val logger = LoggerFactory.getLogger(OpsAuditService::class.java)

    suspend fun resolveTargetUuidByNameOrUuid(rawTarget: String): UUID? {
        val trimmed = rawTarget.trim()
        if (trimmed.isEmpty()) return null
        runCatching { UUID.fromString(trimmed) }.getOrNull()?.let { return it }
        return db.readOnlyJdbc { conn ->
            conn.prepareStatement(
                """
                SELECT uuid
                FROM users
                WHERE LOWER(username) = LOWER(?)
                ORDER BY last_seen_at DESC
                LIMIT 1
                """.trimIndent()
            ).use { st ->
                st.setString(1, trimmed)
                st.executeQuery().use { rs ->
                    if (rs.next()) rs.getObject("uuid", UUID::class.java) else null
                }
            }
        }
    }

    suspend fun buildAuditReport(
        targetUuid: UUID,
        requestedDays: Int = DEFAULT_DAYS,
        nowOverride: Instant? = null
    ): OpsPlayerAuditReport {
        val days = requestedDays.coerceIn(1, MAX_DAYS)
        val now = nowOverride ?: Instant.now()
        val since = now.minusSeconds(days.toLong() * 86_400L)

        val (username, balance, sanctionLines) = db.readOnlyJdbc { conn ->
            var uname: String? = null
            var bal = 0L
            conn.prepareStatement("SELECT username, balance FROM users WHERE uuid = ?").use { st ->
                st.setObject(1, targetUuid)
                st.executeQuery().use { rs ->
                    if (rs.next()) {
                        uname = rs.getString("username")
                        bal = rs.getLong("balance")
                    }
                }
            }

            val sanctions = ArrayList<String>()
            conn.prepareStatement(
                """
                SELECT track, sanction_type, status, reason, created_at
                FROM ops_sanctions
                WHERE target_uuid = ?
                  AND (status = 'ACTIVE' OR created_at >= ?)
                ORDER BY created_at DESC
                LIMIT 15
                """.trimIndent()
            ).use { st ->
                st.setObject(1, targetUuid)
                st.setTimestamp(2, java.sql.Timestamp.from(since))
                st.executeQuery().use { rs ->
                    while (rs.next()) {
                        val track = rs.getString("track")
                        val type = rs.getString("sanction_type")
                        val status = rs.getString("status")
                        val reason = rs.getString("reason")
                        val createdAt = rs.getTimestamp("created_at").toInstant()
                        sanctions.add("[$track/$type] status=$status reason=$reason at=$createdAt")
                    }
                }
            }
            Triple(uname, bal, sanctions)
        }

        val sections = ArrayList<OpsAuditSection>()
        sections.add(OpsAuditSection("ops-sanctions", "운영 제재 내역", sanctionLines))

        val contributors = capabilities.getCapabilities<OpsAuditContributorPort>()
            .sortedWith(compareBy<OpsAuditContributorPort> { it.order }.thenBy { it.domainId })
        for (contributor in contributors) {
            try {
                sections.add(contributor.collectPlayerAudit(db, targetUuid, since))
            } catch (ce: CancellationException) {
                throw ce
            } catch (ex: Exception) {
                logger.warn("OpsAuditContributorPort '{}' failed for {}", contributor.domainId, targetUuid, ex)
                sections.add(
                    OpsAuditSection(
                        domainId = contributor.domainId,
                        title = contributor.domainId,
                        lines = listOf("조회 실패 (${ex.javaClass.simpleName})")
                    )
                )
            }
        }

        return OpsPlayerAuditReport(
            targetUuid = targetUuid,
            username = username,
            balance = balance,
            days = days,
            sections = sections
        )
    }

    companion object {
        const val DEFAULT_DAYS: Int = 7
        const val MAX_DAYS: Int = 30
    }
}
