package prd.minecraft.suit.research

import prd.minecraft.suit.core.SuitCoreRuntime
import prd.minecraft.suit.core.economy.SuitEconomyApi
import prd.minecraft.suit.core.event.ResearchNodeUnlockedEvent
import prd.minecraft.suit.core.event.SuitEventBus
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
 * PostgreSQL SSOT service for Mothership Global Research & Pacing (`ADR-018`, `ADR-020` M3, `INV-RES-001`).
 *
 * Enforces:
 * - Monotonic node state machine: `LOCKED -> ACTIVE -> UNLOCKED` (never regresses from `UNLOCKED`).
 * - Pacing Cap: donations cannot exceed `floor(required_points * max_donation_ratio)` nor unlock before `min_unlock_at`.
 * - Receipt idempotency: duplicate `receipt_id` commits once under `ON CONFLICT (receipt_id) DO NOTHING RETURNING`.
 * - Permanent account cosmetics: `account_cosmetic_entitlements.permanent = TRUE` survives season resets.
 *
 * Lock DAG: `users (FOR NO KEY UPDATE)` -> `research_nodes (FOR UPDATE)` -> `research_contributions` / `account_cosmetic_entitlements`.
 */
class ResearchService(
    private val db: DatabaseHandle,
    private val snapshotCache: ResearchSnapshotCache? = null,
    private val events: SuitEventBus = SuitCoreRuntime.events
) {
    companion object {
        private fun saturatingAdd(a: Long, b: Long): Long =
            if (b > 0L && a > Long.MAX_VALUE - b) Long.MAX_VALUE else a + b
    }

    suspend fun createNode(
        nodeKey: String,
        seasonId: String,
        tier: Int,
        requiredPoints: Long,
        minUnlockAt: Instant,
        maxDonationRatio: Double = 0.30,
        initialStatus: ResearchNodeStatus = ResearchNodeStatus.LOCKED
    ): ResearchActionResult<ResearchNodeRecord> {
        val key = nodeKey.trim()
        if (key.isBlank() || key.length > 128) return ResearchActionResult.fail("유효하지 않은 연구 노드 키입니다.")
        if (seasonId.isBlank() || seasonId.length > 64) return ResearchActionResult.fail("유효하지 않은 시즌 ID입니다.")
        if (tier !in 1..10) return ResearchActionResult.fail("연구 티어는 1..10 범위여야 합니다.")
        if (requiredPoints <= 0L) return ResearchActionResult.fail("필요 포인트는 1 이상이어야 합니다.")
        if (!maxDonationRatio.isFinite() || maxDonationRatio < 0.0 || maxDonationRatio > 1.0) {
            return ResearchActionResult.fail("후원 가속 상한 비율은 0.0..1.0 유한 범위여야 합니다.")
        }
        if (initialStatus == ResearchNodeStatus.UNLOCKED) return ResearchActionResult.fail("연구 노드는 LOCKED 또는 ACTIVE 상태로만 생성할 수 있습니다.")

        val record = try {
            db.dbQuery {
                val conn = jdbcConnection()
                conn.prepareStatement(
                    """
                    INSERT INTO research_nodes (
                        node_key, season_id, tier, status, required_points, current_points,
                        donation_points_applied, max_donation_ratio, min_unlock_at, unlocked_at, created_at, updated_at
                    ) VALUES (?, ?, ?, ?, ?, 0, 0, ?, ?, NULL, NOW(), NOW())
                    RETURNING *
                    """.trimIndent()
                ).use { stmt ->
                    stmt.setString(1, key)
                    stmt.setString(2, seasonId.trim())
                    stmt.setInt(3, tier)
                    stmt.setString(4, initialStatus.name)
                    stmt.setLong(5, requiredPoints)
                    stmt.setDouble(6, maxDonationRatio)
                    stmt.setTimestamp(7, Timestamp.from(minUnlockAt))
                    stmt.executeQuery().use { rs ->
                        check(rs.next())
                        rs.toNodeRecord()
                    }
                }
            }
        } catch (ex: Exception) {
            if (isPostgresUniqueViolation(ex)) {
                return ResearchActionResult.fail("이미 존재하는 연구 노드 키입니다: $key")
            }
            throw ex
        }
        refreshCacheIfBound()
        return ResearchActionResult.ok(record)
    }

    suspend fun activateNode(nodeKey: String): ResearchActionResult<ResearchNodeRecord> {
        val result = db.dbQuery {
            val conn = jdbcConnection()
            val node = lockNodeForUpdate(conn, nodeKey)
                ?: return@dbQuery ResearchActionResult.fail("존재하지 않는 연구 노드입니다: $nodeKey")
            when (node.status) {
                ResearchNodeStatus.UNLOCKED -> return@dbQuery ResearchActionResult.fail("이미 해금된(UNLOCKED) 연구 노드는 상태를 되돌릴 수 없습니다.")
                ResearchNodeStatus.ACTIVE -> return@dbQuery ResearchActionResult.ok(node)
                ResearchNodeStatus.LOCKED -> {
                    val updated = conn.prepareStatement(
                        "UPDATE research_nodes SET status = 'ACTIVE', updated_at = NOW() WHERE node_key = ? RETURNING *"
                    ).use { stmt ->
                        stmt.setString(1, nodeKey)
                        stmt.executeQuery().use { rs ->
                            check(rs.next())
                            rs.toNodeRecord()
                        }
                    }
                    ResearchActionResult.ok(updated)
                }
            }
        }
        if (result.success) refreshCacheIfBound()
        return result
    }

    /**
     * Records non-donation progress (`TIME`, `INGAME_RESOURCE`, `QUEST`).
     * Automatically transitions `ACTIVE -> UNLOCKED` once `current_points >= required_points && now >= min_unlock_at`.
     */
    suspend fun addProgress(
        nodeKey: String,
        actorUuid: UUID?,
        sourceType: ResearchContributionSource,
        pointsDelta: Long,
        receiptId: String? = null,
        nowOverride: Instant? = null
    ): ResearchActionResult<ResearchNodeRecord> {
        if (sourceType == ResearchContributionSource.DONATION) {
            return ResearchActionResult.fail("후원 가속은 applyDonationAcceleration을 사용해야 합니다.")
        }
        if (pointsDelta <= 0L) return ResearchActionResult.fail("기여 포인트는 1 이상이어야 합니다.")
        val cleanReceipt = receiptId?.trim()?.takeIf { it.isNotEmpty() }
        if (cleanReceipt != null && cleanReceipt.length > 128) {
            return ResearchActionResult.fail("receiptId는 128자를 초과할 수 없습니다.")
        }

        val (result, unlockedNow) = db.dbQuery {
            val conn = jdbcConnection()
            if (actorUuid != null) {
                SuitEconomyApi.ensureUserRow(conn, actorUuid)
                SuitEconomyApi.lockUserForNoKeyUpdate(conn, actorUuid)
            }
            val node = lockNodeForUpdate(conn, nodeKey)
                ?: return@dbQuery ResearchActionResult.fail<ResearchNodeRecord>("존재하지 않는 연구 노드입니다: $nodeKey") to false
            if (node.status == ResearchNodeStatus.LOCKED) {
                return@dbQuery ResearchActionResult.fail<ResearchNodeRecord>("잠금(LOCKED) 상태의 연구 노드에는 기여할 수 없습니다.") to false
            }
            if (node.status == ResearchNodeStatus.UNLOCKED) {
                return@dbQuery ResearchActionResult.ok(node, "already unlocked") to false
            }

            if (cleanReceipt != null) {
                val existing = findReceiptTx(conn, cleanReceipt)
                if (existing != null) {
                    return@dbQuery (if (existing.nodeKey == nodeKey && existing.actorUuid == actorUuid) {
                        ResearchActionResult.ok(node, "idempotent replay")
                    } else {
                        ResearchActionResult.fail("다른 연구 노드 또는 다른 계정에서 이미 사용된 영수증 ID입니다.")
                    }) to false
                }
            }

            val inserted = insertContributionIfAbsentTx(conn, nodeKey, actorUuid, sourceType, pointsDelta, cleanReceipt)
            if (!inserted) {
                val existing = cleanReceipt?.let { findReceiptTx(conn, it) }
                return@dbQuery (if (existing != null && existing.nodeKey == nodeKey && existing.actorUuid == actorUuid) {
                    ResearchActionResult.ok(node, "idempotent replay")
                } else {
                    ResearchActionResult.fail("다른 연구 노드 또는 다른 계정에서 이미 사용된 영수증 ID입니다.")
                }) to false
            }

            val now = nowOverride ?: conn.fetchDbNow()
            val nextPoints = saturatingAdd(node.currentPoints, pointsDelta)
            val shouldUnlock = nextPoints >= node.requiredPoints && !now.isBefore(node.minUnlockAt)

            val updated = updateNodeProgressTx(
                conn = conn,
                nodeKey = nodeKey,
                currentPoints = nextPoints,
                donationPointsApplied = node.donationPointsApplied,
                unlockAt = if (shouldUnlock) now else null
            )
            ResearchActionResult.ok(updated) to (shouldUnlock && updated.status == ResearchNodeStatus.UNLOCKED)
        }
        if (result.success) {
            refreshCacheIfBound()
            val unlocked = result.data
            if (unlockedNow && unlocked != null) {
                events.postAsync(ResearchNodeUnlockedEvent(unlocked.nodeKey, unlocked.seasonId, unlocked.unlockedAt ?: Instant.now()))
            }
        }
        return result
    }

    /**
     * Applies donation acceleration subject to Pacing Cap (`max_donation_ratio` + `min_unlock_at`)
     * and receipt idempotency (`INV-RES-001`), plus optional permanent cosmetic entitlement grant.
     */
    suspend fun applyDonationAcceleration(
        nodeKey: String,
        actorUuid: UUID,
        requestedPoints: Long,
        receiptId: String,
        cosmeticKey: String? = null,
        cosmeticKind: CosmeticKind = CosmeticKind.TITLE,
        nowOverride: Instant? = null
    ): ResearchActionResult<DonationApplyOutcome> {
        if (requestedPoints <= 0L) return ResearchActionResult.fail("후원 가속 포인트는 1 이상이어야 합니다.")
        val cleanReceipt = receiptId.trim()
        if (cleanReceipt.isBlank() || cleanReceipt.length > 128) {
            return ResearchActionResult.fail("후원 가속에는 고유한 receiptId가 필수입니다.")
        }
        val cleanCosmetic = cosmeticKey?.trim()?.takeIf { it.isNotEmpty() }
        if (cleanCosmetic != null && cleanCosmetic.length > 128) {
            return ResearchActionResult.fail("cosmeticKey는 128자를 초과할 수 없습니다.")
        }

        val (result, unlockedNow) = db.dbQuery {
            val conn = jdbcConnection()
            SuitEconomyApi.ensureUserRow(conn, actorUuid)
            SuitEconomyApi.lockUserForNoKeyUpdate(conn, actorUuid)

            val node = lockNodeForUpdate(conn, nodeKey)
                ?: return@dbQuery ResearchActionResult.fail<DonationApplyOutcome>("존재하지 않는 연구 노드입니다: $nodeKey") to false

            // Idempotent replay check before any mutation (`INV-RES-001`, `AUD-22`)
            val existing = findReceiptTx(conn, cleanReceipt)
            if (existing != null) {
                return@dbQuery (if (existing.nodeKey == nodeKey && existing.actorUuid == actorUuid) {
                    ResearchActionResult.ok(
                        DonationApplyOutcome(
                            node = node,
                            appliedPoints = 0L,
                            clampedByPacingCap = false,
                            idempotentReplay = true,
                            cosmeticGranted = false
                        ),
                        "idempotent replay"
                    )
                } else {
                    ResearchActionResult.fail("다른 연구 노드 또는 다른 계정에서 이미 사용된 영수증 ID입니다.")
                }) to false
            }

            if (node.status != ResearchNodeStatus.ACTIVE) {
                return@dbQuery ResearchActionResult.fail<DonationApplyOutcome>("활성(ACTIVE) 상태의 연구 노드에만 후원 가속을 적용할 수 있습니다.") to false
            }

            val remainingPointsNeeded = (node.requiredPoints - node.currentPoints).coerceAtLeast(0L)
            if (remainingPointsNeeded <= 0L) {
                return@dbQuery ResearchActionResult.fail<DonationApplyOutcome>("이미 목표 연구 포인트가 모두 채워져 최소 해금 시각(min_unlock_at)을 대기 중인 노드입니다.") to false
            }

            val allowance = node.remainingDonationAllowance()
            if (allowance <= 0L) {
                return@dbQuery ResearchActionResult.fail<DonationApplyOutcome>("이 연구 노드의 후원 가속 상한(Pacing Cap)에 도달했습니다.") to false
            }

            val applied = minOf(requestedPoints, allowance, remainingPointsNeeded)
            val clamped = applied < requestedPoints
            val inserted = insertContributionIfAbsentTx(conn, nodeKey, actorUuid, ResearchContributionSource.DONATION, applied, cleanReceipt)
            if (!inserted) {
                val raceReceipt = findReceiptTx(conn, cleanReceipt)
                return@dbQuery (if (raceReceipt != null && raceReceipt.nodeKey == nodeKey && raceReceipt.actorUuid == actorUuid) {
                    ResearchActionResult.ok(
                        DonationApplyOutcome(
                            node = node,
                            appliedPoints = 0L,
                            clampedByPacingCap = false,
                            idempotentReplay = true,
                            cosmeticGranted = false
                        ),
                        "idempotent replay"
                    )
                } else {
                    ResearchActionResult.fail("다른 연구 노드 또는 다른 계정에서 이미 사용된 영수증 ID입니다.")
                }) to false
            }

            val now = nowOverride ?: conn.fetchDbNow()
            val nextPoints = saturatingAdd(node.currentPoints, applied)
            val nextDonation = saturatingAdd(node.donationPointsApplied, applied)
            val shouldUnlock = nextPoints >= node.requiredPoints && !now.isBefore(node.minUnlockAt)

            val updated = updateNodeProgressTx(
                conn = conn,
                nodeKey = nodeKey,
                currentPoints = nextPoints,
                donationPointsApplied = nextDonation,
                unlockAt = if (shouldUnlock) now else null
            )

            val grantedCosmetic = if (cleanCosmetic != null) {
                grantPermanentCosmeticTx(conn, actorUuid, cleanCosmetic, cosmeticKind, nodeKey)
            } else {
                false
            }

            ResearchActionResult.ok(
                DonationApplyOutcome(
                    node = updated,
                    appliedPoints = applied,
                    clampedByPacingCap = clamped,
                    idempotentReplay = false,
                    cosmeticGranted = grantedCosmetic
                )
            ) to (shouldUnlock && updated.status == ResearchNodeStatus.UNLOCKED)
        }
        if (result.success) {
            refreshCacheIfBound()
            val unlocked = result.data?.node
            if (unlockedNow && unlocked != null) {
                events.postAsync(ResearchNodeUnlockedEvent(unlocked.nodeKey, unlocked.seasonId, unlocked.unlockedAt ?: Instant.now()))
            }
        }
        return result
    }

    /**
     * Finalizes unlock for an `ACTIVE` node whose points are already satisfied once `now >= min_unlock_at`.
     */
    suspend fun tryFinalizeEligibleUnlock(
        nodeKey: String,
        nowOverride: Instant? = null
    ): ResearchActionResult<ResearchNodeRecord> {
        val (result, unlockedNow) = db.dbQuery {
            val conn = jdbcConnection()
            val node = lockNodeForUpdate(conn, nodeKey)
                ?: return@dbQuery ResearchActionResult.fail<ResearchNodeRecord>("존재하지 않는 연구 노드입니다: $nodeKey") to false
            if (node.status == ResearchNodeStatus.UNLOCKED) {
                return@dbQuery ResearchActionResult.ok(node) to false
            }
            val now = nowOverride ?: conn.fetchDbNow()
            if (!node.isEligibleToUnlock(now)) {
                return@dbQuery ResearchActionResult.fail<ResearchNodeRecord>("해금 조건(포인트 및 min_unlock_at)이 아직 충족되지 않았습니다.") to false
            }
            val updated = updateNodeProgressTx(
                conn = conn,
                nodeKey = nodeKey,
                currentPoints = node.currentPoints,
                donationPointsApplied = node.donationPointsApplied,
                unlockAt = now
            )
            ResearchActionResult.ok(updated) to (updated.status == ResearchNodeStatus.UNLOCKED)
        }
        if (result.success) {
            refreshCacheIfBound()
            val unlocked = result.data
            if (unlockedNow && unlocked != null) {
                events.postAsync(ResearchNodeUnlockedEvent(unlocked.nodeKey, unlocked.seasonId, unlocked.unlockedAt ?: Instant.now()))
            }
        }
        return result
    }

    suspend fun getNode(nodeKey: String): ResearchNodeRecord? = db.readOnlyJdbc { conn ->
        conn.prepareStatement("SELECT * FROM research_nodes WHERE node_key = ?").use { stmt ->
            stmt.setString(1, nodeKey)
            stmt.executeQuery().use { rs -> if (rs.next()) rs.toNodeRecord() else null }
        }
    }

    suspend fun listNodes(seasonId: String? = null): List<ResearchNodeRecord> = db.readOnlyJdbc { conn ->
        val sql = if (seasonId != null) {
            "SELECT * FROM research_nodes WHERE season_id = ? ORDER BY tier ASC, node_key ASC"
        } else {
            "SELECT * FROM research_nodes ORDER BY season_id ASC, tier ASC, node_key ASC"
        }
        conn.prepareStatement(sql).use { stmt ->
            if (seasonId != null) stmt.setString(1, seasonId)
            stmt.executeQuery().use { rs ->
                buildList { while (rs.next()) add(rs.toNodeRecord()) }
            }
        }
    }

    suspend fun listPermanentCosmetics(accountUuid: UUID): List<CosmeticEntitlementRecord> = db.readOnlyJdbc { conn ->
        conn.prepareStatement(
            "SELECT * FROM account_cosmetic_entitlements WHERE account_uuid = ? ORDER BY granted_at ASC, cosmetic_key ASC"
        ).use { stmt ->
            stmt.setObject(1, accountUuid)
            stmt.executeQuery().use { rs ->
                buildList { while (rs.next()) add(rs.toCosmeticRecord()) }
            }
        }
    }

    private suspend fun refreshCacheIfBound() {
        val cache = snapshotCache ?: return
        cache.refreshBestEffort(db)
    }

    private fun lockNodeForUpdate(conn: Connection, nodeKey: String): ResearchNodeRecord? =
        conn.prepareStatement("SELECT * FROM research_nodes WHERE node_key = ? FOR UPDATE").use { stmt ->
            stmt.setString(1, nodeKey)
            stmt.executeQuery().use { rs -> if (rs.next()) rs.toNodeRecord() else null }
        }

    private data class ReceiptRef(val nodeKey: String, val actorUuid: UUID?)

    private fun findReceiptTx(conn: Connection, receiptId: String): ReceiptRef? =
        conn.prepareStatement("SELECT node_key, actor_uuid FROM research_contributions WHERE receipt_id = ? LIMIT 1").use { stmt ->
            stmt.setString(1, receiptId)
            stmt.executeQuery().use { rs ->
                if (rs.next()) {
                    ReceiptRef(
                        nodeKey = rs.getString("node_key"),
                        actorUuid = rs.getObject("actor_uuid", UUID::class.java)
                    )
                } else {
                    null
                }
            }
        }

    private fun insertContributionIfAbsentTx(
        conn: Connection,
        nodeKey: String,
        actorUuid: UUID?,
        sourceType: ResearchContributionSource,
        pointsDelta: Long,
        receiptId: String?
    ): Boolean = conn.prepareStatement(
        """
        INSERT INTO research_contributions (
            contribution_id, node_key, actor_uuid, source_type, points_delta, receipt_id, created_at
        ) VALUES (?, ?, ?, ?, ?, ?, NOW())
        ON CONFLICT (receipt_id) DO NOTHING
        RETURNING contribution_id
        """.trimIndent()
    ).use { stmt ->
        stmt.setObject(1, UUID.randomUUID())
        stmt.setString(2, nodeKey)
        if (actorUuid != null) stmt.setObject(3, actorUuid) else stmt.setNull(3, Types.OTHER)
        stmt.setString(4, sourceType.name)
        stmt.setLong(5, pointsDelta)
        if (receiptId != null) stmt.setString(6, receiptId) else stmt.setNull(6, Types.VARCHAR)
        stmt.executeQuery().use { it.next() }
    }

    private fun updateNodeProgressTx(
        conn: Connection,
        nodeKey: String,
        currentPoints: Long,
        donationPointsApplied: Long,
        unlockAt: Instant?
    ): ResearchNodeRecord = if (unlockAt != null) {
        conn.prepareStatement(
            """
            UPDATE research_nodes
            SET current_points = ?,
                donation_points_applied = ?,
                status = 'UNLOCKED',
                unlocked_at = COALESCE(unlocked_at, ?),
                updated_at = NOW()
            WHERE node_key = ?
            RETURNING *
            """.trimIndent()
        ).use { stmt ->
            stmt.setLong(1, currentPoints)
            stmt.setLong(2, donationPointsApplied)
            stmt.setTimestamp(3, Timestamp.from(unlockAt))
            stmt.setString(4, nodeKey)
            stmt.executeQuery().use { rs ->
                check(rs.next())
                rs.toNodeRecord()
            }
        }
    } else {
        conn.prepareStatement(
            """
            UPDATE research_nodes
            SET current_points = ?,
                donation_points_applied = ?,
                updated_at = NOW()
            WHERE node_key = ?
            RETURNING *
            """.trimIndent()
        ).use { stmt ->
            stmt.setLong(1, currentPoints)
            stmt.setLong(2, donationPointsApplied)
            stmt.setString(3, nodeKey)
            stmt.executeQuery().use { rs ->
                check(rs.next())
                rs.toNodeRecord()
            }
        }
    }

    private fun grantPermanentCosmeticTx(
        conn: Connection,
        accountUuid: UUID,
        cosmeticKey: String,
        kind: CosmeticKind,
        sourceNodeKey: String
    ): Boolean = conn.prepareStatement(
        """
        INSERT INTO account_cosmetic_entitlements (
            entitlement_id, account_uuid, cosmetic_key, kind, source_node_key, permanent, granted_at
        ) VALUES (?, ?, ?, ?, ?, TRUE, NOW())
        ON CONFLICT (account_uuid, cosmetic_key) DO NOTHING
        """.trimIndent()
    ).use { stmt ->
        stmt.setObject(1, UUID.randomUUID())
        stmt.setObject(2, accountUuid)
        stmt.setString(3, cosmeticKey)
        stmt.setString(4, kind.name)
        stmt.setString(5, sourceNodeKey)
        stmt.executeUpdate() > 0
    }

    private fun ResultSet.toNodeRecord(): ResearchNodeRecord = ResearchNodeRecord(
        nodeKey = getString("node_key"),
        seasonId = getString("season_id"),
        tier = getInt("tier"),
        status = ResearchNodeStatus.valueOf(getString("status")),
        requiredPoints = getLong("required_points"),
        currentPoints = getLong("current_points"),
        donationPointsApplied = getLong("donation_points_applied"),
        maxDonationRatio = getDouble("max_donation_ratio"),
        minUnlockAt = getTimestamp("min_unlock_at").toInstant(),
        unlockedAt = getTimestamp("unlocked_at")?.toInstant(),
        createdAt = getTimestamp("created_at").toInstant(),
        updatedAt = getTimestamp("updated_at").toInstant()
    )

    private fun ResultSet.toCosmeticRecord(): CosmeticEntitlementRecord = CosmeticEntitlementRecord(
        entitlementId = getObject("entitlement_id", UUID::class.java),
        accountUuid = getObject("account_uuid", UUID::class.java),
        cosmeticKey = getString("cosmetic_key"),
        kind = CosmeticKind.valueOf(getString("kind")),
        sourceNodeKey = getString("source_node_key"),
        permanent = getBoolean("permanent"),
        grantedAt = getTimestamp("granted_at").toInstant()
    )
}
