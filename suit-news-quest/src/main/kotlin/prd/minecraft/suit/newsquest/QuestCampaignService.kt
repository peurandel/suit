package prd.minecraft.suit.newsquest

import com.fasterxml.jackson.databind.ObjectMapper
import prd.minecraft.suit.core.SuitCoreRuntime
import prd.minecraft.suit.core.economy.SuitEconomyApi
import prd.minecraft.suit.core.module.getCapability
import prd.minecraft.suit.core.persistence.CampaignSettlementSummary
import prd.minecraft.suit.core.persistence.EventEscrowBudgetPort
import prd.minecraft.suit.core.persistence.EventQuestCampaignPort
import prd.minecraft.suit.core.persistence.OpsCircuitBreakerGate
import prd.minecraft.suit.database.DatabaseHandle
import prd.minecraft.suit.database.DatabaseManager
import prd.minecraft.suit.database.jdbcConnection
import java.math.BigInteger
import java.util.UUID

enum class CampaignMode {
    INDIVIDUAL,
    GLOBAL_COOP,
    COMPETITIVE_RANKED,
    PHASED_CAMPAIGN
}

data class CampaignSettlementResult(
    val contractId: UUID,
    val totalPaidCoins: Long,
    val refundCoins: Long,
    val payoutsByPlayer: Map<UUID, Long>
)

/**
 * 3-archetype campaign quest engine (`GLOBAL_COOP`, `COMPETITIVE_RANKED`, `PHASED_CAMPAIGN`)
 * enforcing `sum(paid) + refunded == escrowed` (`news_quest V3`, `REQ-EVT-003`, `INV-EVT-001`).
 */
class QuestCampaignService(
    private val db: DatabaseHandle,
    private val budgetPortProvider: () -> EventEscrowBudgetPort? = {
        SuitCoreRuntime.capabilities.getCapability<EventEscrowBudgetPort>()
    }
) : EventQuestCampaignPort {

    private val mapper = ObjectMapper()

    companion object {
        fun cancelEventCampaignsInTx(conn: java.sql.Connection, eventId: UUID): Int {
            conn.prepareStatement(
                "SELECT pg_advisory_xact_lock(hashtext('quest_campaign_budget'), hashtext(?))"
            ).use { st ->
                st.setString(1, eventId.toString())
                st.executeQuery().use { }
            }
            return conn.prepareStatement(
                """
                UPDATE quest_contracts
                SET status = 'CANCELLED',
                    remaining_escrow_coins = 0,
                    updated_at = NOW()
                WHERE parent_event_id = ? AND status IN ('OPEN', 'LOCKED_STAGE')
                """.trimIndent()
            ).use { st ->
                st.setObject(1, eventId)
                st.executeUpdate()
            }
        }
    }

    override fun cancelEventCampaignsInConnection(conn: java.sql.Connection, eventId: UUID): Int =
        cancelEventCampaignsInTx(conn, eventId)

    suspend fun createCampaignContract(
        parentEventId: UUID,
        issuerUuid: UUID?,
        title: String,
        campaignMode: CampaignMode,
        objectiveType: String,
        objectiveTarget: String,
        targetAmount: Long,
        escrowedCoins: Long,
        phaseIndex: Int = 1,
        rankPayouts: List<Long> = emptyList(),
        initialStatus: String = if (campaignMode == CampaignMode.PHASED_CAMPAIGN && phaseIndex > 1) "LOCKED_STAGE" else "OPEN"
    ): UUID {
        if (OpsCircuitBreakerGate.isTrippedGlobal(OpsCircuitBreakerGate.GATE_QUEST_PUBLISH)) {
            val reason = OpsCircuitBreakerGate.reasonGlobal(OpsCircuitBreakerGate.GATE_QUEST_PUBLISH).orEmpty()
            throw IllegalStateException("퀘스트 계약 발행이 긴급 동결(TRIPPED) 상태입니다${if (reason.isNotBlank()) ": $reason" else "."}")
        }
        require(campaignMode != CampaignMode.INDIVIDUAL) { "Use QuestContractService for INDIVIDUAL contracts" }
        require(targetAmount > 0L) { "targetAmount must be positive" }
        require(escrowedCoins > 0L) { "escrowedCoins must be positive" }
        require(phaseIndex >= 1) { "phaseIndex must be >= 1" }
        if (campaignMode == CampaignMode.COMPETITIVE_RANKED) {
            require(objectiveType in setOf("DELIVERY", "RESEARCH_CONTRIBUTION")) {
                "COMPETITIVE_RANKED only permits anti-abuse objectives (DELIVERY, RESEARCH_CONTRIBUTION)"
            }
            require(rankPayouts.isNotEmpty() && rankPayouts.all { it > 0L }) {
                "rankPayouts must contain positive amounts"
            }
            val totalRankPayouts = runCatching { rankPayouts.fold(0L, Math::addExact) }.getOrElse {
                throw IllegalArgumentException("Sum of rankPayouts exceeds Long range")
            }
            require(totalRankPayouts <= escrowedCoins) {
                "Sum of rankPayouts ($totalRankPayouts) exceeds escrowedCoins ($escrowedCoins)"
            }
        }

        val budgetPort = budgetPortProvider()
            ?: throw IllegalStateException("EventEscrowBudgetPort is required to allocate event-backed campaign escrow (INV-CONS-001)")
        val parentBudget = budgetPort.escrowedBudgetForEvent(parentEventId)
            ?: throw IllegalStateException("Parent event $parentEventId not found or already closed")

        val rankJson = if (rankPayouts.isNotEmpty()) mapper.writeValueAsString(rankPayouts) else null
        return db.dbQuery {
            val jdbc = jdbcConnection()
            if (issuerUuid != null) SuitEconomyApi.ensureUserRow(jdbc, issuerUuid)
            if (!budgetPort.isEventActiveForCampaignInConnection(jdbc, parentEventId)) {
                throw IllegalStateException("Parent event $parentEventId not found or already closed")
            }
            jdbc.prepareStatement(
                "SELECT pg_advisory_xact_lock(hashtext('quest_campaign_budget'), hashtext(?))"
            ).use { st ->
                st.setString(1, parentEventId.toString())
                st.executeQuery().use { }
            }
            val alreadyAllocated = jdbc.prepareStatement(
                """
                SELECT COALESCE(SUM(escrowed_coins), 0)
                FROM quest_contracts
                WHERE parent_event_id = ? AND status NOT IN ('CANCELLED', 'EXPIRED')
                """.trimIndent()
            ).use { st ->
                st.setObject(1, parentEventId)
                st.executeQuery().use { rs -> rs.next(); rs.getLong(1) }
            }
            require(Math.addExact(alreadyAllocated, escrowedCoins) <= parentBudget) {
                "Campaign escrow allocation (${alreadyAllocated + escrowedCoins}) exceeds parent event budget ($parentBudget) (INV-CONS-001)"
            }
            val contractId = UUID.randomUUID()
            jdbc.prepareStatement(
                """
                INSERT INTO quest_contracts (
                    contract_id, issuer_type, issuer_uuid, title,
                    objective_type, objective_target, target_amount,
                    reward_coins, escrowed_coins, remaining_escrow_coins,
                    max_completions, completed_count, per_account_limit,
                    status, campaign_mode, parent_event_id, phase_index, rank_payouts_json
                ) VALUES (?, 'FACTORY_AI', ?, ?, ?, ?, ?, ?, ?, ?, 1, 0, 1, ?, ?, ?, ?, ?)
                """.trimIndent()
            ).use { st ->
                st.setObject(1, contractId)
                st.setObject(2, issuerUuid)
                st.setString(3, title.trim().take(128))
                st.setString(4, objectiveType)
                st.setString(5, objectiveTarget.take(128))
                st.setLong(6, targetAmount)
                st.setLong(7, escrowedCoins)
                st.setLong(8, escrowedCoins)
                st.setLong(9, escrowedCoins)
                st.setString(10, initialStatus)
                st.setString(11, campaignMode.name)
                st.setObject(12, parentEventId)
                st.setInt(13, phaseIndex)
                st.setString(14, rankJson)
                st.executeUpdate()
            }
            contractId
        }
    }

    /**
     * Records verified player contribution atomically. For `PHASED_CAMPAIGN`, reaching `target_amount`
     * atomically transitions current stage to `COMPLETED` and unlocks `phase_index + 1` (`LOCKED_STAGE -> OPEN`).
     */
    suspend fun recordContribution(
        contractId: UUID,
        contributorUuid: UUID,
        delta: Long
    ): Pair<Boolean, String> {
        if (delta <= 0L) return false to "기여량은 양수여야 합니다."
        return db.dbQuery {
            val jdbc = jdbcConnection()
            SuitEconomyApi.ensureUserRow(jdbc, contributorUuid)
            SuitEconomyApi.lockUserForNoKeyUpdate(jdbc, contributorUuid)

            data class ContractRow(
                val status: String,
                val mode: CampaignMode,
                val targetAmount: Long,
                val parentEventId: UUID?,
                val phaseIndex: Int
            )
            val row = jdbc.prepareStatement(
                """
                SELECT status, campaign_mode, target_amount, parent_event_id, phase_index
                FROM quest_contracts WHERE contract_id = ? FOR UPDATE
                """.trimIndent()
            ).use { st ->
                st.setObject(1, contractId)
                st.executeQuery().use { rs ->
                    if (!rs.next()) null else ContractRow(
                        rs.getString("status"),
                        CampaignMode.valueOf(rs.getString("campaign_mode")),
                        rs.getLong("target_amount"),
                        rs.getObject("parent_event_id") as UUID?,
                        rs.getInt("phase_index")
                    )
                }
            } ?: return@dbQuery false to "캠페인 계약을 찾을 수 없습니다."

            if (row.mode == CampaignMode.INDIVIDUAL) {
                return@dbQuery false to "INDIVIDUAL 계약은 캠페인 기여 대상이 아닙니다."
            }
            if (row.status != "OPEN") {
                return@dbQuery false to "현재 기여할 수 없는 상태입니다 (${row.status})."
            }

            jdbc.prepareStatement(
                """
                INSERT INTO quest_campaign_contributions (contract_id, contributor_uuid, contribution_amount)
                VALUES (?, ?, ?)
                ON CONFLICT (contract_id, contributor_uuid) DO UPDATE SET
                    contribution_amount = quest_campaign_contributions.contribution_amount + EXCLUDED.contribution_amount,
                    updated_at = NOW()
                """.trimIndent()
            ).use { st ->
                st.setObject(1, contractId)
                st.setObject(2, contributorUuid)
                st.setLong(3, delta)
                st.executeUpdate()
            }

            val totalContrib = jdbc.prepareStatement(
                "SELECT COALESCE(SUM(contribution_amount), 0) FROM quest_campaign_contributions WHERE contract_id = ?"
            ).use { st ->
                st.setObject(1, contractId)
                st.executeQuery().use { rs -> rs.next(); rs.getLong(1) }
            }

            if (row.mode == CampaignMode.PHASED_CAMPAIGN && totalContrib >= row.targetAmount && row.parentEventId != null) {
                jdbc.prepareStatement(
                    "UPDATE quest_contracts SET status = 'COMPLETED', updated_at = NOW() WHERE contract_id = ?"
                ).use { st ->
                    st.setObject(1, contractId)
                    st.executeUpdate()
                }
                jdbc.prepareStatement(
                    """
                    UPDATE quest_contracts
                    SET status = 'OPEN', updated_at = NOW()
                    WHERE parent_event_id = ? AND phase_index = ? AND status = 'LOCKED_STAGE'
                    """.trimIndent()
                ).use { st ->
                    st.setObject(1, row.parentEventId)
                    st.setInt(2, row.phaseIndex + 1)
                    st.executeUpdate()
                }
            }

            true to "기여 ${delta} 누적 완료 (총 ${totalContrib}/${row.targetAmount})"
        }
    }

    /**
     * Atomically settles a campaign contract, crediting verified winners under canonical `users FOR NO KEY UPDATE`
     * lock order and returning exact remainder (`escrowed - sum(paid)`) for origin refund (`INV-EVT-001`).
     */
    suspend fun settleCampaign(contractId: UUID): CampaignSettlementResult {
        // Phase 0: freeze OPEN/LOCKED_STAGE -> COMPLETED so no new contributor can enter while locking users.
        db.dbQuery {
            val jdbc = jdbcConnection()
            jdbc.prepareStatement(
                """
                UPDATE quest_contracts
                SET status = 'COMPLETED', updated_at = NOW()
                WHERE contract_id = ? AND status IN ('OPEN', 'LOCKED_STAGE') AND remaining_escrow_coins > 0 AND campaign_mode <> 'INDIVIDUAL'
                """.trimIndent()
            ).use { st ->
                st.setObject(1, contractId)
                st.executeUpdate()
            }
        }

        // Phase 1: lock users canonically BEFORE quest_contracts (global lock DAG), retrying if any contributor slipped in.
        repeat(3) {
            val attemptResult: CampaignSettlementResult? = db.dbQuery {
                val jdbc = jdbcConnection()

                data class ContractRow(
                    val status: String,
                    val mode: CampaignMode,
                    val targetAmount: Long,
                    val remainingEscrow: Long,
                    val rankPayoutsJson: String?
                )

                val candidateUsers = jdbc.prepareStatement(
                    "SELECT contributor_uuid FROM quest_campaign_contributions WHERE contract_id = ? AND settled = FALSE"
                ).use { st ->
                    st.setObject(1, contractId)
                    st.executeQuery().use { rs ->
                        buildList {
                            while (rs.next()) add(rs.getObject("contributor_uuid", UUID::class.java))
                        }
                    }
                }.distinct().sorted()

                if (candidateUsers.isNotEmpty()) {
                    SuitEconomyApi.lockUsersCanonical(jdbc, candidateUsers)
                }

                val row = jdbc.prepareStatement(
                    """
                    SELECT status, campaign_mode, target_amount, remaining_escrow_coins, rank_payouts_json
                    FROM quest_contracts WHERE contract_id = ? FOR UPDATE
                    """.trimIndent()
                ).use { st ->
                    st.setObject(1, contractId)
                    st.executeQuery().use { rs ->
                        if (!rs.next()) error("Campaign contract not found: $contractId")
                        ContractRow(
                            rs.getString("status"),
                            CampaignMode.valueOf(rs.getString("campaign_mode")),
                            rs.getLong("target_amount"),
                            rs.getLong("remaining_escrow_coins"),
                            rs.getString("rank_payouts_json")
                        )
                    }
                }

                if (row.mode == CampaignMode.INDIVIDUAL) {
                    throw IllegalArgumentException("INDIVIDUAL contract $contractId cannot be settled via settleCampaign")
                }

                if (row.remainingEscrow == 0L || row.status == "CANCELLED" || row.status == "EXPIRED") {
                    return@dbQuery CampaignSettlementResult(contractId, 0L, 0L, emptyMap())
                }

                val contributions = jdbc.prepareStatement(
                    """
                    SELECT contributor_uuid, contribution_amount
                    FROM quest_campaign_contributions
                    WHERE contract_id = ? AND settled = FALSE AND contribution_amount > 0
                    ORDER BY contribution_amount DESC, contributor_uuid ASC
                    """.trimIndent()
                ).use { st ->
                    st.setObject(1, contractId)
                    st.executeQuery().use { rs ->
                        buildList {
                            while (rs.next()) {
                                add(rs.getObject("contributor_uuid", UUID::class.java) to rs.getLong("contribution_amount"))
                            }
                        }
                    }
                }

                val lockedSet = candidateUsers.toHashSet()
                if (contributions.any { it.first !in lockedSet }) {
                    return@dbQuery null
                }

                val payouts = LinkedHashMap<UUID, Long>()
                when (row.mode) {
                    CampaignMode.GLOBAL_COOP, CampaignMode.PHASED_CAMPAIGN -> {
                        val totalBi = contributions.fold(BigInteger.ZERO) { acc, (_, amt) ->
                            acc.add(BigInteger.valueOf(amt))
                        }
                        // Only disburse escrow when collective target is reached; otherwise 100% refunds to origin.
                        if (totalBi >= BigInteger.valueOf(row.targetAmount) && totalBi > BigInteger.ZERO) {
                            val escrowedBi = BigInteger.valueOf(row.remainingEscrow)
                            for ((uid, amt) in contributions) {
                                val share = escrowedBi.multiply(BigInteger.valueOf(amt)).divide(totalBi).toLong()
                                if (share > 0L) payouts[uid] = share
                            }
                        }
                    }
                    CampaignMode.COMPETITIVE_RANKED -> {
                        val rankTable: List<Long> = row.rankPayoutsJson?.let {
                            mapper.readValue(it, Array<Long>::class.java).toList()
                        }.orEmpty()
                        for (i in contributions.indices) {
                            if (i >= rankTable.size) break
                            val prize = rankTable[i]
                            if (prize > 0L) payouts[contributions[i].first] = prize
                        }
                    }
                    CampaignMode.INDIVIDUAL -> Unit
                }

                var totalPaid = 0L
                for ((uid, prize) in payouts.entries.sortedBy { it.key }) {
                    SuitEconomyApi.creditLocked(jdbc, uid, prize)
                    jdbc.prepareStatement(
                        """
                        UPDATE quest_campaign_contributions
                        SET payout_coins = ?, settled = TRUE, updated_at = NOW()
                        WHERE contract_id = ? AND contributor_uuid = ?
                        """.trimIndent()
                    ).use { st ->
                        st.setLong(1, prize)
                        st.setObject(2, contractId)
                        st.setObject(3, uid)
                        st.executeUpdate()
                    }
                    totalPaid = Math.addExact(totalPaid, prize)
                }
                // Mark zero-payout contributors settled as well
                jdbc.prepareStatement(
                    "UPDATE quest_campaign_contributions SET settled = TRUE, updated_at = NOW() WHERE contract_id = ? AND settled = FALSE"
                ).use { st ->
                    st.setObject(1, contractId)
                    st.executeUpdate()
                }

                val refund = row.remainingEscrow - totalPaid
                check(refund >= 0L) { "INV-EVT-001 violation: totalPaid ($totalPaid) exceeded escrow (${row.remainingEscrow})" }

                jdbc.prepareStatement(
                    "UPDATE quest_contracts SET remaining_escrow_coins = 0, status = 'COMPLETED', updated_at = NOW() WHERE contract_id = ?"
                ).use { st ->
                    st.setObject(1, contractId)
                    st.executeUpdate()
                }

                CampaignSettlementResult(contractId, totalPaid, refund, payouts)
            }
            if (attemptResult != null) return attemptResult
        }
        error("Failed to settle campaign contract $contractId after concurrent contributor retries")
    }

    override suspend fun activateEventCampaigns(eventId: UUID): Int = db.dbQuery {
        val jdbc = jdbcConnection()
        jdbc.prepareStatement(
            """
            UPDATE quest_contracts
            SET status = 'OPEN', updated_at = NOW()
            WHERE parent_event_id = ? AND phase_index = 1 AND status = 'LOCKED_STAGE'
            """.trimIndent()
        ).use { st ->
            st.setObject(1, eventId)
            st.executeUpdate()
        }
    }

    override suspend fun settleEventCampaigns(eventId: UUID): CampaignSettlementSummary {
        val contractIds = db.readOnlyJdbc { conn ->
            conn.prepareStatement(
                "SELECT contract_id FROM quest_contracts WHERE parent_event_id = ? AND remaining_escrow_coins > 0 ORDER BY phase_index ASC"
            ).use { st ->
                st.setObject(1, eventId)
                st.executeQuery().use { rs ->
                    buildList {
                        while (rs.next()) add(rs.getObject("contract_id", UUID::class.java))
                    }
                }
            }
        }
        var paid = 0L
        var refunded = 0L
        for (cid in contractIds) {
            val res = settleCampaign(cid)
            paid = Math.addExact(paid, res.totalPaidCoins)
            refunded = Math.addExact(refunded, res.refundCoins)
        }
        val cumulativePaid = db.readOnlyJdbc { conn ->
            conn.prepareStatement(
                """
                SELECT COALESCE(SUM(c.payout_coins), 0)
                FROM quest_campaign_contributions c
                JOIN quest_contracts q ON q.contract_id = c.contract_id
                WHERE q.parent_event_id = ? AND c.settled = TRUE
                """.trimIndent()
            ).use { st ->
                st.setObject(1, eventId)
                st.executeQuery().use { rs -> rs.next(); rs.getLong(1) }
            }
        }
        return CampaignSettlementSummary(eventId, contractIds.size, paid, refunded, cumulativePaid)
    }
}

internal object LazyEventQuestCampaignPort : EventQuestCampaignPort {
    private fun svc(): QuestCampaignService =
        QuestCampaignService(DatabaseManager.handleOrNull() ?: error("DatabaseHandle is not initialized"))

    override suspend fun activateEventCampaigns(eventId: UUID): Int = svc().activateEventCampaigns(eventId)

    override suspend fun settleEventCampaigns(eventId: UUID): CampaignSettlementSummary = svc().settleEventCampaigns(eventId)

    override fun cancelEventCampaignsInConnection(conn: java.sql.Connection, eventId: UUID): Int =
        QuestCampaignService.cancelEventCampaignsInTx(conn, eventId)
}
