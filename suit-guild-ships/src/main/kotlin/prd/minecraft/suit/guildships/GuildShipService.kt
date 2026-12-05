package prd.minecraft.suit.guildships

import prd.minecraft.suit.core.economy.SuitEconomyApi
import prd.minecraft.suit.database.DatabaseHandle
import java.sql.Connection
import java.sql.ResultSet
import java.sql.Timestamp
import java.time.Duration
import java.time.Instant
import java.util.UUID

/**
 * PostgreSQL SSOT ledger for Guild Ships and mutual-consent ship duel contracts (`ADR-018`, `M4-2`).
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
        if (cleanName.isBlank() || cleanName.length > 128) return GuildShipActionResult.fail("유효하지 않은 길드 함선 이름입니다.")
        if (maxPassengers < 1) return GuildShipActionResult.fail("최대 탑승 인원은 1 이상이어야 합니다.")
        if (boardingFeeCoins < 0L) return GuildShipActionResult.fail("승선권 비용은 0 이상이어야 합니다.")

        return db.dbQuery {
            val conn = connection.connection as Connection
            SuitEconomyApi.ensureUserRow(conn, actorUuid)
            SuitEconomyApi.lockUserForNoKeyUpdate(conn, actorUuid)
            lockGuildsCanonical(conn, listOf(guildId))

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
                stmt.setString(5, hullClass.trim().uppercase())
                stmt.setInt(6, maxPassengers)
                stmt.setLong(7, boardingFeeCoins)
                stmt.executeQuery().use { rs ->
                    check(rs.next())
                    rs.toGuildShipRecord()
                }
            }
            GuildShipActionResult.ok(record)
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
        val now = nowOverride ?: Instant.now()

        return db.dbQuery {
            val conn = connection.connection as Connection
            SuitEconomyApi.ensureUserRow(conn, proposerUuid)
            SuitEconomyApi.lockUserForNoKeyUpdate(conn, proposerUuid)
            lockGuildsCanonical(conn, listOf(challengerGuildId, defenderGuildId))

            if (!isGuildMemberTx(conn, challengerGuildId, proposerUuid)) {
                return@dbQuery GuildShipActionResult.fail("도전 길드 구성원만 결투를 신청할 수 있습니다.")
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
     * verifying defender guild membership and updating [GuildShipDuelVerifier] immediately after commit.
     */
    suspend fun acceptDuel(
        defenderActorUuid: UUID,
        duelId: UUID,
        nowOverride: Instant? = null
    ): GuildShipActionResult<GuildShipDuelContract> {
        val now = nowOverride ?: Instant.now()
        val result = db.dbQuery {
            val conn = connection.connection as Connection
            SuitEconomyApi.ensureUserRow(conn, defenderActorUuid)
            SuitEconomyApi.lockUserForNoKeyUpdate(conn, defenderActorUuid)

            val pre = findDuelTx(conn, duelId)
                ?: return@dbQuery GuildShipActionResult.fail("존재하지 않는 결투 계약입니다: $duelId")
            lockGuildsCanonical(conn, listOf(pre.challengerGuildId, pre.defenderGuildId))

            val contract = lockDuelForUpdate(conn, duelId)
                ?: return@dbQuery GuildShipActionResult.fail("존재하지 않는 결투 계약입니다: $duelId")
            if (contract.status != GuildShipDuelStatus.PROPOSED) {
                return@dbQuery GuildShipActionResult.fail("이미 수락되었거나 종료된 결투 계약입니다 (${contract.status}).")
            }
            if (!now.isBefore(contract.expiresAt)) {
                return@dbQuery GuildShipActionResult.fail("만료된 결투 계약은 수락할 수 없습니다.")
            }
            if (!isGuildMemberTx(conn, contract.defenderGuildId, defenderActorUuid)) {
                return@dbQuery GuildShipActionResult.fail("방어 길드 구성원만 결투를 수락할 수 있습니다.")
            }

            // Ensure no other ACTIVE duel exists for this target zone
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
            val conn = connection.connection as Connection
            SuitEconomyApi.ensureUserRow(conn, actorUuid)
            SuitEconomyApi.lockUserForNoKeyUpdate(conn, actorUuid)

            val contract = lockDuelForUpdate(conn, duelId)
                ?: return@dbQuery GuildShipActionResult.fail("존재하지 않는 결투 계약입니다: $duelId")
            if (contract.status != GuildShipDuelStatus.ACTIVE) {
                return@dbQuery GuildShipActionResult.fail("활성(ACTIVE) 결투만 완료할 수 있습니다.")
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
            duelVerifier?.removeByZone(result.data.targetZoneId)
        }
        return result
    }

    private fun lockGuildsCanonical(conn: Connection, guildIds: Collection<UUID>) {
        val sorted = guildIds.distinct().sorted()
        if (sorted.isEmpty()) return
        val arr = conn.createArrayOf("uuid", sorted.toTypedArray())
        try {
            conn.prepareStatement("SELECT guild_id FROM guilds WHERE guild_id = ANY(?) ORDER BY guild_id FOR UPDATE").use { stmt ->
                stmt.setArray(1, arr)
                stmt.executeQuery().use { while (it.next()) Unit }
            }
        } finally {
            runCatching { arr.free() }
        }
    }

    private fun isGuildMemberTx(conn: Connection, guildId: UUID, userUuid: UUID): Boolean =
        conn.prepareStatement(
            "SELECT 1 FROM guild_members WHERE guild_id = ? AND user_uuid = ? LIMIT 1"
        ).use { stmt ->
            stmt.setObject(1, guildId)
            stmt.setObject(2, userUuid)
            stmt.executeQuery().use { it.next() }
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
