package prd.minecraft.suit.mothership

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import prd.minecraft.suit.config.DynamicParameterRegistry
import prd.minecraft.suit.config.GovernanceMode
import prd.minecraft.suit.config.MothershipGovernanceRegistry
import prd.minecraft.suit.config.MothershipGovernanceService
import prd.minecraft.suit.config.ParameterAccessTier
import prd.minecraft.suit.core.SuitCoreRuntime
import prd.minecraft.suit.core.authz.AuthzObject
import prd.minecraft.suit.core.authz.AuthzSubject
import prd.minecraft.suit.core.authz.SuitAuthzEngine
import prd.minecraft.suit.core.authz.TupleMutation
import prd.minecraft.suit.core.economy.SuitEconomyApi
import prd.minecraft.suit.core.event.CouncilProposalAwaitingOpsReviewEvent
import prd.minecraft.suit.core.event.MothershipOrbitedPlanetChangedEvent
import prd.minecraft.suit.core.event.SuitEventBus
import prd.minecraft.suit.core.module.CapabilityRegistry
import prd.minecraft.suit.core.module.getCapability
import prd.minecraft.suit.core.permission.SuitPermissionApi
import prd.minecraft.suit.core.persistence.CouncilDecreeExecutionPort
import prd.minecraft.suit.core.persistence.CouncilDecreeOutcome
import prd.minecraft.suit.core.persistence.CouncilOpsReviewPort
import prd.minecraft.suit.core.persistence.CouncilPendingReviewSummary
import prd.minecraft.suit.database.DatabaseHandle
import prd.minecraft.suit.database.DatabaseManager
import prd.minecraft.suit.database.fetchDbNow
import prd.minecraft.suit.database.isPostgresUniqueViolation
import prd.minecraft.suit.database.jdbcConnection
import prd.minecraft.suit.vessel.VesselClass
import prd.minecraft.suit.vessel.VesselCoordinates
import prd.minecraft.suit.vessel.VesselOwnerType
import prd.minecraft.suit.vessel.VesselService
import prd.minecraft.suit.vessel.VesselStatus
import java.sql.Connection
import java.sql.ResultSet
import java.sql.Timestamp
import java.sql.Types
import java.time.Duration
import java.time.Instant
import java.util.UUID

/**
 * Mothership civic domain service (`ADR-018`, `ADR-024`, `INV-MSH-001 ~ 002`):
 * - Council: strictly enforced 1-person-1-vote (`PRIMARY KEY (proposal_id, voter_uuid)`),
 *   typed legislation (`AUTO_ENACT` vs `OPS_MANUAL_REVIEW` for `AMEND_SECURITY_LAW`),
 *   and Mothership orbital navigation (`MOVE_MOTHERSHIP` via `:suit-vessel-core`).
 * - Shipyard: atomic balance debit + `vessels` creation + `mothership_shipyard_orders` idempotent ledger.
 *
 * Global lock DAG strictly obeyed:
 * `users (FOR NO KEY UPDATE)` -> `mothership_treasury` -> `vessels (FOR UPDATE)` ->
 * `mothership_council_proposals (FOR UPDATE)` -> `mothership_state (FOR UPDATE)` -> `planet_registry` / `system_parameters`.
 */
class MothershipService(
    private val db: DatabaseHandle,
    private val vesselService: VesselService = VesselService(db),
    private val capabilities: CapabilityRegistry = SuitCoreRuntime.capabilities,
    private val events: SuitEventBus = SuitCoreRuntime.events
) : CouncilOpsReviewPort {

    companion object {
        // Matches GuildPermission.ZONE_MANAGE (1L shl 2) without coupling :suit-mothership to :suit-social.
        private const val GUILD_SHIP_COMMISSION_PERMISSION_BIT: Long = 1L shl 2
        private const val MAX_ROLE_TTL_SECONDS: Long = 31_536_000L
        private val jsonMapper = ObjectMapper()
    }

    suspend fun createProposal(
        proposerUuid: UUID,
        title: String,
        description: String,
        quorumVotes: Int,
        closesAt: Instant,
        isOperatorActor: Boolean = false
    ): MothershipActionResult<CouncilProposalRecord> = createTypedProposal(
        proposerUuid = proposerUuid,
        proposalType = CouncilProposalType.GENERAL,
        title = title,
        description = description,
        quorumVotes = quorumVotes,
        closesAt = closesAt,
        isOperatorActor = isOperatorActor
    )

    /**
     * Creates a typed Council proposal enforcing per-service Mothership governance modes (`ADR-028`, `INV-GOV-001`, `INV-MSH-002`):
     * - `OPERATOR` blocks non-operator proposal creation for that service.
     * - `SUPERVISED` sets `executionMode = OPS_MANUAL_REVIEW` (requires final admin sign-off after quorum).
     * - `COUNCIL` sets `AUTO_ENACT` for typed decrees & `COUNCIL`-tier policy updates (`planets.law.*` always stays `OPS_MANUAL_REVIEW`).
     */
    suspend fun createTypedProposal(
        proposerUuid: UUID,
        proposalType: CouncilProposalType,
        title: String,
        description: String,
        quorumVotes: Int,
        closesAt: Instant,
        payloadJson: String = "{}",
        targetUserUuid: UUID? = null,
        targetRole: String? = null,
        roleTtlSeconds: Long? = null,
        isOperatorActor: Boolean = false
    ): MothershipActionResult<CouncilProposalRecord> {
        val cleanTitle = title.trim()
        if (cleanTitle.isBlank() || cleanTitle.length > 128) return MothershipActionResult.fail("안건 제목이 유효하지 않습니다.")
        if (description.isBlank()) return MothershipActionResult.fail("안건 내용이 비어 있습니다.")
        if (quorumVotes < 1) return MothershipActionResult.fail("정족수는 1 이상이어야 합니다.")
        if (roleTtlSeconds != null && (roleTtlSeconds <= 0L || roleTtlSeconds > MAX_ROLE_TTL_SECONDS)) {
            return MothershipActionResult.fail("역할 만료 시간(roleTtlSeconds)은 1초~${MAX_ROLE_TTL_SECONDS}초(365일) 범위여야 합니다.")
        }

        val normalizedPayload = normalizeAndValidatePayload(proposalType, payloadJson, targetUserUuid, targetRole)
            ?: return MothershipActionResult.fail("안건 페이로드 JSON 형식이 유효하지 않습니다.")
        val scope = resolveGovernanceScope(proposalType, normalizedPayload)
        if (scope is GovernanceScopeResult.Invalid) {
            return MothershipActionResult.fail(scope.message)
        }

        val snapshot = DynamicParameterRegistry.snapshot()
        val executionMode = when (scope) {
            is GovernanceScopeResult.Invalid -> return MothershipActionResult.fail(scope.message)
            GovernanceScopeResult.General -> {
                if (!isOperatorActor && !MothershipGovernanceRegistry.isAnyServiceOpenToCouncil(snapshot)) {
                    return MothershipActionResult.fail("현재 모든 모선 서비스가 운영자 직할(OPERATOR) 모드이므로 일반 안건을 발의할 수 없습니다.")
                }
                CouncilExecutionMode.DECLARATIVE
            }
            is GovernanceScopeResult.Scoped -> {
                val effectiveMode = MothershipGovernanceRegistry.effectiveMode(scope.service, snapshot)
                if (!isOperatorActor && effectiveMode == GovernanceMode.OPERATOR) {
                    return MothershipActionResult.fail(
                        "'${scope.service.displayName}' 서비스는 현재 운영자 직할(OPERATOR) 모드입니다."
                    )
                }
                when {
                    scope.touchesOrbitalLaw -> CouncilExecutionMode.OPS_MANUAL_REVIEW
                    effectiveMode == GovernanceMode.SUPERVISED -> CouncilExecutionMode.OPS_MANUAL_REVIEW
                    proposalType == CouncilProposalType.AMEND_SECURITY_LAW && effectiveMode == GovernanceMode.OPERATOR ->
                        CouncilExecutionMode.OPS_MANUAL_REVIEW
                    else -> CouncilExecutionMode.AUTO_ENACT
                }
            }
        }

        val (payloadOk, payloadErr) = validateProposalSemantics(proposalType, normalizedPayload, targetUserUuid, targetRole, scope)
        if (!payloadOk) return MothershipActionResult.fail(payloadErr)

        val txOutcome = db.dbQuery {
            val conn = jdbcConnection()
            if (proposalType == CouncilProposalType.AMEND_SECURITY_LAW && scope is GovernanceScopeResult.Scoped) {
                val hasParams = parseJsonOrNull(normalizedPayload)?.path("parameters")
                    ?.let { it.isObject && it.size() > 0 } == true
                if (!scope.touchesOrbitalLaw || hasParams) {
                    val paramCheck = validateCouncilPolicyParametersInTx(
                        conn = conn,
                        payloadJson = normalizedPayload,
                        allowOrbitalLaw = scope.touchesOrbitalLaw
                    )
                    if (!paramCheck.first) {
                        return@dbQuery MothershipActionResult.fail<CouncilProposalRecord>(paramCheck.second)
                    }
                }
            }
            SuitEconomyApi.ensureUserRow(conn, proposerUuid)
            if (targetUserUuid != null) SuitEconomyApi.ensureUserRow(conn, targetUserUuid)
            SuitEconomyApi.lockUserForNoKeyUpdate(conn, proposerUuid)

            val inserted = conn.prepareStatement(
                """
                INSERT INTO mothership_council_proposals (
                    proposal_id, title, description, proposer_uuid, status, quorum_votes,
                    yes_votes, no_votes, closes_at, created_at, finalized_at,
                    proposal_type, target_user_uuid, target_role, role_ttl_seconds,
                    payload_json, execution_mode
                ) VALUES (?, ?, ?, ?, 'OPEN', ?, 0, 0, ?, NOW(), NULL, ?, ?, ?, ?, ?::jsonb, ?)
                RETURNING *
                """.trimIndent()
            ).use { stmt ->
                stmt.setObject(1, UUID.randomUUID())
                stmt.setString(2, cleanTitle)
                stmt.setString(3, description.trim())
                stmt.setObject(4, proposerUuid)
                stmt.setInt(5, quorumVotes)
                stmt.setTimestamp(6, Timestamp.from(closesAt))
                stmt.setString(7, proposalType.name)
                if (targetUserUuid != null) stmt.setObject(8, targetUserUuid) else stmt.setNull(8, Types.OTHER)
                if (targetRole != null) stmt.setString(9, targetRole.lowercase()) else stmt.setNull(9, Types.VARCHAR)
                if (roleTtlSeconds != null) stmt.setLong(10, roleTtlSeconds) else stmt.setNull(10, Types.BIGINT)
                stmt.setString(11, normalizedPayload)
                stmt.setString(12, executionMode.name)
                stmt.executeQuery().use { rs ->
                    check(rs.next())
                    rs.toProposalRecord()
                }
            }
            MothershipActionResult.ok(inserted)
        }
        return txOutcome
    }

    /**
     * Casts a single vote per player per proposal (`1-person-1-vote` enforced via composite PK + `FOR UPDATE`).
     */
    suspend fun castVote(
        proposalId: UUID,
        voterUuid: UUID,
        choice: CouncilVoteChoice,
        nowOverride: Instant? = null
    ): MothershipActionResult<CouncilProposalRecord> = db.dbQuery {
        val subj = AuthzSubject.user(voterUuid)
        if (SuitAuthzEngine.check(subj, "server", "global", "banned") ||
            SuitAuthzEngine.check(subj, "mothership", "main", "exiled")
        ) {
            return@dbQuery MothershipActionResult.fail("제재(banned/exiled) 상태에서는 의회 투표에 참여할 수 없습니다.")
        }
        val conn = jdbcConnection()
        val now = nowOverride ?: conn.fetchDbNow()
        SuitEconomyApi.ensureUserRow(conn, voterUuid)
        SuitEconomyApi.lockUserForNoKeyUpdate(conn, voterUuid)

        val proposal = lockProposalForUpdate(conn, proposalId)
            ?: return@dbQuery MothershipActionResult.fail("존재하지 않는 의회 안건입니다: $proposalId")
        if (proposal.status != CouncilProposalStatus.OPEN) {
            return@dbQuery MothershipActionResult.fail("이미 종료된 안건입니다 (${proposal.status}).")
        }
        if (!now.isBefore(proposal.closesAt)) {
            return@dbQuery MothershipActionResult.fail("투표 마감 시각이 지났습니다.")
        }

        val inserted = conn.prepareStatement(
            """
            INSERT INTO mothership_council_votes (proposal_id, voter_uuid, vote_choice, voted_at)
            VALUES (?, ?, ?, NOW())
            ON CONFLICT (proposal_id, voter_uuid) DO NOTHING
            """.trimIndent()
        ).use { stmt ->
            stmt.setObject(1, proposalId)
            stmt.setObject(2, voterUuid)
            stmt.setString(3, choice.name)
            stmt.executeUpdate()
        }
        if (inserted == 0) {
            return@dbQuery MothershipActionResult.fail("1인 1표 원칙에 따라 이미 투표한 안건에는 재투표할 수 없습니다.")
        }

        val yesDelta = if (choice == CouncilVoteChoice.YES) 1 else 0
        val noDelta = if (choice == CouncilVoteChoice.NO) 1 else 0
        val updated = conn.prepareStatement(
            """
            UPDATE mothership_council_proposals
            SET yes_votes = yes_votes + ?, no_votes = no_votes + ?
            WHERE proposal_id = ?
            RETURNING *
            """.trimIndent()
        ).use { stmt ->
            stmt.setInt(1, yesDelta)
            stmt.setInt(2, noDelta)
            stmt.setObject(3, proposalId)
            stmt.executeQuery().use { rs ->
                check(rs.next())
                rs.toProposalRecord()
            }
        }
        MothershipActionResult.ok(updated)
    }

    /**
     * Finalizes voting on [proposalId] after `closesAt` (`INV-MSH-001`, `INV-MSH-002`):
     * - `OPS_MANUAL_REVIEW` (`AMEND_SECURITY_LAW`): transitions to `AWAITING_OPS_REVIEW` and notifies ops (never auto-applies).
     * - `AUTO_ENACT`: transitions to `PASSED` and immediately attempts idempotent [enactPassedProposal].
     * - `DECLARATIVE` (`GENERAL`): transitions to `PASSED`.
     */
    suspend fun finalizeProposal(
        proposalId: UUID,
        nowOverride: Instant? = null,
        executorUuid: UUID? = null
    ): MothershipActionResult<CouncilProposalRecord> {
        val (finalized, transitionedToOpsReview, shouldAutoEnact) = db.dbQuery {
            val conn = jdbcConnection()
            val now = nowOverride ?: conn.fetchDbNow()
            val proposal = lockProposalForUpdate(conn, proposalId)
                ?: return@dbQuery Triple(null as CouncilProposalRecord?, false, false)
            if (proposal.status != CouncilProposalStatus.OPEN) {
                return@dbQuery Triple(proposal, false, false)
            }
            if (now.isBefore(proposal.closesAt)) {
                return@dbQuery Triple(proposal.copy(executionResult = "__TOO_EARLY__"), false, false)
            }

            val totalVotes = proposal.yesVotes + proposal.noVotes
            val passed = totalVotes >= proposal.quorumVotes && proposal.yesVotes > proposal.noVotes
            val liveScope = resolveGovernanceScope(proposal.proposalType, proposal.payloadJson)
            val downgradedFromCouncil = passed &&
                proposal.executionMode == CouncilExecutionMode.AUTO_ENACT &&
                liveScope is GovernanceScopeResult.Scoped &&
                MothershipGovernanceRegistry.effectiveMode(liveScope.service) != GovernanceMode.COUNCIL
            val finalStatus = when {
                totalVotes < proposal.quorumVotes -> CouncilProposalStatus.EXPIRED
                !passed -> CouncilProposalStatus.REJECTED
                proposal.executionMode == CouncilExecutionMode.OPS_MANUAL_REVIEW || downgradedFromCouncil ->
                    CouncilProposalStatus.AWAITING_OPS_REVIEW
                else -> CouncilProposalStatus.PASSED
            }

            val updated = conn.prepareStatement(
                """
                UPDATE mothership_council_proposals
                SET status = ?, finalized_at = NOW()
                WHERE proposal_id = ? AND status = 'OPEN'
                RETURNING *
                """.trimIndent()
            ).use { stmt ->
                stmt.setString(1, finalStatus.name)
                stmt.setObject(2, proposalId)
                stmt.executeQuery().use { rs ->
                    check(rs.next())
                    rs.toProposalRecord()
                }
            }
            Triple(
                updated,
                finalStatus == CouncilProposalStatus.AWAITING_OPS_REVIEW,
                finalStatus == CouncilProposalStatus.PASSED && updated.executionMode == CouncilExecutionMode.AUTO_ENACT
            )
        }

        if (finalized == null) {
            return MothershipActionResult.fail("존재하지 않는 의회 안건입니다: $proposalId")
        }
        if (finalized.executionResult == "__TOO_EARLY__") {
            return MothershipActionResult.fail("아직 투표 마감 시각 전입니다.")
        }

        if (transitionedToOpsReview) {
            events.postAsync(
                CouncilProposalAwaitingOpsReviewEvent(
                    proposalId = finalized.proposalId,
                    proposalType = finalized.proposalType.name,
                    title = finalized.title,
                    proposerUuid = finalized.proposerUuid,
                    payloadJson = finalized.payloadJson,
                    passedAt = finalized.finalizedAt ?: Instant.now()
                )
            )
            val finalizedScope = resolveGovernanceScope(finalized.proposalType, finalized.payloadJson)
            val reviewMessage = when {
                finalizedScope is GovernanceScopeResult.Scoped && finalizedScope.touchesOrbitalLaw ->
                    "가결됨 — 보안 법률 개정 안건은 운영자 검토 대기(AWAITING_OPS_REVIEW)로 등록되었으며 운영진에게 통지되었습니다."
                finalized.executionMode == CouncilExecutionMode.AUTO_ENACT ->
                    "가결됨 — 거버넌스 모드 전환에 따라 자동 집행 대신 운영자 검토 대기(AWAITING_OPS_REVIEW)로 등록되었습니다."
                else ->
                    "가결됨 — 감독(SUPERVISED) 거버넌스 정책에 따라 운영자 검토 대기(AWAITING_OPS_REVIEW)로 등록되었으며 운영진에게 통지되었습니다."
            }
            return MothershipActionResult.ok(finalized, reviewMessage)
        }

        if (shouldAutoEnact) {
            return enactPassedProposal(
                proposalId = finalized.proposalId,
                actorUuid = executorUuid ?: finalized.proposerUuid,
                nowOverride = nowOverride
            )
        }

        return MothershipActionResult.ok(finalized)
    }

    /**
     * Atomically and idempotently enacts a `PASSED` `AUTO_ENACT` Council proposal (`INV-MSH-002`).
     * Concurrent calls serialize cleanly via PostgreSQL `FOR UPDATE` locks; only the first commits mutations.
     */
    suspend fun enactPassedProposal(
        proposalId: UUID,
        actorUuid: UUID,
        nowOverride: Instant? = null
    ): MothershipActionResult<CouncilProposalRecord> {
        val precheck = db.readOnlyJdbc { conn ->
            val p = findProposalTx(conn, proposalId)
            val vesselUuid = readMothershipVesselUuidTx(conn)
            p to vesselUuid
        }
        val initialProposal = precheck.first
            ?: return MothershipActionResult.fail("존재하지 않는 의회 안건입니다: $proposalId")
        if (initialProposal.status == CouncilProposalStatus.ENACTED) {
            return MothershipActionResult.ok(initialProposal, "already enacted")
        }
        if (initialProposal.status != CouncilProposalStatus.PASSED) {
            return MothershipActionResult.fail("집행 가능한 상태(PASSED)가 아닙니다: ${initialProposal.status}")
        }
        if (initialProposal.executionMode != CouncilExecutionMode.AUTO_ENACT) {
            return MothershipActionResult.fail("자동 집행 대상 안건이 아닙니다 (${initialProposal.executionMode}).")
        }

        val decreePort = capabilities.getCapability<CouncilDecreeExecutionPort>()
        var targetVesselUuid = precheck.second
        lateinit var txOutcome: EnactTxOutcome
        for (attempt in 1..2) {
            txOutcome = db.dbQuery {
                val conn = jdbcConnection()
                // Global lock DAG step 1: users (canonical unsigned order BEFORE ensureUserRow & FOR NO KEY UPDATE, INV-CNC-002)
                val usersToLock = buildList {
                    add(actorUuid)
                    initialProposal.targetUserUuid?.let { add(it) }
                    decreePort?.extractLockUserUuids(initialProposal.proposalType.name, initialProposal.payloadJson)
                        ?.let { addAll(it) }
                }.distinct().sortedWith(Comparator { a, b -> compareUuidsUnsigned(a, b) })
                for (u in usersToLock) {
                    SuitEconomyApi.ensureUserRow(conn, u)
                    SuitEconomyApi.lockUserForNoKeyUpdate(conn, u)
                }

                // Global lock DAG step 4: vessels (FOR UPDATE) BEFORE locking proposal row when MOVE_MOTHERSHIP
                val lockedVesselUuid = if (initialProposal.proposalType == CouncilProposalType.MOVE_MOTHERSHIP) {
                    val vid = targetVesselUuid ?: readMothershipVesselUuidTx(conn)
                    if (vid != null) {
                        conn.prepareStatement("SELECT 1 FROM vessels WHERE vessel_uuid = ? FOR UPDATE").use { st ->
                            st.setObject(1, vid)
                            st.executeQuery().close()
                        }
                    }
                    vid
                } else {
                    null
                }

                // Global lock DAG step 5: mothership_council_proposals (FOR UPDATE)
                val proposal = lockProposalForUpdate(conn, proposalId)
                if (proposal == null) {
                    rollback()
                    return@dbQuery EnactTxOutcome(MothershipActionResult.fail("존재하지 않는 의회 안건입니다: $proposalId"))
                }
                if (proposal.status == CouncilProposalStatus.ENACTED) {
                    rollback()
                    return@dbQuery EnactTxOutcome(MothershipActionResult.ok(proposal, "already enacted"))
                }
                if (proposal.status != CouncilProposalStatus.PASSED) {
                    rollback()
                    return@dbQuery EnactTxOutcome(MothershipActionResult.fail("안건 상태가 변경되어 집행할 수 없습니다: ${proposal.status}"))
                }
                val liveScope = resolveGovernanceScope(proposal.proposalType, proposal.payloadJson)
                if (liveScope is GovernanceScopeResult.Invalid) {
                    rollback()
                    return@dbQuery EnactTxOutcome(MothershipActionResult.fail(liveScope.message))
                }
                if (liveScope is GovernanceScopeResult.Scoped) {
                    val liveMode = MothershipGovernanceRegistry.effectiveMode(liveScope.service)
                    if (liveMode != GovernanceMode.COUNCIL) {
                        rollback()
                        return@dbQuery EnactTxOutcome(
                            MothershipActionResult.fail(
                                "'${liveScope.service.displayName}' 서비스의 현재 거버넌스 모드가 ${liveMode.name}이므로 의회 자동 집행을 실행할 수 없습니다."
                            )
                        )
                    }
                }

                executeProposalActionInTx(
                    proposal = proposal,
                    actorUuid = actorUuid,
                    effectivePayloadJson = proposal.payloadJson,
                    reason = "council proposal ${proposal.proposalId}",
                    isManualOpsReview = false,
                    lockedVesselUuid = lockedVesselUuid,
                    nowOverride = nowOverride,
                    decreePort = decreePort
                )
            }
            val swapUuid = txOutcome.retryWithVesselUuid
            if (swapUuid == null || attempt >= 2) break
            targetVesselUuid = swapUuid
        }

        applyPostCommitSideEffects(txOutcome, decreePort)
        return txOutcome.result
    }

    /**
     * Direct operator Mothership orbital move bypassing the 1h+ Council vote (`OPERATOR` mode / emergency launch override, `INV-GOV-001`).
     * Strictly follows global lock DAG: `users (FOR NO KEY UPDATE) -> vessels (FOR UPDATE) -> mothership_state (FOR UPDATE)`.
     */
    suspend fun operatorMoveMothership(
        actorUuid: UUID,
        planetKey: String,
        reason: String,
        nowOverride: Instant? = null
    ): MothershipActionResult<MothershipStateRecord> {
        val cleanKey = planetKey.trim().lowercase()
        val cleanReason = reason.trim()
        if (cleanKey.isEmpty()) return MothershipActionResult.fail("목적지 planetKey가 비어 있습니다.")
        if (cleanReason.isEmpty()) return MothershipActionResult.fail("모선 이동 감사 사유(reason)는 필수입니다.")

        var targetVesselUuid = db.readOnlyJdbc { conn -> readMothershipVesselUuidTx(conn) }
        val decreePort = capabilities.getCapability<CouncilDecreeExecutionPort>()
        data class OpMoveOutcome(
            val result: MothershipActionResult<MothershipStateRecord>,
            val movedEvent: MothershipOrbitedPlanetChangedEvent? = null,
            val retryWithVesselUuid: UUID? = null
        )

        lateinit var outcome: OpMoveOutcome
        for (attempt in 1..2) {
            outcome = db.dbQuery {
                val conn = jdbcConnection()
                SuitEconomyApi.ensureUserRow(conn, actorUuid)
                SuitEconomyApi.lockUserForNoKeyUpdate(conn, actorUuid)

                val vid = targetVesselUuid ?: readMothershipVesselUuidTx(conn)
                if (vid != null) {
                    conn.prepareStatement("SELECT 1 FROM vessels WHERE vessel_uuid = ? FOR UPDATE").use { st ->
                        st.setObject(1, vid)
                        st.executeQuery().close()
                    }
                }
                val state = lockMothershipStateForUpdate(conn)
                val boundVessel = state.mothershipVesselUuid
                if (boundVessel != null && boundVessel != vid) {
                    rollback()
                    return@dbQuery OpMoveOutcome(
                        result = MothershipActionResult.fail("모선 바인딩 변경으로 트랜잭션을 재시도합니다."),
                        retryWithVesselUuid = boundVessel
                    )
                }
                val vesselUuid = boundVessel ?: vid ?: run {
                    rollback()
                    return@dbQuery OpMoveOutcome(MothershipActionResult.fail("모선 함선(mothership_vessel_uuid)이 아직 바인딩되지 않았습니다. /ops mothership bind-vessel로 먼저 연결하세요."))
                }
                val target = decreePort?.resolvePlanetWarpTargetInTx(conn, cleanKey) ?: run {
                    rollback()
                    return@dbQuery OpMoveOutcome(MothershipActionResult.fail("등록되지 않은 행성입니다: $cleanKey (/ops planet register로 먼저 등록하세요)"))
                }
                val destCoords = VesselCoordinates(
                    dimensionId = target.dimensionId,
                    x = target.warpX,
                    y = target.warpY,
                    z = target.warpZ
                )
                val warpRes = vesselService.executeWarpInConnection(
                    conn = conn,
                    actorUuid = actorUuid,
                    vesselUuid = vesselUuid,
                    destination = destCoords,
                    nowOverride = nowOverride,
                    isAuthorized = true
                )
                val warpData = warpRes.data
                if (!warpRes.success || warpData == null) {
                    rollback()
                    return@dbQuery OpMoveOutcome(MothershipActionResult.fail(warpRes.message))
                }

                val updatedState = conn.prepareStatement(
                    """
                    UPDATE mothership_state
                    SET orbited_planet_key = ?,
                        orbited_dimension_id = ?,
                        last_moved_proposal_id = NULL,
                        updated_at = NOW()
                    WHERE state_id = 'MAIN'
                    RETURNING *
                    """.trimIndent()
                ).use { st ->
                    st.setString(1, target.planetKey)
                    st.setString(2, target.dimensionId)
                    st.executeQuery().use { rs ->
                        check(rs.next())
                        rs.toMothershipStateRecord()
                    }
                }
                OpMoveOutcome(
                    result = MothershipActionResult.ok(
                        updatedState,
                        "운영 직할로 모선을 행성 [${target.planetKey}](${target.dimensionId}) 궤도로 이동했습니다 (연료 ${warpData.warpWave.fuelSpent} 소비, 사유: $cleanReason)."
                    ),
                    movedEvent = MothershipOrbitedPlanetChangedEvent(
                        vesselUuid = vesselUuid,
                        previousPlanetKey = state.orbitedPlanetKey,
                        previousDimensionId = state.orbitedDimensionId,
                        newPlanetKey = target.planetKey,
                        newDimensionId = target.dimensionId,
                        movedByProposalId = null,
                        occurredAt = nowOverride ?: Instant.now()
                    )
                )
            }
            val swapUuid = outcome.retryWithVesselUuid
            if (swapUuid == null || attempt >= 2) break
            targetVesselUuid = swapUuid
        }

        if (outcome.result.success) {
            decreePort?.refreshSecurityCachesAfterCommit()
            outcome.movedEvent?.let { events.postAsync(it) }
        }
        return outcome.result
    }

    // ---- CouncilOpsReviewPort (Manual Review Queue for SUPERVISED & AMEND_SECURITY_LAW & Layer-1 Veto) ----

    override suspend fun listPendingOpsReviews(): List<CouncilPendingReviewSummary> = db.readOnlyJdbc { conn ->
        conn.prepareStatement(
            """
            SELECT proposal_id, proposal_type, title, description, proposer_uuid, payload_json::text AS payload_text,
                   yes_votes, no_votes, finalized_at
            FROM mothership_council_proposals
            WHERE status = 'AWAITING_OPS_REVIEW'
            ORDER BY finalized_at ASC NULLS LAST, created_at ASC
            """.trimIndent()
        ).use { st ->
            st.executeQuery().use { rs ->
                buildList {
                    while (rs.next()) {
                        add(
                            CouncilPendingReviewSummary(
                                proposalId = rs.getObject("proposal_id", UUID::class.java),
                                proposalType = rs.getString("proposal_type"),
                                title = rs.getString("title"),
                                description = rs.getString("description"),
                                proposerUuid = rs.getObject("proposer_uuid", UUID::class.java),
                                payloadJson = rs.getString("payload_text") ?: "{}",
                                yesVotes = rs.getInt("yes_votes"),
                                noVotes = rs.getInt("no_votes"),
                                finalizedAt = rs.getTimestamp("finalized_at")?.toInstant()
                            )
                        )
                    }
                }
            }
        }
    }

    override suspend fun approveReviewedProposal(
        proposalId: UUID,
        reviewerUuid: UUID?,
        overridePayloadJson: String?,
        reason: String
    ): Pair<Boolean, String> {
        val cleanReason = reason.trim()
        if (cleanReason.isEmpty()) return false to "운영자 검토 감사 사유(reason)는 필수입니다."
        val precheck = db.readOnlyJdbc { conn ->
            val p = findProposalTx(conn, proposalId)
            val vesselUuid = readMothershipVesselUuidTx(conn)
            p to vesselUuid
        }
        val initialProposal = precheck.first
            ?: return false to "존재하지 않는 의회 안건입니다: $proposalId"
        if (initialProposal.status != CouncilProposalStatus.AWAITING_OPS_REVIEW) {
            return false to "운영자 검토 대기 상태(AWAITING_OPS_REVIEW)가 아닙니다: ${initialProposal.status}"
        }

        val effectivePayloadRaw = overridePayloadJson?.trim()?.takeIf { it.isNotEmpty() } ?: initialProposal.payloadJson
        val effectivePayload = normalizeAndValidatePayload(
            initialProposal.proposalType,
            effectivePayloadRaw,
            initialProposal.targetUserUuid,
            initialProposal.targetRole
        ) ?: return false to "반영할 페이로드 JSON이 유효하지 않습니다."
        val scope = resolveGovernanceScope(initialProposal.proposalType, effectivePayload)
        if (scope is GovernanceScopeResult.Invalid) {
            return false to scope.message
        }

        val decreePort = capabilities.getCapability<CouncilDecreeExecutionPort>()
        val requiresPlanetsPort = (scope is GovernanceScopeResult.Scoped && scope.touchesOrbitalLaw) ||
            initialProposal.proposalType == CouncilProposalType.SET_PLANET_SECURITY ||
            initialProposal.proposalType == CouncilProposalType.AMNESTY_DEAL
        if (requiresPlanetsPort && decreePort == null) {
            return false to ":suit-planets 모듈이 로드되지 않아 해당 안건을 반영할 수 없습니다."
        }

        var targetVesselUuid = precheck.second
        lateinit var txOutcome: EnactTxOutcome
        for (attempt in 1..2) {
            txOutcome = db.dbQuery {
                val conn = jdbcConnection()
                // Global lock DAG step 1: canonical users before vessels & proposal row
                val usersToLock = buildList {
                    reviewerUuid?.let { add(it) }
                    initialProposal.targetUserUuid?.let { add(it) }
                    decreePort?.extractLockUserUuids(initialProposal.proposalType.name, effectivePayload)
                        ?.let { addAll(it) }
                }.distinct().sortedWith(Comparator { a, b -> compareUuidsUnsigned(a, b) })
                for (u in usersToLock) {
                    SuitEconomyApi.ensureUserRow(conn, u)
                    SuitEconomyApi.lockUserForNoKeyUpdate(conn, u)
                }

                val lockedVesselUuid = if (initialProposal.proposalType == CouncilProposalType.MOVE_MOTHERSHIP) {
                    val vid = targetVesselUuid ?: readMothershipVesselUuidTx(conn)
                    if (vid != null) {
                        conn.prepareStatement("SELECT 1 FROM vessels WHERE vessel_uuid = ? FOR UPDATE").use { st ->
                            st.setObject(1, vid)
                            st.executeQuery().close()
                        }
                    }
                    vid
                } else {
                    null
                }

                val proposal = lockProposalForUpdate(conn, proposalId)
                if (proposal == null) {
                    rollback()
                    return@dbQuery EnactTxOutcome(MothershipActionResult.fail("존재하지 않는 의회 안건입니다: $proposalId"))
                }
                if (proposal.status != CouncilProposalStatus.AWAITING_OPS_REVIEW) {
                    rollback()
                    return@dbQuery EnactTxOutcome(MothershipActionResult.fail("운영자 검토 대기 상태(AWAITING_OPS_REVIEW)가 아닙니다: ${proposal.status}"))
                }

                executeProposalActionInTx(
                    proposal = proposal,
                    actorUuid = reviewerUuid,
                    effectivePayloadJson = effectivePayload,
                    reason = cleanReason,
                    isManualOpsReview = true,
                    lockedVesselUuid = lockedVesselUuid,
                    nowOverride = null,
                    decreePort = decreePort
                )
            }
            val swapUuid = txOutcome.retryWithVesselUuid
            if (swapUuid == null || attempt >= 2) break
            targetVesselUuid = swapUuid
        }

        applyPostCommitSideEffects(txOutcome, decreePort)
        val msg = txOutcome.result.message.ifBlank { txOutcome.result.data?.executionResult.orEmpty() }
        return txOutcome.result.success to msg
    }

    override suspend fun vetoProposal(
        proposalId: UUID,
        reviewerUuid: UUID?,
        reason: String
    ): Pair<Boolean, String> {
        val cleanReason = reason.trim()
        if (cleanReason.isEmpty()) return false to "거부(veto) 감사 사유는 필수입니다."
        return db.dbQuery {
            val conn = jdbcConnection()
            if (reviewerUuid != null) {
                SuitEconomyApi.ensureUserRow(conn, reviewerUuid)
                SuitEconomyApi.lockUserForNoKeyUpdate(conn, reviewerUuid)
            }

            val proposal = lockProposalForUpdate(conn, proposalId)
                ?: return@dbQuery false to "존재하지 않는 의회 안건입니다: $proposalId"
            if (proposal.status !in setOf(
                    CouncilProposalStatus.OPEN,
                    CouncilProposalStatus.PASSED,
                    CouncilProposalStatus.AWAITING_OPS_REVIEW
                )
            ) {
                return@dbQuery false to "거부할 수 없는 상태입니다: ${proposal.status}"
            }

            conn.prepareStatement(
                """
                UPDATE mothership_council_proposals
                SET status = 'VETOED',
                    reviewed_by = ?,
                    reviewed_at = NOW(),
                    review_note = ?,
                    execution_result = 'VETOED_BY_OPS'
                WHERE proposal_id = ?
                """.trimIndent()
            ).use { st ->
                st.setObject(1, reviewerUuid)
                st.setString(2, cleanReason.take(512))
                st.setObject(3, proposalId)
                st.executeUpdate()
            }
            true to "의회 안건 [$proposalId]을 Layer-1 운영자 권한으로 거부(VETOED)했습니다."
        }
    }

    // ---- Mothership Orbital State & Read Queries ----

    suspend fun bindMothershipVessel(
        vesselUuid: UUID,
        initialPlanetKey: String? = null,
        initialDimensionId: String? = null
    ): MothershipActionResult<MothershipStateRecord> {
        val cleanPlanetKey = initialPlanetKey?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        val outcome = db.dbQuery {
            val conn = jdbcConnection()
            // Global lock DAG: vessels (FOR UPDATE) -> mothership_state (FOR UPDATE) (`INV-MOD-003`, `S4-02`)
            val vesselRow = conn.prepareStatement(
                "SELECT vessel_class, status FROM vessels WHERE vessel_uuid = ? FOR UPDATE"
            ).use { st ->
                st.setObject(1, vesselUuid)
                st.executeQuery().use { rs ->
                    if (!rs.next()) null
                    else rs.getString("vessel_class") to rs.getString("status")
                }
            }
            if (vesselRow == null || vesselRow.first != VesselClass.MOTHERSHIP.name) {
                return@dbQuery MothershipActionResult.fail<MothershipStateRecord>("MOTHERSHIP 함급 함선($vesselUuid)을 찾을 수 없습니다.")
            }
            if (vesselRow.second == VesselStatus.DECOMMISSIONED.name) {
                return@dbQuery MothershipActionResult.fail<MothershipStateRecord>("퇴역(DECOMMISSIONED)된 함선은 모선으로 지정할 수 없습니다 ($vesselUuid).")
            }
            lockMothershipStateForUpdate(conn)
            val record = conn.prepareStatement(
                """
                UPDATE mothership_state
                SET mothership_vessel_uuid = ?,
                    orbited_planet_key = COALESCE(?, orbited_planet_key),
                    orbited_dimension_id = COALESCE(?, orbited_dimension_id),
                    updated_at = NOW()
                WHERE state_id = 'MAIN'
                RETURNING *
                """.trimIndent()
            ).use { st ->
                st.setObject(1, vesselUuid)
                if (cleanPlanetKey != null) st.setString(2, cleanPlanetKey) else st.setNull(2, Types.VARCHAR)
                if (initialDimensionId != null) st.setString(3, initialDimensionId) else st.setNull(3, Types.VARCHAR)
                st.executeQuery().use { rs ->
                    check(rs.next())
                    rs.toMothershipStateRecord()
                }
            }
            MothershipActionResult.ok(record)
        }

        if (outcome.success) {
            capabilities.getCapability<CouncilDecreeExecutionPort>()?.refreshSecurityCachesAfterCommit()
        }
        return outcome
    }

    suspend fun getMothershipState(): MothershipStateRecord = db.readOnlyJdbc { conn ->
        conn.prepareStatement("SELECT * FROM mothership_state WHERE state_id = 'MAIN'").use { st ->
            st.executeQuery().use { rs ->
                if (rs.next()) rs.toMothershipStateRecord()
                else MothershipStateRecord("MAIN", null, null, null, null, Instant.EPOCH)
            }
        }
    }

    suspend fun findProposal(proposalId: UUID): CouncilProposalRecord? = db.readOnlyJdbc { conn ->
        findProposalTx(conn, proposalId)
    }

    suspend fun listProposals(
        statusFilter: CouncilProposalStatus? = null,
        limit: Int = 20
    ): List<CouncilProposalRecord> = db.readOnlyJdbc { conn ->
        val bounded = limit.coerceIn(1, 100)
        val sql = if (statusFilter != null) {
            "SELECT * FROM mothership_council_proposals WHERE status = ? ORDER BY created_at DESC LIMIT ?"
        } else {
            "SELECT * FROM mothership_council_proposals ORDER BY created_at DESC LIMIT ?"
        }
        conn.prepareStatement(sql).use { st ->
            if (statusFilter != null) {
                st.setString(1, statusFilter.name)
                st.setInt(2, bounded)
            } else {
                st.setInt(1, bounded)
            }
            st.executeQuery().use { rs ->
                buildList {
                    while (rs.next()) add(rs.toProposalRecord())
                }
            }
        }
    }

    /**
     * Atomically commissions a new guild ship or personal craft at the Mothership Shipyard:
     * locks `users (FOR NO KEY UPDATE)`, checks idempotency key, debits balance, inserts `vessels`
     * and `mothership_shipyard_orders` in a single PostgreSQL transaction (`INV-CONS-001`, `INV-CNC-002`).
     */
    suspend fun commissionVessel(
        buyerUuid: UUID,
        ownerType: VesselOwnerType,
        ownerId: UUID,
        vesselClass: VesselClass,
        displayName: String,
        hullTier: Int,
        costCoins: Long,
        maxFuel: Long = 10_000L * hullTier,
        spawnCoordinates: VesselCoordinates = VesselCoordinates("minecraft:overworld", 0.0, 128.0, 0.0),
        idempotencyKey: UUID? = null
    ): MothershipActionResult<ShipyardCommissionResult> {
        if (ownerType == VesselOwnerType.PUBLIC || vesselClass == VesselClass.MOTHERSHIP) {
            return MothershipActionResult.fail("조선소에서는 길드 함선 또는 소형 개인정만 건조할 수 있습니다.")
        }
        val validPairing = (ownerType == VesselOwnerType.GUILD && vesselClass == VesselClass.GUILD_SHIP) ||
            (ownerType == VesselOwnerType.PLAYER && vesselClass == VesselClass.PERSONAL_CRAFT)
        if (!validPairing) {
            return MothershipActionResult.fail("함선 소유 주체($ownerType)와 함급($vesselClass) 조합이 일치하지 않습니다.")
        }
        if (ownerType == VesselOwnerType.PLAYER && ownerId != buyerUuid) {
            return MothershipActionResult.fail("소형 개인정은 구매자 본인 소유로만 건조할 수 있습니다.")
        }
        val cleanName = displayName.trim()
        if (cleanName.isBlank() || cleanName.length > 128) return MothershipActionResult.fail("함선 이름이 유효하지 않습니다.")
        if (hullTier !in 1..10) return MothershipActionResult.fail("선체 티어는 1..10 범위여야 합니다.")
        if (costCoins <= 0L) return MothershipActionResult.fail("건조 비용은 1 이상이어야 합니다.")
        if (maxFuel <= 0L) return MothershipActionResult.fail("최대 연료 용량은 1 이상이어야 합니다.")
        if (!spawnCoordinates.x.isFinite() || !spawnCoordinates.y.isFinite() || !spawnCoordinates.z.isFinite()) {
            return MothershipActionResult.fail("유효하지 않은 스폰 좌표입니다.")
        }
        if (ownerType == VesselOwnerType.GUILD) {
            val permissionApi = capabilities.getCapability<SuitPermissionApi>()
                ?: return MothershipActionResult.fail("길드 권한 검증 서비스(SuitPermissionApi)가 초기화되지 않아 길드 함선을 건조할 수 없습니다.")
            if (!permissionApi.hasGuildPermission(buyerUuid, ownerId, GUILD_SHIP_COMMISSION_PERMISSION_BIT)) {
                return MothershipActionResult.fail("해당 길드의 함선 건조 권한(ZONE_MANAGE)이 없습니다.")
            }
        }

        return try {
            db.dbQuery {
                val conn = jdbcConnection()
                SuitEconomyApi.ensureUserRow(conn, buyerUuid)
                SuitEconomyApi.lockUserForNoKeyUpdate(conn, buyerUuid)

                if (idempotencyKey != null) {
                    val existing = findOrderByIdempotencyTx(conn, buyerUuid, idempotencyKey)
                    if (existing != null) {
                        val existingVessel = vesselService.findVesselTx(conn, existing.vesselUuid)
                            ?: error("Shipyard order ${existing.orderId} missing vessel ${existing.vesselUuid}")
                        return@dbQuery MothershipActionResult.ok(
                            ShipyardCommissionResult(existing, existingVessel, idempotentReplay = true),
                            "idempotent replay"
                        )
                    }
                }

                val remaining = SuitEconomyApi.tryDebitLocked(conn, buyerUuid, costCoins)
                    ?: return@dbQuery MothershipActionResult.fail("건조 비용 잔고가 부족합니다 (필요: $costCoins).")
                check(remaining >= 0L)

                val vessel = vesselService.insertVesselTx(
                    conn = conn,
                    vesselUuid = UUID.randomUUID(),
                    vesselClass = vesselClass,
                    ownerType = ownerType,
                    ownerId = ownerId,
                    zoneId = null,
                    displayName = cleanName,
                    hullTier = hullTier,
                    fuel = maxFuel,
                    maxFuel = maxFuel,
                    coordinates = spawnCoordinates
                )

                val order = conn.prepareStatement(
                    """
                    INSERT INTO mothership_shipyard_orders (
                        order_id, buyer_uuid, owner_type, owner_id, vessel_class, display_name,
                        hull_tier, cost_coins, status, vessel_uuid, idempotency_key, created_at, completed_at
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, 'COMPLETED', ?, ?, NOW(), NOW())
                    RETURNING *
                    """.trimIndent()
                ).use { stmt ->
                    stmt.setObject(1, UUID.randomUUID())
                    stmt.setObject(2, buyerUuid)
                    stmt.setString(3, ownerType.name)
                    stmt.setObject(4, ownerId)
                    stmt.setString(5, vesselClass.name)
                    stmt.setString(6, cleanName)
                    stmt.setInt(7, hullTier)
                    stmt.setLong(8, costCoins)
                    stmt.setObject(9, vessel.vesselUuid)
                    if (idempotencyKey != null) stmt.setObject(10, idempotencyKey) else stmt.setNull(10, Types.OTHER)
                    stmt.executeQuery().use { rs ->
                        check(rs.next())
                        rs.toShipyardOrderRecord()
                    }
                }
                MothershipActionResult.ok(ShipyardCommissionResult(order, vessel))
            }
        } catch (ex: Exception) {
            if (idempotencyKey != null && isPostgresUniqueViolation(ex)) {
                db.readOnlyJdbc { conn ->
                    val existing = findOrderByIdempotencyTx(conn, buyerUuid, idempotencyKey)
                    if (existing != null) {
                        val existingVessel = vesselService.findVesselTx(conn, existing.vesselUuid)
                        if (existingVessel != null) {
                            return@readOnlyJdbc MothershipActionResult.ok(
                                ShipyardCommissionResult(existing, existingVessel, idempotentReplay = true),
                                "idempotent replay"
                            )
                        }
                    }
                    MothershipActionResult.fail("동시 요청에서 이미 처리된 멱등키입니다.")
                }
            } else {
                throw ex
            }
        }
    }

    private sealed interface GovernanceScopeResult {
        data object General : GovernanceScopeResult
        data class Scoped(
            val service: MothershipGovernanceService,
            val touchesOrbitalLaw: Boolean = false
        ) : GovernanceScopeResult
        data class Invalid(val message: String) : GovernanceScopeResult
    }

    private data class EnactTxOutcome(
        val result: MothershipActionResult<CouncilProposalRecord>,
        val refreshParamsAfterCommit: Boolean = false,
        val refreshAuthzAfterCommit: Boolean = false,
        val refreshSecurityAfterCommit: Boolean = false,
        val orbitedChangedEvent: MothershipOrbitedPlanetChangedEvent? = null,
        val retryWithVesselUuid: UUID? = null
    )

    private suspend fun applyPostCommitSideEffects(
        txOutcome: EnactTxOutcome,
        decreePort: CouncilDecreeExecutionPort?
    ) {
        if (txOutcome.refreshParamsAfterCommit) {
            DynamicParameterRegistry.loadFromDatabase(db)
        }
        if (txOutcome.refreshAuthzAfterCommit) {
            SuitAuthzEngine.snapshotCache.refreshFromDatabase(db)
        }
        if (txOutcome.refreshSecurityAfterCommit) {
            decreePort?.refreshSecurityCachesAfterCommit()
        }
        txOutcome.orbitedChangedEvent?.let { events.postAsync(it) }
    }

    private fun prd.minecraft.suit.database.SuitTransaction.executeProposalActionInTx(
        proposal: CouncilProposalRecord,
        actorUuid: UUID?,
        effectivePayloadJson: String,
        reason: String,
        isManualOpsReview: Boolean,
        lockedVesselUuid: UUID?,
        nowOverride: Instant?,
        decreePort: CouncilDecreeExecutionPort?
    ): EnactTxOutcome {
        val conn = connection
        val proposalId = proposal.proposalId
        fun recordOutcomeSuccess(
            resultSummary: String,
            refreshParams: Boolean = false,
            refreshAuthz: Boolean = false,
            refreshSecurity: Boolean = false,
            movedEvent: MothershipOrbitedPlanetChangedEvent? = null
        ): EnactTxOutcome {
            val enacted = if (isManualOpsReview) {
                markReviewedProposalEnactedTx(conn, proposalId, effectivePayloadJson, actorUuid, reason, resultSummary)
            } else {
                markProposalEnactedTx(conn, proposalId, resultSummary)
            }
            return EnactTxOutcome(
                result = MothershipActionResult.ok(enacted, resultSummary),
                refreshParamsAfterCommit = refreshParams,
                refreshAuthzAfterCommit = refreshAuthz,
                refreshSecurityAfterCommit = refreshSecurity,
                orbitedChangedEvent = movedEvent
            )
        }

        return when (proposal.proposalType) {
            CouncilProposalType.MOVE_MOTHERSHIP -> {
                val payloadNode = parseJsonOrNull(effectivePayloadJson) ?: run {
                    rollback()
                    return EnactTxOutcome(MothershipActionResult.fail("MOVE_MOTHERSHIP 페이로드가 손상되었습니다."))
                }
                val targetPlanetKey = payloadNode.path("planetKey").asText("").trim().lowercase()
                if (targetPlanetKey.isEmpty()) {
                    rollback()
                    return EnactTxOutcome(MothershipActionResult.fail("목적지 planetKey가 비어 있습니다."))
                }

                // Global lock DAG step 6: mothership_state (FOR UPDATE)
                val state = lockMothershipStateForUpdate(conn)
                val boundVessel = state.mothershipVesselUuid
                if (boundVessel != null && boundVessel != lockedVesselUuid) {
                    rollback()
                    return EnactTxOutcome(
                        MothershipActionResult.fail("모선 바인딩 변경으로 트랜잭션을 재시도합니다."),
                        retryWithVesselUuid = boundVessel
                    )
                }
                val vesselUuid = boundVessel ?: lockedVesselUuid ?: run {
                    if (isManualOpsReview) {
                        rollback()
                        return EnactTxOutcome(MothershipActionResult.fail("모선 함선(mothership_vessel_uuid)이 아직 바인딩되지 않았습니다."))
                    }
                    return EnactTxOutcome(recordDeferredOutcome(conn, proposalId, "모선 함선(mothership_vessel_uuid)이 아직 바인딩되지 않았습니다."))
                }

                val target = decreePort?.resolvePlanetWarpTargetInTx(conn, targetPlanetKey)
                if (decreePort != null && target == null) {
                    if (isManualOpsReview) {
                        rollback()
                        return EnactTxOutcome(MothershipActionResult.fail("등록되지 않은 행성입니다: $targetPlanetKey"))
                    }
                    return EnactTxOutcome(recordDeferredOutcome(conn, proposalId, "등록되지 않은 행성입니다: $targetPlanetKey"))
                }
                val canonicalPlanetKey = target?.planetKey ?: targetPlanetKey
                val destDim = target?.dimensionId
                    ?: payloadNode.path("dimensionId").asText("").trim().takeIf { it.isNotEmpty() }
                    ?: run {
                        if (isManualOpsReview) {
                            rollback()
                            return EnactTxOutcome(MothershipActionResult.fail("등록되지 않은 행성입니다: $canonicalPlanetKey"))
                        }
                        return EnactTxOutcome(recordDeferredOutcome(conn, proposalId, "등록되지 않은 행성입니다: $canonicalPlanetKey"))
                    }
                val destCoords = VesselCoordinates(
                    dimensionId = destDim,
                    x = target?.warpX ?: payloadNode.path("warpX").asDouble(0.0),
                    y = target?.warpY ?: payloadNode.path("warpY").asDouble(192.0),
                    z = target?.warpZ ?: payloadNode.path("warpZ").asDouble(0.0)
                )

                val warpRes = vesselService.executeWarpInConnection(
                    conn = conn,
                    actorUuid = actorUuid,
                    vesselUuid = vesselUuid,
                    destination = destCoords,
                    nowOverride = nowOverride,
                    isAuthorized = true
                )
                val warpData = warpRes.data
                if (!warpRes.success || warpData == null) {
                    if (isManualOpsReview) {
                        rollback()
                        return EnactTxOutcome(MothershipActionResult.fail(warpRes.message))
                    }
                    return EnactTxOutcome(recordDeferredOutcome(conn, proposalId, warpRes.message))
                }

                conn.prepareStatement(
                    """
                    UPDATE mothership_state
                    SET orbited_planet_key = ?,
                        orbited_dimension_id = ?,
                        last_moved_proposal_id = ?,
                        updated_at = NOW()
                    WHERE state_id = 'MAIN'
                    """.trimIndent()
                ).use { st ->
                    st.setString(1, canonicalPlanetKey)
                    st.setString(2, destDim)
                    st.setObject(3, proposalId)
                    st.executeUpdate()
                }

                recordOutcomeSuccess(
                    resultSummary = "모선이 행성 [$canonicalPlanetKey]($destDim) 궤도로 이동했습니다 (연료 ${warpData.warpWave.fuelSpent} 소비).",
                    refreshSecurity = true,
                    movedEvent = MothershipOrbitedPlanetChangedEvent(
                        vesselUuid = vesselUuid,
                        previousPlanetKey = state.orbitedPlanetKey,
                        previousDimensionId = state.orbitedDimensionId,
                        newPlanetKey = canonicalPlanetKey,
                        newDimensionId = destDim,
                        movedByProposalId = proposalId,
                        occurredAt = nowOverride ?: Instant.now()
                    )
                )
            }

            CouncilProposalType.SET_PLANET_SECURITY,
            CouncilProposalType.AMNESTY_DEAL -> {
                if (decreePort == null) {
                    if (isManualOpsReview) {
                        rollback()
                        return EnactTxOutcome(MothershipActionResult.fail(":suit-planets 모듈이 로드되지 않아 집행할 수 없습니다."))
                    }
                    return EnactTxOutcome(recordDeferredOutcome(conn, proposalId, ":suit-planets 모듈이 로드되지 않아 집행을 보류합니다."))
                }
                val decreeSavepoint = conn.setSavepoint("council_decree")
                val outcome = decreePort.executePassedDecreeInTx(
                    conn = conn,
                    proposalId = proposalId,
                    proposalType = proposal.proposalType.name,
                    payloadJson = effectivePayloadJson,
                    actorUuid = actorUuid
                )
                if (!outcome.success) {
                    return if (outcome.deferred && !isManualOpsReview) {
                        conn.rollback(decreeSavepoint)
                        conn.releaseSavepoint(decreeSavepoint)
                        EnactTxOutcome(recordDeferredOutcome(conn, proposalId, outcome.message))
                    } else {
                        rollback()
                        EnactTxOutcome(MothershipActionResult.fail(outcome.message))
                    }
                }
                conn.releaseSavepoint(decreeSavepoint)
                recordOutcomeSuccess(resultSummary = outcome.message, refreshSecurity = true)
            }

            CouncilProposalType.APPOINT_ROLE -> {
                val targetUser = proposal.targetUserUuid ?: run {
                    rollback()
                    return EnactTxOutcome(MothershipActionResult.fail("임명 대상 targetUserUuid가 없습니다."))
                }
                val roleRel = proposal.targetRole?.lowercase() ?: run {
                    rollback()
                    return EnactTxOutcome(MothershipActionResult.fail("임명 역할 targetRole이 없습니다."))
                }
                val (ns, objId) = when (roleRel) {
                    "key_figure" -> "server" to "global"
                    "council_member", "judiciary" -> "mothership" to "main"
                    else -> {
                        rollback()
                        return EnactTxOutcome(MothershipActionResult.fail("허용되지 않은 임명 역할입니다: $roleRel"))
                    }
                }
                val expiresAt = proposal.roleTtlSeconds?.takeIf { it > 0L }?.let {
                    (nowOverride ?: Instant.now()).plus(Duration.ofSeconds(it))
                }
                SuitAuthzEngine.writeTuplesInConnection(
                    conn,
                    listOf(TupleMutation.Upsert(AuthzObject(ns, objId), roleRel, AuthzSubject.user(targetUser), expiresAt)),
                    actorUuid,
                    if (isManualOpsReview) "ops approved council appointment $proposalId: $reason" else "council appointment proposal $proposalId"
                )
                recordOutcomeSuccess(
                    resultSummary = "$targetUser 에게 $ns:$objId#$roleRel 임명 완료",
                    refreshAuthz = true
                )
            }

            CouncilProposalType.TREASURY_EVENT -> {
                recordOutcomeSuccess(
                    resultSummary = if (isManualOpsReview) {
                        "운영자 검토 승인 완료 — 국고 이벤트 안건 집행 승인"
                    } else {
                        "국고 이벤트 안건 가결 확인 완료 (OpsEventScheduler에서 집행 가능)"
                    }
                )
            }

            CouncilProposalType.AMEND_SECURITY_LAW -> {
                val scope = resolveGovernanceScope(proposal.proposalType, effectivePayloadJson)
                if (scope !is GovernanceScopeResult.Scoped) {
                    rollback()
                    val err = (scope as? GovernanceScopeResult.Invalid)?.message ?: "지원되지 않는 정책 안건 페이로드입니다."
                    return EnactTxOutcome(MothershipActionResult.fail(err))
                }
                if (scope.touchesOrbitalLaw) {
                    if (!isManualOpsReview) {
                        rollback()
                        return EnactTxOutcome(MothershipActionResult.fail("궤도 보안 법률 개정은 운영자 수동 검토(AWAITING_OPS_REVIEW)만 허용됩니다."))
                    }
                    if (decreePort == null) {
                        rollback()
                        return EnactTxOutcome(MothershipActionResult.fail(":suit-planets 모듈이 로드되지 않아 보안 법률 개정을 반영할 수 없습니다."))
                    }
                    val outcome = decreePort.applyReviewedSecurityLawInTx(
                        conn = conn,
                        proposalId = proposalId,
                        effectivePayloadJson = effectivePayloadJson,
                        reviewerUuid = actorUuid,
                        reason = reason
                    )
                    if (!outcome.success) {
                        rollback()
                        return EnactTxOutcome(MothershipActionResult.fail(outcome.message))
                    }
                    return recordOutcomeSuccess(
                        resultSummary = outcome.message,
                        refreshParams = true,
                        refreshSecurity = true
                    )
                }

                // Pure COUNCIL-tier Mothership policy parameters (bazaar.*, auction.*, showroom.*, safezone.*, suit.*, zone.shield.*)
                val node = parseJsonOrNull(effectivePayloadJson) ?: run {
                    rollback()
                    return EnactTxOutcome(MothershipActionResult.fail("정책 안건 페이로드 JSON 손상"))
                }
                val paramsNode = node.path("parameters")
                if (!paramsNode.isObject || paramsNode.size() == 0) {
                    rollback()
                    return EnactTxOutcome(MothershipActionResult.fail("정책 변경 parameters가 비어 있습니다."))
                }
                val updates = LinkedHashMap<String, String>()
                val fields = paramsNode.properties().iterator()
                while (fields.hasNext()) {
                    val (k, v) = fields.next()
                    updates[k] = v.asText()
                }
                try {
                    DynamicParameterRegistry.updateParametersBatchInConnection(
                        conn = conn,
                        updates = updates,
                        actorUuid = actorUuid,
                        reason = "council[$proposalId]: $reason",
                        allowedTiers = setOf(ParameterAccessTier.COUNCIL)
                    )
                } catch (ex: IllegalArgumentException) {
                    rollback()
                    return EnactTxOutcome(MothershipActionResult.fail(ex.message ?: "정책 파라미터 검증 실패"))
                }
                val prefix = if (isManualOpsReview) "운영자 승인 완료" else "의회 자치 자동 집행"
                recordOutcomeSuccess(
                    resultSummary = "$prefix — ${scope.service.displayName} 설정 ${updates.size}건 반영",
                    refreshParams = true
                )
            }

            CouncilProposalType.GENERAL -> {
                rollback()
                EnactTxOutcome(MothershipActionResult.fail("자동 집행 대상이 아닌 안건 유형입니다: ${proposal.proposalType}"))
            }
        }
    }

    private fun resolveGovernanceScope(
        proposalType: CouncilProposalType,
        payloadJson: String
    ): GovernanceScopeResult = when (proposalType) {
        CouncilProposalType.GENERAL -> GovernanceScopeResult.General
        CouncilProposalType.MOVE_MOTHERSHIP,
        CouncilProposalType.SET_PLANET_SECURITY,
        CouncilProposalType.AMNESTY_DEAL ->
            GovernanceScopeResult.Scoped(MothershipGovernanceService.NAVIGATION_SECURITY)
        CouncilProposalType.APPOINT_ROLE ->
            GovernanceScopeResult.Scoped(MothershipGovernanceService.COUNCIL_APPOINTMENTS)
        CouncilProposalType.TREASURY_EVENT ->
            GovernanceScopeResult.Scoped(MothershipGovernanceService.TREASURY_EVENTS)
        CouncilProposalType.AMEND_SECURITY_LAW -> {
            val node = parseJsonOrNull(payloadJson)
            if (node == null || !node.isObject) {
                GovernanceScopeResult.Invalid("안건 페이로드 JSON 형식이 유효하지 않습니다.")
            } else {
                val paramsNode = node.path("parameters")
                val tiersNode = node.path("indemnityTiers")
                val hasParams = paramsNode.isObject && paramsNode.size() > 0
                val hasTiers = tiersNode.isArray && tiersNode.size() > 0
                if (!hasParams && !hasTiers) {
                    GovernanceScopeResult.Invalid("정책 변경 안건은 parameters 또는 indemnityTiers 중 하나 이상을 포함해야 합니다.")
                } else {
                    val services = LinkedHashSet<MothershipGovernanceService>()
                    var touchesOrbitalLaw = false
                    if (hasTiers) {
                        services.add(MothershipGovernanceService.NAVIGATION_SECURITY)
                        touchesOrbitalLaw = true
                    }
                    var invalidKeyMsg: String? = null
                    if (hasParams) {
                        val fields = paramsNode.properties().iterator()
                        while (fields.hasNext()) {
                            val (k, _) = fields.next()
                            val svc = MothershipGovernanceRegistry.serviceForParameterKey(k)
                            if (svc == null) {
                                invalidKeyMsg = "의회 안건으로 변경할 수 없는 설정 키입니다: $k"
                                break
                            }
                            services.add(svc)
                            if (k.startsWith("planets.law.")) {
                                touchesOrbitalLaw = true
                            }
                        }
                    }
                    when {
                        invalidKeyMsg != null -> GovernanceScopeResult.Invalid(invalidKeyMsg)
                        services.size != 1 -> GovernanceScopeResult.Invalid(
                            "하나의 안건에는 동일한 모선 서비스 소속 설정만 포함할 수 있습니다: ${services.joinToString { it.key }}"
                        )
                        else -> GovernanceScopeResult.Scoped(services.first(), touchesOrbitalLaw)
                    }
                }
            }
        }
    }

    private fun validateCouncilPolicyParametersInTx(
        conn: Connection,
        payloadJson: String,
        allowOrbitalLaw: Boolean = false
    ): Pair<Boolean, String> {
        val node = parseJsonOrNull(payloadJson) ?: return false to "JSON 파싱 실패"
        val paramsNode = node.path("parameters")
        if (!paramsNode.isObject || paramsNode.size() == 0) {
            return false to "정책 변경 parameters가 비어 있습니다."
        }
        val fields = paramsNode.properties().iterator()
        while (fields.hasNext()) {
            val (key, valNode) = fields.next()
            val rawVal = valNode.asText()
            if (allowOrbitalLaw && !key.startsWith("planets.law.")) {
                return false to "보안 법률 개정 안건은 'planets.law.*' 키만 대상화할 수 있습니다: $key"
            }
            if (key == "planets.law.fine_sink_mode" && rawVal !in setOf("TREASURY", "BURN")) {
                return false to "fine_sink_mode는 TREASURY 또는 BURN이어야 합니다."
            }
            val row = conn.prepareStatement(
                "SELECT access_tier, value_type, min_value, max_value FROM system_parameters WHERE param_key = ?"
            ).use { st ->
                st.setString(1, key)
                st.executeQuery().use { rs ->
                    if (!rs.next()) null
                    else Tuple4(
                        rs.getString("access_tier"),
                        rs.getString("value_type"),
                        rs.getString("min_value"),
                        rs.getString("max_value")
                    )
                }
            } ?: return false to "등록되지 않은 설정 키입니다: $key"
            if (!allowOrbitalLaw && row.first != ParameterAccessTier.COUNCIL.name) {
                return false to "의회 정책 투표를 통해 변경할 수 없는 관리자 전용 설정입니다: $key"
            }
            val valueType = prd.minecraft.suit.config.ParameterValueType.valueOf(row.second)
            try {
                DynamicParameterRegistry.validateValueAgainstConstraints(key, valueType, rawVal, row.third, row.fourth)
            } catch (ex: IllegalArgumentException) {
                return false to (ex.message ?: "설정 값 범위 오류: $key")
            }
        }
        return true to ""
    }

    private data class Tuple4<A, B, C, D>(val first: A, val second: B, val third: C, val fourth: D)

    private fun normalizeAndValidatePayload(
        proposalType: CouncilProposalType,
        rawPayload: String,
        targetUserUuid: UUID?,
        targetRole: String?
    ): String? {
        val trimmed = rawPayload.trim().ifEmpty { "{}" }
        val node = parseJsonOrNull(trimmed) ?: return null
        if (!node.isObject) return null
        if (proposalType == CouncilProposalType.APPOINT_ROLE && (targetUserUuid == null || targetRole.isNullOrBlank())) {
            return null
        }
        return jsonMapper.writeValueAsString(node)
    }

    private fun validateProposalSemantics(
        proposalType: CouncilProposalType,
        payloadJson: String,
        targetUserUuid: UUID?,
        targetRole: String?,
        scope: GovernanceScopeResult
    ): Pair<Boolean, String> {
        val node = parseJsonOrNull(payloadJson) ?: return false to "JSON 파싱 실패"
        return when (proposalType) {
            CouncilProposalType.GENERAL, CouncilProposalType.TREASURY_EVENT -> true to ""
            CouncilProposalType.APPOINT_ROLE -> {
                if (targetUserUuid == null) return false to "임명 대상 UUID가 필요합니다."
                val role = targetRole?.lowercase().orEmpty()
                if (role !in setOf("key_figure", "council_member", "judiciary")) {
                    return false to "허용되지 않은 임명 역할입니다: $role"
                }
                true to ""
            }
            CouncilProposalType.MOVE_MOTHERSHIP -> {
                val planetKey = node.path("planetKey").asText("").trim()
                if (planetKey.isEmpty()) false to "MOVE_MOTHERSHIP 안건은 payload.planetKey가 필수입니다."
                else true to ""
            }
            CouncilProposalType.SET_PLANET_SECURITY,
            CouncilProposalType.AMNESTY_DEAL -> {
                val decreePort = capabilities.getCapability<CouncilDecreeExecutionPort>()
                if (decreePort != null) decreePort.validateProposalPayload(proposalType.name, payloadJson)
                else true to ""
            }
            CouncilProposalType.AMEND_SECURITY_LAW -> {
                if (scope is GovernanceScopeResult.Scoped && scope.touchesOrbitalLaw) {
                    val decreePort = capabilities.getCapability<CouncilDecreeExecutionPort>()
                    if (decreePort != null) decreePort.validateProposalPayload(proposalType.name, payloadJson)
                    else true to ""
                } else {
                    true to ""
                }
            }
        }
    }

    private fun parseJsonOrNull(raw: String): JsonNode? = try {
        jsonMapper.readTree(raw)
    } catch (_: Exception) {
        null
    }

    private fun recordDeferredOutcome(
        conn: Connection,
        proposalId: UUID,
        reason: String
    ): MothershipActionResult<CouncilProposalRecord> {
        val updated = conn.prepareStatement(
            """
            UPDATE mothership_council_proposals
            SET execution_result = ?
            WHERE proposal_id = ?
            RETURNING *
            """.trimIndent()
        ).use { st ->
            st.setString(1, "DEFERRED: $reason".take(512))
            st.setObject(2, proposalId)
            st.executeQuery().use { rs ->
                check(rs.next())
                rs.toProposalRecord()
            }
        }
        return MothershipActionResult.ok(updated, "집행 보류(PASSED 유지): $reason")
    }

    private fun markProposalEnactedTx(
        conn: Connection,
        proposalId: UUID,
        resultSummary: String
    ): CouncilProposalRecord = conn.prepareStatement(
        """
        UPDATE mothership_council_proposals
        SET status = 'ENACTED',
            enacted_at = NOW(),
            execution_result = ?
        WHERE proposal_id = ? AND status = 'PASSED'
        RETURNING *
        """.trimIndent()
    ).use { st ->
        st.setString(1, resultSummary.take(512))
        st.setObject(2, proposalId)
        st.executeQuery().use { rs ->
            check(rs.next())
            rs.toProposalRecord()
        }
    }

    private fun markReviewedProposalEnactedTx(
        conn: Connection,
        proposalId: UUID,
        effectivePayloadJson: String,
        reviewerUuid: UUID?,
        reviewNote: String,
        resultSummary: String
    ): CouncilProposalRecord = conn.prepareStatement(
        """
        UPDATE mothership_council_proposals
        SET status = 'ENACTED',
            payload_json = ?::jsonb,
            enacted_at = NOW(),
            reviewed_by = ?,
            reviewed_at = NOW(),
            review_note = ?,
            execution_result = ?
        WHERE proposal_id = ? AND status = 'AWAITING_OPS_REVIEW'
        RETURNING *
        """.trimIndent()
    ).use { st ->
        st.setString(1, effectivePayloadJson)
        st.setObject(2, reviewerUuid)
        st.setString(3, reviewNote.take(512))
        st.setString(4, resultSummary.take(512))
        st.setObject(5, proposalId)
        st.executeQuery().use { rs ->
            check(rs.next())
            rs.toProposalRecord()
        }
    }

    private fun lockMothershipStateForUpdate(conn: Connection): MothershipStateRecord {
        conn.prepareStatement(
            "INSERT INTO mothership_state (state_id) VALUES ('MAIN') ON CONFLICT (state_id) DO NOTHING"
        ).use { it.executeUpdate() }
        return conn.prepareStatement("SELECT * FROM mothership_state WHERE state_id = 'MAIN' FOR UPDATE").use { st ->
            st.executeQuery().use { rs ->
                check(rs.next())
                rs.toMothershipStateRecord()
            }
        }
    }

    private fun readMothershipVesselUuidTx(conn: Connection): UUID? =
        conn.prepareStatement("SELECT mothership_vessel_uuid FROM mothership_state WHERE state_id = 'MAIN'").use { st ->
            st.executeQuery().use { rs ->
                if (rs.next()) rs.getObject("mothership_vessel_uuid", UUID::class.java) else null
            }
        }

    private fun findProposalTx(conn: Connection, proposalId: UUID): CouncilProposalRecord? =
        conn.prepareStatement("SELECT * FROM mothership_council_proposals WHERE proposal_id = ?").use { stmt ->
            stmt.setObject(1, proposalId)
            stmt.executeQuery().use { rs -> if (rs.next()) rs.toProposalRecord() else null }
        }

    private fun lockProposalForUpdate(conn: Connection, proposalId: UUID): CouncilProposalRecord? =
        conn.prepareStatement("SELECT * FROM mothership_council_proposals WHERE proposal_id = ? FOR UPDATE").use { stmt ->
            stmt.setObject(1, proposalId)
            stmt.executeQuery().use { rs -> if (rs.next()) rs.toProposalRecord() else null }
        }

    private fun findOrderByIdempotencyTx(conn: Connection, buyerUuid: UUID, key: UUID): ShipyardOrderRecord? =
        conn.prepareStatement(
            "SELECT * FROM mothership_shipyard_orders WHERE buyer_uuid = ? AND idempotency_key = ?"
        ).use { stmt ->
            stmt.setObject(1, buyerUuid)
            stmt.setObject(2, key)
            stmt.executeQuery().use { rs -> if (rs.next()) rs.toShipyardOrderRecord() else null }
        }

    private fun compareUuidsUnsigned(a: UUID, b: UUID): Int {
        val msb = java.lang.Long.compareUnsigned(a.mostSignificantBits, b.mostSignificantBits)
        return if (msb != 0) msb else java.lang.Long.compareUnsigned(a.leastSignificantBits, b.leastSignificantBits)
    }

    private fun ResultSet.toProposalRecord(): CouncilProposalRecord {
        val type = runCatching { CouncilProposalType.valueOf(getString("proposal_type")) }
            .getOrDefault(CouncilProposalType.GENERAL)
        val execMode = runCatching { CouncilExecutionMode.valueOf(getString("execution_mode")) }
            .getOrDefault(type.defaultExecutionMode())
        return CouncilProposalRecord(
            proposalId = getObject("proposal_id", UUID::class.java),
            title = getString("title"),
            description = getString("description"),
            proposerUuid = getObject("proposer_uuid", UUID::class.java),
            status = CouncilProposalStatus.valueOf(getString("status")),
            quorumVotes = getInt("quorum_votes"),
            yesVotes = getInt("yes_votes"),
            noVotes = getInt("no_votes"),
            closesAt = getTimestamp("closes_at").toInstant(),
            createdAt = getTimestamp("created_at").toInstant(),
            finalizedAt = getTimestamp("finalized_at")?.toInstant(),
            proposalType = type,
            executionMode = execMode,
            payloadJson = getString("payload_json") ?: "{}",
            targetUserUuid = getObject("target_user_uuid", UUID::class.java),
            targetRole = getString("target_role"),
            roleTtlSeconds = getObject("role_ttl_seconds")?.let { (it as Number).toLong() },
            enactedAt = getTimestamp("enacted_at")?.toInstant(),
            reviewedBy = getObject("reviewed_by", UUID::class.java),
            reviewedAt = getTimestamp("reviewed_at")?.toInstant(),
            reviewNote = getString("review_note") ?: "",
            executionResult = getString("execution_result") ?: ""
        )
    }

    private fun ResultSet.toMothershipStateRecord(): MothershipStateRecord = MothershipStateRecord(
        stateId = getString("state_id"),
        mothershipVesselUuid = getObject("mothership_vessel_uuid", UUID::class.java),
        orbitedPlanetKey = getString("orbited_planet_key"),
        orbitedDimensionId = getString("orbited_dimension_id"),
        lastMovedProposalId = getObject("last_moved_proposal_id", UUID::class.java),
        updatedAt = getTimestamp("updated_at").toInstant()
    )

    private fun ResultSet.toShipyardOrderRecord(): ShipyardOrderRecord = ShipyardOrderRecord(
        orderId = getObject("order_id", UUID::class.java),
        buyerUuid = getObject("buyer_uuid", UUID::class.java),
        ownerType = VesselOwnerType.valueOf(getString("owner_type")),
        ownerId = getObject("owner_id", UUID::class.java),
        vesselClass = VesselClass.valueOf(getString("vessel_class")),
        displayName = getString("display_name"),
        hullTier = getInt("hull_tier"),
        costCoins = getLong("cost_coins"),
        status = ShipyardOrderStatus.valueOf(getString("status")),
        vesselUuid = getObject("vessel_uuid", UUID::class.java),
        idempotencyKey = getObject("idempotency_key", UUID::class.java),
        createdAt = getTimestamp("created_at").toInstant(),
        completedAt = getTimestamp("completed_at")?.toInstant()
    )
}

internal object LazyCouncilOpsReviewPort : CouncilOpsReviewPort {
    private fun svc(): MothershipService =
        MothershipService(DatabaseManager.handleOrNull() ?: error("DatabaseHandle is not initialized"))

    override suspend fun listPendingOpsReviews(): List<CouncilPendingReviewSummary> =
        svc().listPendingOpsReviews()

    override suspend fun approveReviewedProposal(
        proposalId: UUID,
        reviewerUuid: UUID?,
        overridePayloadJson: String?,
        reason: String
    ): Pair<Boolean, String> = svc().approveReviewedProposal(proposalId, reviewerUuid, overridePayloadJson, reason)

    override suspend fun vetoProposal(
        proposalId: UUID,
        reviewerUuid: UUID?,
        reason: String
    ): Pair<Boolean, String> = svc().vetoProposal(proposalId, reviewerUuid, reason)
}
