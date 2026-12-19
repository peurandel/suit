package prd.minecraft.suit.ops

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.slf4j.LoggerFactory
import prd.minecraft.suit.core.authz.AuthzSubject
import prd.minecraft.suit.core.authz.SuitAuthzEngine
import prd.minecraft.suit.core.economy.SuitEconomyApi
import prd.minecraft.suit.core.persistence.EventEscrowBudgetPort
import prd.minecraft.suit.core.persistence.EventQuestCampaignPort
import prd.minecraft.suit.core.persistence.MothershipTreasuryPort
import prd.minecraft.suit.core.persistence.OpsCircuitBreakerGate
import prd.minecraft.suit.database.DatabaseHandle
import prd.minecraft.suit.database.jdbcConnection
import java.sql.Timestamp
import java.time.Instant
import java.util.UUID

enum class EventHostTier {
    SYSTEM_ADMIN,
    COUNCIL,
    KEY_FIGURE
}

enum class EventFundingSource {
    PERSONAL_ESCROW,
    TREASURY_ESCROW,
    SYSTEM_FAUCET
}

enum class ScheduledEventStatus {
    DRAFT,
    SCHEDULED,
    ANNOUNCED,
    ACTIVE,
    SETTLING,
    CONCLUDED,
    CANCELLED
}

data class ScheduledEventRecord(
    val eventId: UUID,
    val hostTier: EventHostTier,
    val hostUuid: UUID?,
    val fundingSource: EventFundingSource,
    val escrowedCoins: Long,
    val refundedCoins: Long,
    val status: ScheduledEventStatus,
    val title: String,
    val description: String,
    val targetZoneId: UUID?,
    val campaignMode: String?,
    val startsAt: Instant,
    val endsAt: Instant
)

/**
 * 3-tier governance event scheduler with strict funding guardrails and crash-idempotent lifecycle recovery
 * (`REQ-EVT-001 ~ 002`, `INV-EVT-001`).
 */
class OpsEventSchedulerService(
    private val db: DatabaseHandle,
    private val treasuryPort: MothershipTreasuryPort? = null,
    private val campaignPort: EventQuestCampaignPort? = null,
    private val circuitBreakers: OpsCircuitBreakerGate = OpsRuntime.circuitBreakers,
    private val dailySystemFaucetCap: Long = 1_000_000L,
    private val perEventSystemFaucetCap: Long = 250_000L
) : EventEscrowBudgetPort {
    private val logger = LoggerFactory.getLogger(OpsEventSchedulerService::class.java)
    private val lifecycleMutex = Mutex()

    companion object {
        fun isEventActiveForCampaignInTx(conn: java.sql.Connection, eventId: UUID): Boolean =
            conn.prepareStatement(
                """
                SELECT 1
                FROM ops_scheduled_events
                WHERE event_id = ? AND status NOT IN ('CONCLUDED', 'CANCELLED', 'SETTLING')
                FOR SHARE
                """.trimIndent()
            ).use { st ->
                st.setObject(1, eventId)
                st.executeQuery().use { rs -> rs.next() }
            }
    }

    override fun isEventActiveForCampaignInConnection(conn: java.sql.Connection, eventId: UUID): Boolean =
        isEventActiveForCampaignInTx(conn, eventId)

    suspend fun listEvents(limit: Int = 20): List<ScheduledEventRecord> = db.readOnlyJdbc { conn ->
        val bounded = limit.coerceIn(1, 50)
        conn.prepareStatement(
            "SELECT * FROM ops_scheduled_events ORDER BY starts_at DESC, created_at DESC LIMIT ?"
        ).use { st ->
            st.setInt(1, bounded)
            st.executeQuery().use { rs ->
                buildList {
                    while (rs.next()) {
                        add(
                            ScheduledEventRecord(
                                eventId = rs.getObject("event_id", UUID::class.java),
                                hostTier = EventHostTier.valueOf(rs.getString("host_tier")),
                                hostUuid = rs.getObject("host_uuid", UUID::class.java),
                                fundingSource = EventFundingSource.valueOf(rs.getString("funding_source")),
                                escrowedCoins = rs.getLong("escrowed_coins"),
                                refundedCoins = rs.getLong("refunded_coins"),
                                status = ScheduledEventStatus.valueOf(rs.getString("status")),
                                title = rs.getString("title"),
                                description = rs.getString("description"),
                                targetZoneId = rs.getObject("target_zone_id", UUID::class.java),
                                campaignMode = rs.getString("campaign_mode"),
                                startsAt = rs.getTimestamp("starts_at").toInstant(),
                                endsAt = rs.getTimestamp("ends_at").toInstant()
                            )
                        )
                    }
                }
            }
        }
    }

    override suspend fun escrowedBudgetForEvent(eventId: UUID): Long? = db.readOnlyJdbc { conn ->
        conn.prepareStatement(
            """
            SELECT escrowed_coins
            FROM ops_scheduled_events
            WHERE event_id = ? AND status NOT IN ('CONCLUDED', 'CANCELLED')
            """.trimIndent()
        ).use { st ->
            st.setObject(1, eventId)
            st.executeQuery().use { rs -> if (rs.next()) rs.getLong("escrowed_coins") else null }
        }
    }

    suspend fun scheduleEvent(
        hostUuid: UUID?,
        hostTier: EventHostTier,
        title: String,
        description: String,
        escrowedCoins: Long,
        startsAt: Instant,
        endsAt: Instant,
        targetZoneId: UUID? = null,
        campaignMode: String? = null,
        bypassAuthCheckForConsole: Boolean = false
    ): OpsActionResult<ScheduledEventRecord> {
        if (circuitBreakers.isTripped(OpsCircuitBreakerGate.GATE_EVENT_SCHEDULER)) {
            return OpsActionResult.fail("이벤트 스케줄러가 긴급 동결(TRIPPED) 상태입니다.")
        }
        val cleanTitle = title.trim()
        if (cleanTitle.isEmpty() || cleanTitle.length > 120) {
            return OpsActionResult.fail("이벤트 제목은 1~120자여야 합니다.")
        }
        if (!endsAt.isAfter(startsAt)) {
            return OpsActionResult.fail("종료 시각은 시작 시각보다 이후여야 합니다.")
        }
        if (escrowedCoins < 0L) {
            return OpsActionResult.fail("보상 예치금은 0 이상이어야 합니다.")
        }
        if (hostUuid == null && hostTier == EventHostTier.KEY_FIGURE) {
            return OpsActionResult.fail("핵심인물(PERSONAL_ESCROW) 이벤트는 플레이어 주최자가 필요합니다.")
        }
        if (hostUuid == null && !bypassAuthCheckForConsole) {
            return OpsActionResult.fail("주최자 UUID가 필요합니다 (${hostTier.name}).")
        }

        // Strict 3-tier Zanzibar authorization check + Mothership Governance mode for TREASURY_ESCROW (`INV-GOV-001`)
        val subj = hostUuid?.let { AuthzSubject.user(it) }
        val authSnap = if (bypassAuthCheckForConsole) null else SuitAuthzEngine.freshSnapshot(db)
        if (authSnap != null && subj != null && authSnap.check(subj, "server", "global", "banned", SuitAuthzEngine.registry)) {
            return OpsActionResult.fail("제재 상태에서는 이벤트를 편성할 수 없습니다.")
        }
        val treasuryMode = prd.minecraft.suit.config.MothershipGovernanceRegistry.effectiveMode(
            prd.minecraft.suit.config.MothershipGovernanceService.TREASURY_EVENTS
        )
        val authorized = bypassAuthCheckForConsole || (subj != null && run {
            val snap = authSnap!!
            when (hostTier) {
                EventHostTier.SYSTEM_ADMIN -> snap.check(subj, "server", "global", "staff_admin", SuitAuthzEngine.registry)
                EventHostTier.COUNCIL -> when (treasuryMode) {
                    prd.minecraft.suit.config.GovernanceMode.OPERATOR,
                    prd.minecraft.suit.config.GovernanceMode.SUPERVISED ->
                        snap.check(subj, "server", "global", "staff_admin", SuitAuthzEngine.registry)
                    prd.minecraft.suit.config.GovernanceMode.COUNCIL ->
                        snap.check(subj, "mothership", "main", "council_member", SuitAuthzEngine.registry) ||
                            snap.check(subj, "server", "global", "staff_admin", SuitAuthzEngine.registry)
                }
                EventHostTier.KEY_FIGURE -> snap.check(subj, "server", "global", "key_figure", SuitAuthzEngine.registry)
            }
        })
        if (!authorized) {
            return OpsActionResult.fail("${hostTier.name} 이벤트 편성 권한이 없습니다 (거버넌스 모드=${treasuryMode.name}, REQ-EVT-001).")
        }

        // KEY_FIGURE targeting a specific zone must hold zone#manage via Zanzibar ExternalRelationResolver
        if (hostTier == EventHostTier.KEY_FIGURE && targetZoneId != null && !bypassAuthCheckForConsole) {
            if (!authSnap!!.check(subj!!, "zone", targetZoneId.toString(), "manage", SuitAuthzEngine.registry)) {
                return OpsActionResult.fail("핵심인물 집결 구역 지정은 본인 관할 구역(zone#manage)만 가능합니다.")
            }
        }

        val eventId = UUID.randomUUID()
        val fundingSource = when (hostTier) {
            EventHostTier.KEY_FIGURE -> EventFundingSource.PERSONAL_ESCROW
            EventHostTier.COUNCIL -> EventFundingSource.TREASURY_ESCROW
            EventHostTier.SYSTEM_ADMIN -> EventFundingSource.SYSTEM_FAUCET
        }

        if (fundingSource == EventFundingSource.TREASURY_ESCROW && escrowedCoins > 0L && treasuryPort == null) {
            return OpsActionResult.fail("모선 국고 서비스(MothershipTreasuryPort)가 초기화되지 않았습니다.")
        }

        return db.dbQuery {
            val jdbc = jdbcConnection()
            if (hostUuid != null) {
                SuitEconomyApi.ensureUserRow(jdbc, hostUuid)
                SuitEconomyApi.lockUserForNoKeyUpdate(jdbc, hostUuid)
            }

            when (fundingSource) {
                EventFundingSource.PERSONAL_ESCROW -> {
                    val payer = requireNotNull(hostUuid) { "PERSONAL_ESCROW requires non-null hostUuid" }
                    if (escrowedCoins > 0L && SuitEconomyApi.tryDebitLocked(jdbc, payer, escrowedCoins) == null) {
                        return@dbQuery OpsActionResult.fail("핵심인물 개인 잔고가 부족해 100% 선에스크로 예치에 실패했습니다.")
                    }
                }
                EventFundingSource.TREASURY_ESCROW -> {
                    if (escrowedCoins > 0L) {
                        val debited = treasuryPort!!.escrowForEventInConnection(
                            jdbc, escrowedCoins, hostUuid, eventId, "council event: $cleanTitle"
                        )
                        if (!debited) {
                            return@dbQuery OpsActionResult.fail("모선 국고 잔고가 부족합니다 (요청=${escrowedCoins}).")
                        }
                    }
                }
                EventFundingSource.SYSTEM_FAUCET -> {
                    if (escrowedCoins > perEventSystemFaucetCap) {
                        return@dbQuery OpsActionResult.fail("시스템 Faucet 건별 상한(${perEventSystemFaucetCap})을 초과했습니다.")
                    }
                    if (escrowedCoins > 0L) {
                        // Serialize concurrent daily cap checks across transactions.
                        jdbc.prepareStatement("SELECT pg_advisory_xact_lock(hashtext('ops_system_faucet_daily_cap'))").use { st ->
                            st.executeQuery().use { }
                        }
                        val usedToday = jdbc.prepareStatement(
                            "SELECT COALESCE(SUM(amount), 0) FROM ops_system_faucet_ledger WHERE created_at >= DATE_TRUNC('day', NOW())"
                        ).use { st ->
                            st.executeQuery().use { rs -> rs.next(); rs.getLong(1) }
                        }
                        if (Math.addExact(usedToday, escrowedCoins) > dailySystemFaucetCap) {
                            return@dbQuery OpsActionResult.fail("시스템 Faucet 일일 상한(${dailySystemFaucetCap})을 초과했습니다.")
                        }
                    }
                }
            }

            jdbc.prepareStatement(
                """
                INSERT INTO ops_scheduled_events (
                    event_id, host_tier, host_uuid, funding_source, escrowed_coins, refunded_coins,
                    status, title, description, target_zone_id, campaign_mode, starts_at, ends_at
                ) VALUES (?, ?, ?, ?, ?, 0, 'SCHEDULED', ?, ?, ?, ?, ?, ?)
                """.trimIndent()
            ).use { st ->
                st.setObject(1, eventId)
                st.setString(2, hostTier.name)
                st.setObject(3, hostUuid)
                st.setString(4, fundingSource.name)
                st.setLong(5, escrowedCoins)
                st.setString(6, cleanTitle)
                st.setString(7, description.take(2000))
                st.setObject(8, targetZoneId)
                st.setString(9, campaignMode)
                st.setTimestamp(10, Timestamp.from(startsAt))
                st.setTimestamp(11, Timestamp.from(endsAt))
                st.executeUpdate()
            }

            if (fundingSource == EventFundingSource.SYSTEM_FAUCET && escrowedCoins > 0L) {
                jdbc.prepareStatement(
                    "INSERT INTO ops_system_faucet_ledger (event_id, actor_uuid, amount, reason) VALUES (?, ?, ?, ?)"
                ).use { st ->
                    st.setObject(1, eventId)
                    st.setObject(2, hostUuid)
                    st.setLong(3, escrowedCoins)
                    st.setString(4, "scheduled event: $cleanTitle")
                    st.executeUpdate()
                }
            }

            OpsActionResult.ok(
                "이벤트 '$cleanTitle'이(가) 예약되었습니다.",
                ScheduledEventRecord(
                    eventId = eventId,
                    hostTier = hostTier,
                    hostUuid = hostUuid,
                    fundingSource = fundingSource,
                    escrowedCoins = escrowedCoins,
                    refundedCoins = 0L,
                    status = ScheduledEventStatus.SCHEDULED,
                    title = cleanTitle,
                    description = description,
                    targetZoneId = targetZoneId,
                    campaignMode = campaignMode,
                    startsAt = startsAt,
                    endsAt = endsAt
                )
            )
        }
    }

    /**
     * Cancels a not-yet-started event and refunds 100% of escrowed principal back to the origin account (`INV-EVT-001`).
     */
    suspend fun cancelEvent(
        actorUuid: UUID?,
        eventId: UUID,
        reason: String,
        bypassAuthCheckForConsole: Boolean = false
    ): OpsActionResult<Long> {
        if (actorUuid == null && !bypassAuthCheckForConsole) {
            return OpsActionResult.fail("이벤트 취소 실행자 UUID가 필요합니다.")
        }
        data class RefundOrder(val funding: EventFundingSource, val amount: Long)
        val authSnap = if (bypassAuthCheckForConsole) null else SuitAuthzEngine.freshSnapshot(db)
        val outcome = db.dbQuery {
            val jdbc = jdbcConnection()
            // Read host & funding source first so locks follow global DAG: users -> mothership_treasury -> ops_scheduled_events
            val (preHost, preFunding) = jdbc.prepareStatement(
                "SELECT host_uuid, funding_source FROM ops_scheduled_events WHERE event_id = ?"
            ).use { st ->
                st.setObject(1, eventId)
                st.executeQuery().use { rs ->
                    if (!rs.next()) null else {
                        rs.getObject("host_uuid", UUID::class.java) to
                            EventFundingSource.valueOf(rs.getString("funding_source"))
                    }
                }
            } ?: return@dbQuery OpsActionResult.fail<RefundOrder>("이벤트를 찾을 수 없습니다.")

            val isAdmin = bypassAuthCheckForConsole ||
                (actorUuid != null && authSnap!!.check(AuthzSubject.user(actorUuid), "server", "global", "staff_admin", SuitAuthzEngine.registry))
            val isHost = actorUuid != null && preHost != null && actorUuid == preHost
            if (!isHost && !isAdmin) {
                return@dbQuery OpsActionResult.fail<RefundOrder>("이벤트 주최자 또는 staff_admin만 취소할 수 있습니다.")
            }

            if (preHost != null) {
                SuitEconomyApi.lockUserForNoKeyUpdate(jdbc, preHost)
            }
            if (preFunding == EventFundingSource.TREASURY_ESCROW) {
                treasuryPort?.lockMainTreasuryInConnection(jdbc)
            }

            val locked = jdbc.prepareStatement(
                "SELECT status, funding_source, escrowed_coins, refunded_coins FROM ops_scheduled_events WHERE event_id = ? FOR UPDATE"
            ).use { st ->
                st.setObject(1, eventId)
                st.executeQuery().use { rs ->
                    if (!rs.next()) null else Triple(
                        ScheduledEventStatus.valueOf(rs.getString("status")),
                        EventFundingSource.valueOf(rs.getString("funding_source")),
                        rs.getLong("escrowed_coins") - rs.getLong("refunded_coins")
                    )
                }
            } ?: return@dbQuery OpsActionResult.fail<RefundOrder>("이벤트를 찾을 수 없습니다.")

            val (status, funding, remaining) = locked
            if (status !in setOf(ScheduledEventStatus.DRAFT, ScheduledEventStatus.SCHEDULED, ScheduledEventStatus.ANNOUNCED)) {
                return@dbQuery OpsActionResult.fail<RefundOrder>("이미 시작되었거나 종료된 이벤트는 취소할 수 없습니다 ($status).")
            }

            if (funding == EventFundingSource.PERSONAL_ESCROW && remaining > 0L) {
                if (preHost == null) {
                    return@dbQuery OpsActionResult.fail<RefundOrder>("개인 에스크로 주최자가 없어 환불할 수 없습니다.")
                }
                SuitEconomyApi.creditLocked(jdbc, preHost, remaining)
            } else if (funding == EventFundingSource.TREASURY_ESCROW && remaining > 0L) {
                val port = treasuryPort
                    ?: return@dbQuery OpsActionResult.fail<RefundOrder>("모선 국고 서비스가 초기화되지 않아 환불할 수 없습니다.")
                port.refundFromEventInConnection(jdbc, remaining, eventId, "event cancelled: $reason")
            }
            val refundedAmount = if (funding == EventFundingSource.SYSTEM_FAUCET) 0L else remaining
            jdbc.prepareStatement(
                """
                UPDATE ops_scheduled_events
                SET status = 'CANCELLED',
                    refunded_coins = CASE WHEN funding_source = 'SYSTEM_FAUCET' THEN refunded_coins ELSE escrowed_coins END,
                    updated_at = NOW()
                WHERE event_id = ?
                """.trimIndent()
            ).use { st ->
                st.setObject(1, eventId)
                st.executeUpdate()
            }
            campaignPort?.cancelEventCampaignsInConnection(jdbc, eventId)
            val msg = if (funding == EventFundingSource.SYSTEM_FAUCET) {
                "시스템 Faucet 이벤트를 취소했습니다 (별도 계좌 환불 없음)."
            } else {
                "이벤트를 취소하고 선에스크로 ${refundedAmount} 코인을 환불 처리했습니다."
            }
            OpsActionResult.ok(msg, RefundOrder(funding, refundedAmount))
        }

        return if (outcome.success) {
            OpsActionResult.ok(outcome.message, outcome.data!!.amount)
        } else {
            OpsActionResult.fail(outcome.message)
        }
    }

    /**
     * Crash-idempotent lifecycle sweep (`SCHEDULED/ANNOUNCED -> ACTIVE -> SETTLING -> CONCLUDED`) (`REQ-EVT-002`).
     * Picks up both newly ended `ACTIVE` events and previously interrupted `SETTLING` events.
     */
    suspend fun advanceLifecycle(now: Instant = Instant.now()): Pair<Int, Int> = lifecycleMutex.withLock {
        val hasWork = db.readOnlyJdbc { conn ->
            conn.prepareStatement(
                """
                SELECT 1
                FROM ops_scheduled_events
                WHERE (status IN ('SCHEDULED', 'ANNOUNCED') AND starts_at <= ?)
                   OR status IN ('ACTIVE', 'SETTLING')
                LIMIT 1
                """.trimIndent()
            ).use { st ->
                st.setTimestamp(1, Timestamp.from(now))
                st.executeQuery().use { rs -> rs.next() }
            }
        }
        if (!hasWork) return@withLock (0 to 0)

        val activeToEnsure = if (circuitBreakers.isTripped(OpsCircuitBreakerGate.GATE_EVENT_SCHEDULER)) {
            emptyList<UUID>() to emptyList<UUID>()
        } else {
            db.dbQuery {
                val jdbc = jdbcConnection()
                val newlyActive = jdbc.prepareStatement(
                    """
                    UPDATE ops_scheduled_events
                    SET status = 'ACTIVE', updated_at = NOW()
                    WHERE status IN ('SCHEDULED', 'ANNOUNCED') AND starts_at <= ?
                    RETURNING event_id
                    """.trimIndent()
                ).use { st ->
                    st.setTimestamp(1, Timestamp.from(now))
                    st.executeQuery().use { rs ->
                        buildList {
                            while (rs.next()) add(rs.getObject("event_id", UUID::class.java))
                        }
                    }
                }
                val alreadyActive = if (campaignPort != null) {
                    jdbc.prepareStatement(
                        """
                        SELECT event_id
                        FROM ops_scheduled_events
                        WHERE status = 'ACTIVE' AND ends_at > ?
                        """.trimIndent()
                    ).use { st ->
                        st.setTimestamp(1, Timestamp.from(now))
                        st.executeQuery().use { rs ->
                            buildList {
                                while (rs.next()) add(rs.getObject("event_id", UUID::class.java))
                            }
                        }
                    }
                } else {
                    emptyList()
                }
                newlyActive to alreadyActive
            }
        }
        val toActivate = activeToEnsure.first
        val campaignsToCheck = (activeToEnsure.first + activeToEnsure.second).distinct()
        for (eid in campaignsToCheck) {
            try {
                campaignPort?.activateEventCampaigns(eid)
            } catch (ce: CancellationException) {
                throw ce
            } catch (ex: Exception) {
                logger.error("Failed to activate campaigns for scheduled event {}", eid, ex)
            }
        }

        data class EndingEvent(
            val eventId: UUID,
            val hostUuid: UUID?,
            val funding: EventFundingSource,
            val escrowed: Long,
            val campaignMode: String?
        )
        val toSettle = db.dbQuery {
            val jdbc = jdbcConnection()
            val newlySettling = jdbc.prepareStatement(
                """
                UPDATE ops_scheduled_events
                SET status = 'SETTLING', updated_at = NOW()
                WHERE status = 'ACTIVE' AND ends_at <= ?
                RETURNING event_id, host_uuid, funding_source, escrowed_coins, campaign_mode
                """.trimIndent()
            ).use { st ->
                st.setTimestamp(1, Timestamp.from(now))
                st.executeQuery().use { rs ->
                    buildList {
                        while (rs.next()) {
                            add(
                                EndingEvent(
                                    rs.getObject("event_id", UUID::class.java),
                                    rs.getObject("host_uuid", UUID::class.java),
                                    EventFundingSource.valueOf(rs.getString("funding_source")),
                                    rs.getLong("escrowed_coins"),
                                    rs.getString("campaign_mode")
                                )
                            )
                        }
                    }
                }
            }
            val alreadyIds = newlySettling.mapTo(HashSet()) { it.eventId }
            val stuckSettling = jdbc.prepareStatement(
                """
                SELECT event_id, host_uuid, funding_source, escrowed_coins, campaign_mode
                FROM ops_scheduled_events
                WHERE status = 'SETTLING'
                ORDER BY ends_at ASC
                """.trimIndent()
            ).use { st ->
                st.executeQuery().use { rs ->
                    buildList {
                        while (rs.next()) {
                            val eid = rs.getObject("event_id", UUID::class.java)
                            if (eid !in alreadyIds) {
                                add(
                                    EndingEvent(
                                        eid,
                                        rs.getObject("host_uuid", UUID::class.java),
                                        EventFundingSource.valueOf(rs.getString("funding_source")),
                                        rs.getLong("escrowed_coins"),
                                        rs.getString("campaign_mode")
                                    )
                                )
                            }
                        }
                    }
                }
            }
            newlySettling + stuckSettling
        }

        var concludedCount = 0
        for (ev in toSettle) {
            try {
                val summary = if (campaignPort != null) {
                    campaignPort.settleEventCampaigns(ev.eventId)
                } else if (ev.campaignMode != null || ev.escrowed > 0L) {
                    logger.warn(
                        "Deferring settlement of event {} (campaignMode={}, escrowed={}): EventQuestCampaignPort is unavailable",
                        ev.eventId,
                        ev.campaignMode,
                        ev.escrowed
                    )
                    continue
                } else {
                    null
                }
                val cumulativePaid = summary?.cumulativeEventPaidCoins ?: 0L
                val expectedTotalRefund = (ev.escrowed - cumulativePaid).coerceIn(0L, ev.escrowed)

                val concluded = db.dbQuery {
                    val jdbc = jdbcConnection()
                    if (ev.funding == EventFundingSource.PERSONAL_ESCROW && ev.hostUuid != null) {
                        SuitEconomyApi.lockUserForNoKeyUpdate(jdbc, ev.hostUuid)
                    } else if (ev.funding == EventFundingSource.TREASURY_ESCROW) {
                        treasuryPort?.lockMainTreasuryInConnection(jdbc)
                    }
                    val current = jdbc.prepareStatement(
                        "SELECT status, refunded_coins FROM ops_scheduled_events WHERE event_id = ? FOR UPDATE"
                    ).use { st ->
                        st.setObject(1, ev.eventId)
                        st.executeQuery().use { rs ->
                            if (!rs.next()) null else rs.getString("status") to rs.getLong("refunded_coins")
                        }
                    } ?: return@dbQuery false

                    if (current.first != "SETTLING") return@dbQuery false
                    val deltaRefund = (expectedTotalRefund - current.second).coerceAtLeast(0L)
                    if (deltaRefund > 0L) {
                        when (ev.funding) {
                            EventFundingSource.PERSONAL_ESCROW -> {
                                val recipient = ev.hostUuid
                                if (recipient == null) {
                                    logger.warn("Deferring settlement of PERSONAL_ESCROW event {}: hostUuid is null", ev.eventId)
                                    return@dbQuery false
                                }
                                SuitEconomyApi.creditLocked(jdbc, recipient, deltaRefund)
                            }
                            EventFundingSource.TREASURY_ESCROW -> {
                                val port = treasuryPort ?: run {
                                    logger.warn(
                                        "Deferring settlement of TREASURY_ESCROW event {} (deltaRefund={}): MothershipTreasuryPort is unavailable",
                                        ev.eventId,
                                        deltaRefund
                                    )
                                    return@dbQuery false
                                }
                                port.refundFromEventInConnection(
                                    jdbc, deltaRefund, ev.eventId, "campaign settlement remainder"
                                )
                            }
                            EventFundingSource.SYSTEM_FAUCET -> Unit
                        }
                    }
                    val finalRefunded = if (ev.funding == EventFundingSource.SYSTEM_FAUCET) {
                        current.second
                    } else {
                        (current.second + deltaRefund).coerceAtMost(ev.escrowed)
                    }
                    jdbc.prepareStatement(
                        "UPDATE ops_scheduled_events SET status = 'CONCLUDED', refunded_coins = ?, updated_at = NOW() WHERE event_id = ?"
                    ).use { st ->
                        st.setLong(1, finalRefunded)
                        st.setObject(2, ev.eventId)
                        st.executeUpdate()
                    }
                    true
                }
                if (concluded) concludedCount++
            } catch (ce: CancellationException) {
                throw ce
            } catch (ex: Exception) {
                logger.error("Failed to settle scheduled event {}", ev.eventId, ex)
            }
        }
        toActivate.size to concludedCount
    }
}
