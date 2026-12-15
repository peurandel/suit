package prd.minecraft.suit.newsquest

import prd.minecraft.suit.core.economy.SuitEconomyApi
import prd.minecraft.suit.core.persistence.OpsCircuitBreakerGate
import prd.minecraft.suit.database.DatabaseHandle
import prd.minecraft.suit.database.fetchDbNow
import prd.minecraft.suit.database.isPostgresUniqueViolation
import prd.minecraft.suit.database.jdbcConnection
import java.sql.Connection
import java.sql.ResultSet
import java.sql.Timestamp
import java.sql.Types
import java.time.Instant
import java.util.UUID

/**
 * PostgreSQL SSOT contract quest & escrow service (`INV-QST-001`, `INV-CNC-002`, `INV-MOD-003`).
 *
 * - All `PLAYER` / `GUILD` contracts debit 100% of `rewardCoins * maxCompletions` upfront into
 *   `quest_contracts.escrowed_coins` under `users (FOR NO KEY UPDATE)`.
 * - Completion settles `ACTIVE -> PAID` strictly once under `FOR UPDATE`, decrementing
 *   `remaining_escrow_coins` and crediting the claimer atomically.
 * - Cancellation or expiration refunds the exact remaining escrow back to the issuer (`paid + refunded == escrowed`).
 *
 * Global lock DAG strictly obeyed:
 * `users (canonical FOR NO KEY UPDATE)` -> `quest_contracts (FOR UPDATE)` -> `quest_claims (FOR UPDATE)`.
 */
class QuestContractService(private val db: DatabaseHandle) {

    companion object {
        const val MAX_ACTIVE_CONTRACTS_PER_ISSUER: Int = 20
        const val DEFAULT_OPEN_CONTRACT_LIMIT: Int = 100
        const val MAX_OPEN_CONTRACT_LIMIT: Int = 500
    }

    suspend fun publishEscrowedContract(
        issuerType: QuestIssuerType,
        issuerUuid: UUID,
        title: String,
        objectiveType: QuestObjectiveType,
        objectiveTarget: String,
        targetAmount: Long,
        rewardCoins: Long,
        maxCompletions: Int = 1,
        perAccountLimit: Int = 1,
        expiresAt: Instant? = null,
        idempotencyKey: UUID? = null,
        nowOverride: Instant? = null
    ): QuestActionResult<QuestContractRecord> {
        if (OpsCircuitBreakerGate.isTrippedGlobal(OpsCircuitBreakerGate.GATE_QUEST_PUBLISH)) {
            return QuestActionResult.fail("퀘스트 계약 발행이 긴급 동결(TRIPPED) 상태입니다.")
        }
        if (issuerType != QuestIssuerType.PLAYER && issuerType != QuestIssuerType.GUILD) {
            return QuestActionResult.fail("유저/길드 계약 발행에는 PLAYER 또는 GUILD 주체만 허용됩니다.")
        }
        val cleanTitle = title.trim()
        val cleanTarget = objectiveTarget.trim()
        if (cleanTitle.isBlank() || cleanTitle.length > 128) return QuestActionResult.fail("계약 제목이 유효하지 않습니다.")
        if (cleanTarget.isBlank() || cleanTarget.length > 128) return QuestActionResult.fail("목표 대상이 유효하지 않습니다.")
        if (targetAmount <= 0L) return QuestActionResult.fail("목표 수량은 1 이상이어야 합니다.")
        if (rewardCoins <= 0L) return QuestActionResult.fail("보상 코인은 1 이상이어야 합니다.")
        if (maxCompletions < 1 || perAccountLimit < 1) return QuestActionResult.fail("완료 상한은 1 이상이어야 합니다.")
        if (objectiveType == QuestObjectiveType.COORDINATE_REACH && QuestVerificationEngine.parseCoordinateTarget(cleanTarget) == null) {
            return QuestActionResult.fail("좌표 목표 형식이 올바르지 않습니다 (dim:x:y:z:radius).")
        }

        val totalEscrow = runCatching { Math.multiplyExact(rewardCoins, maxCompletions.toLong()) }.getOrNull()
            ?: return QuestActionResult.fail("총 에스크로 금액이 허용 범위를 초과했습니다.")

        return try {
            db.dbQuery {
                val conn = jdbcConnection()
                SuitEconomyApi.ensureUserRow(conn, issuerUuid)
                SuitEconomyApi.lockUserForNoKeyUpdate(conn, issuerUuid)

                if (idempotencyKey != null) {
                    val existing = findContractByIdempotencyTx(conn, issuerUuid, idempotencyKey)
                    if (existing != null) {
                        return@dbQuery QuestActionResult.ok(existing, "idempotent replay")
                    }
                }

                val dbNow = nowOverride ?: conn.fetchDbNow()
                if (expiresAt != null && !expiresAt.isAfter(dbNow)) {
                    return@dbQuery QuestActionResult.fail("계약 만료 시각은 현재 시각 이후여야 합니다.")
                }

                val activeCount = countActiveOpenContractsForIssuerTx(conn, issuerUuid, dbNow)
                if (activeCount >= MAX_ACTIVE_CONTRACTS_PER_ISSUER) {
                    return@dbQuery QuestActionResult.fail("발행자당 활성 계약 한도(${MAX_ACTIVE_CONTRACTS_PER_ISSUER}건)에 도달했습니다.")
                }

                val remaining = SuitEconomyApi.tryDebitLocked(conn, issuerUuid, totalEscrow)
                    ?: return@dbQuery QuestActionResult.fail("선(先)에스크로 예치 잔고가 부족합니다 (필요: $totalEscrow).")
                check(remaining >= 0L)

                val record = conn.prepareStatement(
                    """
                    INSERT INTO quest_contracts (
                        contract_id, contract_key, issuer_type, issuer_uuid, title,
                        objective_type, objective_target, target_amount, reward_coins,
                        escrowed_coins, remaining_escrow_coins, max_completions, completed_count,
                        per_account_limit, status, expires_at, idempotency_key, created_at, updated_at
                    ) VALUES (?, NULL, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 0, ?, 'OPEN', ?, ?, NOW(), NOW())
                    RETURNING *
                    """.trimIndent()
                ).use { stmt ->
                    stmt.setObject(1, UUID.randomUUID())
                    stmt.setString(2, issuerType.name)
                    stmt.setObject(3, issuerUuid)
                    stmt.setString(4, cleanTitle)
                    stmt.setString(5, objectiveType.name)
                    stmt.setString(6, cleanTarget)
                    stmt.setLong(7, targetAmount)
                    stmt.setLong(8, rewardCoins)
                    stmt.setLong(9, totalEscrow)
                    stmt.setLong(10, totalEscrow)
                    stmt.setInt(11, maxCompletions)
                    stmt.setInt(12, perAccountLimit)
                    if (expiresAt != null) stmt.setTimestamp(13, Timestamp.from(expiresAt)) else stmt.setNull(13, Types.TIMESTAMP_WITH_TIMEZONE)
                    if (idempotencyKey != null) stmt.setObject(14, idempotencyKey) else stmt.setNull(14, Types.OTHER)
                    stmt.executeQuery().use { rs ->
                        check(rs.next())
                        rs.toContractRecord()
                    }
                }
                QuestActionResult.ok(record)
            }
        } catch (ex: Exception) {
            if (idempotencyKey != null && isPostgresUniqueViolation(ex)) {
                val existing = db.readOnlyJdbc { conn -> findContractByIdempotencyTx(conn, issuerUuid, idempotencyKey) }
                if (existing != null) {
                    QuestActionResult.ok(existing, "idempotent replay")
                } else {
                    QuestActionResult.fail("멱등키 충돌이 발생했습니다.")
                }
            } else {
                throw ex
            }
        }
    }

    suspend fun acceptContract(
        contractId: UUID,
        claimerUuid: UUID,
        nowOverride: Instant? = null
    ): QuestActionResult<QuestClaimRecord> = db.dbQuery {
        val conn = jdbcConnection()
        val now = nowOverride ?: conn.fetchDbNow()
        SuitEconomyApi.ensureUserRow(conn, claimerUuid)
        SuitEconomyApi.lockUserForNoKeyUpdate(conn, claimerUuid)

        val contract = lockContractForShare(conn, contractId)
            ?: return@dbQuery QuestActionResult.fail("존재하지 않는 퀘스트 계약입니다: $contractId")
        if (isCampaignOrFactoryAi(contract)) {
            return@dbQuery QuestActionResult.fail("캠페인(FACTORY_AI) 계약은 개별 수락할 수 없습니다.")
        }
        if (contract.status != QuestContractStatus.OPEN) {
            return@dbQuery QuestActionResult.fail("수락할 수 없는 계약 상태입니다 (${contract.status}).")
        }
        if (contract.expiresAt != null && !now.isBefore(contract.expiresAt)) {
            return@dbQuery QuestActionResult.fail("만료된 퀘스트 계약입니다.")
        }
        if (contract.issuerUuid != null && contract.issuerUuid == claimerUuid) {
            return@dbQuery QuestActionResult.fail("본인이 발행한 계약은 직접 수락할 수 없습니다.")
        }
        if (contract.completedCount >= contract.maxCompletions) {
            return@dbQuery QuestActionResult.fail("계약 완료 정원이 모두 소진되었습니다.")
        }

        val paidByPlayer = countPaidClaimsForPlayerTx(conn, contractId, claimerUuid)
        if (paidByPlayer >= contract.perAccountLimit) {
            return@dbQuery QuestActionResult.fail("계정당 수령 상한(${contract.perAccountLimit}회)에 도달했습니다.")
        }

        val activeClaim = findActiveClaimTx(conn, contractId, claimerUuid)
        if (activeClaim != null) {
            return@dbQuery QuestActionResult.fail("이미 진행 중인 계약입니다.")
        }

        val claim = conn.prepareStatement(
            """
            INSERT INTO quest_claims (
                claim_id, contract_id, claimer_uuid, progress_amount, status, payout_coins, claimed_at, paid_at
            ) VALUES (?, ?, ?, 0, 'ACTIVE', 0, NOW(), NULL)
            RETURNING *
            """.trimIndent()
        ).use { stmt ->
            stmt.setObject(1, UUID.randomUUID())
            stmt.setObject(2, contractId)
            stmt.setObject(3, claimerUuid)
            stmt.executeQuery().use { rs ->
                check(rs.next())
                rs.toClaimRecord()
            }
        }
        QuestActionResult.ok(claim)
    }

    suspend fun hasDeliveryIdempotency(claimerUuid: UUID, idempotencyKey: UUID): Boolean =
        db.readOnlyJdbc { conn ->
            conn.prepareStatement(
                "SELECT 1 FROM quest_delivery_idempotency WHERE claimer_uuid = ? AND idempotency_key = ?"
            ).use { st ->
                st.setObject(1, claimerUuid)
                st.setObject(2, idempotencyKey)
                st.executeQuery().use { it.next() }
            }
        }

    /**
     * Records verified progress delta for an `ACTIVE` claim and atomically pays out exactly once
     * when `progress_amount >= target_amount` (`INV-QST-001`).
     */
    suspend fun recordProgressAndSettle(
        contractId: UUID,
        claimerUuid: UUID,
        progressDelta: Long,
        nowOverride: Instant? = null,
        idempotencyKey: UUID? = null
    ): QuestActionResult<QuestProgressOutcome> {
        if (progressDelta <= 0L) return QuestActionResult.fail("진행 증가량은 1 이상이어야 합니다.")

        return db.dbQuery {
            val conn = jdbcConnection()
            val now = nowOverride ?: conn.fetchDbNow()
            SuitEconomyApi.ensureUserRow(conn, claimerUuid)
            SuitEconomyApi.lockUserForNoKeyUpdate(conn, claimerUuid)

            if (idempotencyKey != null) {
                val alreadyRecorded = conn.prepareStatement(
                    "SELECT 1 FROM quest_delivery_idempotency WHERE claimer_uuid = ? AND idempotency_key = ?"
                ).use { st ->
                    st.setObject(1, claimerUuid)
                    st.setObject(2, idempotencyKey)
                    st.executeQuery().use { it.next() }
                }
                if (alreadyRecorded) {
                    return@dbQuery QuestActionResult.fail("이미 처리된 퀘스트 납품 요청입니다.")
                }
            }

            // Non-locking pre-read under user lock to avoid FOR SHARE -> FOR UPDATE upgrade deadlocks on completion.
            val preContract = findContractTx(conn, contractId)
                ?: return@dbQuery QuestActionResult.fail("존재하지 않는 퀘스트 계약입니다: $contractId")
            if (isCampaignOrFactoryAi(preContract)) {
                return@dbQuery QuestActionResult.fail("캠페인(FACTORY_AI) 계약은 개별 정산할 수 없습니다.")
            }
            val preClaim = findActiveClaimTx(conn, contractId, claimerUuid)
                ?: return@dbQuery QuestActionResult.fail("진행 중인 퀘스트 수락 내역이 없습니다.")
            val remainingNeededPre = (preContract.targetAmount - preClaim.progressAmount).coerceAtLeast(0L)
            val willSettle = progressDelta >= remainingNeededPre

            val contract = if (willSettle) {
                lockContractForUpdate(conn, contractId)
            } else {
                lockContractForShare(conn, contractId)
            } ?: return@dbQuery QuestActionResult.fail("존재하지 않는 퀘스트 계약입니다: $contractId")
            if (isCampaignOrFactoryAi(contract)) {
                return@dbQuery QuestActionResult.fail("캠페인(FACTORY_AI) 계약은 개별 정산할 수 없습니다.")
            }
            if (contract.status != QuestContractStatus.OPEN) {
                return@dbQuery QuestActionResult.fail("종료된 계약은 정산할 수 없습니다 (${contract.status}).")
            }
            if (contract.expiresAt != null && !now.isBefore(contract.expiresAt)) {
                return@dbQuery QuestActionResult.fail("만료된 퀘스트 계약입니다.")
            }

            val claim = lockActiveClaimForUpdate(conn, contractId, claimerUuid)
                ?: return@dbQuery QuestActionResult.fail("진행 중인 퀘스트 수락 내역이 없습니다.")

            val remainingNeeded = (contract.targetAmount - claim.progressAmount).coerceAtLeast(0L)
            val appliedDelta = minOf(progressDelta, remainingNeeded)
            if (appliedDelta <= 0L) {
                return@dbQuery QuestActionResult.fail("이미 목표 수량을 달성했습니다.")
            }
            val nextProgress = claim.progressAmount + appliedDelta
            if (nextProgress < contract.targetAmount) {
                val updatedClaim = conn.prepareStatement(
                    "UPDATE quest_claims SET progress_amount = ? WHERE claim_id = ? RETURNING *"
                ).use { stmt ->
                    stmt.setLong(1, nextProgress)
                    stmt.setObject(2, claim.claimId)
                    stmt.executeQuery().use { rs ->
                        check(rs.next())
                        rs.toClaimRecord()
                    }
                }
                if (idempotencyKey != null) {
                    recordDeliveryIdempotencyTx(conn, claimerUuid, idempotencyKey, contractId, appliedDelta, settledNow = false)
                }
                return@dbQuery QuestActionResult.ok(QuestProgressOutcome(updatedClaim, contract, settledNow = false))
            }

            // Reaching target_amount: verify remaining slots & escrow atomically
            if (contract.completedCount >= contract.maxCompletions) {
                return@dbQuery QuestActionResult.fail("계약 완료 정원이 소진되어 정산할 수 없습니다.")
            }
            val requiresEscrow = contract.issuerType == QuestIssuerType.PLAYER || contract.issuerType == QuestIssuerType.GUILD
            if (requiresEscrow && contract.remainingEscrowCoins < contract.rewardCoins) {
                return@dbQuery QuestActionResult.fail("에스크로 잔액이 부족하여 정산할 수 없습니다.")
            }

            val paidByPlayer = countPaidClaimsForPlayerTx(conn, contractId, claimerUuid)
            if (paidByPlayer >= contract.perAccountLimit) {
                return@dbQuery QuestActionResult.fail("계정당 수령 상한에 도달했습니다.")
            }

            val nextCompleted = contract.completedCount + 1
            val nextStatus = if (nextCompleted >= contract.maxCompletions) QuestContractStatus.COMPLETED else QuestContractStatus.OPEN
            val escrowDebit = if (requiresEscrow) contract.rewardCoins else 0L

            val updatedContract = conn.prepareStatement(
                """
                UPDATE quest_contracts
                SET completed_count = ?,
                    remaining_escrow_coins = remaining_escrow_coins - ?,
                    status = ?,
                    updated_at = NOW()
                WHERE contract_id = ? AND status = 'OPEN' AND completed_count < max_completions AND remaining_escrow_coins >= ?
                RETURNING *
                """.trimIndent()
            ).use { stmt ->
                stmt.setInt(1, nextCompleted)
                stmt.setLong(2, escrowDebit)
                stmt.setString(3, nextStatus.name)
                stmt.setObject(4, contractId)
                stmt.setLong(5, escrowDebit)
                stmt.executeQuery().use { rs ->
                    if (rs.next()) rs.toContractRecord() else null
                }
            } ?: return@dbQuery QuestActionResult.fail("동시 완료 경합으로 정산에 실패했습니다.")

            val paidClaim = conn.prepareStatement(
                """
                UPDATE quest_claims
                SET progress_amount = ?, status = 'PAID', payout_coins = ?, paid_at = NOW()
                WHERE claim_id = ? AND status = 'ACTIVE'
                RETURNING *
                """.trimIndent()
            ).use { stmt ->
                stmt.setLong(1, contract.targetAmount)
                stmt.setLong(2, contract.rewardCoins)
                stmt.setObject(3, claim.claimId)
                stmt.executeQuery().use { rs ->
                    check(rs.next())
                    rs.toClaimRecord()
                }
            }

            SuitEconomyApi.creditLocked(conn, claimerUuid, contract.rewardCoins)
            if (idempotencyKey != null) {
                recordDeliveryIdempotencyTx(conn, claimerUuid, idempotencyKey, contractId, appliedDelta, settledNow = true)
            }
            QuestActionResult.ok(QuestProgressOutcome(paidClaim, updatedContract, settledNow = true))
        }
    }

    private fun recordDeliveryIdempotencyTx(
        conn: Connection,
        claimerUuid: UUID,
        idempotencyKey: UUID,
        contractId: UUID,
        progressDelta: Long,
        settledNow: Boolean
    ) {
        conn.prepareStatement(
            """
            INSERT INTO quest_delivery_idempotency (
                claimer_uuid, idempotency_key, contract_id, progress_delta, settled_now
            ) VALUES (?, ?, ?, ?, ?)
            """.trimIndent()
        ).use { st ->
            st.setObject(1, claimerUuid)
            st.setObject(2, idempotencyKey)
            st.setObject(3, contractId)
            st.setLong(4, progressDelta)
            st.setBoolean(5, settledNow)
            st.executeUpdate()
        }
    }

    /**
     * Cancels or expires an `OPEN` contract and refunds exact `remaining_escrow_coins` back to `issuer_uuid`
     * under the global lock DAG (`users FOR NO KEY UPDATE` -> `quest_contracts FOR UPDATE`, `INV-QST-001`).
     */
    suspend fun cancelOrExpireContract(
        contractId: UUID,
        actorUuid: UUID,
        asExpiration: Boolean = false,
        nowOverride: Instant? = null
    ): QuestActionResult<QuestCancelOutcome> = db.dbQuery {
        val conn = jdbcConnection()
        val now = nowOverride ?: conn.fetchDbNow()
        // Pre-read issuerUuid (non-locking) to obey global lock DAG: lock users BEFORE quest_contracts
        val pre = findContractTx(conn, contractId)
            ?: return@dbQuery QuestActionResult.fail("존재하지 않는 퀘스트 계약입니다: $contractId")
        val usersToLock = listOfNotNull(actorUuid, pre.issuerUuid).distinct()
        usersToLock.forEach { SuitEconomyApi.ensureUserRow(conn, it) }
        SuitEconomyApi.lockUsersCanonical(conn, usersToLock)

        val contract = lockContractForUpdate(conn, contractId)
            ?: return@dbQuery QuestActionResult.fail("존재하지 않는 퀘스트 계약입니다: $contractId")
        if (isCampaignOrFactoryAi(contract)) {
            return@dbQuery QuestActionResult.fail("캠페인(FACTORY_AI) 계약은 개별 취소·만료할 수 없습니다.")
        }
        if (contract.status != QuestContractStatus.OPEN) {
            return@dbQuery QuestActionResult.fail("이미 종료된 계약입니다 (${contract.status}).")
        }
        if (asExpiration) {
            if (contract.issuerType == QuestIssuerType.FIXED_NPC) {
                return@dbQuery QuestActionResult.fail("고정 NPC 퀘스트는 만료시킬 수 없습니다.")
            }
            val exp = contract.expiresAt
                ?: return@dbQuery QuestActionResult.fail("만료 시각이 설정되지 않은 무기한 계약은 만료시킬 수 없습니다.")
            if (now.isBefore(exp)) {
                return@dbQuery QuestActionResult.fail("아직 만료 시각($exp)에 도달하지 않은 계약입니다.")
            }
        } else if (contract.issuerUuid != actorUuid) {
            return@dbQuery QuestActionResult.fail("계약 발행자만 취소할 수 있습니다.")
        }

        val refund = contract.remainingEscrowCoins
        val targetStatus = if (asExpiration) QuestContractStatus.EXPIRED else QuestContractStatus.CANCELLED

        val updated = conn.prepareStatement(
            """
            UPDATE quest_contracts
            SET status = ?, remaining_escrow_coins = 0, updated_at = NOW()
            WHERE contract_id = ? AND status = 'OPEN'
            RETURNING *
            """.trimIndent()
        ).use { stmt ->
            stmt.setString(1, targetStatus.name)
            stmt.setObject(2, contractId)
            stmt.executeQuery().use { rs ->
                if (rs.next()) rs.toContractRecord() else null
            }
        } ?: return@dbQuery QuestActionResult.fail("동시 경합으로 계약 취소에 실패했습니다.")

        if (refund > 0L && contract.issuerUuid != null) {
            SuitEconomyApi.creditLocked(conn, contract.issuerUuid, refund)
        }
        QuestActionResult.ok(QuestCancelOutcome(updated, refund))
    }

    suspend fun findByContractKey(contractKey: String): QuestContractRecord? = db.readOnlyJdbc { conn ->
        conn.prepareStatement("SELECT * FROM quest_contracts WHERE contract_key = ?").use { stmt ->
            stmt.setString(1, contractKey)
            stmt.executeQuery().use { rs -> if (rs.next()) rs.toContractRecord() else null }
        }
    }

    suspend fun listOpenContracts(limit: Int = DEFAULT_OPEN_CONTRACT_LIMIT): List<QuestContractRecord> = db.readOnlyJdbc { conn ->
        val safeLimit = limit.coerceIn(1, MAX_OPEN_CONTRACT_LIMIT)
        conn.prepareStatement(
            """
            SELECT * FROM quest_contracts
            WHERE status = 'OPEN'
              AND campaign_mode = 'INDIVIDUAL'
              AND issuer_type <> 'FACTORY_AI'
              AND (expires_at IS NULL OR expires_at > NOW())
            ORDER BY created_at ASC
            LIMIT ?
            """.trimIndent()
        ).use { stmt ->
            stmt.setInt(1, safeLimit)
            stmt.executeQuery().use { rs ->
                val out = mutableListOf<QuestContractRecord>()
                while (rs.next()) out.add(rs.toContractRecord())
                out
            }
        }
    }

    suspend fun listActiveClaimsForPlayer(
        claimerUuid: UUID,
        limit: Int = 50
    ): List<ActivePlayerQuest> = db.readOnlyJdbc { conn ->
        val safeLimit = limit.coerceIn(1, 200)
        conn.prepareStatement(
            """
            SELECT
                c.claim_id AS cl_id, c.contract_id AS cl_contract_id, c.claimer_uuid AS cl_claimer_uuid,
                c.progress_amount AS cl_progress_amount, c.status AS cl_status,
                c.payout_coins AS cl_payout_coins, c.claimed_at AS cl_claimed_at, c.paid_at AS cl_paid_at,
                q.*
            FROM quest_claims c
            JOIN quest_contracts q ON q.contract_id = c.contract_id
            WHERE c.claimer_uuid = ?
              AND c.status = 'ACTIVE'
              AND q.status = 'OPEN'
              AND (q.expires_at IS NULL OR q.expires_at > NOW())
            ORDER BY c.claimed_at ASC
            LIMIT ?
            """.trimIndent()
        ).use { stmt ->
            stmt.setObject(1, claimerUuid)
            stmt.setInt(2, safeLimit)
            stmt.executeQuery().use { rs ->
                buildList {
                    while (rs.next()) {
                        val claim = QuestClaimRecord(
                            claimId = rs.getObject("cl_id", UUID::class.java),
                            contractId = rs.getObject("cl_contract_id", UUID::class.java),
                            claimerUuid = rs.getObject("cl_claimer_uuid", UUID::class.java),
                            progressAmount = rs.getLong("cl_progress_amount"),
                            status = QuestClaimStatus.valueOf(rs.getString("cl_status")),
                            payoutCoins = rs.getLong("cl_payout_coins"),
                            claimedAt = rs.getTimestamp("cl_claimed_at").toInstant(),
                            paidAt = rs.getTimestamp("cl_paid_at")?.toInstant()
                        )
                        add(ActivePlayerQuest(claim = claim, contract = rs.toContractRecord()))
                    }
                }
            }
        }
    }

    suspend fun abandonClaim(
        contractId: UUID,
        claimerUuid: UUID
    ): QuestActionResult<QuestClaimRecord> = db.dbQuery {
        val conn = jdbcConnection()
        SuitEconomyApi.ensureUserRow(conn, claimerUuid)
        SuitEconomyApi.lockUserForNoKeyUpdate(conn, claimerUuid)
        val abandoned = conn.prepareStatement(
            """
            UPDATE quest_claims
            SET status = 'ABANDONED'
            WHERE contract_id = ? AND claimer_uuid = ? AND status = 'ACTIVE'
            RETURNING *
            """.trimIndent()
        ).use { stmt ->
            stmt.setObject(1, contractId)
            stmt.setObject(2, claimerUuid)
            stmt.executeQuery().use { rs -> if (rs.next()) rs.toClaimRecord() else null }
        } ?: return@dbQuery QuestActionResult.fail("포기할 수 있는 진행 중 계약이 없습니다.")
        QuestActionResult.ok(abandoned, "퀘스트 계약을 포기했습니다.")
    }

    private fun isCampaignOrFactoryAi(contract: QuestContractRecord): Boolean =
        contract.issuerType == QuestIssuerType.FACTORY_AI || contract.campaignMode != CampaignMode.INDIVIDUAL

    private fun findContractTx(conn: Connection, contractId: UUID): QuestContractRecord? =
        conn.prepareStatement("SELECT * FROM quest_contracts WHERE contract_id = ?").use { stmt ->
            stmt.setObject(1, contractId)
            stmt.executeQuery().use { rs -> if (rs.next()) rs.toContractRecord() else null }
        }

    private fun findContractByIdempotencyTx(conn: Connection, issuerUuid: UUID, key: UUID): QuestContractRecord? =
        conn.prepareStatement("SELECT * FROM quest_contracts WHERE issuer_uuid = ? AND idempotency_key = ?").use { stmt ->
            stmt.setObject(1, issuerUuid)
            stmt.setObject(2, key)
            stmt.executeQuery().use { rs -> if (rs.next()) rs.toContractRecord() else null }
        }

    private fun countActiveOpenContractsForIssuerTx(conn: Connection, issuerUuid: UUID, now: Instant): Int =
        conn.prepareStatement(
            "SELECT COUNT(*) FROM quest_contracts WHERE issuer_uuid = ? AND status = 'OPEN' AND (expires_at IS NULL OR expires_at > ?)"
        ).use { stmt ->
            stmt.setObject(1, issuerUuid)
            stmt.setTimestamp(2, Timestamp.from(now))
            stmt.executeQuery().use { rs -> if (rs.next()) rs.getInt(1) else 0 }
        }

    private fun lockContractForShare(conn: Connection, contractId: UUID): QuestContractRecord? =
        conn.prepareStatement("SELECT * FROM quest_contracts WHERE contract_id = ? FOR SHARE").use { stmt ->
            stmt.setObject(1, contractId)
            stmt.executeQuery().use { rs -> if (rs.next()) rs.toContractRecord() else null }
        }

    private fun lockContractForUpdate(conn: Connection, contractId: UUID): QuestContractRecord? =
        conn.prepareStatement("SELECT * FROM quest_contracts WHERE contract_id = ? FOR UPDATE").use { stmt ->
            stmt.setObject(1, contractId)
            stmt.executeQuery().use { rs -> if (rs.next()) rs.toContractRecord() else null }
        }

    private fun findActiveClaimTx(conn: Connection, contractId: UUID, claimerUuid: UUID): QuestClaimRecord? =
        conn.prepareStatement(
            "SELECT * FROM quest_claims WHERE contract_id = ? AND claimer_uuid = ? AND status = 'ACTIVE'"
        ).use { stmt ->
            stmt.setObject(1, contractId)
            stmt.setObject(2, claimerUuid)
            stmt.executeQuery().use { rs -> if (rs.next()) rs.toClaimRecord() else null }
        }

    private fun lockActiveClaimForUpdate(conn: Connection, contractId: UUID, claimerUuid: UUID): QuestClaimRecord? =
        conn.prepareStatement(
            "SELECT * FROM quest_claims WHERE contract_id = ? AND claimer_uuid = ? AND status = 'ACTIVE' FOR UPDATE"
        ).use { stmt ->
            stmt.setObject(1, contractId)
            stmt.setObject(2, claimerUuid)
            stmt.executeQuery().use { rs -> if (rs.next()) rs.toClaimRecord() else null }
        }

    private fun countPaidClaimsForPlayerTx(conn: Connection, contractId: UUID, claimerUuid: UUID): Int =
        conn.prepareStatement(
            "SELECT COUNT(*) FROM quest_claims WHERE contract_id = ? AND claimer_uuid = ? AND status = 'PAID'"
        ).use { stmt ->
            stmt.setObject(1, contractId)
            stmt.setObject(2, claimerUuid)
            stmt.executeQuery().use { rs -> if (rs.next()) rs.getInt(1) else 0 }
        }

    private fun ResultSet.toContractRecord(): QuestContractRecord = QuestContractRecord(
        contractId = getObject("contract_id", UUID::class.java),
        contractKey = getString("contract_key"),
        issuerType = QuestIssuerType.valueOf(getString("issuer_type")),
        issuerUuid = getObject("issuer_uuid", UUID::class.java),
        title = getString("title"),
        objectiveType = QuestObjectiveType.valueOf(getString("objective_type")),
        objectiveTarget = getString("objective_target"),
        targetAmount = getLong("target_amount"),
        rewardCoins = getLong("reward_coins"),
        escrowedCoins = getLong("escrowed_coins"),
        remainingEscrowCoins = getLong("remaining_escrow_coins"),
        maxCompletions = getInt("max_completions"),
        completedCount = getInt("completed_count"),
        perAccountLimit = getInt("per_account_limit"),
        status = QuestContractStatus.valueOf(getString("status")),
        expiresAt = getTimestamp("expires_at")?.toInstant(),
        idempotencyKey = getObject("idempotency_key", UUID::class.java),
        createdAt = getTimestamp("created_at").toInstant(),
        updatedAt = getTimestamp("updated_at").toInstant(),
        campaignMode = CampaignMode.valueOf(getString("campaign_mode"))
    )

    private fun ResultSet.toClaimRecord(): QuestClaimRecord = QuestClaimRecord(
        claimId = getObject("claim_id", UUID::class.java),
        contractId = getObject("contract_id", UUID::class.java),
        claimerUuid = getObject("claimer_uuid", UUID::class.java),
        progressAmount = getLong("progress_amount"),
        status = QuestClaimStatus.valueOf(getString("status")),
        payoutCoins = getLong("payout_coins"),
        claimedAt = getTimestamp("claimed_at").toInstant(),
        paidAt = getTimestamp("paid_at")?.toInstant()
    )
}
