package prd.minecraft.suit.planets

import prd.minecraft.suit.config.DynamicParameterRegistry
import prd.minecraft.suit.core.SuitCoreRuntime
import prd.minecraft.suit.core.economy.SuitEconomyApi
import prd.minecraft.suit.core.module.CapabilityRegistry
import prd.minecraft.suit.core.module.getCapability
import prd.minecraft.suit.core.persistence.CouncilDecreeOutcome
import prd.minecraft.suit.core.persistence.GuildMembershipHistoryPort
import prd.minecraft.suit.core.persistence.MothershipTreasuryPort
import prd.minecraft.suit.database.DatabaseHandle
import prd.minecraft.suit.database.fetchDbNow
import prd.minecraft.suit.database.isPostgresUniqueViolation
import prd.minecraft.suit.database.jdbcConnection
import java.sql.Connection
import java.sql.ResultSet
import java.sql.Timestamp
import java.sql.Types
import java.time.Duration
import java.time.Instant
import java.util.UUID
import kotlin.math.ceil
import kotlin.math.pow
import kotlin.math.roundToLong

data class FineRecoveryReceipt(
    val userUuid: UUID,
    val recoveredMilli: Int,
    val standingBeforeMilli: Int,
    val standingAfterMilli: Int,
    val coinsPaid: Long,
    val sinkMode: String,
    val idempotentReplay: Boolean = false
)

data class MothershipAttackResult(
    val attackerUuid: UUID,
    val attackerStandingAfterMilli: Int,
    val collectiveLiabilityTriggered: Boolean,
    val affectedGuildMembers: List<UUID>
)

/**
 * PostgreSQL SSOT service for personal security standing (`[-20000, +5000]`),
 * 4 recovery tracks (Fine, Outlaw Kill, Mothership Trooper Enlistment, Council Diplomatic Deal),
 * and organizational guild collective liability (`ADR-024`, `INV-SEC-002 ~ 003`).
 *
 * Global lock DAG strictly obeyed:
 * `users (canonical FOR NO KEY UPDATE)` -> `mothership_treasury (FOR UPDATE)` -> `guilds (FOR UPDATE)` ->
 * `player_security_standings (canonical FOR UPDATE)` -> `security_enlistments` / `security_amnesty_deals`.
 */
class SecurityStandingService(
    private val db: DatabaseHandle,
    private val snapshotCache: PlanetSecuritySnapshotCache,
    private val capabilities: CapabilityRegistry = SuitCoreRuntime.capabilities,
    private val lawProvider: () -> SecurityLawConfig = { SecurityLawConfig.from(DynamicParameterRegistry.snapshot()) }
) {
    companion object {
        private val CRIMINAL_FLAG_DURATION: Duration = Duration.ofMinutes(15)
        private val FINE_WINDOW_DURATION: Duration = Duration.ofHours(24)

        fun calculateFineCostCoins(
            recoverMilli: Int,
            priorRecoveries: Int,
            law: SecurityLawConfig
        ): Long {
            val units = ceil(recoverMilli / 100.0).toLong().coerceAtLeast(1L)
            val multiplier = law.fineEscalationFactor.pow(priorRecoveries.coerceAtMost(30).toDouble())
            val raw = units.toDouble() * law.fineBaseCoinsPer100Milli.toDouble() * multiplier
            if (!raw.isFinite() || raw >= Long.MAX_VALUE / 2.0) return Long.MAX_VALUE / 2L
            return raw.roundToLong().coerceAtLeast(1L)
        }
    }

    suspend fun setSafetyPin(userUuid: UUID, enabled: Boolean): PlanetsActionResult<PlayerSecurityRecord> {
        val updated = db.dbQuery {
            val conn = jdbcConnection()
            SuitEconomyApi.ensureUserRow(conn, userUuid)
            SuitEconomyApi.lockUserForNoKeyUpdate(conn, userUuid)
            ensureAndLockStandingTx(conn, userUuid)
            conn.prepareStatement(
                """
                UPDATE player_security_standings
                SET safety_pin_enabled = ?, updated_at = NOW()
                WHERE user_uuid = ?
                RETURNING *
                """.trimIndent()
            ).use { st ->
                st.setBoolean(1, enabled)
                st.setObject(2, userUuid)
                st.executeQuery().use { rs ->
                    check(rs.next())
                    rs.toStandingRecord()
                }
            }
        }
        snapshotCache.refreshBestEffort(db)
        return PlanetsActionResult.ok(updated, if (enabled) "안전핀이 활성화되었습니다." else "안전핀이 해제되었습니다. 보호 구역 내 선제 공격 시 범법 처리됩니다.")
    }

    /**
     * Records an ordinary unlawful PvP assault / accomplice / loot theft (`INV-SEC-002`):
     * - Strictly clamps standing at `law.ordinaryPvpFloorMilli` (`-10.0` = `-10000`) — NEVER crosses below `-10.0`.
     * - If the actor is an active 'Mothership Trooper' enlistee, immediately executes dishonorable discharge (`<= -5.5`, permanent re-enlistment ban).
     */
    suspend fun recordIllegalPvpCrime(
        attackerUuid: UUID,
        eventKind: String,
        reason: String,
        isEnlisteeViolation: Boolean = false,
        nowOverride: Instant? = null
    ): PlanetsActionResult<PlayerSecurityRecord> {
        val law = lawProvider()
        val updated = db.dbQuery {
            val conn = jdbcConnection()
            val now = nowOverride ?: conn.fetchDbNow()
            SuitEconomyApi.ensureUserRow(conn, attackerUuid)
            SuitEconomyApi.lockUserForNoKeyUpdate(conn, attackerUuid)

            val current = ensureAndLockStandingTx(conn, attackerUuid)
            val activeEnlistment = findAndLockActiveEnlistmentTx(conn, attackerUuid)

            val targetStanding: Int
            val permBanEnlistment: Boolean
            val appliedKind: String
            if (activeEnlistment != null || isEnlisteeViolation) {
                if (activeEnlistment != null) {
                    conn.prepareStatement(
                        """
                        UPDATE security_enlistments
                        SET status = 'DISHONORABLY_DISCHARGED',
                            completed_at = ?,
                            discharged_reason = ?
                        WHERE enlistment_id = ?
                        """.trimIndent()
                    ).use { st ->
                        st.setTimestamp(1, Timestamp.from(now))
                        st.setString(2, reason.take(255))
                        st.setObject(3, activeEnlistment.enlistmentId)
                        st.executeUpdate()
                    }
                }
                // Drop to <= desertion ceiling (-5.5), while respecting ordinary floor (-10.0) if not already below -10.0
                val desertionTarget = minOf(current.standingMilli + law.ordinaryPvpPenaltyMilli, law.enlistmentDesertionStandingMilli)
                targetStanding = if (current.standingMilli < law.ordinaryPvpFloorMilli) {
                    current.standingMilli
                } else {
                    desertionTarget.coerceAtLeast(law.ordinaryPvpFloorMilli)
                }
                permBanEnlistment = true
                appliedKind = "ENLISTEE_REOFFENSE"
            } else {
                // INV-SEC-002: Ordinary PvP crimes can NEVER push standing below -10.0 (-10000)
                targetStanding = if (current.standingMilli < law.ordinaryPvpFloorMilli) {
                    current.standingMilli
                } else {
                    (current.standingMilli + law.ordinaryPvpPenaltyMilli).coerceAtLeast(law.ordinaryPvpFloorMilli)
                }
                permBanEnlistment = current.enlistmentPermanentlyBanned
                appliedKind = eventKind.take(32)
            }

            val delta = targetStanding - current.standingMilli
            val criminalUntil = now.plus(CRIMINAL_FLAG_DURATION)
            val outlawSince = current.outlawSince ?: if (targetStanding <= -law.banStandingStepMilli) now else null

            val saved = conn.prepareStatement(
                """
                UPDATE player_security_standings
                SET standing_milli = ?,
                    criminal_flag_until = GREATEST(COALESCE(criminal_flag_until, ?), ?),
                    outlaw_since = ?,
                    enlistment_permanently_banned = ?,
                    updated_at = NOW()
                WHERE user_uuid = ?
                RETURNING *
                """.trimIndent()
            ).use { st ->
                st.setInt(1, targetStanding)
                st.setTimestamp(2, Timestamp.from(criminalUntil))
                st.setTimestamp(3, Timestamp.from(criminalUntil))
                if (outlawSince != null) st.setTimestamp(4, Timestamp.from(outlawSince)) else st.setNull(4, Types.TIMESTAMP_WITH_TIMEZONE)
                st.setBoolean(5, permBanEnlistment)
                st.setObject(6, attackerUuid)
                st.executeQuery().use { rs ->
                    check(rs.next())
                    rs.toStandingRecord()
                }
            }
            insertStandingLedgerTx(
                conn = conn,
                userUuid = attackerUuid,
                eventKind = appliedKind,
                deltaMilli = delta,
                beforeMilli = current.standingMilli,
                afterMilli = targetStanding,
                coinsPaid = 0L,
                referenceId = activeEnlistment?.enlistmentId,
                idempotencyKey = null,
                reason = reason
            )
            revokeActiveAmnestyDealsTx(conn, attackerUuid, now)
            saved
        }
        snapshotCache.refreshBestEffort(db)
        return PlanetsActionResult.ok(updated)
    }

    /**
     * Records a direct attack on Mothership hull/facilities/supply outposts (`INV-SEC-002`, `INV-SEC-003`):
     * - Drops attacker below `-10.0` (`<= -10100`, down to `-20000`).
     * - Evaluates organizational guild collective liability (officer involvement OR >= N distinct guild attackers in window OR core facility destroyed).
     * - Blocks 1-person spy griefing AND leave-before/after-attack exploits via `guild_membership_history` lookback (`social V4`).
     * - Strictly obeys global lock DAG (`users canonical -> guilds -> player_security_standings`) with bounded retry so zero deadlocks can occur with concurrent `leaveGuild`.
     */
    suspend fun recordMothershipDirectAttack(
        attackerUuid: UUID,
        attackerGuildId: UUID?,
        targetKind: String,
        targetRefId: UUID? = null,
        destroyedCoreFacility: Boolean = false,
        reason: String = "모선 시설/본체 직접 공격",
        nowOverride: Instant? = null
    ): PlanetsActionResult<MothershipAttackResult> {
        val law = lawProvider()
        val historyPort = capabilities.getCapability<GuildMembershipHistoryPort>()

        // Pre-fetch recent guild (if leave-before-attack) and candidate user set outside write tx so we lock users BEFORE guilds (zero lock-order inversion!)
        val (effectiveGuildId, initialCandidates) = db.readOnlyJdbc { conn ->
            val resolvedGuild = attackerGuildId ?: historyPort?.findRecentGuildForUserInTx(
                conn,
                attackerUuid,
                law.guildLeaveLookbackHours
            )
            val candidates = if (resolvedGuild != null && historyPort != null) {
                val roster = historyPort.snapshotGuildMembersAndRecentLeaversInTx(conn, resolvedGuild, law.guildLeaveLookbackHours)
                (roster.membersAndRecentLeavers.map { it.userUuid } + attackerUuid).toSet()
            } else {
                setOf(attackerUuid)
            }
            resolvedGuild to candidates
        }
        var candidateUsers = initialCandidates

        var result: MothershipAttackResult? = null
        for (attempt in 0 until 3) {
            val currentCandidates = candidateUsers
            val (outcome, expandedCandidates) = db.dbQuery {
                val conn = jdbcConnection()
                val now = nowOverride ?: conn.fetchDbNow()
                val sortedCandidates = currentCandidates.sortedWith(Comparator { a, b -> compareUuidsUnsigned(a, b) })
                for (u in sortedCandidates) {
                    SuitEconomyApi.ensureUserRow(conn, u)
                    SuitEconomyApi.lockUserForNoKeyUpdate(conn, u)
                }

                // Lock guild row strictly AFTER users so concurrent leaveGuild/kickMember/disbandGuild cannot deadlock
                var rosterMembers = emptyList<prd.minecraft.suit.core.persistence.GuildLiabilityMember>()
                if (effectiveGuildId != null) {
                    conn.prepareStatement("SELECT 1 FROM guilds WHERE guild_id = ? FOR UPDATE").use { st ->
                        st.setObject(1, effectiveGuildId)
                        st.executeQuery().close()
                    }
                    if (historyPort != null) {
                        val liveRoster = historyPort.snapshotGuildMembersAndRecentLeaversInTx(
                            conn,
                            effectiveGuildId,
                            law.guildLeaveLookbackHours
                        )
                        val liveIds = (liveRoster.membersAndRecentLeavers.map { it.userUuid } + attackerUuid).toSet()
                        if (!currentCandidates.containsAll(liveIds) && attempt < 2) {
                            rollback()
                            return@dbQuery null to (currentCandidates + liveIds) // retry with expanded user set in strict lock order
                        }
                        rosterMembers = liveRoster.membersAndRecentLeavers
                    }
                }

                val attackerIsOfficer = rosterMembers.any { it.userUuid == attackerUuid && it.isOfficerOrLeader } ||
                    (effectiveGuildId != null && historyPort?.isOfficerOrLeaderLockFree(attackerUuid, effectiveGuildId) == true)

                var collectiveTriggered = false
                val incidentId = UUID.randomUUID()
                if (effectiveGuildId != null) {
                    conn.prepareStatement(
                        """
                        INSERT INTO security_guild_attack_incidents (
                            incident_id, guild_id, attacker_uuid, target_kind, target_ref_id,
                            attacker_is_officer, destroyed_core_facility, collective_triggered, occurred_at
                        ) VALUES (?, ?, ?, ?, ?, ?, ?, FALSE, ?)
                        """.trimIndent()
                    ).use { st ->
                        st.setObject(1, incidentId)
                        st.setObject(2, effectiveGuildId)
                        st.setObject(3, attackerUuid)
                        st.setString(4, targetKind.take(32))
                        if (targetRefId != null) st.setObject(5, targetRefId) else st.setNull(5, Types.OTHER)
                        st.setBoolean(6, attackerIsOfficer)
                        st.setBoolean(7, destroyedCoreFacility)
                        st.setTimestamp(8, Timestamp.from(now))
                        st.executeUpdate()
                    }

                    val windowStart = now.minus(Duration.ofMinutes(law.guildCollectiveWindowMinutes.toLong()))
                    val distinctAttackersInWindow = conn.prepareStatement(
                        """
                        SELECT COUNT(DISTINCT attacker_uuid)
                        FROM security_guild_attack_incidents
                        WHERE guild_id = ? AND occurred_at >= ?
                        """.trimIndent()
                    ).use { st ->
                        st.setObject(1, effectiveGuildId)
                        st.setTimestamp(2, Timestamp.from(windowStart))
                        st.executeQuery().use { rs -> if (rs.next()) rs.getInt(1) else 0 }
                    }

                    collectiveTriggered = attackerIsOfficer ||
                        destroyedCoreFacility ||
                        distinctAttackersInWindow >= law.guildCollectiveMinAttackers

                    if (collectiveTriggered) {
                        conn.prepareStatement(
                            "UPDATE security_guild_attack_incidents SET collective_triggered = TRUE WHERE incident_id = ?"
                        ).use { st ->
                            st.setObject(1, incidentId)
                            st.executeUpdate()
                        }
                    }
                }

                val affectedUsers = if (collectiveTriggered) {
                    (rosterMembers.map { it.userUuid } + attackerUuid).distinct()
                        .filter { it in currentCandidates }
                        .sortedWith(Comparator { a, b -> compareUuidsUnsigned(a, b) })
                } else {
                    listOf(attackerUuid)
                }

                var attackerAfter = 0
                for (targetUser in affectedUsers) {
                    val cur = ensureAndLockStandingTx(conn, targetUser)
                    val rawNext = minOf(
                        SecurityLawConfig.MOTHERSHIP_HOSTILE_CEILING_MILLI,
                        cur.standingMilli + law.mothershipAttackPenaltyMilli
                    ).coerceAtLeast(SecurityLawConfig.MIN_STANDING_MILLI)
                    val delta = rawNext - cur.standingMilli
                    val criminalUntil = now.plus(CRIMINAL_FLAG_DURATION)
                    val outlawSince = cur.outlawSince ?: now

                    conn.prepareStatement(
                        """
                        UPDATE player_security_standings
                        SET standing_milli = ?,
                            criminal_flag_until = GREATEST(COALESCE(criminal_flag_until, ?), ?),
                            outlaw_since = ?,
                            updated_at = NOW()
                        WHERE user_uuid = ?
                        """.trimIndent()
                    ).use { st ->
                        st.setInt(1, rawNext)
                        st.setTimestamp(2, Timestamp.from(criminalUntil))
                        st.setTimestamp(3, Timestamp.from(criminalUntil))
                        st.setTimestamp(4, Timestamp.from(outlawSince))
                        st.setObject(5, targetUser)
                        st.executeUpdate()
                    }
                    // Dishonorably discharge if active enlistee attacked Mothership
                    val activeEnlistment = findAndLockActiveEnlistmentTx(conn, targetUser)
                    if (activeEnlistment != null) {
                        conn.prepareStatement(
                            "UPDATE security_enlistments SET status = 'DISHONORABLY_DISCHARGED', completed_at = ?, discharged_reason = 'MOTHERSHIP_ATTACK' WHERE enlistment_id = ?"
                        ).use { st ->
                            st.setTimestamp(1, Timestamp.from(now))
                            st.setObject(2, activeEnlistment.enlistmentId)
                            st.executeUpdate()
                        }
                        conn.prepareStatement(
                            "UPDATE player_security_standings SET enlistment_permanently_banned = TRUE WHERE user_uuid = ?"
                        ).use { st ->
                            st.setObject(1, targetUser)
                            st.executeUpdate()
                        }
                    }

                    val kind = if (targetUser == attackerUuid) "MOTHERSHIP_DIRECT_ATTACK" else "GUILD_COLLECTIVE_LIABILITY"
                    insertStandingLedgerTx(
                        conn = conn,
                        userUuid = targetUser,
                        eventKind = kind,
                        deltaMilli = delta,
                        beforeMilli = cur.standingMilli,
                        afterMilli = rawNext,
                        coinsPaid = 0L,
                        referenceId = incidentId,
                        idempotencyKey = null,
                        reason = if (targetUser == attackerUuid) reason else "$reason (조직적 길드 연좌)"
                    )
                    revokeActiveAmnestyDealsTx(conn, targetUser, now)
                    if (targetUser == attackerUuid) attackerAfter = rawNext
                }

                MothershipAttackResult(
                    attackerUuid = attackerUuid,
                    attackerStandingAfterMilli = attackerAfter,
                    collectiveLiabilityTriggered = collectiveTriggered,
                    affectedGuildMembers = affectedUsers
                ) to null
            }
            if (outcome != null) {
                result = outcome
                break
            }
            if (expandedCandidates != null) {
                candidateUsers = expandedCandidates
            }
        }

        snapshotCache.refreshBestEffort(db)
        val finalRes = result ?: return PlanetsActionResult.fail("길드 연좌 처리 중 동시성 재시도 한도를 초과했습니다.")
        return PlanetsActionResult.ok(finalRes)
    }

    // ---- Recovery Track 1: Fine Payment (0.0 ~ -10.0 only, exponential escalation + cooldown + daily cap) ----

    suspend fun payFineRecovery(
        userUuid: UUID,
        requestedRecoverMilli: Int,
        idempotencyKey: UUID? = null,
        nowOverride: Instant? = null
    ): PlanetsActionResult<FineRecoveryReceipt> {
        if (requestedRecoverMilli <= 0) return PlanetsActionResult.fail("복구 요청량은 0보다 커야 합니다.")
        val law = lawProvider()
        val treasuryPort = capabilities.getCapability<MothershipTreasuryPort>()

        val result = try {
            db.dbQuery {
                val conn = jdbcConnection()
                val now = nowOverride ?: conn.fetchDbNow()
                SuitEconomyApi.ensureUserRow(conn, userUuid)
                SuitEconomyApi.lockUserForNoKeyUpdate(conn, userUuid)

                if (idempotencyKey != null) {
                    val existing = findLedgerByIdempotencyTx(conn, userUuid, idempotencyKey)
                    if (existing != null) {
                        return@dbQuery PlanetsActionResult.ok(
                            FineRecoveryReceipt(
                                userUuid = userUuid,
                                recoveredMilli = existing.deltaMilli,
                                standingBeforeMilli = existing.beforeMilli,
                                standingAfterMilli = existing.afterMilli,
                                coinsPaid = existing.coinsPaid,
                                sinkMode = law.fineSinkMode,
                                idempotentReplay = true
                            ),
                            "idempotent replay"
                        )
                    }
                }

                // Lock treasury BEFORE player_security_standings to obey global lock DAG: users -> mothership_treasury -> standings
                if (law.fineSinkMode == "TREASURY" && treasuryPort != null) {
                    treasuryPort.lockMainTreasuryInConnection(conn)
                }
                val current = ensureAndLockStandingTx(conn, userUuid)
                if (current.standingMilli < law.ordinaryPvpFloorMilli) {
                    return@dbQuery PlanetsActionResult.fail(
                        "개인 보안 등급(${String.format("%.1f", current.standingMilli / 1000.0)})이 -10.0 미만이므로 시스템 금전 복구가 영구 차단됩니다. 모선 의회 외교 거래를 이용하세요."
                    )
                }
                if (current.standingMilli >= 0) {
                    return@dbQuery PlanetsActionResult.fail("이미 양호한 보안 등급(0.0 이상)입니다.")
                }

                val lastFine = current.lastFineAt
                if (lastFine != null && law.fineCooldownSeconds > 0L) {
                    val readyAt = lastFine.plusSeconds(law.fineCooldownSeconds)
                    if (now.isBefore(readyAt)) {
                        return@dbQuery PlanetsActionResult.fail("벌금 납부 쿨다운 중입니다 (해제 시각: $readyAt).")
                    }
                }

                val windowStart = current.fineWindowStartedAt
                val windowExpired = windowStart == null ||
                    !now.isBefore(windowStart.plus(FINE_WINDOW_DURATION))
                val usedTodayMilli = if (windowExpired) 0 else current.fineCountToday
                val remainingCapMilli = (law.fineDailyCapMilli - usedTodayMilli).coerceAtLeast(0)
                if (remainingCapMilli <= 0) {
                    return@dbQuery PlanetsActionResult.fail("24시간 벌금 복구 한도(${law.fineDailyCapMilli / 1000.0})를 모두 소진했습니다.")
                }

                val maxRecoverToZero = -current.standingMilli
                val effectiveRecover = minOf(requestedRecoverMilli, remainingCapMilli, maxRecoverToZero)
                if (effectiveRecover <= 0) {
                    return@dbQuery PlanetsActionResult.fail("복구 가능한 보안 등급이 없습니다.")
                }

                val costCoins = calculateFineCostCoins(effectiveRecover, current.totalFineRecoveries, law)
                val remainingBal = SuitEconomyApi.tryDebitLocked(conn, userUuid, costCoins)
                    ?: return@dbQuery PlanetsActionResult.fail("벌금 납부 잔고가 부족합니다 (필요: $costCoins 코인).")
                check(remainingBal >= 0L)

                if (law.fineSinkMode == "TREASURY" && treasuryPort != null) {
                    treasuryPort.depositInConnection(
                        conn = conn,
                        sourceTag = "SECURITY_FINE",
                        amount = costCoins,
                        actorUuid = userUuid,
                        referenceId = idempotencyKey,
                        reason = "보안 사무소 벌금 복구 (+${effectiveRecover}milli)"
                    )
                }

                val afterMilli = (current.standingMilli + effectiveRecover).coerceAtMost(0)
                val nextWindowStart = if (windowExpired) now else windowStart
                val nextUsedToday = usedTodayMilli + effectiveRecover
                val nextOutlawSince = if (afterMilli > -law.banStandingStepMilli) null else current.outlawSince

                conn.prepareStatement(
                    """
                    UPDATE player_security_standings
                    SET standing_milli = ?,
                        outlaw_since = ?,
                        fine_count_today = ?,
                        fine_window_started_at = ?,
                        last_fine_at = ?,
                        total_fine_recoveries = total_fine_recoveries + 1,
                        updated_at = NOW()
                    WHERE user_uuid = ?
                    """.trimIndent()
                ).use { st ->
                    st.setInt(1, afterMilli)
                    if (nextOutlawSince != null) st.setTimestamp(2, Timestamp.from(nextOutlawSince)) else st.setNull(2, Types.TIMESTAMP_WITH_TIMEZONE)
                    st.setInt(3, nextUsedToday)
                    st.setTimestamp(4, Timestamp.from(nextWindowStart))
                    st.setTimestamp(5, Timestamp.from(now))
                    st.setObject(6, userUuid)
                    st.executeUpdate()
                }

                insertStandingLedgerTx(
                    conn = conn,
                    userUuid = userUuid,
                    eventKind = "FINE_RECOVERY",
                    deltaMilli = effectiveRecover,
                    beforeMilli = current.standingMilli,
                    afterMilli = afterMilli,
                    coinsPaid = costCoins,
                    referenceId = null,
                    idempotencyKey = idempotencyKey,
                    reason = "보안 사무소 금전 납부 복구 (${law.fineSinkMode})"
                )

                PlanetsActionResult.ok(
                    FineRecoveryReceipt(
                        userUuid = userUuid,
                        recoveredMilli = effectiveRecover,
                        standingBeforeMilli = current.standingMilli,
                        standingAfterMilli = afterMilli,
                        coinsPaid = costCoins,
                        sinkMode = law.fineSinkMode
                    ),
                    "벌금 ${costCoins} 코인 납부 완료 — 보안 등급 ${String.format("%.1f", afterMilli / 1000.0)}"
                )
            }
        } catch (ex: Exception) {
            if (idempotencyKey != null && isPostgresUniqueViolation(ex)) {
                db.readOnlyJdbc { conn ->
                    val existing = findLedgerByIdempotencyTx(conn, userUuid, idempotencyKey)
                    if (existing != null) {
                        PlanetsActionResult.ok(
                            FineRecoveryReceipt(
                                userUuid = userUuid,
                                recoveredMilli = existing.deltaMilli,
                                standingBeforeMilli = existing.beforeMilli,
                                standingAfterMilli = existing.afterMilli,
                                coinsPaid = existing.coinsPaid,
                                sinkMode = law.fineSinkMode,
                                idempotentReplay = true
                            ),
                            "idempotent replay"
                        )
                    } else {
                        PlanetsActionResult.fail("동시 요청에서 이미 처리된 멱등키입니다.")
                    }
                }
            } else {
                throw ex
            }
        }
        if (result.success && result.data?.idempotentReplay == false) {
            snapshotCache.refreshBestEffort(db)
        }
        return result
    }

    // ---- Recovery Track 2: Outlaw Kill Recovery (Anti-Farming Guarded, 0.0 ~ -10.0) ----

    suspend fun recordOutlawKillRecovery(
        killerUuid: UUID,
        victimUuid: UUID,
        victimGearValueEstimate: Long,
        nowOverride: Instant? = null
    ): PlanetsActionResult<PlayerSecurityRecord> {
        if (killerUuid == victimUuid) return PlanetsActionResult.fail("자기 처치는 인정되지 않습니다.")
        val law = lawProvider()
        if (victimGearValueEstimate < law.outlawKillMinGearValue) {
            return PlanetsActionResult.fail("저가치/무장비 대상 처치는 보안 등급 복구에서 제외됩니다 (최소 ${law.outlawKillMinGearValue}).")
        }
        val historyPort = capabilities.getCapability<GuildMembershipHistoryPort>()
        if (historyPort != null && historyPort.areSamePartyOrGuildLockFree(killerUuid, victimUuid)) {
            return PlanetsActionResult.fail("동일 길드원 또는 파티원 처치는 보안 등급 복구에서 제외됩니다.")
        }

        val res = db.dbQuery {
            val conn = jdbcConnection()
            val now = nowOverride ?: conn.fetchDbNow()
            val pair = listOf(killerUuid, victimUuid).sortedWith(Comparator { a, b -> compareUuidsUnsigned(a, b) })
            for (u in pair) {
                SuitEconomyApi.ensureUserRow(conn, u)
                SuitEconomyApi.lockUserForNoKeyUpdate(conn, u)
            }

            // Lock standings in canonical order
            val standings = LinkedHashMap<UUID, PlayerSecurityRecord>(2)
            for (u in pair) {
                standings[u] = ensureAndLockStandingTx(conn, u)
            }
            val killer = standings.getValue(killerUuid)
            val victim = standings.getValue(victimUuid)

            val victimIsFlagged = (victim.criminalFlagUntil != null && now.isBefore(victim.criminalFlagUntil)) ||
                victim.outlawSince != null ||
                victim.standingMilli <= -law.banStandingStepMilli
            if (!victimIsFlagged) {
                return@dbQuery PlanetsActionResult.fail("수배/범죄 대상이 아니므로 보안 등급이 복구되지 않습니다.")
            }
            if (killer.standingMilli < law.ordinaryPvpFloorMilli) {
                return@dbQuery PlanetsActionResult.fail("모선 직접 적대 상태(-10.0 미만)는 수배자 처치로 복구할 수 없습니다.")
            }
            if (killer.standingMilli >= 0) {
                return@dbQuery PlanetsActionResult.ok(killer, "이미 0.0 이상입니다.")
            }

            val lastCredit = conn.prepareStatement(
                "SELECT last_credited_at FROM security_outlaw_kill_cooldowns WHERE killer_uuid = ? AND victim_uuid = ? FOR UPDATE"
            ).use { st ->
                st.setObject(1, killerUuid)
                st.setObject(2, victimUuid)
                st.executeQuery().use { rs -> if (rs.next()) rs.getTimestamp(1).toInstant() else null }
            }
            if (lastCredit != null && now.isBefore(lastCredit.plusSeconds(law.outlawKillRepeatCooldownSec))) {
                return@dbQuery PlanetsActionResult.fail("최근 동일 수배자를 이미 처치해 반복 복구 쿨다운 중입니다.")
            }

            conn.prepareStatement(
                """
                INSERT INTO security_outlaw_kill_cooldowns (killer_uuid, victim_uuid, last_credited_at)
                VALUES (?, ?, ?)
                ON CONFLICT (killer_uuid, victim_uuid) DO UPDATE SET last_credited_at = EXCLUDED.last_credited_at
                """.trimIndent()
            ).use { st ->
                st.setObject(1, killerUuid)
                st.setObject(2, victimUuid)
                st.setTimestamp(3, Timestamp.from(now))
                st.executeUpdate()
            }

            val nextStanding = (killer.standingMilli + law.outlawKillRecoveryMilli).coerceAtMost(0)
            val delta = nextStanding - killer.standingMilli
            val nextOutlawSince = if (nextStanding > -law.banStandingStepMilli) null else killer.outlawSince
            val updated = conn.prepareStatement(
                """
                UPDATE player_security_standings
                SET standing_milli = ?, outlaw_since = ?, updated_at = NOW()
                WHERE user_uuid = ?
                RETURNING *
                """.trimIndent()
            ).use { st ->
                st.setInt(1, nextStanding)
                if (nextOutlawSince != null) st.setTimestamp(2, Timestamp.from(nextOutlawSince)) else st.setNull(2, Types.TIMESTAMP_WITH_TIMEZONE)
                st.setObject(3, killerUuid)
                st.executeQuery().use { rs ->
                    check(rs.next())
                    rs.toStandingRecord()
                }
            }
            insertStandingLedgerTx(
                conn = conn,
                userUuid = killerUuid,
                eventKind = "OUTLAW_KILL_RECOVERY",
                deltaMilli = delta,
                beforeMilli = killer.standingMilli,
                afterMilli = nextStanding,
                coinsPaid = 0L,
                referenceId = victimUuid,
                idempotencyKey = null,
                reason = "수배자 처치 복구 (장비가치 $victimGearValueEstimate)"
            )
            PlanetsActionResult.ok(updated, "수배자 처치로 보안 등급이 ${String.format("%.1f", nextStanding / 1000.0)}으로 복구되었습니다.")
        }
        if (res.success) snapshotCache.refreshBestEffort(db)
        return res
    }

    // ---- Recovery Track 3: 'Mothership Trooper' Enlistment (0.0 ~ -3.0 only) ----

    suspend fun enlistMothershipTrooper(
        userUuid: UUID,
        nowOverride: Instant? = null
    ): PlanetsActionResult<SecurityEnlistmentRecord> {
        val law = lawProvider()
        val res = try {
            db.dbQuery {
                val conn = jdbcConnection()
                val now = nowOverride ?: conn.fetchDbNow()
                SuitEconomyApi.ensureUserRow(conn, userUuid)
                SuitEconomyApi.lockUserForNoKeyUpdate(conn, userUuid)

                val standing = ensureAndLockStandingTx(conn, userUuid)
                if (standing.enlistmentPermanentlyBanned) {
                    return@dbQuery PlanetsActionResult.fail("과거 탈영/불명예 제대 이력으로 재입대가 영구 박탈되었습니다.")
                }
                if (standing.standingMilli >= 0) {
                    return@dbQuery PlanetsActionResult.fail("입대 속죄 대상(음수 보안 등급)이 아닙니다.")
                }
                if (standing.standingMilli < law.enlistmentMinStandingMilli) {
                    return@dbQuery PlanetsActionResult.fail(
                        "입대 속죄는 ${String.format("%.1f", law.enlistmentMinStandingMilli / 1000.0)} 이상 구간에서만 신청할 수 있습니다."
                    )
                }
                if (findAndLockActiveEnlistmentTx(conn, userUuid) != null) {
                    return@dbQuery PlanetsActionResult.fail("이미 '모선의 전사'로 복무 중입니다.")
                }

                val endsAt = now.plus(Duration.ofHours(law.enlistmentMinHours.toLong()))
                val saved = conn.prepareStatement(
                    """
                    INSERT INTO security_enlistments (
                        enlistment_id, user_uuid, status, starting_standing_milli,
                        min_service_ends_at, quota_required, quota_completed,
                        temp_pass_min_security_milli, created_at
                    ) VALUES (?, ?, 'ACTIVE', ?, ?, ?, 0, ?, ?)
                    RETURNING *
                    """.trimIndent()
                ).use { st ->
                    st.setObject(1, UUID.randomUUID())
                    st.setObject(2, userUuid)
                    st.setInt(3, standing.standingMilli)
                    st.setTimestamp(4, Timestamp.from(endsAt))
                    st.setInt(5, law.enlistmentDefaultQuota)
                    st.setInt(6, law.highSecMinMilli)
                    st.setTimestamp(7, Timestamp.from(now))
                    st.executeQuery().use { rs ->
                        check(rs.next())
                        rs.toEnlistmentRecord()
                    }
                }
                PlanetsActionResult.ok(saved, "'모선의 전사' 입대 완료 — 임시 통행권이 발급되었습니다. 복무 중 사설 길드전·선제 공격 시 불명예 제대됩니다.")
            }
        } catch (ex: Exception) {
            if (isPostgresUniqueViolation(ex)) {
                PlanetsActionResult.fail("이미 '모선의 전사'로 복무 중입니다.")
            } else {
                throw ex
            }
        }
        if (res.success) snapshotCache.refreshBestEffort(db)
        return res
    }

    suspend fun recordEnlistmentProgress(
        userUuid: UUID,
        completedDelta: Int = 1,
        nowOverride: Instant? = null
    ): PlanetsActionResult<SecurityEnlistmentRecord> {
        if (completedDelta <= 0) return PlanetsActionResult.fail("진척도는 1 이상이어야 합니다.")
        val res = db.dbQuery {
            val conn = jdbcConnection()
            val now = nowOverride ?: conn.fetchDbNow()
            SuitEconomyApi.ensureUserRow(conn, userUuid)
            SuitEconomyApi.lockUserForNoKeyUpdate(conn, userUuid)
            val standing = ensureAndLockStandingTx(conn, userUuid)
            val active = findAndLockActiveEnlistmentTx(conn, userUuid)
                ?: return@dbQuery PlanetsActionResult.fail("활성 '모선의 전사' 복무 기록이 없습니다.")

            val nextQuota = active.quotaCompleted + completedDelta
            val canComplete = nextQuota >= active.quotaRequired && !now.isBefore(active.minServiceEndsAt)
            val nextStatus = if (canComplete) EnlistmentStatus.COMPLETED else EnlistmentStatus.ACTIVE

            val updated = conn.prepareStatement(
                """
                UPDATE security_enlistments
                SET quota_completed = ?,
                    status = ?,
                    completed_at = ?
                WHERE enlistment_id = ?
                RETURNING *
                """.trimIndent()
            ).use { st ->
                st.setInt(1, nextQuota)
                st.setString(2, nextStatus.name)
                if (canComplete) st.setTimestamp(3, Timestamp.from(now)) else st.setNull(3, Types.TIMESTAMP_WITH_TIMEZONE)
                st.setObject(4, active.enlistmentId)
                st.executeQuery().use { rs ->
                    check(rs.next())
                    rs.toEnlistmentRecord()
                }
            }

            if (canComplete && standing.standingMilli < 0) {
                conn.prepareStatement(
                    "UPDATE player_security_standings SET standing_milli = 0, outlaw_since = NULL, updated_at = NOW() WHERE user_uuid = ?"
                ).use { st ->
                    st.setObject(1, userUuid)
                    st.executeUpdate()
                }
                insertStandingLedgerTx(
                    conn = conn,
                    userUuid = userUuid,
                    eventKind = "ENLISTMENT_HONORABLE",
                    deltaMilli = -standing.standingMilli,
                    beforeMilli = standing.standingMilli,
                    afterMilli = 0,
                    coinsPaid = 0L,
                    referenceId = active.enlistmentId,
                    idempotencyKey = null,
                    reason = "모선의 전사 명예 제대 완료"
                )
            }
            PlanetsActionResult.ok(
                updated,
                if (canComplete) "명예 제대 완료! 개인 보안 등급이 0.0으로 복구되었습니다."
                else "복무 할당량 진척: $nextQuota / ${active.quotaRequired}"
            )
        }
        if (res.success) snapshotCache.refreshBestEffort(db)
        return res
    }

    suspend fun desertEnlistment(
        userUuid: UUID,
        reason: String = "복무 이탈(탈영)",
        nowOverride: Instant? = null
    ): PlanetsActionResult<PlayerSecurityRecord> =
        recordIllegalPvpCrime(userUuid, "ENLISTEE_DESERTION", reason, isEnlisteeViolation = true, nowOverride = nowOverride)

    // ---- Recovery Track 4: Council Diplomatic Deal & Statutory Fallback (-10.1 ~ -20.0 only) ----

    private fun findAmnestyDealByIdempotencyTx(
        conn: Connection,
        userUuid: UUID,
        idempotencyKey: UUID
    ): SecurityAmnestyDealRecord? = conn.prepareStatement(
        "SELECT * FROM security_amnesty_deals WHERE user_uuid = ? AND idempotency_key = ?"
    ).use { st ->
        st.setObject(1, userUuid)
        st.setObject(2, idempotencyKey)
        st.executeQuery().use { rs -> if (rs.next()) rs.toAmnestyDealRecord() else null }
    }

    suspend fun openStatutoryAmnestyDeal(
        userUuid: UUID,
        useFallbackTrack: Boolean = false,
        idempotencyKey: UUID? = null
    ): PlanetsActionResult<SecurityAmnestyDealRecord> {
        val res = try {
            db.dbQuery {
                val conn = jdbcConnection()
                SuitEconomyApi.ensureUserRow(conn, userUuid)
                SuitEconomyApi.lockUserForNoKeyUpdate(conn, userUuid)
                if (idempotencyKey != null) {
                    findAmnestyDealByIdempotencyTx(conn, userUuid, idempotencyKey)?.let { existing ->
                        return@dbQuery PlanetsActionResult.ok(existing, "의회 법정 외교 계약 개시 (idempotent replay)")
                    }
                }
                val standing = ensureAndLockStandingTx(conn, userUuid)
                if (standing.standingMilli > SecurityLawConfig.MOTHERSHIP_HOSTILE_CEILING_MILLI) {
                    return@dbQuery PlanetsActionResult.fail("모선 직접 적대 구간(-10.1 ~ -20.0)만 의회 외교 거래 대상입니다.")
                }

                val desiredTrack = if (useFallbackTrack) "STATUTORY_FALLBACK" else "STANDARD_STATUTORY"
                val tierRow = conn.prepareStatement(
                    """
                    SELECT indemnity_coins, material_quota_json::text AS mat_json, probation_hours
                    FROM security_statute_indemnity_tiers
                    WHERE track = ? AND ? BETWEEN min_standing_milli AND max_standing_milli
                    LIMIT 1
                    """.trimIndent()
                ).use { st ->
                    st.setString(1, desiredTrack)
                    st.setInt(2, standing.standingMilli)
                    st.executeQuery().use { rs ->
                        if (rs.next()) Triple(rs.getLong("indemnity_coins"), rs.getString("mat_json") ?: "{}", rs.getInt("probation_hours"))
                        else null
                    }
                } ?: return@dbQuery PlanetsActionResult.fail(
                    if (useFallbackTrack) "현재 보안 등급에 적용 가능한 법정 속죄 배상표가 없습니다."
                    else "-15.1 ~ -20.0 구간은 모선 의회 본회의 사면 안건(AMNESTY_DEAL) 또는 초고비용 법정 속죄(fallback)를 이용해야 합니다."
                )

                val saved = conn.prepareStatement(
                    """
                    INSERT INTO security_amnesty_deals (
                        deal_id, user_uuid, deal_track, proposal_id, status,
                        indemnity_coins, paid_coins, material_quota_json, probation_hours,
                        target_standing_milli, idempotency_key, created_at
                    ) VALUES (?, ?, ?, NULL, 'PENDING_PAYMENT', ?, 0, ?::jsonb, ?, -10000, ?, NOW())
                    RETURNING *
                    """.trimIndent()
                ).use { st ->
                    st.setObject(1, UUID.randomUUID())
                    st.setObject(2, userUuid)
                    st.setString(3, desiredTrack)
                    st.setLong(4, tierRow.first)
                    st.setString(5, tierRow.second)
                    st.setInt(6, tierRow.third)
                    if (idempotencyKey != null) st.setObject(7, idempotencyKey) else st.setNull(7, Types.OTHER)
                    st.executeQuery().use { rs ->
                        check(rs.next())
                        rs.toAmnestyDealRecord()
                    }
                }
                PlanetsActionResult.ok(saved, "의회 법정 외교 계약 개시 (배상금 ${saved.indemnityCoins} 코인, 유예 ${saved.probationHours}시간)")
            }
        } catch (ex: Exception) {
            if (idempotencyKey != null && isPostgresUniqueViolation(ex)) {
                val existing = db.readOnlyJdbc { conn -> findAmnestyDealByIdempotencyTx(conn, userUuid, idempotencyKey) }
                if (existing != null) {
                    return PlanetsActionResult.ok(existing, "의회 법정 외교 계약 개시 (idempotent replay)")
                }
            }
            throw ex
        }
        return res
    }

    suspend fun listAmnestyDealsForUser(userUuid: UUID): List<SecurityAmnestyDealRecord> = db.readOnlyJdbc { conn ->
        conn.prepareStatement(
            "SELECT * FROM security_amnesty_deals WHERE user_uuid = ? ORDER BY created_at DESC LIMIT 10"
        ).use { st ->
            st.setObject(1, userUuid)
            st.executeQuery().use { rs ->
                buildList {
                    while (rs.next()) add(rs.toAmnestyDealRecord())
                }
            }
        }
    }

    /**
     * Called inside `:suit-mothership`'s transaction when a Council `AMNESTY_DEAL` plenary proposal passes (`INV-MSH-002`).
     */
    fun createPlenaryAmnestyDealInTx(
        conn: Connection,
        proposalId: UUID,
        targetUserUuid: UUID,
        indemnityCoins: Long,
        probationHours: Int
    ): CouncilDecreeOutcome {
        if (indemnityCoins < 0L || probationHours < 0) {
            return CouncilDecreeOutcome(false, "사면 배상금 및 유예 기간은 0 이상이어야 합니다.")
        }
        SuitEconomyApi.ensureUserRow(conn, targetUserUuid)
        val standing = ensureAndLockStandingTx(conn, targetUserUuid)
        if (standing.standingMilli > SecurityLawConfig.MOTHERSHIP_HOSTILE_CEILING_MILLI) {
            return CouncilDecreeOutcome(false, "대상 플레이어가 모선 직접 적대 상태(-10.0 미만)가 아닙니다.")
        }
        val dealId = UUID.randomUUID()
        conn.prepareStatement(
            """
            INSERT INTO security_amnesty_deals (
                deal_id, user_uuid, deal_track, proposal_id, status,
                indemnity_coins, paid_coins, material_quota_json, probation_hours,
                target_standing_milli, created_at
            ) VALUES (?, ?, 'COUNCIL_PLENARY', ?, 'PENDING_PAYMENT', ?, 0, '{}'::jsonb, ?, -10000, NOW())
            """.trimIndent()
        ).use { st ->
            st.setObject(1, dealId)
            st.setObject(2, targetUserUuid)
            st.setObject(3, proposalId)
            st.setLong(4, indemnityCoins)
            st.setInt(5, probationHours)
            st.executeUpdate()
        }
        return CouncilDecreeOutcome(true, "의회 본회의 사면 계약($dealId) 생성 완료 — 배상금 $indemnityCoins 코인 납부 대기")
    }

    suspend fun payAmnestyIndemnity(
        userUuid: UUID,
        dealId: UUID,
        nowOverride: Instant? = null
    ): PlanetsActionResult<SecurityAmnestyDealRecord> {
        val treasuryPort = capabilities.getCapability<MothershipTreasuryPort>()
        val res = db.dbQuery {
            val conn = jdbcConnection()
            val now = nowOverride ?: conn.fetchDbNow()
            SuitEconomyApi.ensureUserRow(conn, userUuid)
            SuitEconomyApi.lockUserForNoKeyUpdate(conn, userUuid)
            treasuryPort?.lockMainTreasuryInConnection(conn)
            ensureAndLockStandingTx(conn, userUuid)

            val deal = conn.prepareStatement("SELECT * FROM security_amnesty_deals WHERE deal_id = ? FOR UPDATE").use { st ->
                st.setObject(1, dealId)
                st.executeQuery().use { rs -> if (rs.next()) rs.toAmnestyDealRecord() else null }
            } ?: return@dbQuery PlanetsActionResult.fail("존재하지 않는 사면 계약입니다.")
            if (deal.userUuid != userUuid) {
                return@dbQuery PlanetsActionResult.fail("본인의 사면 계약만 납부할 수 있습니다.")
            }
            if (deal.status != AmnestyDealStatus.PENDING_PAYMENT) {
                return@dbQuery PlanetsActionResult.fail("납부 대기 상태가 아닙니다 (${deal.status}).")
            }

            val toPay = (deal.indemnityCoins - deal.paidCoins).coerceAtLeast(0L)
            if (toPay > 0L) {
                val rem = SuitEconomyApi.tryDebitLocked(conn, userUuid, toPay)
                    ?: return@dbQuery PlanetsActionResult.fail("외교 배상금 잔고가 부족합니다 (필요: $toPay 코인).")
                check(rem >= 0L)
                treasuryPort?.depositInConnection(
                    conn = conn,
                    sourceTag = "COUNCIL_AMNESTY",
                    amount = toPay,
                    actorUuid = userUuid,
                    referenceId = dealId,
                    reason = "모선 의회 외교 사면 배상금 (${deal.dealTrack})"
                )
            }

            val completeImmediately = deal.probationHours == 0
            val nextStatus = if (completeImmediately) AmnestyDealStatus.COMPLETED else AmnestyDealStatus.PROBATION
            val probationEnds = if (completeImmediately) now else now.plus(Duration.ofHours(deal.probationHours.toLong()))

            val updated = conn.prepareStatement(
                """
                UPDATE security_amnesty_deals
                SET paid_coins = indemnity_coins,
                    status = ?,
                    probation_ends_at = ?,
                    completed_at = ?
                WHERE deal_id = ?
                RETURNING *
                """.trimIndent()
            ).use { st ->
                st.setString(1, nextStatus.name)
                st.setTimestamp(2, Timestamp.from(probationEnds))
                if (completeImmediately) st.setTimestamp(3, Timestamp.from(now)) else st.setNull(3, Types.TIMESTAMP_WITH_TIMEZONE)
                st.setObject(4, dealId)
                st.executeQuery().use { rs ->
                    check(rs.next())
                    rs.toAmnestyDealRecord()
                }
            }

            if (completeImmediately) {
                applyAmnestyStandingMitigationTx(conn, userUuid, deal.targetStandingMilli, dealId, toPay, deal.dealTrack.name)
            }
            PlanetsActionResult.ok(
                updated,
                if (completeImmediately) "외교 사면 이행 완료 — 보안 등급이 ${String.format("%.1f", deal.targetStandingMilli / 1000.0)}으로 완화되었습니다."
                else "배상금 $toPay 코인 납부 완료 — 집행유예 종료 시각: $probationEnds"
            )
        }
        if (res.success) snapshotCache.refreshBestEffort(db)
        return res
    }

    suspend fun completeAmnestyProbation(
        userUuid: UUID,
        dealId: UUID,
        nowOverride: Instant? = null
    ): PlanetsActionResult<SecurityAmnestyDealRecord> {
        val res = db.dbQuery {
            val conn = jdbcConnection()
            val now = nowOverride ?: conn.fetchDbNow()
            SuitEconomyApi.ensureUserRow(conn, userUuid)
            SuitEconomyApi.lockUserForNoKeyUpdate(conn, userUuid)
            ensureAndLockStandingTx(conn, userUuid)

            val deal = conn.prepareStatement("SELECT * FROM security_amnesty_deals WHERE deal_id = ? FOR UPDATE").use { st ->
                st.setObject(1, dealId)
                st.executeQuery().use { rs -> if (rs.next()) rs.toAmnestyDealRecord() else null }
            } ?: return@dbQuery PlanetsActionResult.fail("존재하지 않는 사면 계약입니다.")
            if (deal.userUuid != userUuid) return@dbQuery PlanetsActionResult.fail("본인 계약만 완료할 수 있습니다.")
            if (deal.status != AmnestyDealStatus.PROBATION) return@dbQuery PlanetsActionResult.fail("집행유예 상태가 아닙니다 (${deal.status}).")
            if (deal.probationEndsAt != null && now.isBefore(deal.probationEndsAt)) {
                return@dbQuery PlanetsActionResult.fail("아직 집행유예 기간이 끝나지 않았습니다 (종료: ${deal.probationEndsAt}).")
            }

            val updated = conn.prepareStatement(
                "UPDATE security_amnesty_deals SET status = 'COMPLETED', completed_at = ? WHERE deal_id = ? RETURNING *"
            ).use { st ->
                st.setTimestamp(1, Timestamp.from(now))
                st.setObject(2, dealId)
                st.executeQuery().use { rs ->
                    check(rs.next())
                    rs.toAmnestyDealRecord()
                }
            }
            applyAmnestyStandingMitigationTx(conn, userUuid, deal.targetStandingMilli, dealId, 0L, deal.dealTrack.name)
            PlanetsActionResult.ok(updated, "집행유예 만료 — 모선 적대 해제 및 보안 등급 ${String.format("%.1f", deal.targetStandingMilli / 1000.0)}으로 완화되었습니다.")
        }
        if (res.success) snapshotCache.refreshBestEffort(db)
        return res
    }

    suspend fun adminSetStanding(
        actorUuid: UUID,
        targetUuid: UUID,
        newStandingMilli: Int,
        reason: String
    ): PlanetsActionResult<PlayerSecurityRecord> {
        if (newStandingMilli !in SecurityLawConfig.MIN_STANDING_MILLI..SecurityLawConfig.MAX_STANDING_MILLI) {
            return PlanetsActionResult.fail("보안 등급은 -20000 ~ +5000(milli) 범위여야 합니다.")
        }
        val cleanReason = reason.trim()
        if (cleanReason.isEmpty()) return PlanetsActionResult.fail("감사 사유(reason)는 필수입니다.")
        val law = lawProvider()
        val saved = db.dbQuery {
            val conn = jdbcConnection()
            val users = listOf(actorUuid, targetUuid).distinct().sortedWith(Comparator { a, b -> compareUuidsUnsigned(a, b) })
            for (u in users) {
                SuitEconomyApi.ensureUserRow(conn, u)
                SuitEconomyApi.lockUserForNoKeyUpdate(conn, u)
            }
            val cur = ensureAndLockStandingTx(conn, targetUuid)
            val nextOutlawSince = if (newStandingMilli <= -law.banStandingStepMilli) cur.outlawSince ?: Instant.now() else null
            val updated = conn.prepareStatement(
                """
                UPDATE player_security_standings
                SET standing_milli = ?, outlaw_since = ?, updated_at = NOW()
                WHERE user_uuid = ?
                RETURNING *
                """.trimIndent()
            ).use { st ->
                st.setInt(1, newStandingMilli)
                if (nextOutlawSince != null) st.setTimestamp(2, Timestamp.from(nextOutlawSince)) else st.setNull(2, Types.TIMESTAMP_WITH_TIMEZONE)
                st.setObject(3, targetUuid)
                st.executeQuery().use { rs ->
                    check(rs.next())
                    rs.toStandingRecord()
                }
            }
            insertStandingLedgerTx(
                conn = conn,
                userUuid = targetUuid,
                eventKind = "ADMIN_ADJUST",
                deltaMilli = newStandingMilli - cur.standingMilli,
                beforeMilli = cur.standingMilli,
                afterMilli = newStandingMilli,
                coinsPaid = 0L,
                referenceId = actorUuid,
                idempotencyKey = null,
                reason = cleanReason
            )
            updated
        }
        snapshotCache.refreshBestEffort(db)
        return PlanetsActionResult.ok(saved, "보안 등급을 ${String.format("%.1f", newStandingMilli / 1000.0)}으로 조정했습니다.")
    }

    suspend fun getStanding(userUuid: UUID): PlayerSecurityRecord? = db.readOnlyJdbc { conn ->
        conn.prepareStatement("SELECT * FROM player_security_standings WHERE user_uuid = ?").use { st ->
            st.setObject(1, userUuid)
            st.executeQuery().use { rs -> if (rs.next()) rs.toStandingRecord() else null }
        }
    }

    private fun applyAmnestyStandingMitigationTx(
        conn: Connection,
        userUuid: UUID,
        targetStandingMilli: Int,
        dealId: UUID,
        coinsPaid: Long,
        track: String
    ) {
        val cur = ensureAndLockStandingTx(conn, userUuid)
        val after = maxOf(cur.standingMilli, targetStandingMilli)
        conn.prepareStatement(
            "UPDATE player_security_standings SET standing_milli = ?, updated_at = NOW() WHERE user_uuid = ?"
        ).use { st ->
            st.setInt(1, after)
            st.setObject(2, userUuid)
            st.executeUpdate()
        }
        insertStandingLedgerTx(
            conn = conn,
            userUuid = userUuid,
            eventKind = "COUNCIL_AMNESTY",
            deltaMilli = after - cur.standingMilli,
            beforeMilli = cur.standingMilli,
            afterMilli = after,
            coinsPaid = coinsPaid,
            referenceId = dealId,
            idempotencyKey = null,
            reason = "모선 의회 외교 사면 완료 ($track)"
        )
    }

    private fun revokeActiveAmnestyDealsTx(conn: Connection, userUuid: UUID, now: Instant): Int =
        conn.prepareStatement(
            """
            UPDATE security_amnesty_deals
            SET status = 'REVOKED',
                completed_at = ?
            WHERE user_uuid = ? AND status IN ('PENDING_PAYMENT', 'PROBATION')
            """.trimIndent()
        ).use { st ->
            st.setTimestamp(1, Timestamp.from(now))
            st.setObject(2, userUuid)
            st.executeUpdate()
        }

    private fun ensureAndLockStandingTx(conn: Connection, userUuid: UUID): PlayerSecurityRecord {
        conn.prepareStatement(
            "INSERT INTO player_security_standings (user_uuid) VALUES (?) ON CONFLICT (user_uuid) DO NOTHING"
        ).use { st ->
            st.setObject(1, userUuid)
            st.executeUpdate()
        }
        return conn.prepareStatement("SELECT * FROM player_security_standings WHERE user_uuid = ? FOR UPDATE").use { st ->
            st.setObject(1, userUuid)
            st.executeQuery().use { rs ->
                check(rs.next())
                rs.toStandingRecord()
            }
        }
    }

    private fun findAndLockActiveEnlistmentTx(conn: Connection, userUuid: UUID): SecurityEnlistmentRecord? =
        conn.prepareStatement(
            "SELECT * FROM security_enlistments WHERE user_uuid = ? AND status = 'ACTIVE' FOR UPDATE"
        ).use { st ->
            st.setObject(1, userUuid)
            st.executeQuery().use { rs -> if (rs.next()) rs.toEnlistmentRecord() else null }
        }

    private data class LedgerIdem(val deltaMilli: Int, val beforeMilli: Int, val afterMilli: Int, val coinsPaid: Long)

    private fun findLedgerByIdempotencyTx(conn: Connection, userUuid: UUID, key: UUID): LedgerIdem? =
        conn.prepareStatement(
            "SELECT delta_milli, standing_before_milli, standing_after_milli, coins_paid FROM security_standing_ledger WHERE user_uuid = ? AND idempotency_key = ?"
        ).use { st ->
            st.setObject(1, userUuid)
            st.setObject(2, key)
            st.executeQuery().use { rs ->
                if (rs.next()) LedgerIdem(rs.getInt(1), rs.getInt(2), rs.getInt(3), rs.getLong(4)) else null
            }
        }

    private fun insertStandingLedgerTx(
        conn: Connection,
        userUuid: UUID,
        eventKind: String,
        deltaMilli: Int,
        beforeMilli: Int,
        afterMilli: Int,
        coinsPaid: Long,
        referenceId: UUID?,
        idempotencyKey: UUID?,
        reason: String
    ) {
        conn.prepareStatement(
            """
            INSERT INTO security_standing_ledger (
                user_uuid, event_kind, delta_milli, standing_before_milli, standing_after_milli,
                coins_paid, reference_id, idempotency_key, reason, created_at
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, NOW())
            """.trimIndent()
        ).use { st ->
            st.setObject(1, userUuid)
            st.setString(2, eventKind.take(32))
            st.setInt(3, deltaMilli)
            st.setInt(4, beforeMilli)
            st.setInt(5, afterMilli)
            st.setLong(6, coinsPaid)
            if (referenceId != null) st.setObject(7, referenceId) else st.setNull(7, Types.OTHER)
            if (idempotencyKey != null) st.setObject(8, idempotencyKey) else st.setNull(8, Types.OTHER)
            st.setString(9, reason.take(255))
            st.executeUpdate()
        }
    }

    private fun compareUuidsUnsigned(a: UUID, b: UUID): Int {
        val msb = java.lang.Long.compareUnsigned(a.mostSignificantBits, b.mostSignificantBits)
        return if (msb != 0) msb else java.lang.Long.compareUnsigned(a.leastSignificantBits, b.leastSignificantBits)
    }

    private fun ResultSet.toStandingRecord(): PlayerSecurityRecord = PlayerSecurityRecord(
        userUuid = getObject("user_uuid", UUID::class.java),
        standingMilli = getInt("standing_milli"),
        safetyPinEnabled = getBoolean("safety_pin_enabled"),
        criminalFlagUntil = getTimestamp("criminal_flag_until")?.toInstant(),
        outlawSince = getTimestamp("outlaw_since")?.toInstant(),
        fineCountToday = getInt("fine_count_today"),
        fineWindowStartedAt = getTimestamp("fine_window_started_at")?.toInstant(),
        lastFineAt = getTimestamp("last_fine_at")?.toInstant(),
        totalFineRecoveries = getInt("total_fine_recoveries"),
        enlistmentPermanentlyBanned = getBoolean("enlistment_permanently_banned"),
        updatedAt = getTimestamp("updated_at").toInstant()
    )

    private fun ResultSet.toEnlistmentRecord(): SecurityEnlistmentRecord = SecurityEnlistmentRecord(
        enlistmentId = getObject("enlistment_id", UUID::class.java),
        userUuid = getObject("user_uuid", UUID::class.java),
        status = EnlistmentStatus.valueOf(getString("status")),
        startingStandingMilli = getInt("starting_standing_milli"),
        minServiceEndsAt = getTimestamp("min_service_ends_at").toInstant(),
        quotaRequired = getInt("quota_required"),
        quotaCompleted = getInt("quota_completed"),
        tempPassMinSecurityMilli = getInt("temp_pass_min_security_milli"),
        createdAt = getTimestamp("created_at").toInstant(),
        completedAt = getTimestamp("completed_at")?.toInstant(),
        dischargedReason = getString("discharged_reason") ?: ""
    )

    private fun ResultSet.toAmnestyDealRecord(): SecurityAmnestyDealRecord = SecurityAmnestyDealRecord(
        dealId = getObject("deal_id", UUID::class.java),
        userUuid = getObject("user_uuid", UUID::class.java),
        dealTrack = AmnestyDealTrack.valueOf(getString("deal_track")),
        proposalId = getObject("proposal_id", UUID::class.java),
        status = AmnestyDealStatus.valueOf(getString("status")),
        indemnityCoins = getLong("indemnity_coins"),
        paidCoins = getLong("paid_coins"),
        materialQuotaJson = getString("material_quota_json") ?: "{}",
        materialDeliveredJson = getString("material_delivered_json") ?: "{}",
        probationHours = getInt("probation_hours"),
        probationEndsAt = getTimestamp("probation_ends_at")?.toInstant(),
        targetStandingMilli = getInt("target_standing_milli"),
        createdAt = getTimestamp("created_at").toInstant(),
        completedAt = getTimestamp("completed_at")?.toInstant()
    )
}
