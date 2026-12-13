package prd.minecraft.suit.social

import prd.minecraft.suit.core.module.CapabilityRegistry
import prd.minecraft.suit.core.module.registerCapability
import prd.minecraft.suit.core.persistence.OpsAuditContributorPort
import prd.minecraft.suit.core.persistence.OpsAuditSection
import prd.minecraft.suit.database.DatabaseHandle
import java.sql.Timestamp
import java.time.Instant
import java.util.UUID

/**
 * Registers `:suit-social` [OpsAuditContributorPort] for `/ops audit <player> [days]` (`ADR-027`).
 */
internal fun registerSocialAuditBridge(capabilities: CapabilityRegistry) {
    capabilities.registerCapability<OpsAuditContributorPort>(object : OpsAuditContributorPort {
        override val domainId: String = "social"
        override val order: Int = 40

        override suspend fun collectPlayerAudit(handle: DatabaseHandle, targetUuid: UUID, since: Instant): OpsAuditSection {
            val lines = handle.readOnlyJdbc { conn ->
                val out = ArrayList<String>()
                val membershipLine = conn.prepareStatement(
                    """
                    SELECT g.name AS guild_name, g.tag AS guild_tag, gr.name AS role_name, gm.joined_at
                    FROM guild_members gm
                    JOIN guilds g ON g.guild_id = gm.guild_id
                    JOIN guild_roles gr ON gr.role_id = gm.role_id
                    WHERE gm.user_uuid = ?
                    """.trimIndent()
                ).use { st ->
                    st.setObject(1, targetUuid)
                    st.executeQuery().use { rs ->
                        if (rs.next()) {
                            "현재 소속 길드: [${rs.getString("guild_tag")}] ${rs.getString("guild_name")} (직책=${rs.getString("role_name")}, 가입=${rs.getTimestamp("joined_at").toInstant()})"
                        } else {
                            "현재 소속 길드: 없음"
                        }
                    }
                }
                out.add(membershipLine)

                conn.prepareStatement(
                    """
                    SELECT h.event_type, h.role_name, COALESCE(g.name, h.guild_id::text) AS guild_label, h.occurred_at
                    FROM guild_membership_history h
                    LEFT JOIN guilds g ON g.guild_id = h.guild_id
                    WHERE h.user_uuid = ? AND h.occurred_at >= ?
                    ORDER BY h.occurred_at DESC
                    LIMIT 8
                    """.trimIndent()
                ).use { st ->
                    st.setObject(1, targetUuid)
                    st.setTimestamp(2, Timestamp.from(since))
                    st.executeQuery().use { rs ->
                        while (rs.next()) {
                            out.add(
                                " - [${rs.getTimestamp("occurred_at").toInstant()}] ${rs.getString("event_type")}: ${rs.getString("guild_label")} (${rs.getString("role_name")})"
                            )
                        }
                    }
                }
                out
            }
            return OpsAuditSection(domainId = domainId, title = "소셜 · 길드 소속 이력", lines = lines)
        }
    })
}
