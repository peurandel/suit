package prd.minecraft.suit.guildships

import prd.minecraft.suit.core.economy.SuitEconomyApi
import prd.minecraft.suit.database.DatabaseHandle
import prd.minecraft.suit.database.fetchDbNow
import prd.minecraft.suit.database.isPostgresUniqueViolation
import prd.minecraft.suit.database.jdbcConnection
import prd.minecraft.suit.social.GuildPermission
import java.sql.Connection
import java.sql.ResultSet
import java.sql.Timestamp
import java.time.Duration
import java.time.Instant
import java.util.UUID

/**
 * PostgreSQL SSOT ledger for Guild Ships and mutual-consent ship duel contracts (`ADR-018`, `M4-2`, `AUD-07`).
 *
 * Global lock DAG strictly obeyed (`INV-MOD-003`):
 * `users (FOR NO KEY UPDATE)` -> `guilds (ORDER BY guild_id FOR UPDATE)` -> `zones (FOR UPDATE)` -> `guild_ship_* (FOR UPDATE)`.
 */
class GuildShipService(
    private val db: DatabaseHandle,
    private val duelVerifier: GuildShipDuelVerifier? = null
) {

    suspend fun registerGuildShip(
        actorUuid: UUID,
        shipUuid: UUID,
        guildId: UUID,
        zoneId: UUID,
        shipName: String,
        hullClass: String = "FRIGATE",
        maxPassengers: Int = 16,
        boardingFeeCoins: Long = 0L
    ): GuildShipActionResult<GuildShipRecord> {
        val cleanName = shipName.trim()
        val cleanHull = hullClass.trim().uppercase()
        if (cleanName.isBlank() || cleanName.length > 128) return GuildShipActionResult.fail("유효하지 않은 길드 함선 이름입니다.")
        if (cleanHull.isBlank() || cleanHull.length > 32) return GuildShipActionResult.fail("유효하지 않은 선체 등급(hullClass)입니다.")
        if (maxPassengers < 1) return GuildShipActionResult.fail("최대 탑승 인원은 1 이상이어야 합니다.")
        if (boardingFeeCoins < 0L) return GuildShipActionResult.fail("승선권 비용은 0 이상이어야 합니다.")

        return try {
            db.dbQuery {
                val conn = jdbcConnection()
                SuitEconomyApi.ensureUserRow(conn, actorUuid)
                SuitEconomyApi.lockUserForNoKeyUpdate(conn, actorUuid)
                val guildLeaders = lockGuildsCanonical(conn, listOf(guildId))
                val leaderUuid = guildLeaders[guildId]
                    ?: return@dbQuery GuildShipActionResult.fail("존재하지 않는 길드입니다: $guildId")
                if (!hasGuildPermissionTx(conn, guildId, leaderUuid, actorUuid, GuildPermission.ZONE_MANAGE)) {
                    return@dbQuery GuildShipActionResult.fail("길드 함선 등록 권한(ZONE_MANAGE)이 없습니다.")
                }

                val zoneInfo = lockZoneForUpdate(conn, zoneId)
                    ?: return@dbQuery GuildShipActionResult.fail("존재하지 않는 구역입니다: $zoneId")
                if (zoneInfo.second != guildId || zoneInfo.first != "GUILD_SHIP") {
                    return@dbQuery GuildShipActionResult.fail("해당 길드 소유의 GUILD_SHIP 구역만 함선으로 등록할 수 있습니다.")
                }

                val vesselOwned = conn.prepareStatement(
                    "SELECT 1 FROM vessels WHERE vessel_uuid = ? AND owner_type = 'GUILD' AND owner_id = ? FOR UPDATE"
                ).use { stmt ->
                    stmt.setObject(1, shipUuid)
                    stmt.setObject(2, guildId)
                    stmt.executeQuery().use { it.next() }
                }
                if (!vesselOwned) {
                    return@dbQuery GuildShipActionResult.fail("해당 길드 소유의 함선(vessels)을 찾을 수 없습니다.")
                }

                val record = conn.prepareStatement(
                    """
                    INSERT INTO guild_ship_registry (
                        ship_uuid, guild_id, zone_id, ship_name, hull_class,
                        max_passengers, boarding_fee_coins, status, created_at, updated_at
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, 'ACTIVE', NOW(), NOW())
                    RETURNING *
                    """.trimIndent()
                ).use { stmt ->
                    stmt.setObject(1, shipUuid)
                    stmt.setObject(2, guildId)
                    stmt.setObject(3, zoneId)
                    stmt.setString(4, cleanName)
                    stmt.setString(5, cleanHull)
                    stmt.setInt(6, maxPassengers)
                    stmt.setLong(7, boardingFeeCoins)
                    stmt.executeQuery().use { rs ->
                        check(rs.next())
                        rs.toGuildShipRecord()
                    }
                }
                GuildShipActionResult.ok(record)
            }
        } catch (ex: Exception) {
            if (isPostgresUniqueViolation(ex)) {
                GuildShipActionResult.fail("이미 등록된 함선 또는 구역입니다.")
            } else {
                throw ex
            }
        }
    }

    /**
     * Transitions an active guild ship to `DISABLED` so the guild may later disband cleanly (`INV-SOC-001`, `AUD-19`).
     * Follows the global lock DAG: `users -> guilds -> zones -> guild_ship_registry -> guild_ship_duel_contracts`.
     */
    suspend fun disableGuildShip(
        actorUuid: UUID,
        shipUuid: UUID
    ): GuildShipActionResult<GuildShipRecord> = db.dbQuery {
        val conn = jdbcConnection()
        SuitEconomyApi.ensureUserRow(conn, actorUuid)
        SuitEconomyApi.lockUserForNoKeyUpdate(conn, actorUuid)

        val pre = conn.prepareStatement("SELECT * FROM guild_ship_registry WHERE ship_uuid = ?").use { stmt ->
            stmt.setObject(1, shipUuid)
            stmt.executeQuery().use { rs -> if (rs.next()) rs.toGuildShipRecord() else null }
        } ?: return@dbQuery GuildShipActionResult.fail("존재하지 않는 길드 함선입니다: $shipUuid")

        val leaders = lockGuildsCanonical(conn, listOf(pre.guildId))
        val leaderUuid = leaders[pre.guildId]
            ?: return@dbQuery GuildShipActionResult.fail("존재하지 않는 길드입니다: ${pre.guildId}")
        if (!hasGuildPermissionTx(conn, pre.guildId, leaderUuid, actorUuid, GuildPermission.ZONE_MANAGE)) {
            return@dbQuery GuildShipActionResult.fail("길드 함선 비활성화 권한(ZONE_MANAGE)이 없습니다.")
        }

        lockZoneForUpdate(conn, pre.zoneId)

        val current = conn.prepareStatement("SELECT * FROM guild_ship_registry WHERE ship_uuid = ? FOR UPDATE").use { stmt ->
            stmt.setObject(1, shipUuid)
            stmt.executeQuery().use { rs -> if (rs.next()) rs.toGuildShipRecord() else null }
        } ?: return@dbQuery GuildShipActionResult.fail("존재하지 않는 길드 함선입니다: $shipUuid")

        if (current.status == GuildShipStatus.DISABLED) {
            return@dbQuery GuildShipActionResult.ok(current)
        }

        val hasLiveDuel = conn.prepareStatement(
            """
            SELECT 1 FROM guild_ship_duel_contracts
            WHERE target_zone_id = ? AND status = 'ACTIVE' AND expires_at > NOW()
            LIMIT 1
            FOR UPDATE
            """.trimIndent()
        ).use { stmt ->
            stmt.setObject(1, current.zoneId)
            stmt.executeQuery().use { it.next() }
        }
        if (hasLiveDuel) {
            return@dbQuery GuildShipActionResult.fail("진행 중인 결투가 있는 함선은 비활성화할 수 없습니다.")
        }

        val updated = conn.prepareStatement(
            """
            UPDATE guild_ship_registry
            SET status = 'DISABLED', updated_at = NOW()
            WHERE ship_uuid = ?
            RETURNING *
            """.trimIndent()
        ).use { stmt ->
            stmt.setObject(1, shipUuid)
            stmt.executeQuery().use { rs ->
                check(rs.next())
                rs.toGuildShipRecord()
            }
        }
        GuildShipActionResult.ok(updated)
    }

    private fun findRegisteredShipStatusByZoneTx(conn: Connection, zoneId: UUID): GuildShipStatus? =
        conn.prepareStatement("SELECT status FROM guild_ship_registry WHERE zone_id = ? LIMIT 1 FOR UPDATE").use { stmt ->
            stmt.setObject(1, zoneId)
            stmt.executeQuery().use { rs ->
                if (!rs.next()) null
                else runCatching { GuildShipStatus.valueOf(rs.getString("status")) }.getOrNull()
            }
        }

    /**
     * Proposes a mutual-consent duel on [targetZoneId] owned by [defenderGuildId].
     */
    suspend fun proposeDuel(
        proposerUuid: UUID,
        challengerGuildId: UUID,
        defenderGuildId: UUID,
        targetZoneId: UUID,
        duration: Duration = Duration.ofMinutes(30),
        nowOverride: Instant? = null
    ): GuildShipActionResult<GuildShipDuelContract> {
        if (challengerGuildId == defenderGuildId) {
            return GuildShipActionResult.fail("동일 길드끼리는 결투를 신청할 수 없습니다.")
        }
        if (duration <= Duration.ZERO || duration > Duration.ofHours(2)) {
            return GuildShipActionResult.fail("결투 기간은 1초~2시간 사이여야 합니다.")
        }

        return db.dbQuery {
            val conn = jdbcConnection()
            val now = nowOverride ?: conn.fetchDbNow()
            SuitEconomyApi.ensureUserRow(conn, proposerUuid)
            SuitEconomyApi.lockUserForNoKeyUpdate(conn, proposerUuid)
            val leaders = lockGuildsCanonical(conn, listOf(challengerGuildId, defenderGuildId))
            val challengerLeader = leaders[challengerGuildId]
                ?: return@dbQuery GuildShipActionResult.fail("도전 길드가 존재하지 않습니다.")
            if (!leaders.containsKey(defenderGuildId)) {
                return@dbQuery GuildShipActionResult.fail("방어 길드가 존재하지 않습니다.")
            }

            if (!hasGuildPermissionTx(conn, challengerGuildId, challengerLeader, proposerUuid, GuildPermission.DIPLOMACY)) {
                return@dbQuery GuildShipActionResult.fail("도전 길드의 외교(DIPLOMACY) 권한 보유자만 결투를 신청할 수 있습니다.")
            }

            // AUD-07: Lock target zone in DAG order and verify defender ownership + siegeable guild zone type
            val zoneInfo = lockZoneForUpdate(conn, targetZoneId)
                ?: return@dbQuery GuildShipActionResult.fail("대상 구역이 존재하지 않습니다: $targetZoneId")
            if (zoneInfo.second != defenderGuildId || (zoneInfo.first != "GUILD_SHIP" && zoneInfo.first != "GUILD_OUTPOST")) {
                return@dbQuery GuildShipActionResult.fail("방어 길드 소유의 GUILD_SHIP 또는 GUILD_OUTPOST 구역만 결투 대상으로 지정할 수 있습니다.")
            }
            val shipStatus = findRegisteredShipStatusByZoneTx(conn, targetZoneId)
            if (shipStatus != null && shipStatus != GuildShipStatus.ACTIVE) {
                return@dbQuery GuildShipActionResult.fail("비활성(${shipStatus.name}) 상태의 함선 구역에는 결투를 신청할 수 없습니다.")
            }

            val contract = conn.prepareStatement(
                """
                INSERT INTO guild_ship_duel_contracts (
                    duel_id, challenger_guild_id, defender_guild_id, target_zone_id, status,
                    proposed_by_uuid, accepted_by_uuid, starts_at, expires_at, created_at, updated_at
                ) VALUES (?, ?, ?, ?, 'PROPOSED', ?, NULL, NULL, ?, NOW(), NOW())
                RETURNING *
                """.trimIndent()
            ).use { stmt ->
                stmt.setObject(1, UUID.randomUUID())
                stmt.setObject(2, challengerGuildId)
                stmt.setObject(3, defenderGuildId)
                stmt.setObject(4, targetZoneId)
                stmt.setObject(5, proposerUuid)
                stmt.setTimestamp(6, Timestamp.from(now.plus(duration)))
                stmt.executeQuery().use { rs ->
                    check(rs.next())
                    rs.toDuelContract()
                }
            }
            GuildShipActionResult.ok(contract)
        }
    }

    /**
     * Atomically accepts a `PROPOSED` duel contract (`PROPOSED -> ACTIVE` exactly once),
     * locking `users -> guilds -> zones -> guild_ship_duel_contracts`, verifying defender ownership & DIPLOMACY RBAC,
     * retiring stale expired `ACTIVE` rows, and updating [GuildShipDuelVerifier] immediately after commit.
     */
    suspend fun acceptDuel(
        defenderActorUuid: UUID,
        duelId: UUID,
        nowOverride: Instant? = null
    ): GuildShipActionResult<GuildShipDuelContract> {
        val result = try {
            db.dbQuery {
                val conn = jdbcConnection()
                val now = nowOverride ?: conn.fetchDbNow()
                SuitEconomyApi.ensureUserRow(conn, defenderActorUuid)
                SuitEconomyApi.lockUserForNoKeyUpdate(conn, defenderActorUuid)

                val pre = findDuelTx(conn, duelId)
                    ?: return@dbQuery GuildShipActionResult.fail("존재하지 않는 결투 계약입니다: $duelId")
                val leaders = lockGuildsCanonical(conn, listOf(pre.challengerGuildId, pre.defenderGuildId))
                val defenderLeader = leaders[pre.defenderGuildId]
                    ?: return@dbQuery GuildShipActionResult.fail("방어 길드가 존재하지 않습니다.")

                // AUD-07: Acquire zones FOR UPDATE before duel contract rows so disjoint guild pairs serialize cleanly
                val zoneInfo = lockZoneForUpdate(conn, pre.targetZoneId)
                    ?: return@dbQuery GuildShipActionResult.fail("대상 구역이 존재하지 않습니다: ${pre.targetZoneId}")

                val contract = lockDuelForUpdate(conn, duelId)
                    ?: return@dbQuery GuildShipActionResult.fail("존재하지 않는 결투 계약입니다: $duelId")
                if (contract.status != GuildShipDuelStatus.PROPOSED) {
                    return@dbQuery GuildShipActionResult.fail("이미 수락되었거나 종료된 결투 계약입니다 (${contract.status}).")
                }
                if (!now.isBefore(contract.expiresAt)) {
                    return@dbQuery GuildShipActionResult.fail("만료된 결투 계약은 수락할 수 없습니다.")
                }
                if (zoneInfo.second != contract.defenderGuildId || (zoneInfo.first != "GUILD_SHIP" && zoneInfo.first != "GUILD_OUTPOST")) {
                    return@dbQuery GuildShipActionResult.fail("방어 길드 소유의 함선/거점 구역이 아니므로 결투를 수락할 수 없습니다.")
                }
                val shipStatus = findRegisteredShipStatusByZoneTx(conn, contract.targetZoneId)
                if (shipStatus != null && shipStatus != GuildShipStatus.ACTIVE) {
                    return@dbQuery GuildShipActionResult.fail("비활성(${shipStatus.name}) 상태의 함선 구역에서는 결투를 수락할 수 없습니다.")
                }
                if (!hasGuildPermissionTx(conn, contract.defenderGuildId, defenderLeader, defenderActorUuid, GuildPermission.DIPLOMACY)) {
                    return@dbQuery GuildShipActionResult.fail("방어 길드의 외교(DIPLOMACY) 권한 보유자만 결투를 수락할 수 있습니다.")
                }

                // Auto-retire stale expired ACTIVE contracts on this zone so uq_guild_ship_duel_active_zone never wedges permanently
                conn.prepareStatement(
                    """
                    UPDATE guild_ship_duel_contracts
                    SET status = 'COMPLETED', updated_at = NOW()
                    WHERE target_zone_id = ? AND status = 'ACTIVE' AND expires_at <= ?
                    """.trimIndent()
                ).use { stmt ->
                    stmt.setObject(1, contract.targetZoneId)
                    stmt.setTimestamp(2, Timestamp.from(now))
                    stmt.executeUpdate()
                }

                // Ensure no other live ACTIVE duel exists for this target zone
                val existingActive = conn.prepareStatement(
                    "SELECT duel_id FROM guild_ship_duel_contracts WHERE target_zone_id = ? AND status = 'ACTIVE' FOR UPDATE"
                ).use { stmt ->
                    stmt.setObject(1, contract.targetZoneId)
                    stmt.executeQuery().use { it.next() }
                }
                if (existingActive) {
                    return@dbQuery GuildShipActionResult.fail("해당 구역에는 이미 진행 중인 결투가 있습니다.")
                }

                val updated = conn.prepareStatement(
                    """
                    UPDATE guild_ship_duel_contracts
                    SET status = 'ACTIVE', accepted_by_uuid = ?, starts_at = ?, updated_at = NOW()
                    WHERE duel_id = ? AND status = 'PROPOSED'
                    RETURNING *
                    """.trimIndent()
                ).use { stmt ->
                    stmt.setObject(1, defenderActorUuid)
                    stmt.setTimestamp(2, Timestamp.from(now))
                    stmt.setObject(3, duelId)
                    stmt.executeQuery().use { rs ->
                        if (rs.next()) rs.toDuelContract() else null
                    }
                } ?: return@dbQuery GuildShipActionResult.fail("동시 수락 경합으로 결투 수락에 실패했습니다.")

                GuildShipActionResult.ok(updated)
            }
        } catch (ex: Exception) {
            if (isPostgresUniqueViolation(ex)) {
                GuildShipActionResult.fail("동시 수락 경합으로 해당 구역에 이미 활성 결투가 존재합니다.")
            } else {
                throw ex
            }
        }

        if (result.success && result.data != null) {
            duelVerifier?.putActive(result.data)
        }
        return result
    }

    suspend fun completeDuel(
        actorUuid: UUID,
        duelId: UUID
    ): GuildShipActionResult<GuildShipDuelContract> {
        val result = db.dbQuery {
            val conn = jdbcConnection()
            SuitEconomyApi.ensureUserRow(conn, actorUuid)
            SuitEconomyApi.lockUserForNoKeyUpdate(conn, actorUuid)

            val pre = findDuelTx(conn, duelId)
                ?: return@dbQuery GuildShipActionResult.fail("존재하지 않는 결투 계약입니다: $duelId")
            val leaders = lockGuildsCanonical(conn, listOf(pre.challengerGuildId, pre.defenderGuildId))
            lockZoneForUpdate(conn, pre.targetZoneId)

            val contract = lockDuelForUpdate(conn, duelId)
                ?: return@dbQuery GuildShipActionResult.fail("존재하지 않는 결투 계약입니다: $duelId")
            if (contract.status != GuildShipDuelStatus.ACTIVE) {
                return@dbQuery GuildShipActionResult.fail("활성(ACTIVE) 결투만 완료할 수 있습니다.")
            }

            val authorizedChallenger = leaders[contract.challengerGuildId]?.let {
                hasGuildPermissionTx(conn, contract.challengerGuildId, it, actorUuid, GuildPermission.DIPLOMACY)
            } ?: false
            val authorizedDefender = leaders[contract.defenderGuildId]?.let {
                hasGuildPermissionTx(conn, contract.defenderGuildId, it, actorUuid, GuildPermission.DIPLOMACY)
            } ?: false
            if (!authorizedChallenger && !authorizedDefender) {
                return@dbQuery GuildShipActionResult.fail("결투 당사 길드의 외교(DIPLOMACY) 권한 보유자만 결투를 종료할 수 있습니다.")
            }

            val updated = conn.prepareStatement(
                """
                UPDATE guild_ship_duel_contracts
                SET status = 'COMPLETED', updated_at = NOW()
                WHERE duel_id = ? AND status = 'ACTIVE'
                RETURNING *
                """.trimIndent()
            ).use { stmt ->
                stmt.setObject(1, duelId)
                stmt.executeQuery().use { rs ->
                    if (rs.next()) rs.toDuelContract() else null
                }
            } ?: return@dbQuery GuildShipActionResult.fail("결투 완료 처리에 실패했습니다.")

            GuildShipActionResult.ok(updated)
        }
        if (result.success && result.data != null) {
            duelVerifier?.removeIfDuel(result.data.targetZoneId, result.data.duelId)
        }
        return result
    }

    private fun lockGuildsCanonical(conn: Connection, guildIds: Collection<UUID>): Map<UUID, UUID> {
        val sorted = guildIds.distinct().sorted()
        if (sorted.isEmpty()) return emptyMap()
        val arr = conn.createArrayOf("uuid", sorted.toTypedArray())
        return try {
            conn.prepareStatement("SELECT guild_id, leader_uuid FROM guilds WHERE guild_id = ANY(?) ORDER BY guild_id FOR UPDATE").use { stmt ->
                stmt.setArray(1, arr)
                stmt.executeQuery().use { rs ->
                    buildMap {
                        while (rs.next()) {
                            put(rs.getObject("guild_id", UUID::class.java), rs.getObject("leader_uuid", UUID::class.java))
                        }
                    }
                }
            }
        } finally {
            runCatching { arr.free() }
        }
    }

    private fun lockZoneForUpdate(conn: Connection, zoneId: UUID): Pair<String, UUID?>? =
        conn.prepareStatement("SELECT zone_type, owner_guild_id FROM zones WHERE zone_id = ? FOR UPDATE").use { stmt ->
            stmt.setObject(1, zoneId)
            stmt.executeQuery().use { rs ->
                if (!rs.next()) null
                else rs.getString("zone_type") to rs.getObject("owner_guild_id", UUID::class.java)
            }
        }

    private fun hasGuildPermissionTx(
        conn: Connection,
        guildId: UUID,
        leaderUuid: UUID,
        userUuid: UUID,
        permission: GuildPermission
    ): Boolean {
        if (userUuid == leaderUuid) return true
        val mask = conn.prepareStatement(
            """
            SELECT r.permissions_mask
            FROM guild_members m
            JOIN guild_roles r ON r.role_id = m.role_id
            WHERE m.guild_id = ? AND m.user_uuid = ?
            LIMIT 1
            """.trimIndent()
        ).use { stmt ->
            stmt.setObject(1, guildId)
            stmt.setObject(2, userUuid)
            stmt.executeQuery().use { rs -> if (rs.next()) rs.getLong("permissions_mask") else null }
        } ?: return false
        return GuildPermission.hasPermission(mask, permission)
    }

    private fun findDuelTx(conn: Connection, duelId: UUID): GuildShipDuelContract? =
        conn.prepareStatement("SELECT * FROM guild_ship_duel_contracts WHERE duel_id = ?").use { stmt ->
            stmt.setObject(1, duelId)
            stmt.executeQuery().use { rs -> if (rs.next()) rs.toDuelContract() else null }
        }

    private fun lockDuelForUpdate(conn: Connection, duelId: UUID): GuildShipDuelContract? =
        conn.prepareStatement("SELECT * FROM guild_ship_duel_contracts WHERE duel_id = ? FOR UPDATE").use { stmt ->
            stmt.setObject(1, duelId)
            stmt.executeQuery().use { rs -> if (rs.next()) rs.toDuelContract() else null }
        }

    private fun ResultSet.toGuildShipRecord(): GuildShipRecord = GuildShipRecord(
        shipUuid = getObject("ship_uuid", UUID::class.java),
        guildId = getObject("guild_id", UUID::class.java),
        zoneId = getObject("zone_id", UUID::class.java),
        shipName = getString("ship_name"),
        hullClass = getString("hull_class"),
        maxPassengers = getInt("max_passengers"),
        boardingFeeCoins = getLong("boarding_fee_coins"),
        status = GuildShipStatus.valueOf(getString("status")),
        createdAt = getTimestamp("created_at").toInstant(),
        updatedAt = getTimestamp("updated_at").toInstant()
    )

    private fun ResultSet.toDuelContract(): GuildShipDuelContract = GuildShipDuelContract(
        duelId = getObject("duel_id", UUID::class.java),
        challengerGuildId = getObject("challenger_guild_id", UUID::class.java),
        defenderGuildId = getObject("defender_guild_id", UUID::class.java),
        targetZoneId = getObject("target_zone_id", UUID::class.java),
        status = GuildShipDuelStatus.valueOf(getString("status")),
        proposedByUuid = getObject("proposed_by_uuid", UUID::class.java),
        acceptedByUuid = getObject("accepted_by_uuid", UUID::class.java),
        startsAt = getTimestamp("starts_at")?.toInstant(),
        expiresAt = getTimestamp("expires_at").toInstant(),
        createdAt = getTimestamp("created_at").toInstant(),
        updatedAt = getTimestamp("updated_at").toInstant()
    )
}
