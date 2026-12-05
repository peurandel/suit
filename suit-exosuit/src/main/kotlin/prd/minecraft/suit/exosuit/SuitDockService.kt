package prd.minecraft.suit.exosuit

import prd.minecraft.suit.core.economy.SuitEconomyApi
import prd.minecraft.suit.database.DatabaseHandle
import prd.minecraft.suit.database.jdbcConnection
import java.sql.Connection
import java.sql.ResultSet
import java.sql.Types
import java.time.Instant
import java.util.UUID

enum class DockStandStatus {
    DOCKED,
    RECLAIMED,
    CAPTURED
}

data class SuitDockedStandRecord(
    val dockId: UUID,
    val suitUuid: UUID,
    val ownerUuid: UUID,
    val dimensionId: String,
    val posX: Double,
    val posY: Double,
    val posZ: Double,
    val encryptionUuid: UUID?,
    val carrierNbtJson: String,
    val status: DockStandStatus,
    val claimedByUuid: UUID?,
    val dockedAt: Instant,
    val resolvedAt: Instant?
)

data class DockActionResult<T>(
    val success: Boolean,
    val data: T? = null,
    val message: String = ""
) {
    companion object {
        fun <T> ok(data: T, message: String = ""): DockActionResult<T> = DockActionResult(true, data, message)
        fun <T> fail(message: String): DockActionResult<T> = DockActionResult(false, null, message)
    }
}

/**
 * PostgreSQL SSOT persistence service for `ARMOR_STAND_DOCK` (`REQ-3A2-003`, `INV-CIPHER-KEY`,
 * `INV-PART-CONSERVATION`, `INV-MOD-003`).
 *
 * Global lock DAG strictly obeyed:
 * `users (FOR NO KEY UPDATE)` -> `suits (FOR UPDATE)` -> `suit_docked_stands (FOR UPDATE)`.
 */
class SuitDockService(private val db: DatabaseHandle) {

    suspend fun dockSuit(
        ownerUuid: UUID,
        suitUuid: UUID,
        dimensionId: String,
        posX: Double,
        posY: Double,
        posZ: Double,
        encryptionUuid: UUID?,
        carrierNbtJson: String
    ): DockActionResult<SuitDockedStandRecord> {
        if (dimensionId.isBlank() || dimensionId.length > 128) return DockActionResult.fail("유효하지 않은 차원 ID입니다.")
        if (!posX.isFinite() || !posY.isFinite() || !posZ.isFinite()) return DockActionResult.fail("유효하지 않은 도킹 좌표입니다.")
        if (carrierNbtJson.isBlank()) return DockActionResult.fail("캐리어 스냅샷이 비어 있습니다.")

        return db.dbQuery {
            val conn = jdbcConnection()
            SuitEconomyApi.ensureUserRow(conn, ownerUuid)
            SuitEconomyApi.lockUserForNoKeyUpdate(conn, ownerUuid)

            val suitMeta = conn.prepareStatement(
                "SELECT status, owner_uuid, delivery_status FROM suits WHERE suit_uuid = ? FOR UPDATE"
            ).use { stmt ->
                stmt.setObject(1, suitUuid)
                stmt.executeQuery().use { rs ->
                    if (!rs.next()) null
                    else Triple(
                        rs.getString("status"),
                        rs.getObject("owner_uuid", UUID::class.java),
                        rs.getString("delivery_status")
                    )
                }
            } ?: return@dbQuery DockActionResult.fail("존재하지 않는 슈트입니다: $suitUuid")

            if (suitMeta.first != SuitStatus.ACTIVE.name) {
                return@dbQuery DockActionResult.fail("파괴된 슈트는 도킹할 수 없습니다.")
            }
            if (suitMeta.second != ownerUuid) {
                return@dbQuery DockActionResult.fail("슈트 소유자 본인만 거치대에 도킹할 수 있습니다 (INV-IDN-001).")
            }
            if (suitMeta.third != SuitDeliveryStatus.DELIVERED.name) {
                return@dbQuery DockActionResult.fail("지급 완료(DELIVERED)된 슈트만 월드에 도킹할 수 있습니다 (INV-PART-CONSERVATION).")
            }

            // Reject if already actively docked
            val alreadyDocked = conn.prepareStatement(
                "SELECT dock_id FROM suit_docked_stands WHERE suit_uuid = ? AND status = 'DOCKED' FOR UPDATE"
            ).use { stmt ->
                stmt.setObject(1, suitUuid)
                stmt.executeQuery().use { it.next() }
            }
            if (alreadyDocked) {
                return@dbQuery DockActionResult.fail("이미 월드에 도킹된 슈트입니다.")
            }

            val dockId = UUID.randomUUID()
            val record = conn.prepareStatement(
                """
                INSERT INTO suit_docked_stands (
                    dock_id, suit_uuid, owner_uuid, dimension_id, pos_x, pos_y, pos_z,
                    encryption_uuid, carrier_nbt_json, status, claimed_by_uuid, docked_at, resolved_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 'DOCKED', NULL, NOW(), NULL)
                RETURNING *
                """.trimIndent()
            ).use { stmt ->
                stmt.setObject(1, dockId)
                stmt.setObject(2, suitUuid)
                stmt.setObject(3, ownerUuid)
                stmt.setString(4, dimensionId)
                stmt.setDouble(5, posX)
                stmt.setDouble(6, posY)
                stmt.setDouble(7, posZ)
                if (encryptionUuid != null) stmt.setObject(8, encryptionUuid) else stmt.setNull(8, Types.OTHER)
                stmt.setString(9, carrierNbtJson)
                stmt.executeQuery().use { rs ->
                    check(rs.next())
                    rs.toDockRecord()
                }
            }
            DockActionResult.ok(record)
        }
    }

    /**
     * Atomically reclaims a `DOCKED` stand (`DOCKED -> RECLAIMED` exactly once under `users -> suits -> suit_docked_stands`),
     * rejecting destroyed suits (`INV-DEATH-LOOT-ONCE`) and enforcing cipher key / safezone owner rules (`INV-CIPHER-KEY`, `AUD-32`).
     */
    suspend fun reclaimDockedSuit(
        actorUuid: UUID,
        dockId: UUID,
        heldCipherKeyUuids: Set<UUID>,
        isDecrypted: Boolean = false,
        inSafezone: Boolean = false
    ): DockActionResult<SuitDockedStandRecord> = db.dbQuery {
        val conn = jdbcConnection()
        SuitEconomyApi.ensureUserRow(conn, actorUuid)
        SuitEconomyApi.lockUserForNoKeyUpdate(conn, actorUuid)

        val preSuitUuid = findDockSuitUuidTx(conn, dockId)
            ?: return@dbQuery DockActionResult.fail("존재하지 않는 도킹 거치대입니다: $dockId")
        val suitStatus = lockSuitStatusTx(conn, preSuitUuid)
            ?: return@dbQuery DockActionResult.fail("존재하지 않는 슈트입니다: $preSuitUuid")
        if (suitStatus != SuitStatus.ACTIVE.name) {
            return@dbQuery DockActionResult.fail("파괴된 슈트는 도킹 거치대에서 부활·회수할 수 없습니다 (INV-DEATH-LOOT-ONCE).")
        }

        val current = lockDockForUpdate(conn, dockId)
            ?: return@dbQuery DockActionResult.fail("존재하지 않는 도킹 거치대입니다: $dockId")
        if (current.status != DockStandStatus.DOCKED) {
            return@dbQuery DockActionResult.fail("이미 회수되었거나 노획된 거치대입니다 (${current.status}).")
        }

        val decision = SuitDeploymentController.evaluateDockReclaim(
            encryptionUuid = current.encryptionUuid,
            isDecrypted = isDecrypted,
            heldCipherKeyUuids = heldCipherKeyUuids,
            ownerUuid = current.ownerUuid,
            actorUuid = actorUuid,
            inSafezone = inSafezone
        )
        if (!decision.allowed) {
            return@dbQuery DockActionResult.fail(decision.message)
        }

        val updated = conn.prepareStatement(
            """
            UPDATE suit_docked_stands
            SET status = 'RECLAIMED', claimed_by_uuid = ?, resolved_at = NOW()
            WHERE dock_id = ? AND status = 'DOCKED'
            RETURNING *
            """.trimIndent()
        ).use { stmt ->
            stmt.setObject(1, actorUuid)
            stmt.setObject(2, dockId)
            stmt.executeQuery().use { rs ->
                if (rs.next()) rs.toDockRecord() else null
            }
        } ?: return@dbQuery DockActionResult.fail("동시 회수 경합으로 도킹 회수에 실패했습니다.")

        DockActionResult.ok(updated)
    }

    /**
     * Atomically captures/destroys a `DOCKED` stand outside a safezone (`DOCKED -> CAPTURED` exactly once),
     * locking `users -> suits -> suit_docked_stands` and rejecting already-destroyed suits (`REQ-3A2-003`, `AUD-32`).
     */
    suspend fun captureDockedSuit(
        attackerUuid: UUID,
        dockId: UUID,
        inSafezone: Boolean
    ): DockActionResult<SuitDockedStandRecord> {
        val decision = SuitDeploymentController.evaluateDockCapture(inSafezone)
        if (!decision.allowed) {
            return DockActionResult.fail(decision.message)
        }

        return db.dbQuery {
            val conn = jdbcConnection()
            SuitEconomyApi.ensureUserRow(conn, attackerUuid)
            SuitEconomyApi.lockUserForNoKeyUpdate(conn, attackerUuid)

            val preSuitUuid = findDockSuitUuidTx(conn, dockId)
                ?: return@dbQuery DockActionResult.fail("존재하지 않는 도킹 거치대입니다: $dockId")
            val suitStatus = lockSuitStatusTx(conn, preSuitUuid)
                ?: return@dbQuery DockActionResult.fail("존재하지 않는 슈트입니다: $preSuitUuid")
            if (suitStatus != SuitStatus.ACTIVE.name) {
                return@dbQuery DockActionResult.fail("파괴된 슈트는 노획할 수 없습니다 (INV-DEATH-LOOT-ONCE).")
            }

            val current = lockDockForUpdate(conn, dockId)
                ?: return@dbQuery DockActionResult.fail("존재하지 않는 도킹 거치대입니다: $dockId")
            if (current.status != DockStandStatus.DOCKED) {
                return@dbQuery DockActionResult.fail("이미 회수되었거나 노획된 거치대입니다 (${current.status}).")
            }

            val updated = conn.prepareStatement(
                """
                UPDATE suit_docked_stands
                SET status = 'CAPTURED', claimed_by_uuid = ?, resolved_at = NOW()
                WHERE dock_id = ? AND status = 'DOCKED'
                RETURNING *
                """.trimIndent()
            ).use { stmt ->
                stmt.setObject(1, attackerUuid)
                stmt.setObject(2, dockId)
                stmt.executeQuery().use { rs ->
                    if (rs.next()) rs.toDockRecord() else null
                }
            } ?: return@dbQuery DockActionResult.fail("동시 경합으로 노획에 실패했습니다.")

            DockActionResult.ok(updated)
        }
    }

    suspend fun listActiveDocksInDimension(dimensionId: String): List<SuitDockedStandRecord> = db.readOnlyJdbc { conn ->
        conn.prepareStatement(
            "SELECT * FROM suit_docked_stands WHERE dimension_id = ? AND status = 'DOCKED' ORDER BY docked_at ASC"
        ).use { stmt ->
            stmt.setString(1, dimensionId)
            stmt.executeQuery().use { rs ->
                val out = mutableListOf<SuitDockedStandRecord>()
                while (rs.next()) out.add(rs.toDockRecord())
                out
            }
        }
    }

    private fun findDockSuitUuidTx(conn: Connection, dockId: UUID): UUID? =
        conn.prepareStatement("SELECT suit_uuid FROM suit_docked_stands WHERE dock_id = ?").use { stmt ->
            stmt.setObject(1, dockId)
            stmt.executeQuery().use { rs -> if (rs.next()) rs.getObject("suit_uuid", UUID::class.java) else null }
        }

    private fun lockSuitStatusTx(conn: Connection, suitUuid: UUID): String? =
        conn.prepareStatement("SELECT status FROM suits WHERE suit_uuid = ? FOR UPDATE").use { stmt ->
            stmt.setObject(1, suitUuid)
            stmt.executeQuery().use { rs -> if (rs.next()) rs.getString("status") else null }
        }

    private fun lockDockForUpdate(conn: Connection, dockId: UUID): SuitDockedStandRecord? =
        conn.prepareStatement("SELECT * FROM suit_docked_stands WHERE dock_id = ? FOR UPDATE").use { stmt ->
            stmt.setObject(1, dockId)
            stmt.executeQuery().use { rs -> if (rs.next()) rs.toDockRecord() else null }
        }

    private fun ResultSet.toDockRecord(): SuitDockedStandRecord = SuitDockedStandRecord(
        dockId = getObject("dock_id", UUID::class.java),
        suitUuid = getObject("suit_uuid", UUID::class.java),
        ownerUuid = getObject("owner_uuid", UUID::class.java),
        dimensionId = getString("dimension_id"),
        posX = getDouble("pos_x"),
        posY = getDouble("pos_y"),
        posZ = getDouble("pos_z"),
        encryptionUuid = getObject("encryption_uuid", UUID::class.java),
        carrierNbtJson = getString("carrier_nbt_json"),
        status = DockStandStatus.valueOf(getString("status")),
        claimedByUuid = getObject("claimed_by_uuid", UUID::class.java),
        dockedAt = getTimestamp("docked_at").toInstant(),
        resolvedAt = getTimestamp("resolved_at")?.toInstant()
    )
}
