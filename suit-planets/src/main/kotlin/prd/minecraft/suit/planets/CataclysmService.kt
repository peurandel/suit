package prd.minecraft.suit.planets

import com.fasterxml.jackson.databind.ObjectMapper
import prd.minecraft.suit.core.SuitCoreRuntime
import prd.minecraft.suit.core.economy.SuitEconomyApi
import prd.minecraft.suit.core.event.CataclysmEligibilityReachedEvent
import prd.minecraft.suit.core.event.SuitEventBus
import prd.minecraft.suit.core.module.CapabilityRegistry
import prd.minecraft.suit.core.module.SuitResearchApi
import prd.minecraft.suit.core.persistence.CataclysmCampaignSummary
import prd.minecraft.suit.database.DatabaseHandle
import prd.minecraft.suit.database.isPostgresUniqueViolation
import prd.minecraft.suit.database.jdbcConnection
import java.sql.ResultSet
import java.sql.Types
import java.time.Instant
import java.util.UUID

/**
 * Non-scheduled, player-driven eligibility + explicit operator-declared Cataclysm campaign state machine
 * (`ADR-024`, `INV-SEC-004`):
 * - `PEACETIME -> ELIGIBLE`: autonomously unlocked when players satisfy DB-defined criteria (`ResearchGate` + rebel escrow).
 * - `ELIGIBLE -> CATACLYSM_PREP -> CATACLYSM_ACTIVE`: strictly requires explicit server operator (`staff_admin`) declaration.
 * - Supply outposts remain `INVULNERABLE_PEACETIME` outside `CATACLYSM_PREP` / `CATACLYSM_ACTIVE`.
 */
class CataclysmService(
    private val db: DatabaseHandle,
    private val snapshotCache: PlanetSecuritySnapshotCache,
    private val standingService: SecurityStandingService = SecurityStandingService(db, snapshotCache),
    private val capabilities: CapabilityRegistry = SuitCoreRuntime.capabilities,
    private val events: SuitEventBus = SuitCoreRuntime.events
) {
    companion object {
        private val mapper = ObjectMapper()
    }

    suspend fun createCampaign(
        seasonKey: String,
        requiredResearchNodes: List<String> = emptyList(),
        requiredRebelEscrowCoins: Long = 0L
    ): PlanetsActionResult<CataclysmCampaignRecord> {
        val cleanSeason = seasonKey.trim()
        if (cleanSeason.isEmpty() || cleanSeason.length > 64) {
            return PlanetsActionResult.fail("seasonKey가 유효하지 않습니다.")
        }
        if (requiredRebelEscrowCoins < 0L) {
            return PlanetsActionResult.fail("필요 에스크로 금액은 0 이상이어야 합니다.")
        }
        val criteriaJson = mapper.writeValueAsString(mapOf("requiredResearchNodes" to requiredResearchNodes))

        val res = try {
            db.dbQuery {
                val conn = jdbcConnection()
                val rec = conn.prepareStatement(
                    """
                    INSERT INTO cataclysm_campaigns (
                        campaign_id, season_key, status, unlock_criteria_json,
                        rebel_escrow_coins, required_rebel_escrow_coins, created_at, updated_at
                    ) VALUES (?, ?, 'PEACETIME', ?::jsonb, 0, ?, NOW(), NOW())
                    RETURNING *
                    """.trimIndent()
                ).use { st ->
                    st.setObject(1, UUID.randomUUID())
                    st.setString(2, cleanSeason)
                    st.setString(3, criteriaJson)
                    st.setLong(4, requiredRebelEscrowCoins)
                    st.executeQuery().use { rs ->
                        check(rs.next())
                        rs.toCampaignRecord()
                    }
                }
                PlanetsActionResult.ok(rec, "대격변 캠페인 [$cleanSeason] 생성 완료 (PEACETIME)")
            }
        } catch (ex: Exception) {
            if (isPostgresUniqueViolation(ex)) {
                PlanetsActionResult.fail("이미 진행 중인 대격변 캠페인이 존재합니다.")
            } else {
                throw ex
            }
        }
        if (res.success) snapshotCache.refreshBestEffort(db)
        return res
    }

    suspend fun registerSabotageNode(
        campaignId: UUID,
        routeKey: String,
        zoneId: UUID?,
        nodeKind: String,
        displayName: String,
        maxHp: Long,
        suppressionEffectBps: Int = 1_500
    ): PlanetsActionResult<CataclysmSabotageNodeRecord> {
        if (maxHp <= 0L) return PlanetsActionResult.fail("maxHp는 1 이상이어야 합니다.")
        if (suppressionEffectBps !in 0..10_000) return PlanetsActionResult.fail("억제율(bps)은 0~10000 범위여야 합니다.")
        val saved = db.dbQuery {
            val conn = jdbcConnection()
            val camp = conn.prepareStatement("SELECT status FROM cataclysm_campaigns WHERE campaign_id = ? FOR UPDATE").use { st ->
                st.setObject(1, campaignId)
                st.executeQuery().use { rs -> if (rs.next()) CataclysmStatus.valueOf(rs.getString(1)) else null }
            } ?: return@dbQuery null
            val initStatus = if (camp == CataclysmStatus.CATACLYSM_PREP || camp == CataclysmStatus.CATACLYSM_ACTIVE) {
                SabotageNodeStatus.VULNERABLE
            } else {
                SabotageNodeStatus.INVULNERABLE_PEACETIME
            }
            conn.prepareStatement(
                """
                INSERT INTO cataclysm_sabotage_nodes (
                    node_id, campaign_id, route_key, zone_id, node_kind, display_name,
                    max_hp, current_hp, status, suppression_effect_bps, updated_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, NOW())
                RETURNING *
                """.trimIndent()
            ).use { st ->
                st.setObject(1, UUID.randomUUID())
                st.setObject(2, campaignId)
                st.setString(3, routeKey.trim().lowercase())
                if (zoneId != null) st.setObject(4, zoneId) else st.setNull(4, Types.OTHER)
                st.setString(5, nodeKind.trim().uppercase())
                st.setString(6, displayName.trim())
                st.setLong(7, maxHp)
                st.setLong(8, maxHp)
                st.setString(9, initStatus.name)
                st.setInt(10, suppressionEffectBps)
                st.executeQuery().use { rs ->
                    check(rs.next())
                    rs.toSabotageNodeRecord()
                }
            }
        } ?: return PlanetsActionResult.fail("존재하지 않는 대격변 캠페인입니다.")
        snapshotCache.refreshBestEffort(db)
        return PlanetsActionResult.ok(saved)
    }

    /**
     * Player/rebel escrow contribution toward Cataclysm unlock criteria (`users -> cataclysm_campaigns`).
     * Automatically re-evaluates eligibility (`PEACETIME -> ELIGIBLE`) on commit.
     */
    suspend fun contributeRebelEscrow(actorUuid: UUID, amount: Long): PlanetsActionResult<CataclysmCampaignRecord> {
        if (amount <= 0L) return PlanetsActionResult.fail("기여 금액은 1 이상이어야 합니다.")
        val updated = db.dbQuery {
            val conn = jdbcConnection()
            SuitEconomyApi.ensureUserRow(conn, actorUuid)
            SuitEconomyApi.lockUserForNoKeyUpdate(conn, actorUuid)

            val camp = lockOpenCampaignForUpdate(conn)
                ?: return@dbQuery PlanetsActionResult.fail("진행 중인 대격변 캠페인이 없습니다.")
            if (camp.status !in setOf(CataclysmStatus.PEACETIME, CataclysmStatus.ELIGIBLE, CataclysmStatus.CATACLYSM_PREP)) {
                return@dbQuery PlanetsActionResult.fail("현재 캠페인 상태(${camp.status})에서는 공작 자금을 기여할 수 없습니다.")
            }
            val rem = SuitEconomyApi.tryDebitLocked(conn, actorUuid, amount)
                ?: return@dbQuery PlanetsActionResult.fail("잔고가 부족합니다 (필요: $amount).")
            check(rem >= 0L)

            val saved = conn.prepareStatement(
                """
                UPDATE cataclysm_campaigns
                SET rebel_escrow_coins = rebel_escrow_coins + ?, updated_at = NOW()
                WHERE campaign_id = ?
                RETURNING *
                """.trimIndent()
            ).use { st ->
                st.setLong(1, amount)
                st.setObject(2, camp.campaignId)
                st.executeQuery().use { rs ->
                    check(rs.next())
                    rs.toCampaignRecord()
                }
            }
            PlanetsActionResult.ok(saved, "반군 공작 자금 $amount 코인 예치 완료 (누적 ${saved.rebelEscrowCoins} / ${saved.requiredRebelEscrowCoins})")
        }
        if (updated.success) {
            evaluateAndAdvanceEligibility()
        }
        return updated
    }

    /**
     * Evaluates data-driven unlock criteria (`ResearchGate` + rebel escrow) with zero calendar schedules.
     * When satisfied, transitions `PEACETIME -> ELIGIBLE` and notifies operators (`CataclysmEligibilityReachedEvent`).
     */
    suspend fun evaluateAndAdvanceEligibility(): PlanetsActionResult<CataclysmCampaignRecord> {
        var reachedEvent: CataclysmEligibilityReachedEvent? = null
        val res = db.dbQuery {
            val conn = jdbcConnection()
            val camp = lockOpenCampaignForUpdate(conn)
                ?: return@dbQuery PlanetsActionResult.fail("진행 중인 대격변 캠페인이 없습니다.")
            if (camp.status != CataclysmStatus.PEACETIME) {
                return@dbQuery PlanetsActionResult.ok(camp, "이미 ${camp.status} 상태입니다.")
            }

            val requiredNodes = parseRequiredResearchNodes(camp.unlockCriteriaJson)
            val missingNodes = requiredNodes.filterNot { SuitResearchApi.isUnlocked(it, capabilities) }
            val escrowMet = camp.rebelEscrowCoins >= camp.requiredRebelEscrowCoins
            if (missingNodes.isNotEmpty() || !escrowMet) {
                val detail = buildString {
                    if (missingNodes.isNotEmpty()) append("미해금 연구: ${missingNodes.joinToString(",")}; ")
                    if (!escrowMet) append("공작 자금 부족: ${camp.rebelEscrowCoins}/${camp.requiredRebelEscrowCoins}")
                }
                return@dbQuery PlanetsActionResult.ok(camp, "조건 미충족 — $detail")
            }

            val updated = conn.prepareStatement(
                """
                UPDATE cataclysm_campaigns
                SET status = 'ELIGIBLE', eligible_at = NOW(), updated_at = NOW()
                WHERE campaign_id = ? AND status = 'PEACETIME'
                RETURNING *
                """.trimIndent()
            ).use { st ->
                st.setObject(1, camp.campaignId)
                st.executeQuery().use { rs ->
                    check(rs.next())
                    rs.toCampaignRecord()
                }
            }
            val summary = "연구(${requiredNodes.size}개) 및 공작 에스크로(${updated.rebelEscrowCoins}) 충족 — 운영자 /ops cataclysm declare 대기"
            reachedEvent = CataclysmEligibilityReachedEvent(
                campaignId = updated.campaignId,
                seasonKey = updated.seasonKey,
                satisfiedCriteriaSummary = summary,
                occurredAt = updated.eligibleAt ?: Instant.now()
            )
            PlanetsActionResult.ok(updated, summary)
        }
        reachedEvent?.let {
            snapshotCache.refreshBestEffort(db)
            events.postAsync(it)
        }
        return res
    }

    /**
     * Explicit operator declaration (`ELIGIBLE -> CATACLYSM_PREP`), opening sabotage supply outposts (`INV-SEC-004`).
     */
    suspend fun declareCataclysmPrep(actorUuid: UUID, reason: String): PlanetsActionResult<CataclysmCampaignRecord> {
        val cleanReason = reason.trim()
        if (cleanReason.isEmpty()) return PlanetsActionResult.fail("운영자 선언 사유(reason)는 필수입니다.")
        val res = db.dbQuery {
            val conn = jdbcConnection()
            SuitEconomyApi.ensureUserRow(conn, actorUuid)
            SuitEconomyApi.lockUserForNoKeyUpdate(conn, actorUuid)
            val camp = lockOpenCampaignForUpdate(conn)
                ?: return@dbQuery PlanetsActionResult.fail("진행 중인 대격변 캠페인이 없습니다.")
            if (camp.status != CataclysmStatus.ELIGIBLE) {
                return@dbQuery PlanetsActionResult.fail("조건 충족 상태(ELIGIBLE)에서만 대격변 준비 페이즈를 선언할 수 있습니다 (현재: ${camp.status}).")
            }

            val updated = conn.prepareStatement(
                """
                UPDATE cataclysm_campaigns
                SET status = 'CATACLYSM_PREP', declared_by = ?, declared_at = NOW(), updated_at = NOW()
                WHERE campaign_id = ? AND status = 'ELIGIBLE'
                RETURNING *
                """.trimIndent()
            ).use { st ->
                st.setObject(1, actorUuid)
                st.setObject(2, camp.campaignId)
                st.executeQuery().use { rs ->
                    check(rs.next())
                    rs.toCampaignRecord()
                }
            }

            conn.prepareStatement(
                """
                UPDATE cataclysm_sabotage_nodes
                SET status = 'VULNERABLE', updated_at = NOW()
                WHERE campaign_id = ? AND status = 'INVULNERABLE_PEACETIME'
                """.trimIndent()
            ).use { st ->
                st.setObject(1, camp.campaignId)
                st.executeUpdate()
            }
            PlanetsActionResult.ok(updated, "대격변 사전 공작 페이즈(CATACLYSM_PREP)가 공식 선언되었습니다. 보급 거점 무력화 작전이 개방됩니다.")
        }
        if (res.success) snapshotCache.refreshBestEffort(db)
        return res
    }

    suspend fun selectAttackRoute(routeKey: String): PlanetsActionResult<CataclysmCampaignRecord> {
        val cleanRoute = routeKey.trim().lowercase()
        if (cleanRoute.isEmpty() || cleanRoute.length > 64) return PlanetsActionResult.fail("유효한 공격 루트 키를 입력하세요.")
        val res = db.dbQuery {
            val conn = jdbcConnection()
            val camp = lockOpenCampaignForUpdate(conn)
                ?: return@dbQuery PlanetsActionResult.fail("진행 중인 대격변 캠페인이 없습니다.")
            if (camp.status != CataclysmStatus.CATACLYSM_PREP) {
                return@dbQuery PlanetsActionResult.fail("CATACLYSM_PREP 상태에서만 공격 루트를 설정할 수 있습니다.")
            }
            val updated = conn.prepareStatement(
                "UPDATE cataclysm_campaigns SET selected_route_key = ?, updated_at = NOW() WHERE campaign_id = ? RETURNING *"
            ).use { st ->
                st.setString(1, cleanRoute)
                st.setObject(2, camp.campaignId)
                st.executeQuery().use { rs ->
                    check(rs.next())
                    rs.toCampaignRecord()
                }
            }
            PlanetsActionResult.ok(updated, "대격변 공격 루트가 [$cleanRoute]로 확정되었습니다.")
        }
        if (res.success) snapshotCache.refreshBestEffort(db)
        return res
    }

    /**
     * Attacks a Mothership supply outpost node (`INV-SEC-004`).
     * Strictly rejected outside `CATACLYSM_PREP` / `CATACLYSM_ACTIVE`.
     * Successful hit also records a direct Mothership attack (pushing attacker below -10.0 + guild collective liability if triggered).
     */
    suspend fun damageSabotageNode(
        attackerUuid: UUID,
        attackerGuildId: UUID?,
        nodeId: UUID,
        damage: Long
    ): PlanetsActionResult<CataclysmSabotageNodeRecord> {
        if (damage <= 0L) return PlanetsActionResult.fail("피해량은 1 이상이어야 합니다.")
        val nodeRes = db.dbQuery {
            val conn = jdbcConnection()
            val camp = lockOpenCampaignForUpdate(conn)
                ?: return@dbQuery PlanetsActionResult.fail("활성 대격변 캠페인이 없습니다.")
            if (camp.status != CataclysmStatus.CATACLYSM_PREP && camp.status != CataclysmStatus.CATACLYSM_ACTIVE) {
                return@dbQuery PlanetsActionResult.fail("평시(${camp.status})에는 모선 보급 거점이 완전 무적 상태입니다 (INV-SEC-004).")
            }
            val node = conn.prepareStatement(
                "SELECT * FROM cataclysm_sabotage_nodes WHERE node_id = ? AND campaign_id = ? FOR UPDATE"
            ).use { st ->
                st.setObject(1, nodeId)
                st.setObject(2, camp.campaignId)
                st.executeQuery().use { rs -> if (rs.next()) rs.toSabotageNodeRecord() else null }
            } ?: return@dbQuery PlanetsActionResult.fail("존재하지 않는 보급 거점 노드입니다.")

            if (node.status != SabotageNodeStatus.VULNERABLE && node.status != SabotageNodeStatus.REPAIRED) {
                return@dbQuery PlanetsActionResult.fail("공격 가능한 상태가 아닙니다 (${node.status}).")
            }

            val nextHp = (node.currentHp - damage).coerceAtLeast(0L)
            val nextStatus = if (nextHp == 0L) SabotageNodeStatus.DESTROYED else SabotageNodeStatus.VULNERABLE
            val updated = conn.prepareStatement(
                """
                UPDATE cataclysm_sabotage_nodes
                SET current_hp = ?, status = ?, updated_at = NOW()
                WHERE node_id = ?
                RETURNING *
                """.trimIndent()
            ).use { st ->
                st.setLong(1, nextHp)
                st.setString(2, nextStatus.name)
                st.setObject(3, nodeId)
                st.executeQuery().use { rs ->
                    check(rs.next())
                    rs.toSabotageNodeRecord()
                }
            }
            PlanetsActionResult.ok(updated)
        }

        if (nodeRes.success && nodeRes.data != null) {
            val destroyed = nodeRes.data.status == SabotageNodeStatus.DESTROYED
            standingService.recordMothershipDirectAttack(
                attackerUuid = attackerUuid,
                attackerGuildId = attackerGuildId,
                targetKind = "SUPPLY_OUTPOST",
                targetRefId = nodeId,
                destroyedCoreFacility = destroyed,
                reason = if (destroyed) "모선 보급 거점 [${nodeRes.data.displayName}] 완파" else "모선 보급 거점 [${nodeRes.data.displayName}] 공격"
            )
            snapshotCache.refreshBestEffort(db)
        }
        return nodeRes
    }

    suspend fun activateCataclysm(actorUuid: UUID, reason: String): PlanetsActionResult<CataclysmCampaignRecord> {
        if (reason.isBlank()) return PlanetsActionResult.fail("사유는 필수입니다.")
        val res = db.dbQuery {
            val conn = jdbcConnection()
            SuitEconomyApi.ensureUserRow(conn, actorUuid)
            SuitEconomyApi.lockUserForNoKeyUpdate(conn, actorUuid)
            val camp = lockOpenCampaignForUpdate(conn)
                ?: return@dbQuery PlanetsActionResult.fail("진행 중인 대격변 캠페인이 없습니다.")
            if (camp.status != CataclysmStatus.CATACLYSM_PREP) {
                return@dbQuery PlanetsActionResult.fail("CATACLYSM_PREP 상태에서만 본전을 개시할 수 있습니다 (현재: ${camp.status}).")
            }
            val updated = conn.prepareStatement(
                "UPDATE cataclysm_campaigns SET status = 'CATACLYSM_ACTIVE', activated_at = NOW(), updated_at = NOW() WHERE campaign_id = ? RETURNING *"
            ).use { st ->
                st.setObject(1, camp.campaignId)
                st.executeQuery().use { rs ->
                    check(rs.next())
                    rs.toCampaignRecord()
                }
            }
            PlanetsActionResult.ok(updated, "대격변 본전(CATACLYSM_ACTIVE)이 개시되었습니다!")
        }
        if (res.success) snapshotCache.refreshBestEffort(db)
        return res
    }

    suspend fun concludeCataclysm(actorUuid: UUID, outcome: String, reason: String): PlanetsActionResult<CataclysmCampaignRecord> =
        finishCampaign(actorUuid, CataclysmStatus.CONCLUDED, outcome.uppercase(), reason)

    suspend fun abortCataclysm(actorUuid: UUID, reason: String): PlanetsActionResult<CataclysmCampaignRecord> =
        finishCampaign(actorUuid, CataclysmStatus.ABORTED, "ABORTED", reason)

    private suspend fun finishCampaign(
        actorUuid: UUID,
        targetStatus: CataclysmStatus,
        outcome: String,
        reason: String
    ): PlanetsActionResult<CataclysmCampaignRecord> {
        if (reason.isBlank()) return PlanetsActionResult.fail("감사 사유(reason)는 필수입니다.")
        val res = db.dbQuery {
            val conn = jdbcConnection()
            SuitEconomyApi.ensureUserRow(conn, actorUuid)
            SuitEconomyApi.lockUserForNoKeyUpdate(conn, actorUuid)
            val camp = lockOpenCampaignForUpdate(conn)
                ?: return@dbQuery PlanetsActionResult.fail("종료할 활성 대격변 캠페인이 없습니다.")
            val updated = conn.prepareStatement(
                """
                UPDATE cataclysm_campaigns
                SET status = ?, outcome = ?, concluded_at = NOW(), updated_at = NOW()
                WHERE campaign_id = ?
                RETURNING *
                """.trimIndent()
            ).use { st ->
                st.setString(1, targetStatus.name)
                st.setString(2, outcome.take(32))
                st.setObject(3, camp.campaignId)
                st.executeQuery().use { rs ->
                    check(rs.next())
                    rs.toCampaignRecord()
                }
            }
            conn.prepareStatement(
                "UPDATE cataclysm_sabotage_nodes SET status = 'INVULNERABLE_PEACETIME', updated_at = NOW() WHERE campaign_id = ?"
            ).use { st ->
                st.setObject(1, camp.campaignId)
                st.executeUpdate()
            }
            PlanetsActionResult.ok(updated, "대격변 캠페인이 ${targetStatus.name}($outcome) 상태로 종료되었습니다.")
        }
        if (res.success) snapshotCache.refreshBestEffort(db)
        return res
    }

    suspend fun getActiveCampaignSummary(): CataclysmCampaignSummary? = db.readOnlyJdbc { conn ->
        val camp = conn.prepareStatement(
            "SELECT * FROM cataclysm_campaigns WHERE status NOT IN ('CONCLUDED', 'ABORTED') LIMIT 1"
        ).use { st ->
            st.executeQuery().use { rs -> if (rs.next()) rs.toCampaignRecord() else null }
        } ?: return@readOnlyJdbc null

        val (total, destroyed) = conn.prepareStatement(
            "SELECT COUNT(*), COUNT(*) FILTER (WHERE status = 'DESTROYED') FROM cataclysm_sabotage_nodes WHERE campaign_id = ?"
        ).use { st ->
            st.setObject(1, camp.campaignId)
            st.executeQuery().use { rs -> if (rs.next()) rs.getInt(1) to rs.getInt(2) else 0 to 0 }
        }

        CataclysmCampaignSummary(
            campaignId = camp.campaignId,
            seasonKey = camp.seasonKey,
            status = camp.status.name,
            selectedRouteKey = camp.selectedRouteKey,
            rebelEscrowCoins = camp.rebelEscrowCoins,
            totalNodes = total,
            destroyedNodes = destroyed,
            eligibleAt = camp.eligibleAt,
            declaredAt = camp.declaredAt,
            activatedAt = camp.activatedAt
        )
    }

    private fun lockOpenCampaignForUpdate(conn: java.sql.Connection): CataclysmCampaignRecord? =
        conn.prepareStatement(
            "SELECT * FROM cataclysm_campaigns WHERE status NOT IN ('CONCLUDED', 'ABORTED') FOR UPDATE"
        ).use { st ->
            st.executeQuery().use { rs -> if (rs.next()) rs.toCampaignRecord() else null }
        }

    private fun parseRequiredResearchNodes(criteriaJson: String): List<String> {
        val node = runCatching { mapper.readTree(criteriaJson) }.getOrNull() ?: return emptyList()
        val arr = node.path("requiredResearchNodes")
        if (!arr.isArray) return emptyList()
        return arr.mapNotNull { it.asText("").trim().takeIf(String::isNotEmpty) }
    }

    private fun ResultSet.toCampaignRecord(): CataclysmCampaignRecord = CataclysmCampaignRecord(
        campaignId = getObject("campaign_id", UUID::class.java),
        seasonKey = getString("season_key"),
        status = CataclysmStatus.valueOf(getString("status")),
        unlockCriteriaJson = getString("unlock_criteria_json") ?: "{}",
        selectedRouteKey = getString("selected_route_key"),
        rebelEscrowCoins = getLong("rebel_escrow_coins"),
        requiredRebelEscrowCoins = getLong("required_rebel_escrow_coins"),
        antiMothershipGearReady = getBoolean("anti_mothership_gear_ready"),
        eligibleAt = getTimestamp("eligible_at")?.toInstant(),
        declaredBy = getObject("declared_by", UUID::class.java),
        declaredAt = getTimestamp("declared_at")?.toInstant(),
        activatedAt = getTimestamp("activated_at")?.toInstant(),
        concludedAt = getTimestamp("concluded_at")?.toInstant(),
        outcome = getString("outcome") ?: ""
    )

    private fun ResultSet.toSabotageNodeRecord(): CataclysmSabotageNodeRecord = CataclysmSabotageNodeRecord(
        nodeId = getObject("node_id", UUID::class.java),
        campaignId = getObject("campaign_id", UUID::class.java),
        routeKey = getString("route_key"),
        zoneId = getObject("zone_id", UUID::class.java),
        nodeKind = getString("node_kind"),
        displayName = getString("display_name"),
        maxHp = getLong("max_hp"),
        currentHp = getLong("current_hp"),
        status = SabotageNodeStatus.valueOf(getString("status")),
        suppressionEffectBps = getInt("suppression_effect_bps")
    )
}
