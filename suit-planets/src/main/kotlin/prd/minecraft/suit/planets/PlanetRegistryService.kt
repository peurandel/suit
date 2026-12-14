package prd.minecraft.suit.planets

import prd.minecraft.suit.core.persistence.CouncilDecreeOutcome
import prd.minecraft.suit.core.persistence.PlanetWarpTarget
import prd.minecraft.suit.database.DatabaseHandle
import prd.minecraft.suit.database.jdbcConnection
import java.sql.Connection
import java.sql.ResultSet
import java.sql.Types
import java.util.UUID

/**
 * Data-driven Planetary Registry service (`ADR-024`, `INV-SEC-001`):
 * eliminates hardcoded planet lists and lets Council (`SET_PLANET_SECURITY`) adjust
 * non-orbited planet security ratings within constitutional `min..max` bounds.
 */
class PlanetRegistryService(
    private val db: DatabaseHandle,
    private val snapshotCache: PlanetSecuritySnapshotCache
) {
    suspend fun registerPlanet(
        planetKey: String,
        dimensionId: String,
        displayName: String,
        resourceTier: PlanetResourceTier,
        baseSecurityMilli: Int,
        minSecurityMilli: Int = -1_000,
        maxSecurityMilli: Int = 900,
        orbitalAltitudeY: Double = 320.0,
        orbitalDimensionId: String? = null,
        warpX: Double = 0.0,
        warpY: Double = 192.0,
        warpZ: Double = 0.0
    ): PlanetsActionResult<PlanetRecord> {
        val cleanKey = planetKey.trim().lowercase()
        val cleanDim = dimensionId.trim()
        val cleanName = displayName.trim()
        if (cleanKey.isEmpty() || cleanKey.length > 64 || !cleanKey.all { it in 'a'..'z' || it in '0'..'9' || it == '_' || it == '-' }) {
            return PlanetsActionResult.fail("planetKey는 영소문자/숫자/_/- 1~64자여야 합니다.")
        }
        if (cleanDim.isEmpty() || cleanDim.length > 128) return PlanetsActionResult.fail("dimensionId가 유효하지 않습니다.")
        if (cleanName.isEmpty() || cleanName.length > 128) return PlanetsActionResult.fail("displayName이 유효하지 않습니다.")
        if (minSecurityMilli !in -1_000..1_000 || maxSecurityMilli !in -1_000..1_000 || minSecurityMilli > maxSecurityMilli) {
            return PlanetsActionResult.fail("보안 등급 허용 범위(min..max)가 올바르지 않습니다.")
        }
        if (baseSecurityMilli !in minSecurityMilli..maxSecurityMilli) {
            return PlanetsActionResult.fail("기본 보안 등급($baseSecurityMilli)은 허용 범위($minSecurityMilli..$maxSecurityMilli) 내여야 합니다.")
        }

        val saved = db.dbQuery {
            val conn = jdbcConnection()
            conn.prepareStatement(
                """
                INSERT INTO planet_registry (
                    planet_key, dimension_id, display_name, resource_tier,
                    base_security_milli, min_security_milli, max_security_milli,
                    orbital_altitude_y, orbital_dimension_id, warp_x, warp_y, warp_z,
                    enabled, created_at, updated_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, TRUE, NOW(), NOW())
                ON CONFLICT (planet_key) DO UPDATE
                    SET dimension_id = EXCLUDED.dimension_id,
                        display_name = EXCLUDED.display_name,
                        resource_tier = EXCLUDED.resource_tier,
                        base_security_milli = EXCLUDED.base_security_milli,
                        min_security_milli = EXCLUDED.min_security_milli,
                        max_security_milli = EXCLUDED.max_security_milli,
                        orbital_altitude_y = EXCLUDED.orbital_altitude_y,
                        orbital_dimension_id = EXCLUDED.orbital_dimension_id,
                        warp_x = EXCLUDED.warp_x,
                        warp_y = EXCLUDED.warp_y,
                        warp_z = EXCLUDED.warp_z,
                        enabled = TRUE,
                        updated_at = NOW()
                RETURNING *
                """.trimIndent()
            ).use { st ->
                st.setString(1, cleanKey)
                st.setString(2, cleanDim)
                st.setString(3, cleanName)
                st.setString(4, resourceTier.name)
                st.setInt(5, baseSecurityMilli)
                st.setInt(6, minSecurityMilli)
                st.setInt(7, maxSecurityMilli)
                st.setDouble(8, orbitalAltitudeY)
                if (orbitalDimensionId != null) st.setString(9, orbitalDimensionId) else st.setNull(9, Types.VARCHAR)
                st.setDouble(10, warpX)
                st.setDouble(11, warpY)
                st.setDouble(12, warpZ)
                st.executeQuery().use { rs ->
                    check(rs.next())
                    rs.toPlanetRecord()
                }
            }
        }
        snapshotCache.refreshBestEffort(db)
        return PlanetsActionResult.ok(saved, "행성 [$cleanKey] 등록/갱신 완료")
    }

    /**
     * Executes Council `SET_PLANET_SECURITY` inside the caller's JDBC transaction (`INV-MSH-002`, `INV-SEC-001`).
     */
    fun applyCouncilPlanetSecurityInTx(
        conn: Connection,
        proposalId: UUID,
        planetKey: String,
        newBaseSecurityMilli: Int
    ): CouncilDecreeOutcome {
        val cleanKey = planetKey.trim().lowercase()
        val planet = conn.prepareStatement("SELECT * FROM planet_registry WHERE planet_key = ? FOR UPDATE").use { st ->
            st.setString(1, cleanKey)
            st.executeQuery().use { rs -> if (rs.next()) rs.toPlanetRecord() else null }
        } ?: return CouncilDecreeOutcome(false, "등록되지 않은 행성입니다: $cleanKey")

        if (newBaseSecurityMilli !in planet.minSecurityMilli..planet.maxSecurityMilli) {
            return CouncilDecreeOutcome(
                false,
                "행성 [$cleanKey] 보안 등급($newBaseSecurityMilli)이 허용 범위(${planet.minSecurityMilli}..${planet.maxSecurityMilli})를 벗어납니다."
            )
        }

        conn.prepareStatement(
            """
            UPDATE planet_registry
            SET base_security_milli = ?,
                updated_by_proposal_id = ?,
                updated_at = NOW()
            WHERE planet_key = ?
            """.trimIndent()
        ).use { st ->
            st.setInt(1, newBaseSecurityMilli)
            st.setObject(2, proposalId)
            st.setString(3, cleanKey)
            st.executeUpdate()
        }
        return CouncilDecreeOutcome(
            true,
            "의회 결의($proposalId)로 행성 [$cleanKey] 기본 보안 등급을 ${String.format("%.1f", newBaseSecurityMilli / 1000.0)}으로 조정했습니다."
        )
    }

    suspend fun operatorSetPlanetSecurity(
        planetKey: String,
        newBaseSecurityMilli: Int,
        actorUuid: UUID? = null,
        reason: String? = null
    ): PlanetsActionResult<PlanetRecord> {
        val cleanKey = planetKey.trim().lowercase()
        val outcome = db.dbQuery {
            val conn = jdbcConnection()
            val planet = conn.prepareStatement("SELECT * FROM planet_registry WHERE planet_key = ? FOR UPDATE").use { st ->
                st.setString(1, cleanKey)
                st.executeQuery().use { rs -> if (rs.next()) rs.toPlanetRecord() else null }
            } ?: return@dbQuery PlanetsActionResult.fail("등록되지 않은 행성입니다: $cleanKey")
            if (newBaseSecurityMilli !in planet.minSecurityMilli..planet.maxSecurityMilli) {
                return@dbQuery PlanetsActionResult.fail(
                    "행성 [$cleanKey] 보안 등급($newBaseSecurityMilli)이 허용 범위(${planet.minSecurityMilli}..${planet.maxSecurityMilli})를 벗어납니다."
                )
            }
            val updated = conn.prepareStatement(
                """
                UPDATE planet_registry
                SET base_security_milli = ?,
                    updated_by_proposal_id = NULL,
                    updated_at = NOW()
                WHERE planet_key = ?
                RETURNING *
                """.trimIndent()
            ).use { st ->
                st.setInt(1, newBaseSecurityMilli)
                st.setString(2, cleanKey)
                st.executeQuery().use { rs -> check(rs.next()); rs.toPlanetRecord() }
            }
            prd.minecraft.suit.core.SuitCoreRuntime.logger.info(
                "Audit M-13: operatorSetPlanetSecurity planetKey={} baseSecurityMilli={} (prev={}) actorUuid={} reason={}",
                cleanKey, newBaseSecurityMilli, planet.baseSecurityMilli, actorUuid, reason ?: ""
            )
            PlanetsActionResult.ok(
                updated,
                "운영 직할로 행성 [$cleanKey] 기본 보안 등급을 ${String.format("%.1f", newBaseSecurityMilli / 1000.0)}으로 설정했습니다."
            )
        }
        if (outcome.success) {
            snapshotCache.refreshBestEffort(db)
        }
        return outcome
    }

    fun resolveWarpTargetInTx(conn: Connection, planetKey: String): PlanetWarpTarget? =
        conn.prepareStatement(
            "SELECT planet_key, dimension_id, warp_x, warp_y, warp_z FROM planet_registry WHERE planet_key = ? AND enabled = TRUE"
        ).use { st ->
            st.setString(1, planetKey.trim().lowercase())
            st.executeQuery().use { rs ->
                if (!rs.next()) return null
                PlanetWarpTarget(
                    planetKey = rs.getString("planet_key"),
                    dimensionId = rs.getString("dimension_id"),
                    warpX = rs.getDouble("warp_x"),
                    warpY = rs.getDouble("warp_y"),
                    warpZ = rs.getDouble("warp_z")
                )
            }
        }

    suspend fun listPlanets(): List<PlanetRecord> = db.readOnlyJdbc { conn ->
        conn.prepareStatement("SELECT * FROM planet_registry WHERE enabled = TRUE ORDER BY base_security_milli DESC, planet_key ASC").use { st ->
            st.executeQuery().use { rs ->
                buildList { while (rs.next()) add(rs.toPlanetRecord()) }
            }
        }
    }

    private fun ResultSet.toPlanetRecord(): PlanetRecord = PlanetRecord(
        planetKey = getString("planet_key"),
        dimensionId = getString("dimension_id"),
        displayName = getString("display_name"),
        resourceTier = PlanetResourceTier.valueOf(getString("resource_tier")),
        baseSecurityMilli = getInt("base_security_milli"),
        minSecurityMilli = getInt("min_security_milli"),
        maxSecurityMilli = getInt("max_security_milli"),
        orbitalAltitudeY = getDouble("orbital_altitude_y"),
        orbitalDimensionId = getString("orbital_dimension_id")?.takeIf { it.isNotBlank() },
        warpX = getDouble("warp_x"),
        warpY = getDouble("warp_y"),
        warpZ = getDouble("warp_z"),
        enabled = getBoolean("enabled"),
        updatedByProposalId = getObject("updated_by_proposal_id", UUID::class.java),
        updatedAt = getTimestamp("updated_at").toInstant()
    )
}
