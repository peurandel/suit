package prd.minecraft.suit.discord

import com.fasterxml.jackson.databind.ObjectMapper
import prd.minecraft.suit.core.authz.AuthzSubject
import prd.minecraft.suit.core.authz.SuitAuthzEngine
import prd.minecraft.suit.database.DatabaseHandle
import prd.minecraft.suit.database.jdbcConnection
import java.time.Instant
import java.util.UUID

data class DiscordRoleMapping(
    val mappingId: UUID,
    val namespace: String,
    val objectId: String,
    val relation: String,
    val discordRoleId: String
)

/**
 * Synchronizes `:suit-core` Zanzibar governance roles to Discord Guild Roles and publishes
 * Scheduled Events / official feeds through PostgreSQL `discord_outbox` (`REQ-DSC-002 ~ 003`).
 */
class DiscordRoleSyncService(
    private val db: DatabaseHandle,
    private val linkService: DiscordAccountLinkService,
    private val outbox: DiscordOutboxWorker
) {
    private val mapper = ObjectMapper()

    suspend fun upsertRoleMapping(
        namespace: String,
        objectId: String,
        relation: String,
        discordRoleId: String
    ): UUID = db.dbQuery {
        val jdbc = jdbcConnection()
        val cleanNs = namespace.trim()
        val cleanObj = objectId.trim()
        val cleanRel = relation.trim()
        val cleanRole = discordRoleId.trim()
        val candidateId = UUID.randomUUID()
        val insertedId = jdbc.prepareStatement(
            """
            INSERT INTO discord_role_mappings (mapping_id, zanzibar_namespace, zanzibar_object_id, zanzibar_relation, discord_role_id)
            VALUES (?, ?, ?, ?, ?)
            ON CONFLICT (zanzibar_namespace, zanzibar_object_id, zanzibar_relation, discord_role_id) DO NOTHING
            RETURNING mapping_id
            """.trimIndent()
        ).use { st ->
            st.setObject(1, candidateId)
            st.setString(2, cleanNs)
            st.setString(3, cleanObj)
            st.setString(4, cleanRel)
            st.setString(5, cleanRole)
            st.executeQuery().use { rs -> if (rs.next()) rs.getObject("mapping_id", UUID::class.java) else null }
        }
        insertedId ?: jdbc.prepareStatement(
            """
            SELECT mapping_id
            FROM discord_role_mappings
            WHERE zanzibar_namespace = ? AND zanzibar_object_id = ? AND zanzibar_relation = ? AND discord_role_id = ?
            """.trimIndent()
        ).use { st ->
            st.setString(1, cleanNs)
            st.setString(2, cleanObj)
            st.setString(3, cleanRel)
            st.setString(4, cleanRole)
            st.executeQuery().use { rs ->
                check(rs.next()) { "discord_role_mappings row disappeared after conflict" }
                rs.getObject("mapping_id", UUID::class.java)
            }
        }
    }

    suspend fun enqueueRoleSyncForUser(discordGuildId: String, minecraftUuid: UUID): Int {
        val discordUserId = linkService.findDiscordIdByMinecraftUuid(minecraftUuid) ?: return 0
        val (mappings, latestSeq) = db.readOnlyJdbc { conn ->
            val rows = conn.prepareStatement(
                "SELECT mapping_id, zanzibar_namespace, zanzibar_object_id, zanzibar_relation, discord_role_id FROM discord_role_mappings"
            ).use { st ->
                st.executeQuery().use { rs ->
                    buildList {
                        while (rs.next()) {
                            add(
                                DiscordRoleMapping(
                                    rs.getObject("mapping_id", UUID::class.java),
                                    rs.getString("zanzibar_namespace"),
                                    rs.getString("zanzibar_object_id"),
                                    rs.getString("zanzibar_relation"),
                                    rs.getString("discord_role_id")
                                )
                            )
                        }
                    }
                }
            }
            val seq = conn.prepareStatement("SELECT COALESCE(MAX(zookie_seq), 0) FROM authz_changelog").use { st ->
                st.executeQuery().use { rs -> if (rs.next()) rs.getLong(1) else 0L }
            }
            rows to seq
        }
        if (mappings.isEmpty()) return 0
        val curSnap = SuitAuthzEngine.snapshotCache.snapshot()
        val authzSnap = if (curSnap.zookie.seq < latestSeq || SuitAuthzEngine.snapshotCache.isDirty()) {
            SuitAuthzEngine.snapshotCache.refreshFromDatabase(db)
        } else {
            curSnap
        }
        var enqueued = 0
        val subj = AuthzSubject.user(minecraftUuid)
        for (m in mappings) {
            val holds = authzSnap.check(subj, m.namespace, m.objectId, m.relation, SuitAuthzEngine.registry)
            val method = if (holds) "PUT" else "DELETE"
            outbox.enqueue(
                routeBucket = "guild-member-role:$discordGuildId",
                httpMethod = method,
                endpointPath = "/guilds/$discordGuildId/members/$discordUserId/roles/${m.discordRoleId}",
                payloadJson = "{}"
            )
            enqueued++
        }
        return enqueued
    }

    suspend fun enqueueScheduledEvent(
        discordGuildId: String,
        title: String,
        description: String,
        startsAt: Instant,
        endsAt: Instant
    ): Long {
        val payload = mapper.writeValueAsString(
            mapOf(
                "name" to title.take(100),
                "description" to description.take(1000),
                "privacy_level" to 2,
                "entity_type" to 3,
                "entity_metadata" to mapOf("location" to "Suit Server"),
                "scheduled_start_time" to startsAt.toString(),
                "scheduled_end_time" to endsAt.toString()
            )
        )
        return outbox.enqueue(
            routeBucket = "scheduled-events:$discordGuildId",
            httpMethod = "POST",
            endpointPath = "/guilds/$discordGuildId/scheduled-events",
            payloadJson = payload
        )
    }

    suspend fun enqueueChannelFeedMessage(channelId: String, content: String): Long {
        val payload = mapper.writeValueAsString(
            mapOf(
                "content" to content.take(1900),
                "allowed_mentions" to mapOf("parse" to emptyList<String>())
            )
        )
        return outbox.enqueue(
            routeBucket = "channel-msg:$channelId",
            httpMethod = "POST",
            endpointPath = "/channels/$channelId/messages",
            payloadJson = payload
        )
    }
}
