package prd.minecraft.suit.vessel

import prd.minecraft.suit.core.economy.SuitEconomyApi
import prd.minecraft.suit.core.persistence.OpsCircuitBreakerGate
import prd.minecraft.suit.database.DatabaseHandle
import prd.minecraft.suit.database.fetchDbNow
import prd.minecraft.suit.database.jdbcConnection
import java.sql.Connection
import java.sql.ResultSet
import java.sql.Timestamp
import java.sql.Types
import java.time.Duration
import java.time.Instant
import java.util.UUID
import kotlin.math.ceil
import kotlin.math.hypot

/**
 * Shared vessel core service (`ADR-018`, `M4-2`):
 * manages vessel registration, fuel budgeting, deterministic warp jumps, and residual warp waves.
 *
 * Global lock DAG: `users (FOR NO KEY UPDATE)` -> `vessels (FOR UPDATE)` -> `vessel_warp_waves`.
 */
class VesselService(private val db: DatabaseHandle) {

    companion object {
        val DEFAULT_WARP_COOLDOWN: Duration = Duration.ofMinutes(15)
        val DEFAULT_WAVE_SIGNATURE_TTL: Duration = Duration.ofMinutes(10)
        const val CROSS_DIMENSION_BASE_FUEL: Long = 500L
        const val SAME_DIMENSION_FUEL_PER_100_BLOCKS: Long = 10L

        fun calculateWarpFuelCost(origin: VesselCoordinates, destination: VesselCoordinates): Long {
            if (!origin.x.isFinite() || !origin.z.isFinite() || !destination.x.isFinite() || !destination.z.isFinite()) {
                return Long.MAX_VALUE
            }
            if (origin.dimensionId != destination.dimensionId) {
                return CROSS_DIMENSION_BASE_FUEL
            }
            val dist = hypot(destination.x - origin.x, destination.z - origin.z)
            if (!dist.isFinite()) return Long.MAX_VALUE
            val segments = ceil(dist / 100.0)
            val maxSegments = (Long.MAX_VALUE / SAME_DIMENSION_FUEL_PER_100_BLOCKS).toDouble()
            if (!segments.isFinite() || segments >= maxSegments) return Long.MAX_VALUE
            return segments.toLong().coerceAtLeast(1L) * SAME_DIMENSION_FUEL_PER_100_BLOCKS
        }
    }

    suspend fun registerVessel(
        vesselClass: VesselClass,
        ownerType: VesselOwnerType,
        ownerId: UUID,
        displayName: String,
        hullTier: Int = 1,
        maxFuel: Long = 10_000L,
        initialFuel: Long = maxFuel,
        zoneId: UUID? = null,
        coordinates: VesselCoordinates = VesselCoordinates("minecraft:overworld", 0.0, 128.0, 0.0)
    ): VesselActionResult<VesselRecord> {
        val cleanName = displayName.trim()
        if (cleanName.isBlank() || cleanName.length > 128) return VesselActionResult.fail("유효하지 않은 함선 이름입니다.")
        if (hullTier !in 1..10) return VesselActionResult.fail("선체 티어는 1..10 범위여야 합니다.")
        if (maxFuel <= 0L || initialFuel !in 0L..maxFuel) return VesselActionResult.fail("연료 범위가 올바르지 않습니다.")
        if (!coordinates.x.isFinite() || !coordinates.y.isFinite() || !coordinates.z.isFinite()) {
            return VesselActionResult.fail("유효하지 않은 함선 좌표입니다.")
        }

        val record = db.dbQuery {
            val conn = jdbcConnection()
            insertVesselTx(
                conn = conn,
                vesselUuid = UUID.randomUUID(),
                vesselClass = vesselClass,
                ownerType = ownerType,
                ownerId = ownerId,
                zoneId = zoneId,
                displayName = cleanName,
                hullTier = hullTier,
                fuel = initialFuel,
                maxFuel = maxFuel,
                coordinates = coordinates
            )
        }
        return VesselActionResult.ok(record)
    }

    fun insertVesselTx(
        conn: Connection,
        vesselUuid: UUID,
        vesselClass: VesselClass,
        ownerType: VesselOwnerType,
        ownerId: UUID,
        zoneId: UUID?,
        displayName: String,
        hullTier: Int,
        fuel: Long,
        maxFuel: Long,
        coordinates: VesselCoordinates
    ): VesselRecord = conn.prepareStatement(
        """
        INSERT INTO vessels (
            vessel_uuid, vessel_class, owner_type, owner_id, zone_id, display_name,
            hull_tier, fuel, max_fuel, warp_dim_id, warp_x, warp_y, warp_z, status, created_at, updated_at
        ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'DOCKED', NOW(), NOW())
        RETURNING *
        """.trimIndent()
    ).use { stmt ->
        stmt.setObject(1, vesselUuid)
        stmt.setString(2, vesselClass.name)
        stmt.setString(3, ownerType.name)
        stmt.setObject(4, ownerId)
        if (zoneId != null) stmt.setObject(5, zoneId) else stmt.setNull(5, Types.OTHER)
        stmt.setString(6, displayName)
        stmt.setInt(7, hullTier)
        stmt.setLong(8, fuel)
        stmt.setLong(9, maxFuel)
        stmt.setString(10, coordinates.dimensionId)
        stmt.setDouble(11, coordinates.x)
        stmt.setDouble(12, coordinates.y)
        stmt.setDouble(13, coordinates.z)
        stmt.executeQuery().use { rs ->
            check(rs.next())
            rs.toVesselRecord()
        }
    }

    suspend fun refuelVessel(
        actorUuid: UUID,
        vesselUuid: UUID,
        amount: Long,
        isAuthorized: Boolean = false
    ): VesselActionResult<VesselRecord> {
        if (amount <= 0L) return VesselActionResult.fail("충전 연료량은 1 이상이어야 합니다.")
        return db.dbQuery {
            val conn = jdbcConnection()
            SuitEconomyApi.ensureUserRow(conn, actorUuid)
            SuitEconomyApi.lockUserForNoKeyUpdate(conn, actorUuid)

            val vessel = lockVesselForUpdate(conn, vesselUuid)
                ?: return@dbQuery VesselActionResult.fail("존재하지 않는 함선입니다: $vesselUuid")
            if (!isActorAuthorizedForVessel(vessel, actorUuid, isAuthorized)) {
                return@dbQuery VesselActionResult.fail("해당 함선에 연료를 보급할 권한이 없습니다.")
            }
            if (vessel.status == VesselStatus.DECOMMISSIONED) {
                return@dbQuery VesselActionResult.fail("퇴역한 함선에는 연료를 보급할 수 없습니다.")
            }
            val room = (vessel.maxFuel - vessel.fuel).coerceAtLeast(0L)
            val nextFuel = vessel.fuel + minOf(amount, room)
            val updated = conn.prepareStatement(
                "UPDATE vessels SET fuel = ?, updated_at = NOW() WHERE vessel_uuid = ? RETURNING *"
            ).use { stmt ->
                stmt.setLong(1, nextFuel)
                stmt.setObject(2, vesselUuid)
                stmt.executeQuery().use { rs ->
                    check(rs.next())
                    rs.toVesselRecord()
                }
            }
            VesselActionResult.ok(updated)
        }
    }

    /**
     * Atomically executes a warp jump under `users (FOR NO KEY UPDATE) -> vessels (FOR UPDATE)`,
     * enforcing ownership/authorization, non-negative cooldown/TTL, saturating fuel budget, and residual warp waves (`INV-VSL-001`).
     */
    suspend fun executeWarp(
        actorUuid: UUID,
        vesselUuid: UUID,
        destination: VesselCoordinates,
        cooldown: Duration = DEFAULT_WARP_COOLDOWN,
        waveTtl: Duration = DEFAULT_WAVE_SIGNATURE_TTL,
        nowOverride: Instant? = null,
        isAuthorized: Boolean = false
    ): VesselActionResult<VesselWarpResult> {
        if (OpsCircuitBreakerGate.isTrippedGlobal(OpsCircuitBreakerGate.GATE_VESSEL_WARP)) {
            return VesselActionResult.fail("함선 워프가 긴급 동결(TRIPPED) 상태입니다.")
        }
        if (cooldown.isNegative) return VesselActionResult.fail("워프 쿨다운은 0 이상이어야 합니다.")
        if (waveTtl.isNegative || waveTtl.isZero) return VesselActionResult.fail("워프 잔향 TTL은 0보다 커야 합니다.")
        if (destination.dimensionId.isBlank() || destination.dimensionId.length > 128 ||
            !destination.x.isFinite() || !destination.y.isFinite() || !destination.z.isFinite()
        ) {
            return VesselActionResult.fail("유효하지 않은 워프 목적지 좌표입니다.")
        }

        return db.dbQuery {
            executeWarpInConnection(
                conn = jdbcConnection(),
                actorUuid = actorUuid,
                vesselUuid = vesselUuid,
                destination = destination,
                cooldown = cooldown,
                waveTtl = waveTtl,
                nowOverride = nowOverride,
                isAuthorized = isAuthorized
            )
        }
    }

    /**
     * Executes a warp inside an existing JDBC transaction under `users (FOR NO KEY UPDATE) -> vessels (FOR UPDATE)`
     * so callers such as `:suit-mothership` (`MOVE_MOTHERSHIP`) can commit vessel warp and domain state atomically.
     */
    fun executeWarpInConnection(
        conn: Connection,
        actorUuid: UUID?,
        vesselUuid: UUID,
        destination: VesselCoordinates,
        cooldown: Duration = DEFAULT_WARP_COOLDOWN,
        waveTtl: Duration = DEFAULT_WAVE_SIGNATURE_TTL,
        nowOverride: Instant? = null,
        isAuthorized: Boolean = false
    ): VesselActionResult<VesselWarpResult> {
        if (OpsCircuitBreakerGate.isTrippedGlobal(OpsCircuitBreakerGate.GATE_VESSEL_WARP)) {
            return VesselActionResult.fail("함선 워프가 긴급 동결(TRIPPED) 상태입니다.")
        }
        if (cooldown.isNegative) return VesselActionResult.fail("워프 쿨다운은 0 이상이어야 합니다.")
        if (waveTtl.isNegative || waveTtl.isZero) return VesselActionResult.fail("워프 잔향 TTL은 0보다 커야 합니다.")
        if (destination.dimensionId.isBlank() || destination.dimensionId.length > 128 ||
            !destination.x.isFinite() || !destination.y.isFinite() || !destination.z.isFinite()
        ) {
            return VesselActionResult.fail("유효하지 않은 워프 목적지 좌표입니다.")
        }

        val now = nowOverride ?: conn.fetchDbNow()
        if (actorUuid != null) {
            SuitEconomyApi.ensureUserRow(conn, actorUuid)
            SuitEconomyApi.lockUserForNoKeyUpdate(conn, actorUuid)
        }

        val vessel = lockVesselForUpdate(conn, vesselUuid)
            ?: return VesselActionResult.fail("존재하지 않는 함선입니다: $vesselUuid")
        if (!isActorAuthorizedForVessel(vessel, actorUuid, isAuthorized)) {
            return VesselActionResult.fail("해당 함선을 워프할 권한이 없습니다.")
        }
        if (vessel.status == VesselStatus.DECOMMISSIONED) {
            return VesselActionResult.fail("퇴역한 함선은 워프할 수 없습니다.")
        }
        val cooldownUntil = vessel.warpCooldownUntil
        if (cooldownUntil != null && now.isBefore(cooldownUntil)) {
            return VesselActionResult.fail("차원추진기가 냉각 중입니다 (종료: $cooldownUntil).")
        }

        val fuelCost = calculateWarpFuelCost(vessel.coordinates, destination)
        if (vessel.fuel < fuelCost) {
            return VesselActionResult.fail("워프 연료가 부족합니다 (필요: $fuelCost, 보유: ${vessel.fuel}).")
        }

        val nextCooldown = now.plus(cooldown)
        val updatedVessel = conn.prepareStatement(
            """
            UPDATE vessels
            SET fuel = fuel - ?,
                warp_dim_id = ?,
                warp_x = ?,
                warp_y = ?,
                warp_z = ?,
                warp_cooldown_until = ?,
                status = 'DEPLOYED',
                updated_at = NOW()
            WHERE vessel_uuid = ? AND fuel >= ?
            RETURNING *
            """.trimIndent()
        ).use { stmt ->
            stmt.setLong(1, fuelCost)
            stmt.setString(2, destination.dimensionId)
            stmt.setDouble(3, destination.x)
            stmt.setDouble(4, destination.y)
            stmt.setDouble(5, destination.z)
            stmt.setTimestamp(6, Timestamp.from(nextCooldown))
            stmt.setObject(7, vesselUuid)
            stmt.setLong(8, fuelCost)
            stmt.executeQuery().use { rs ->
                if (rs.next()) rs.toVesselRecord() else null
            }
        } ?: return VesselActionResult.fail("동시 워프 경합으로 연료 차감에 실패했습니다.")

        val wave = conn.prepareStatement(
            """
            INSERT INTO vessel_warp_waves (
                wave_id, vessel_uuid, origin_dim_id, origin_x, origin_y, origin_z,
                dest_dim_id, dest_x, dest_y, dest_z, fuel_spent, signature_expires_at, created_at
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, NOW())
            RETURNING *
            """.trimIndent()
        ).use { stmt ->
            stmt.setObject(1, UUID.randomUUID())
            stmt.setObject(2, vesselUuid)
            stmt.setString(3, vessel.coordinates.dimensionId)
            stmt.setDouble(4, vessel.coordinates.x)
            stmt.setDouble(5, vessel.coordinates.y)
            stmt.setDouble(6, vessel.coordinates.z)
            stmt.setString(7, destination.dimensionId)
            stmt.setDouble(8, destination.x)
            stmt.setDouble(9, destination.y)
            stmt.setDouble(10, destination.z)
            stmt.setLong(11, fuelCost)
            stmt.setTimestamp(12, Timestamp.from(now.plus(waveTtl)))
            stmt.executeQuery().use { rs ->
                check(rs.next())
                rs.toWarpWaveRecord()
            }
        }

        return VesselActionResult.ok(VesselWarpResult(updatedVessel, wave))
    }

    private fun isActorAuthorizedForVessel(vessel: VesselRecord, actorUuid: UUID?, isAuthorized: Boolean): Boolean {
        if (isAuthorized) return true
        if (actorUuid == null) return false
        return when (vessel.ownerType) {
            VesselOwnerType.PLAYER -> vessel.ownerId == actorUuid
            VesselOwnerType.GUILD, VesselOwnerType.PUBLIC -> false
        }
    }

    suspend fun getVessel(vesselUuid: UUID): VesselRecord? = db.readOnlyJdbc { conn ->
        findVesselTx(conn, vesselUuid)
    }

    fun findVesselTx(conn: Connection, vesselUuid: UUID): VesselRecord? =
        conn.prepareStatement("SELECT * FROM vessels WHERE vessel_uuid = ?").use { stmt ->
            stmt.setObject(1, vesselUuid)
            stmt.executeQuery().use { rs -> if (rs.next()) rs.toVesselRecord() else null }
        }

    suspend fun listActiveWarpWaves(nowOverride: Instant? = null): List<VesselWarpWaveRecord> = db.readOnlyJdbc { conn ->
        val now = nowOverride ?: conn.fetchDbNow()
        conn.prepareStatement(
            "SELECT * FROM vessel_warp_waves WHERE signature_expires_at > ? ORDER BY created_at DESC"
        ).use { stmt ->
            stmt.setTimestamp(1, Timestamp.from(now))
            stmt.executeQuery().use { rs ->
                val list = mutableListOf<VesselWarpWaveRecord>()
                while (rs.next()) list.add(rs.toWarpWaveRecord())
                list
            }
        }
    }

    private fun lockVesselForUpdate(conn: Connection, vesselUuid: UUID): VesselRecord? =
        conn.prepareStatement("SELECT * FROM vessels WHERE vessel_uuid = ? FOR UPDATE").use { stmt ->
            stmt.setObject(1, vesselUuid)
            stmt.executeQuery().use { rs -> if (rs.next()) rs.toVesselRecord() else null }
        }

    private fun ResultSet.toVesselRecord(): VesselRecord = VesselRecord(
        vesselUuid = getObject("vessel_uuid", UUID::class.java),
        vesselClass = VesselClass.valueOf(getString("vessel_class")),
        ownerType = VesselOwnerType.valueOf(getString("owner_type")),
        ownerId = getObject("owner_id", UUID::class.java),
        zoneId = getObject("zone_id", UUID::class.java),
        displayName = getString("display_name"),
        hullTier = getInt("hull_tier"),
        fuel = getLong("fuel"),
        maxFuel = getLong("max_fuel"),
        coordinates = VesselCoordinates(
            dimensionId = getString("warp_dim_id"),
            x = getDouble("warp_x"),
            y = getDouble("warp_y"),
            z = getDouble("warp_z")
        ),
        warpCooldownUntil = getTimestamp("warp_cooldown_until")?.toInstant(),
        status = VesselStatus.valueOf(getString("status")),
        createdAt = getTimestamp("created_at").toInstant(),
        updatedAt = getTimestamp("updated_at").toInstant()
    )

    private fun ResultSet.toWarpWaveRecord(): VesselWarpWaveRecord = VesselWarpWaveRecord(
        waveId = getObject("wave_id", UUID::class.java),
        vesselUuid = getObject("vessel_uuid", UUID::class.java),
        origin = VesselCoordinates(
            dimensionId = getString("origin_dim_id"),
            x = getDouble("origin_x"),
            y = getDouble("origin_y"),
            z = getDouble("origin_z")
        ),
        destination = VesselCoordinates(
            dimensionId = getString("dest_dim_id"),
            x = getDouble("dest_x"),
            y = getDouble("dest_y"),
            z = getDouble("dest_z")
        ),
        fuelSpent = getLong("fuel_spent"),
        signatureExpiresAt = getTimestamp("signature_expires_at").toInstant(),
        createdAt = getTimestamp("created_at").toInstant()
    )
}
