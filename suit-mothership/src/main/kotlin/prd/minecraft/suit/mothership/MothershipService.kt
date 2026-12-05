package prd.minecraft.suit.mothership

import prd.minecraft.suit.core.economy.SuitEconomyApi
import prd.minecraft.suit.database.DatabaseHandle
import prd.minecraft.suit.database.isPostgresUniqueViolation
import prd.minecraft.suit.database.jdbcConnection
import prd.minecraft.suit.vessel.VesselClass
import prd.minecraft.suit.vessel.VesselCoordinates
import prd.minecraft.suit.vessel.VesselOwnerType
import prd.minecraft.suit.vessel.VesselService
import java.sql.Connection
import java.sql.ResultSet
import java.sql.Timestamp
import java.sql.Types
import java.time.Instant
import java.util.UUID

/**
 * Mothership civic domain service (`ADR-018`, `M4-2`):
 * - Council: strictly enforced 1-person-1-vote (`PRIMARY KEY (proposal_id, voter_uuid)`)
 * - Shipyard: atomic balance debit + `vessels` creation + `mothership_shipyard_orders` idempotent ledger
 *
 * Global lock DAG strictly obeyed:
 * `users (FOR NO KEY UPDATE)` -> `mothership_council_proposals / vessels / mothership_shipyard_orders (FOR UPDATE)`.
 */
class MothershipService(
    private val db: DatabaseHandle,
    private val vesselService: VesselService = VesselService(db)
) {

    suspend fun createProposal(
        proposerUuid: UUID,
        title: String,
        description: String,
        quorumVotes: Int,
        closesAt: Instant
    ): MothershipActionResult<CouncilProposalRecord> {
        val cleanTitle = title.trim()
        if (cleanTitle.isBlank() || cleanTitle.length > 128) return MothershipActionResult.fail("안건 제목이 유효하지 않습니다.")
        if (description.isBlank()) return MothershipActionResult.fail("안건 내용이 비어 있습니다.")
        if (quorumVotes < 1) return MothershipActionResult.fail("정족수는 1 이상이어야 합니다.")

        val record = db.dbQuery {
            val conn = connection.connection as Connection
            SuitEconomyApi.ensureUserRow(conn, proposerUuid)
            SuitEconomyApi.lockUserForNoKeyUpdate(conn, proposerUuid)

            conn.prepareStatement(
                """
                INSERT INTO mothership_council_proposals (
                    proposal_id, title, description, proposer_uuid, status, quorum_votes,
                    yes_votes, no_votes, closes_at, created_at, finalized_at
                ) VALUES (?, ?, ?, ?, 'OPEN', ?, 0, 0, ?, NOW(), NULL)
                RETURNING *
                """.trimIndent()
            ).use { stmt ->
                stmt.setObject(1, UUID.randomUUID())
                stmt.setString(2, cleanTitle)
                stmt.setString(3, description.trim())
                stmt.setObject(4, proposerUuid)
                stmt.setInt(5, quorumVotes)
                stmt.setTimestamp(6, Timestamp.from(closesAt))
                stmt.executeQuery().use { rs ->
                    check(rs.next())
                    rs.toProposalRecord()
                }
            }
        }
        return MothershipActionResult.ok(record)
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
        val now = nowOverride ?: Instant.now()
        val conn = connection.connection as Connection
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

    suspend fun finalizeProposal(
        proposalId: UUID,
        nowOverride: Instant? = null
    ): MothershipActionResult<CouncilProposalRecord> = db.dbQuery {
        val now = nowOverride ?: Instant.now()
        val conn = connection.connection as Connection
        val proposal = lockProposalForUpdate(conn, proposalId)
            ?: return@dbQuery MothershipActionResult.fail("존재하지 않는 의회 안건입니다: $proposalId")
        if (proposal.status != CouncilProposalStatus.OPEN) {
            return@dbQuery MothershipActionResult.ok(proposal, "already finalized")
        }
        if (now.isBefore(proposal.closesAt)) {
            return@dbQuery MothershipActionResult.fail("아직 투표 마감 시각 전입니다.")
        }

        val totalVotes = proposal.yesVotes + proposal.noVotes
        val finalStatus = when {
            totalVotes < proposal.quorumVotes -> CouncilProposalStatus.EXPIRED
            proposal.yesVotes > proposal.noVotes -> CouncilProposalStatus.PASSED
            else -> CouncilProposalStatus.REJECTED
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
        MothershipActionResult.ok(updated)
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
            return MothershipActionResult.fail("함선 소유 주체($ownerType)와 함급($vesselClass) 조합이 일치하지 않습니다 (INV-MSH-001).")
        }
        if (ownerType == VesselOwnerType.PLAYER && ownerId != buyerUuid) {
            return MothershipActionResult.fail("소형 개인정은 구매자 본인 소유로만 건조할 수 있습니다 (INV-IDN-001).")
        }
        val cleanName = displayName.trim()
        if (cleanName.isBlank() || cleanName.length > 128) return MothershipActionResult.fail("함선 이름이 유효하지 않습니다.")
        if (hullTier !in 1..10) return MothershipActionResult.fail("선체 티어는 1..10 범위여야 합니다.")
        if (costCoins <= 0L) return MothershipActionResult.fail("건조 비용은 1 이상이어야 합니다.")
        if (maxFuel <= 0L) return MothershipActionResult.fail("최대 연료 용량은 1 이상이어야 합니다.")
        if (!spawnCoordinates.x.isFinite() || !spawnCoordinates.y.isFinite() || !spawnCoordinates.z.isFinite()) {
            return MothershipActionResult.fail("유효하지 않은 스폰 좌표입니다.")
        }

        return try {
            db.dbQuery {
                val conn = jdbcConnection()
                SuitEconomyApi.ensureUserRow(conn, buyerUuid)
                SuitEconomyApi.lockUserForNoKeyUpdate(conn, buyerUuid)

                if (idempotencyKey != null) {
                    val existing = findOrderByIdempotencyTx(conn, buyerUuid, idempotencyKey)
                    if (existing != null) {
                        val existingVessel = findVesselTx(conn, existing.vesselUuid)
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
                        val existingVessel = findVesselTx(conn, existing.vesselUuid)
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

    private fun findVesselTx(conn: Connection, vesselUuid: UUID) =
        conn.prepareStatement("SELECT * FROM vessels WHERE vessel_uuid = ?").use { stmt ->
            stmt.setObject(1, vesselUuid)
            stmt.executeQuery().use { rs ->
                if (!rs.next()) null
                else prd.minecraft.suit.vessel.VesselRecord(
                    vesselUuid = rs.getObject("vessel_uuid", UUID::class.java),
                    vesselClass = VesselClass.valueOf(rs.getString("vessel_class")),
                    ownerType = VesselOwnerType.valueOf(rs.getString("owner_type")),
                    ownerId = rs.getObject("owner_id", UUID::class.java),
                    zoneId = rs.getObject("zone_id", UUID::class.java),
                    displayName = rs.getString("display_name"),
                    hullTier = rs.getInt("hull_tier"),
                    fuel = rs.getLong("fuel"),
                    maxFuel = rs.getLong("max_fuel"),
                    coordinates = VesselCoordinates(
                        dimensionId = rs.getString("warp_dim_id"),
                        x = rs.getDouble("warp_x"),
                        y = rs.getDouble("warp_y"),
                        z = rs.getDouble("warp_z")
                    ),
                    warpCooldownUntil = rs.getTimestamp("warp_cooldown_until")?.toInstant(),
                    status = prd.minecraft.suit.vessel.VesselStatus.valueOf(rs.getString("status")),
                    createdAt = rs.getTimestamp("created_at").toInstant(),
                    updatedAt = rs.getTimestamp("updated_at").toInstant()
                )
            }
        }

    private fun ResultSet.toProposalRecord(): CouncilProposalRecord = CouncilProposalRecord(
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
        finalizedAt = getTimestamp("finalized_at")?.toInstant()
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
