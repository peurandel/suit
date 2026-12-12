package prd.minecraft.suit.social

import prd.minecraft.suit.core.economy.SuitEconomyApi
import prd.minecraft.suit.database.DatabaseHandle
import prd.minecraft.suit.database.jdbcConnection
import java.sql.Timestamp
import java.time.Duration
import java.time.Instant
import java.util.UUID

/**
 * Guild diplomacy and mercenary contract operations extracted from [SocialService] (`ADR-020` M1).
 */
internal class SocialDiplomacyService(
    private val db: DatabaseHandle,
    private val snapshotCache: SocialSnapshotCache
) {
    // -------------------------------------------------------------------------
    // Guild Diplomacy (Unilateral escalation / Mutual ALLY & peace)
    // -------------------------------------------------------------------------

    /**
     * Applies unilateral diplomacy transitions (`HOSTILE`, `WAR`, or breaking an existing `ALLY`/`HOSTILE` to `NEUTRAL`).
     * Forming an alliance (`-> ALLY`) and ending a war (`WAR -> NEUTRAL/HOSTILE`) require mutual consent
     * via [proposeDiplomacy] and [acceptDiplomacyProposal].
     */
    suspend fun setDiplomacy(
        actorUuid: UUID,
        actorGuildId: UUID,
        otherGuildId: UUID,
        status: DiplomacyStatus
    ): SocialActionResult<DiplomacyStatus> {
        if (actorGuildId == otherGuildId) {
            return SocialActionResult.fail("자기 길드와 외교 관계를 설정할 수 없습니다.")
        }
        if (status == DiplomacyStatus.ALLY) {
            return SocialActionResult.fail("동맹(ALLY) 체결은 상호 제안 및 수락(proposeDiplomacy / acceptDiplomacyProposal)이 필요합니다.")
        }
        val pair = CanonicalUuidPair.of(actorGuildId, otherGuildId)
        val result = db.dbQuery {
            val jdbc = jdbcConnection()
            // H-01: Lock FK-referenced actor user BEFORE guilds
            if (!SuitEconomyApi.lockUserForNoKeyUpdate(jdbc, actorUuid)) {
                return@dbQuery SocialActionResult.fail("플레이어 계정을 찾을 수 없습니다.")
            }
            val leaders = SocialSqlSupport.lockTwoGuildsCanonical(jdbc, pair.first, pair.second)
            val actorLeader = leaders[actorGuildId]
                ?: return@dbQuery SocialActionResult.fail("소속 길드가 존재하지 않습니다.")
            if (!leaders.containsKey(otherGuildId)) {
                return@dbQuery SocialActionResult.fail("상대 길드가 존재하지 않습니다.")
            }
            if (!SocialSqlSupport.hasPermissionInGuild(jdbc, actorUuid, actorGuildId, actorLeader, GuildPermission.DIPLOMACY)) {
                return@dbQuery SocialActionResult.fail("외교(DIPLOMACY) 권한이 없습니다.")
            }

            val currentStatus = SocialSqlSupport.findDiplomacyStatusLocked(jdbc, pair)
            if (currentStatus == status) {
                return@dbQuery SocialActionResult.fail("이미 외교 상태가 ${status.name}입니다.")
            }
            if (currentStatus == DiplomacyStatus.WAR && status != DiplomacyStatus.WAR) {
                return@dbQuery SocialActionResult.fail("전쟁(WAR) 종료는 양 길드의 상호 평화 제안 및 수락이 필요합니다.")
            }
            if (currentStatus == DiplomacyStatus.HOSTILE && status == DiplomacyStatus.NEUTRAL) {
                return@dbQuery SocialActionResult.fail("적대(HOSTILE) 해제는 양 길드의 상호 평화 제안 및 수락(proposeDiplomacy / acceptDiplomacyProposal)이 필요합니다.")
            }

            SocialSqlSupport.deleteDiplomacyProposal(jdbc, pair)
            SocialSqlSupport.upsertDiplomacy(jdbc, pair, status, actorUuid)
            if (status == DiplomacyStatus.WAR || status == DiplomacyStatus.HOSTILE) {
                SocialSqlSupport.revokeCrossGuildMercenaryContracts(jdbc, pair.first, pair.second)
            }
            SocialActionResult.ok("외교 상태를 ${status.name}(으)로 변경했습니다.", status)
        }
        if (result.success) {
            snapshotCache.refreshBestEffort(db)
        }
        return result
    }

    /**
     * Proposes a mutual diplomacy change (`ALLY` or peace `NEUTRAL`).
     * If the opposite guild already has an active proposal for the same [proposedStatus], auto-accepts immediately.
     */
    suspend fun proposeDiplomacy(
        actorUuid: UUID,
        actorGuildId: UUID,
        otherGuildId: UUID,
        proposedStatus: DiplomacyStatus,
        proposalTtl: Duration = SocialService.DEFAULT_DIPLOMACY_PROPOSAL_TTL
    ): SocialActionResult<DiplomacyProposalResult> {
        if (actorGuildId == otherGuildId) {
            return SocialActionResult.fail("자기 길드와 외교 제안을 할 수 없습니다.")
        }
        if (proposedStatus != DiplomacyStatus.ALLY && proposedStatus != DiplomacyStatus.NEUTRAL) {
            return SocialActionResult.fail("상호 외교 제안은 ALLY 또는 NEUTRAL(종전/평화)만 가능합니다.")
        }
        if (proposalTtl < SocialService.MIN_DIPLOMACY_PROPOSAL_TTL || proposalTtl > SocialService.MAX_DIPLOMACY_PROPOSAL_TTL) {
            return SocialActionResult.fail("외교 제안 유효시간은 1초 이상 ${SocialService.MAX_DIPLOMACY_PROPOSAL_TTL.toDays()}일 이하여야 합니다.")
        }
        val pair = CanonicalUuidPair.of(actorGuildId, otherGuildId)
        val result = db.dbQuery {
            val jdbc = jdbcConnection()
            // H-01: Lock FK-referenced actor user BEFORE guilds
            if (!SuitEconomyApi.lockUserForNoKeyUpdate(jdbc, actorUuid)) {
                return@dbQuery SocialActionResult.fail("플레이어 계정을 찾을 수 없습니다.")
            }
            val leaders = SocialSqlSupport.lockTwoGuildsCanonical(jdbc, pair.first, pair.second)
            val actorLeader = leaders[actorGuildId]
                ?: return@dbQuery SocialActionResult.fail("소속 길드가 존재하지 않습니다.")
            if (!leaders.containsKey(otherGuildId)) {
                return@dbQuery SocialActionResult.fail("상대 길드가 존재하지 않습니다.")
            }
            if (!SocialSqlSupport.hasPermissionInGuild(jdbc, actorUuid, actorGuildId, actorLeader, GuildPermission.DIPLOMACY)) {
                return@dbQuery SocialActionResult.fail("외교(DIPLOMACY) 권한이 없습니다.")
            }

            val currentStatus = SocialSqlSupport.findDiplomacyStatusLocked(jdbc, pair)
            if (currentStatus == proposedStatus) {
                return@dbQuery SocialActionResult.fail("이미 외교 상태가 ${proposedStatus.name}입니다.")
            }

            val existing = jdbc.prepareStatement(
                """
                SELECT proposer_guild_id, proposed_status, (expires_at > NOW()) AS active
                FROM guild_diplomacy_proposals
                WHERE guild_a = ? AND guild_b = ?
                FOR UPDATE
                """.trimIndent()
            ).use { stmt ->
                stmt.setObject(1, pair.first)
                stmt.setObject(2, pair.second)
                stmt.executeQuery().use { rs ->
                    if (rs.next()) {
                        Triple(
                            rs.getObject("proposer_guild_id", UUID::class.java),
                            DiplomacyStatus.valueOf(rs.getString("proposed_status")),
                            rs.getBoolean("active")
                        )
                    } else {
                        null
                    }
                }
            }

            if (existing != null && existing.third && existing.first == otherGuildId && existing.second == proposedStatus) {
                // Reverse proposal matches -> auto-accept!
                SocialSqlSupport.deleteDiplomacyProposal(jdbc, pair)
                SocialSqlSupport.upsertDiplomacy(jdbc, pair, proposedStatus, actorUuid)
                return@dbQuery SocialActionResult.ok(
                    "상대 길드의 ${proposedStatus.name} 제안을 수락해 외교 관계가 체결되었습니다.",
                    DiplomacyProposalResult(proposedStatus, accepted = true, expiresAt = null)
                )
            }

            val expiresAt = jdbc.prepareStatement(
                """
                INSERT INTO guild_diplomacy_proposals
                    (guild_a, guild_b, proposer_guild_id, proposed_status, proposed_by, created_at, expires_at)
                VALUES (?, ?, ?, ?, ?, NOW(), NOW() + (? * INTERVAL '1 millisecond'))
                ON CONFLICT (guild_a, guild_b) DO UPDATE
                    SET proposer_guild_id = EXCLUDED.proposer_guild_id,
                        proposed_status = EXCLUDED.proposed_status,
                        proposed_by = EXCLUDED.proposed_by,
                        created_at = NOW(),
                        expires_at = EXCLUDED.expires_at
                RETURNING expires_at
                """.trimIndent()
            ).use { stmt ->
                stmt.setObject(1, pair.first)
                stmt.setObject(2, pair.second)
                stmt.setObject(3, actorGuildId)
                stmt.setString(4, proposedStatus.name)
                stmt.setObject(5, actorUuid)
                stmt.setLong(6, proposalTtl.toMillis())
                stmt.executeQuery().use { rs ->
                    rs.next()
                    rs.getTimestamp("expires_at").toInstant()
                }
            }

            SocialActionResult.ok(
                "상대 길드에 ${proposedStatus.name} 외교 제안을 보냈습니다.",
                DiplomacyProposalResult(proposedStatus, accepted = false, expiresAt = expiresAt)
            )
        }
        if (result.success && result.data?.accepted == true) {
            snapshotCache.refreshBestEffort(db)
        }
        return result
    }

    suspend fun acceptDiplomacyProposal(
        actorUuid: UUID,
        actorGuildId: UUID,
        proposerGuildId: UUID
    ): SocialActionResult<DiplomacyStatus> {
        if (actorGuildId == proposerGuildId) {
            return SocialActionResult.fail("잘못된 외교 수락 요청입니다.")
        }
        val pair = CanonicalUuidPair.of(actorGuildId, proposerGuildId)
        val result = db.dbQuery {
            val jdbc = jdbcConnection()
            // H-01: Lock FK-referenced actor user BEFORE guilds
            if (!SuitEconomyApi.lockUserForNoKeyUpdate(jdbc, actorUuid)) {
                return@dbQuery SocialActionResult.fail("플레이어 계정을 찾을 수 없습니다.")
            }
            val leaders = SocialSqlSupport.lockTwoGuildsCanonical(jdbc, pair.first, pair.second)
            val actorLeader = leaders[actorGuildId]
                ?: return@dbQuery SocialActionResult.fail("소속 길드가 존재하지 않습니다.")
            if (!leaders.containsKey(proposerGuildId)) {
                return@dbQuery SocialActionResult.fail("제안한 길드가 존재하지 않습니다.")
            }
            if (!SocialSqlSupport.hasPermissionInGuild(jdbc, actorUuid, actorGuildId, actorLeader, GuildPermission.DIPLOMACY)) {
                return@dbQuery SocialActionResult.fail("외교(DIPLOMACY) 권한이 없습니다.")
            }

            val proposedStatus = jdbc.prepareStatement(
                """
                SELECT proposed_status
                FROM guild_diplomacy_proposals
                WHERE guild_a = ? AND guild_b = ? AND proposer_guild_id = ? AND expires_at > NOW()
                FOR UPDATE
                """.trimIndent()
            ).use { stmt ->
                stmt.setObject(1, pair.first)
                stmt.setObject(2, pair.second)
                stmt.setObject(3, proposerGuildId)
                stmt.executeQuery().use { rs ->
                    if (rs.next()) DiplomacyStatus.valueOf(rs.getString("proposed_status")) else null
                }
            } ?: return@dbQuery SocialActionResult.fail("수락할 유효한 외교 제안이 없습니다.")

            SocialSqlSupport.deleteDiplomacyProposal(jdbc, pair)
            SocialSqlSupport.upsertDiplomacy(jdbc, pair, proposedStatus, actorUuid)
            SocialActionResult.ok("외교 제안을 수락해 상태를 ${proposedStatus.name}(으)로 변경했습니다.", proposedStatus)
        }
        if (result.success) {
            snapshotCache.refreshBestEffort(db)
        }
        return result
    }

    // -------------------------------------------------------------------------
    // Mercenary Contracts (Two-step Offer & Accept Consent)
    // -------------------------------------------------------------------------

    suspend fun offerMercenaryContract(
        actorUuid: UUID,
        employerGuildId: UUID,
        mercenaryUuid: UUID,
        duration: Duration
    ): SocialActionResult<MercenaryContractRecord> {
        if (duration < SocialService.MIN_MERCENARY_DURATION || duration > SocialService.MAX_MERCENARY_DURATION) {
            return SocialActionResult.fail("용병 계약 기간은 1초 이상 ${SocialService.MAX_MERCENARY_DURATION.toDays()}일 이하여야 합니다.")
        }
        return db.dbQuery {
            val jdbc = jdbcConnection()
            // H-01: Global lock order: users (actor + mercenary, FOR NO KEY UPDATE) -> guilds (canonical FOR UPDATE)
            val usersLocked = if (actorUuid == mercenaryUuid) {
                SuitEconomyApi.lockUserForNoKeyUpdate(jdbc, mercenaryUuid)
            } else {
                val userPair = CanonicalUuidPair.of(actorUuid, mercenaryUuid)
                SuitEconomyApi.lockUsersCanonical(jdbc, userPair.first, userPair.second)
            }
            if (!usersLocked) {
                return@dbQuery SocialActionResult.fail("용병 대상 또는 요청자 플레이어를 찾을 수 없습니다.")
            }

            // H-04: Lock all guilds relevant to diplomacy validation (employer + own guild + active mercenary employers)
            val preMercenaryGuildId = SocialSqlSupport.findMemberGuildId(jdbc, mercenaryUuid)
            val activeEmployerGuildIds = SocialSqlSupport.findActiveAcceptedMercenaryEmployerGuildIds(jdbc, mercenaryUuid)
            val guildsToLock = buildList {
                add(employerGuildId)
                if (preMercenaryGuildId != null) add(preMercenaryGuildId)
                addAll(activeEmployerGuildIds)
            }.distinct()
            val leaders = SocialSqlSupport.lockGuildsCanonical(jdbc, guildsToLock)
            val leaderUuid = leaders[employerGuildId]
                ?: return@dbQuery SocialActionResult.fail("고용 길드가 존재하지 않습니다.")

            val allowed = SocialSqlSupport.hasPermissionInGuild(jdbc, actorUuid, employerGuildId, leaderUuid, GuildPermission.DIPLOMACY) ||
                SocialSqlSupport.hasPermissionInGuild(jdbc, actorUuid, employerGuildId, leaderUuid, GuildPermission.RECRUIT)
            if (!allowed) {
                return@dbQuery SocialActionResult.fail("용병 계약 권한(DIPLOMACY 또는 RECRUIT)이 없습니다.")
            }
            if (SocialSqlSupport.isBlockedEitherWay(jdbc, actorUuid, mercenaryUuid) ||
                SocialSqlSupport.isBlockedEitherWay(jdbc, leaderUuid, mercenaryUuid)
            ) {
                return@dbQuery SocialActionResult.fail("차단 상태에서는 용병 계약을 제안할 수 없습니다.")
            }
            val mercenaryGuildId = SocialSqlSupport.findMemberGuildId(jdbc, mercenaryUuid)
            if (mercenaryGuildId == employerGuildId) {
                return@dbQuery SocialActionResult.fail("이미 같은 길드원은 용병으로 고용할 수 없습니다.")
            }
            if (mercenaryGuildId != null) {
                val dip = SocialSqlSupport.findDiplomacyStatusLocked(jdbc, CanonicalUuidPair.of(employerGuildId, mercenaryGuildId))
                if (dip == DiplomacyStatus.WAR || dip == DiplomacyStatus.HOSTILE) {
                    return@dbQuery SocialActionResult.fail("적대 또는 전쟁 중인 길드원은 용병으로 고용할 수 없습니다.")
                }
            }
            // H-04: Reject offering mercenary contract if candidate already serves a WAR/HOSTILE employer guild.
            for (existingEmployerId in activeEmployerGuildIds) {
                if (existingEmployerId == employerGuildId) continue
                val dip = SocialSqlSupport.findDiplomacyStatusLocked(jdbc, CanonicalUuidPair.of(employerGuildId, existingEmployerId))
                if (dip == DiplomacyStatus.WAR || dip == DiplomacyStatus.HOSTILE) {
                    return@dbQuery SocialActionResult.fail("적대 또는 전쟁 중인 길드의 활성 용병은 고용할 수 없습니다.")
                }
            }
            if (activeEmployerGuildIds.size >= SocialLimits.MAX_ACTIVE_MERCENARY_CONTRACTS_PER_PLAYER) {
                return@dbQuery SocialActionResult.fail(
                    "대상 플레이어가 동시 활성 용병 계약 상한(${SocialLimits.MAX_ACTIVE_MERCENARY_CONTRACTS_PER_PLAYER}건)에 도달했습니다."
                )
            }

            val duplicateExists = jdbc.prepareStatement(
                """
                SELECT 1 FROM guild_mercenary_contracts
                WHERE employer_guild_id = ? AND mercenary_uuid = ? AND revoked_at IS NULL AND expires_at > NOW()
                LIMIT 1
                """.trimIndent()
            ).use { stmt ->
                stmt.setObject(1, employerGuildId)
                stmt.setObject(2, mercenaryUuid)
                stmt.executeQuery().use { it.next() }
            }
            if (duplicateExists) {
                return@dbQuery SocialActionResult.fail("해당 플레이어와 이미 진행 중이거나 대기 중인 용병 계약이 있습니다.")
            }

            val contractId = UUID.randomUUID()
            val (createdAt, expiresAt) = jdbc.prepareStatement(
                """
                INSERT INTO guild_mercenary_contracts
                    (contract_id, employer_guild_id, mercenary_uuid, created_by, status, created_at, accepted_at, expires_at, revoked_at)
                VALUES (?, ?, ?, ?, 'PENDING', NOW(), NULL, NOW() + (? * INTERVAL '1 millisecond'), NULL)
                RETURNING created_at, expires_at
                """.trimIndent()
            ).use { stmt ->
                stmt.setObject(1, contractId)
                stmt.setObject(2, employerGuildId)
                stmt.setObject(3, mercenaryUuid)
                stmt.setObject(4, actorUuid)
                stmt.setLong(5, duration.toMillis())
                stmt.executeQuery().use { rs ->
                    rs.next()
                    rs.getTimestamp("created_at").toInstant() to rs.getTimestamp("expires_at").toInstant()
                }
            }

            SocialActionResult.ok(
                "용병 계약 제안을 보냈습니다. 대상의 수락 후 효력이 발생합니다.",
                MercenaryContractRecord(
                    contractId = contractId,
                    employerGuildId = employerGuildId,
                    mercenaryUuid = mercenaryUuid,
                    createdBy = actorUuid,
                    status = MercenaryContractStatus.PENDING,
                    createdAt = createdAt,
                    acceptedAt = null,
                    expiresAt = expiresAt,
                    revokedAt = null
                )
            )
        }
    }

    suspend fun acceptMercenaryContract(
        mercenaryUuid: UUID,
        contractId: UUID
    ): SocialActionResult<MercenaryContractRecord> {
        val result = db.dbQuery {
            val jdbc = jdbcConnection()
            // Non-locking pre-read to discover employer_guild_id so we obey global lock order
            val preRead = jdbc.prepareStatement(
                "SELECT employer_guild_id, mercenary_uuid FROM guild_mercenary_contracts WHERE contract_id = ?"
            ).use { stmt ->
                stmt.setObject(1, contractId)
                stmt.executeQuery().use { rs ->
                    if (rs.next()) {
                        rs.getObject("employer_guild_id", UUID::class.java) to rs.getObject("mercenary_uuid", UUID::class.java)
                    } else {
                        null
                    }
                }
            } ?: return@dbQuery SocialActionResult.fail("용병 계약을 찾을 수 없습니다.")

            val (employerGuildId, targetMercenaryUuid) = preRead
            if (targetMercenaryUuid != mercenaryUuid) {
                return@dbQuery SocialActionResult.fail("본인에게 온 용병 계약만 수락할 수 있습니다.")
            }

            // Global lock order: users (FOR NO KEY UPDATE) -> guilds (canonical FOR UPDATE) -> guild_mercenary_contracts (FOR UPDATE)
            if (!SuitEconomyApi.lockUserForNoKeyUpdate(jdbc, mercenaryUuid)) {
                return@dbQuery SocialActionResult.fail("플레이어 계정을 찾을 수 없습니다.")
            }
            val preMercenaryGuildId = SocialSqlSupport.findMemberGuildId(jdbc, mercenaryUuid)
            val activeEmployerGuildIds = SocialSqlSupport.findActiveAcceptedMercenaryEmployerGuildIds(jdbc, mercenaryUuid)
            val guildsToLock = buildList {
                add(employerGuildId)
                if (preMercenaryGuildId != null) add(preMercenaryGuildId)
                addAll(activeEmployerGuildIds)
            }.distinct()
            val leaders = SocialSqlSupport.lockGuildsCanonical(jdbc, guildsToLock)
            val leaderUuid = leaders[employerGuildId]
                ?: return@dbQuery SocialActionResult.fail("고용 길드가 이미 해산되었습니다.")

            val contractRow = jdbc.prepareStatement(
                """
                SELECT created_by, status, created_at, expires_at
                FROM guild_mercenary_contracts
                WHERE contract_id = ? AND employer_guild_id = ? AND mercenary_uuid = ?
                  AND revoked_at IS NULL AND expires_at > NOW()
                FOR UPDATE
                """.trimIndent()
            ).use { stmt ->
                stmt.setObject(1, contractId)
                stmt.setObject(2, employerGuildId)
                stmt.setObject(3, mercenaryUuid)
                stmt.executeQuery().use { rs ->
                    if (rs.next()) {
                        SocialSqlSupport.Quad(
                            rs.getObject("created_by", UUID::class.java),
                            MercenaryContractStatus.valueOf(rs.getString("status")),
                            rs.getTimestamp("created_at").toInstant(),
                            rs.getTimestamp("expires_at").toInstant()
                        )
                    } else {
                        null
                    }
                }
            } ?: return@dbQuery SocialActionResult.fail("유효한 대기 중 용병 계약이 없습니다.")

            if (contractRow.second != MercenaryContractStatus.PENDING) {
                return@dbQuery SocialActionResult.fail("이미 수락된 용병 계약입니다.")
            }

            // M-04: Reject acceptance if either the contract creator or current guild leader is blocked either way.
            if (SocialSqlSupport.isBlockedEitherWay(jdbc, contractRow.first, mercenaryUuid) ||
                SocialSqlSupport.isBlockedEitherWay(jdbc, leaderUuid, mercenaryUuid)
            ) {
                return@dbQuery SocialActionResult.fail("차단 상태에서는 용병 계약을 수락할 수 없습니다.")
            }

            val mercenaryGuildId = SocialSqlSupport.findMemberGuildId(jdbc, mercenaryUuid)
            if (mercenaryGuildId == employerGuildId) {
                return@dbQuery SocialActionResult.fail("이미 같은 길드원은 용병 계약을 수락할 수 없습니다.")
            }
            if (mercenaryGuildId != null) {
                val dip = SocialSqlSupport.findDiplomacyStatusLocked(jdbc, CanonicalUuidPair.of(employerGuildId, mercenaryGuildId))
                if (dip == DiplomacyStatus.WAR || dip == DiplomacyStatus.HOSTILE) {
                    return@dbQuery SocialActionResult.fail("적대 또는 전쟁 중인 길드의 용병 계약은 수락할 수 없습니다.")
                }
            }
            // H-04: Reject accepting a mercenary contract from a guild at WAR/HOSTILE with any existing active employer.
            for (existingEmployerId in activeEmployerGuildIds) {
                if (existingEmployerId == employerGuildId) continue
                val dip = SocialSqlSupport.findDiplomacyStatusLocked(jdbc, CanonicalUuidPair.of(employerGuildId, existingEmployerId))
                if (dip == DiplomacyStatus.WAR || dip == DiplomacyStatus.HOSTILE) {
                    return@dbQuery SocialActionResult.fail("이미 적대 또는 전쟁 중인 길드의 용병으로 활동 중이므로 수락할 수 없습니다.")
                }
            }
            if (activeEmployerGuildIds.size >= SocialLimits.MAX_ACTIVE_MERCENARY_CONTRACTS_PER_PLAYER) {
                return@dbQuery SocialActionResult.fail(
                    "동시 활성 용병 계약 상한(${SocialLimits.MAX_ACTIVE_MERCENARY_CONTRACTS_PER_PLAYER}건)을 초과하여 수락할 수 없습니다."
                )
            }

            val acceptedAt = jdbc.prepareStatement(
                """
                UPDATE guild_mercenary_contracts
                SET status = 'ACCEPTED', accepted_at = NOW()
                WHERE contract_id = ?
                RETURNING accepted_at
                """.trimIndent()
            ).use { stmt ->
                stmt.setObject(1, contractId)
                stmt.executeQuery().use { rs ->
                    rs.next()
                    rs.getTimestamp("accepted_at").toInstant()
                }
            }

            SocialActionResult.ok(
                "용병 계약을 수락했습니다.",
                MercenaryContractRecord(
                    contractId = contractId,
                    employerGuildId = employerGuildId,
                    mercenaryUuid = mercenaryUuid,
                    createdBy = contractRow.first,
                    status = MercenaryContractStatus.ACCEPTED,
                    createdAt = contractRow.third,
                    acceptedAt = acceptedAt,
                    expiresAt = contractRow.fourth,
                    revokedAt = null
                )
            )
        }
        if (result.success) {
            snapshotCache.refreshBestEffort(db)
        }
        return result
    }

    /**
     * Revokes an active mercenary contract or cancels/declines a pending offer.
     * Permitted for both the employer guild (`DIPLOMACY`/`RECRUIT`) AND the mercenary themselves.
     * Locks `guilds` before `guild_mercenary_contracts` to eliminate AB-BA deadlocks with [disbandGuild].
     */
    suspend fun revokeMercenaryContract(
        actorUuid: UUID,
        contractId: UUID
    ): SocialActionResult<Unit> {
        val (result, wasAccepted) = db.dbQuery<Pair<SocialActionResult<Unit>, Boolean>> {
            val jdbc = jdbcConnection()
            // Step 1: non-locking lookup of employer_guild_id
            val employerGuildId = jdbc.prepareStatement(
                "SELECT employer_guild_id FROM guild_mercenary_contracts WHERE contract_id = ?"
            ).use { stmt ->
                stmt.setObject(1, contractId)
                stmt.executeQuery().use { rs ->
                    if (rs.next()) rs.getObject("employer_guild_id", UUID::class.java) else null
                }
            } ?: return@dbQuery SocialActionResult.fail<Unit>("활성 용병 계약을 찾을 수 없습니다.") to false

            // Step 2: lock parent guild BEFORE child contract (matches disbandGuild lock order)
            val leaderUuid = SocialSqlSupport.lockGuildLeader(jdbc, employerGuildId)
                ?: return@dbQuery SocialActionResult.fail<Unit>("고용 길드가 존재하지 않습니다.") to false

            // Step 3: lock child contract row and verify active & unexpired
            val contractInfo = jdbc.prepareStatement(
                """
                SELECT mercenary_uuid, status
                FROM guild_mercenary_contracts
                WHERE contract_id = ? AND employer_guild_id = ? AND revoked_at IS NULL AND expires_at > NOW()
                FOR UPDATE
                """.trimIndent()
            ).use { stmt ->
                stmt.setObject(1, contractId)
                stmt.setObject(2, employerGuildId)
                stmt.executeQuery().use { rs ->
                    if (rs.next()) {
                        rs.getObject("mercenary_uuid", UUID::class.java) to MercenaryContractStatus.valueOf(rs.getString("status"))
                    } else {
                        null
                    }
                }
            } ?: return@dbQuery SocialActionResult.fail<Unit>("활성 용병 계약을 찾을 수 없습니다.") to false

            val (mercenaryUuid, status) = contractInfo
            val allowed = actorUuid == mercenaryUuid ||
                SocialSqlSupport.hasPermissionInGuild(jdbc, actorUuid, employerGuildId, leaderUuid, GuildPermission.DIPLOMACY) ||
                SocialSqlSupport.hasPermissionInGuild(jdbc, actorUuid, employerGuildId, leaderUuid, GuildPermission.RECRUIT)
            if (!allowed) {
                return@dbQuery SocialActionResult.fail<Unit>("용병 계약 해지 권한이 없습니다.") to false
            }

            jdbc.prepareStatement(
                "UPDATE guild_mercenary_contracts SET revoked_at = NOW() WHERE contract_id = ?"
            ).use { stmt ->
                stmt.setObject(1, contractId)
                stmt.executeUpdate()
            }
            SocialActionResult.ok<Unit>("용병 계약을 해지했습니다.") to (status == MercenaryContractStatus.ACCEPTED)
        }
        if (result.success && wasAccepted) {
            snapshotCache.refreshBestEffort(db)
        }
        return result
    }
}
