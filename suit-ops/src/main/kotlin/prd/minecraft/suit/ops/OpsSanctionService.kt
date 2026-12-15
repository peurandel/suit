package prd.minecraft.suit.ops

import kotlinx.coroutines.CancellationException
import net.minecraft.network.chat.Component
import org.slf4j.LoggerFactory
import prd.minecraft.suit.core.authz.AuthzObject
import prd.minecraft.suit.core.authz.AuthzSubject
import prd.minecraft.suit.core.authz.SuitAuthzEngine
import prd.minecraft.suit.core.authz.TupleMutation
import prd.minecraft.suit.core.economy.SuitEconomyApi
import prd.minecraft.suit.database.DatabaseHandle
import prd.minecraft.suit.database.fetchDbNow
import prd.minecraft.suit.database.jdbcConnection
import java.sql.Timestamp
import java.time.Duration
import java.time.Instant
import java.util.UUID

/**
 * 2-track judicial sanction & ticket ledger with atomic `:suit-core` Zanzibar exclusion tuples (`REQ-OPS-001`, `INV-OPS-001`).
 *
 * Track isolation:
 * - `SYSTEM` (`SYSTEM_BAN`, `CHAT_MUTE`, `TRADE_FREEZE`): strictly `server:global#staff_moderator` (or admin/owner).
 * - `CIVIC` (`MOTHERSHIP_EXILE`, `CARGO_*`, `CIVIC_FINE`): `mothership:main#judiciary` (or council/admin);
 *   civic authorities are strictly forbidden from issuing or revoking `SYSTEM` sanctions.
 */
class OpsSanctionService(
    private val db: DatabaseHandle
) {
    private val logger = LoggerFactory.getLogger(OpsSanctionService::class.java)

    private fun reconcileSanctionTupleInTx(
        jdbc: java.sql.Connection,
        targetUuid: UUID,
        type: SanctionType,
        actorUuid: UUID?,
        reason: String,
        additionalExpiresAt: Instant?,
        includeAdditional: Boolean
    ): Long {
        val ns = type.zanzibarNamespace ?: return 0L
        val objId = type.zanzibarObjectId ?: return 0L
        val relation = type.zanzibarRelation ?: return 0L

        var hasPermanent = includeAdditional && additionalExpiresAt == null
        var maxExpiresAt: Instant? = if (includeAdditional && additionalExpiresAt != null) additionalExpiresAt else null
        jdbc.prepareStatement(
            """
            SELECT expires_at
            FROM ops_sanctions
            WHERE target_uuid = ? AND sanction_type = ? AND status = 'ACTIVE'
              AND (expires_at IS NULL OR expires_at > NOW())
            """.trimIndent()
        ).use { st ->
            st.setObject(1, targetUuid)
            st.setString(2, type.name)
            st.executeQuery().use { rs ->
                while (rs.next()) {
                    val exp = rs.getTimestamp("expires_at")?.toInstant()
                    if (exp == null) {
                        hasPermanent = true
                    } else if (!hasPermanent && (maxExpiresAt == null || exp.isAfter(maxExpiresAt))) {
                        maxExpiresAt = exp
                    }
                }
            }
        }
        val obj = AuthzObject(ns, objId)
        val subj = AuthzSubject.user(targetUuid)
        return if (hasPermanent || maxExpiresAt != null) {
            SuitAuthzEngine.writeTuplesInConnection(
                jdbc,
                listOf(TupleMutation.Upsert(obj, relation, subj, if (hasPermanent) null else maxExpiresAt)),
                actorUuid,
                reason
            ).seq
        } else {
            SuitAuthzEngine.writeTuplesInConnection(
                jdbc,
                listOf(TupleMutation.Delete(obj, relation, subj)),
                actorUuid,
                reason
            ).seq
        }
    }

    private suspend fun refreshAuthzBestEffort() {
        try {
            SuitAuthzEngine.snapshotCache.refreshFromDatabase(db)
        } catch (ce: CancellationException) {
            throw ce
        } catch (ex: Exception) {
            SuitAuthzEngine.markDirty()
            logger.warn("Authz snapshot refresh after sanction mutation failed; marked dirty for retry", ex)
        }
    }

    fun canOperateTrack(
        actorUuid: UUID,
        track: SanctionTrack,
        snap: prd.minecraft.suit.core.authz.ZanzibarSnapshot = SuitAuthzEngine.snapshotCache.snapshot()
    ): Boolean {
        val subj = AuthzSubject.user(actorUuid)
        return when (track) {
            SanctionTrack.SYSTEM -> snap.check(subj, "server", "global", "staff_moderator", SuitAuthzEngine.registry)
            SanctionTrack.CIVIC -> {
                if (snap.check(subj, "server", "global", "staff_admin", SuitAuthzEngine.registry)) return true
                val civicMode = prd.minecraft.suit.config.MothershipGovernanceRegistry.effectiveMode(
                    prd.minecraft.suit.config.MothershipGovernanceService.CIVIC_SANCTIONS
                )
                civicMode == prd.minecraft.suit.config.GovernanceMode.COUNCIL &&
                    snap.check(subj, "mothership", "main", "judiciary", SuitAuthzEngine.registry)
            }
        }
    }

    suspend fun issueSanction(
        issuerUuid: UUID?,
        targetUuid: UUID,
        type: SanctionType,
        duration: Duration?,
        rawReason: String,
        evidenceRef: String? = null,
        bypassAuthCheckForConsole: Boolean = false
    ): OpsActionResult<SanctionRecord> {
        val reason = rawReason.trim()
        if (reason.isEmpty() || reason.length > 255) {
            return OpsActionResult.fail("제재 사유는 1~255자로 입력해야 합니다.")
        }
        if (duration != null && (duration.isZero || duration.isNegative)) {
            return OpsActionResult.fail("제재 기간은 양수여야 합니다.")
        }
        if (!type.isEnforced) {
            return OpsActionResult.fail("제재 유형(${type.name})은 현재 지원되지 않습니다. 지원 유형: SYSTEM_BAN, CHAT_MUTE, TRADE_FREEZE, MOTHERSHIP_EXILE")
        }
        if (!bypassAuthCheckForConsole) {
            val authSnap = SuitAuthzEngine.freshSnapshot(db)
            if (issuerUuid == null || !canOperateTrack(issuerUuid, type.track, authSnap)) {
                return OpsActionResult.fail(
                    "${type.track.name} 트랙 제재(${type.name})를 집행할 권한이 없습니다."
                )
            }
            if (issuerUuid == targetUuid) {
                return OpsActionResult.fail("자기 자신에게 제재를 부과할 수 없습니다.")
            }
            val issuerRank = SuitAuthzEngine.rawStaffRankInSnapshot(authSnap, issuerUuid)
            val targetRank = SuitAuthzEngine.rawStaffRankInSnapshot(authSnap, targetUuid)
            if (targetRank > 0 && issuerRank <= targetRank) {
                return OpsActionResult.fail("동급 또는 상위 권한 운영진에게는 제재를 부과할 수 없습니다.")
            }
        }

        val cleanEvidence = evidenceRef?.trim()?.take(128)?.takeIf { it.isNotEmpty() }
        val result = db.dbQuery {
            val jdbc = jdbcConnection()
            // Global lock DAG: users (canonical FOR NO KEY UPDATE) -> authz_relation_tuples -> ops_sanctions
            val lockOrder = SuitEconomyApi.ensureUsersCanonical(jdbc, listOfNotNull(issuerUuid, targetUuid))
            if (!SuitEconomyApi.lockUsersCanonical(jdbc, lockOrder)) {
                return@dbQuery OpsActionResult.fail("플레이어 계정을 잠금할 수 없습니다.")
            }

            val now = jdbc.fetchDbNow()
            val expiresAt = duration?.let { now.plus(it) }
            val sanctionId = UUID.randomUUID()

            val zookieSeq = reconcileSanctionTupleInTx(
                jdbc = jdbc,
                targetUuid = targetUuid,
                type = type,
                actorUuid = issuerUuid,
                reason = "sanction ${type.name}: $reason",
                additionalExpiresAt = expiresAt,
                includeAdditional = true
            )

            jdbc.prepareStatement(
                """
                INSERT INTO ops_sanctions (
                    sanction_id, track, sanction_type, target_uuid, issuer_uuid,
                    status, reason, evidence_ref, zookie_seq, created_at, expires_at
                ) VALUES (?, ?, ?, ?, ?, 'ACTIVE', ?, ?, ?, ?, ?)
                """.trimIndent()
            ).use { st ->
                st.setObject(1, sanctionId)
                st.setString(2, type.track.name)
                st.setString(3, type.name)
                st.setObject(4, targetUuid)
                st.setObject(5, issuerUuid)
                st.setString(6, reason)
                st.setString(7, cleanEvidence)
                st.setLong(8, zookieSeq)
                st.setTimestamp(9, Timestamp.from(now))
                st.setTimestamp(10, expiresAt?.let { Timestamp.from(it) })
                st.executeUpdate()
            }

            OpsActionResult.ok(
                "제재(${type.name})를 부과했습니다.",
                SanctionRecord(
                    sanctionId = sanctionId,
                    track = type.track,
                    type = type,
                    targetUuid = targetUuid,
                    issuerUuid = issuerUuid,
                    status = SanctionStatus.ACTIVE,
                    reason = reason,
                    evidenceRef = cleanEvidence,
                    zookieSeq = zookieSeq,
                    createdAt = now,
                    expiresAt = expiresAt
                )
            )
        }
        if (result.success) {
            refreshAuthzBestEffort()
            if (type == SanctionType.SYSTEM_BAN) {
                OpsRuntime.activeServer?.let { srv ->
                    srv.execute {
                        srv.playerList.getPlayer(targetUuid)?.connection?.disconnect(
                            Component.literal("[Ops] 제재(SYSTEM_BAN)로 서버 접속이 종료되었습니다: $reason")
                        )
                    }
                }
            }
        }
        return result
    }

    suspend fun revokeSanction(
        actorUuid: UUID?,
        sanctionId: UUID,
        rawReason: String,
        bypassAuthCheckForConsole: Boolean = false
    ): OpsActionResult<Unit> {
        val reason = rawReason.trim()
        if (reason.isEmpty() || reason.length > 255) {
            return OpsActionResult.fail("사면/해제 사유는 1~255자로 입력해야 합니다.")
        }
        val authSnap = if (bypassAuthCheckForConsole) null else SuitAuthzEngine.freshSnapshot(db)

        val result: OpsActionResult<Unit> = db.dbQuery {
            val jdbc = jdbcConnection()
            // Read target/track/issuer first, then acquire users lock before ops_sanctions FOR UPDATE (lock DAG)
            data class PreRow(val track: SanctionTrack, val type: SanctionType, val targetUuid: UUID, val issuerUuid: UUID?)
            val pre = jdbc.prepareStatement(
                "SELECT track, sanction_type, target_uuid, issuer_uuid FROM ops_sanctions WHERE sanction_id = ?"
            ).use { st ->
                st.setObject(1, sanctionId)
                st.executeQuery().use { rs ->
                    if (!rs.next()) null else PreRow(
                        SanctionTrack.valueOf(rs.getString("track")),
                        SanctionType.valueOf(rs.getString("sanction_type")),
                        rs.getObject("target_uuid", UUID::class.java),
                        rs.getObject("issuer_uuid", UUID::class.java)
                    )
                }
            } ?: return@dbQuery OpsActionResult.fail("제재 기록을 찾을 수 없습니다.")

            if (!bypassAuthCheckForConsole) {
                val snap = authSnap!!
                if (actorUuid == null || !canOperateTrack(actorUuid, pre.track, snap)) {
                    return@dbQuery OpsActionResult.fail(
                        "${pre.track.name} 트랙 제재를 해제할 권한이 없습니다."
                    )
                }
                if (actorUuid == pre.targetUuid) {
                    return@dbQuery OpsActionResult.fail("자기 자신의 제재를 스스로 해제할 수 없습니다.")
                }
                val actorRank = SuitAuthzEngine.rawStaffRankInSnapshot(snap, actorUuid)
                val targetRank = SuitAuthzEngine.rawStaffRankInSnapshot(snap, pre.targetUuid)
                if (targetRank > 0 && actorRank <= targetRank) {
                    return@dbQuery OpsActionResult.fail("동급 또는 상위 권한 운영진의 제재는 해제할 수 없습니다.")
                }
                val issuerRank = if (pre.issuerUuid == null) 2 else SuitAuthzEngine.rawStaffRankInSnapshot(snap, pre.issuerUuid)
                if (issuerRank > actorRank) {
                    return@dbQuery OpsActionResult.fail("상위 운영자가 부과한 제재는 해제할 수 없습니다.")
                }
            }

            val lockOrder = SuitEconomyApi.ensureUsersCanonical(jdbc, listOfNotNull(actorUuid, pre.targetUuid))
            SuitEconomyApi.lockUsersCanonical(jdbc, lockOrder)

            val updated = jdbc.prepareStatement(
                """
                UPDATE ops_sanctions
                SET status = 'REVOKED', revoked_by = ?, revoked_reason = ?, revoked_at = NOW()
                WHERE sanction_id = ? AND status = 'ACTIVE'
                """.trimIndent()
            ).use { st ->
                st.setObject(1, actorUuid)
                st.setString(2, reason)
                st.setObject(3, sanctionId)
                st.executeUpdate()
            }
            if (updated == 0) {
                return@dbQuery OpsActionResult.fail("이미 해제되었거나 만료된 제재입니다.")
            }

            // Recompute remaining active sanctions of the same type for targetUuid before clearing Zanzibar tuple
            val type = pre.type
            reconcileSanctionTupleInTx(
                jdbc = jdbc,
                targetUuid = pre.targetUuid,
                type = type,
                actorUuid = actorUuid,
                reason = "revoke sanction ${type.name}: $reason",
                additionalExpiresAt = null,
                includeAdditional = false
            )
            OpsActionResult.ok("제재(${type.name})를 해제했습니다.")
        }
        if (result.success) {
            refreshAuthzBestEffort()
        }
        return result
    }

    suspend fun createTicket(
        reporterUuid: UUID,
        type: TicketType,
        summary: String,
        targetUuid: UUID? = null,
        relatedSanctionId: UUID? = null,
        evidenceRef: String? = null
    ): OpsActionResult<TicketRecord> {
        val cleanSummary = summary.trim()
        if (cleanSummary.isEmpty() || cleanSummary.length > 255) {
            return OpsActionResult.fail("티켓 요약은 1~255자로 입력해야 합니다.")
        }
        val cleanEvidence = evidenceRef?.trim()?.take(128)?.takeIf { it.isNotEmpty() }
        return db.dbQuery {
            val jdbc = jdbcConnection()
            SuitEconomyApi.ensureUserRow(jdbc, reporterUuid)
            if (targetUuid != null) SuitEconomyApi.ensureUserRow(jdbc, targetUuid)
            val now = jdbc.fetchDbNow()
            val ticketId = UUID.randomUUID()
            jdbc.prepareStatement(
                """
                INSERT INTO ops_tickets (
                    ticket_id, ticket_type, reporter_uuid, target_uuid, related_sanction_id,
                    status, summary, evidence_ref, created_at, updated_at
                ) VALUES (?, ?, ?, ?, ?, 'OPEN', ?, ?, ?, ?)
                """.trimIndent()
            ).use { st ->
                st.setObject(1, ticketId)
                st.setString(2, type.name)
                st.setObject(3, reporterUuid)
                st.setObject(4, targetUuid)
                st.setObject(5, relatedSanctionId)
                st.setString(6, cleanSummary)
                st.setString(7, cleanEvidence)
                st.setTimestamp(8, Timestamp.from(now))
                st.setTimestamp(9, Timestamp.from(now))
                st.executeUpdate()
            }
            OpsActionResult.ok(
                "티켓이 접수되었습니다.",
                TicketRecord(
                    ticketId = ticketId,
                    type = type,
                    reporterUuid = reporterUuid,
                    targetUuid = targetUuid,
                    relatedSanctionId = relatedSanctionId,
                    status = TicketStatus.OPEN,
                    summary = cleanSummary,
                    evidenceRef = cleanEvidence,
                    assignedStaffUuid = null,
                    resolutionNote = null,
                    createdAt = now,
                    updatedAt = now
                )
            )
        }
    }

    suspend fun listActiveSanctions(targetUuid: UUID): List<SanctionRecord> = db.readOnlyJdbc { conn ->
        conn.prepareStatement(
            """
            SELECT sanction_id, track, sanction_type, target_uuid, issuer_uuid, status, reason,
                   evidence_ref, zookie_seq, created_at, expires_at, revoked_by, revoked_reason, revoked_at
            FROM ops_sanctions
            WHERE target_uuid = ? AND status = 'ACTIVE' AND (expires_at IS NULL OR expires_at > NOW())
            ORDER BY created_at DESC
            """.trimIndent()
        ).use { st ->
            st.setObject(1, targetUuid)
            st.executeQuery().use { rs ->
                buildList {
                    while (rs.next()) {
                        add(
                            SanctionRecord(
                                sanctionId = rs.getObject("sanction_id", UUID::class.java),
                                track = SanctionTrack.valueOf(rs.getString("track")),
                                type = SanctionType.valueOf(rs.getString("sanction_type")),
                                targetUuid = rs.getObject("target_uuid", UUID::class.java),
                                issuerUuid = rs.getObject("issuer_uuid") as UUID?,
                                status = SanctionStatus.valueOf(rs.getString("status")),
                                reason = rs.getString("reason"),
                                evidenceRef = rs.getString("evidence_ref"),
                                zookieSeq = rs.getLong("zookie_seq"),
                                createdAt = rs.getTimestamp("created_at").toInstant(),
                                expiresAt = rs.getTimestamp("expires_at")?.toInstant(),
                                revokedBy = rs.getObject("revoked_by") as UUID?,
                                revokedReason = rs.getString("revoked_reason"),
                                revokedAt = rs.getTimestamp("revoked_at")?.toInstant()
                            )
                        )
                    }
                }
            }
        }
    }
}
