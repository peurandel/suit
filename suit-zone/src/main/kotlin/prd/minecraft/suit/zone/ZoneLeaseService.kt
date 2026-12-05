package prd.minecraft.suit.zone

import kotlinx.coroutines.CancellationException
import prd.minecraft.suit.core.economy.SuitEconomyApi
import prd.minecraft.suit.database.DatabaseHandle
import prd.minecraft.suit.database.fetchDbNow
import prd.minecraft.suit.database.jdbcConnection
import prd.minecraft.suit.social.CanonicalUuidPair
import java.sql.Timestamp
import java.time.Duration
import java.time.Instant
import java.util.UUID

/**
 * Expiring lease grant, revocation, and eviction dispatch operations extracted from [ZoneService] (`ADR-020` M1).
 */
internal class ZoneLeaseService(
    private val db: DatabaseHandle,
    private val snapshotCache: ZoneSnapshotCache
) {
    // -------------------------------------------------------------------------
    // Expiring Leases & WITHDRAW_ONLY Eviction (INV-ZONE-002, INV-ZONE-005)
    // -------------------------------------------------------------------------

    suspend fun grantLease(
        actorUuid: UUID,
        isAdmin: Boolean,
        zoneId: UUID,
        tenantUuid: UUID,
        leaseType: LeaseType,
        duration: Duration,
        graceDuration: Duration = if (leaseType.isExclusiveSubzoneLease()) ZoneService.DEFAULT_EVICTION_GRACE else Duration.ZERO,
        permissionsMask: Long = ZoneService.defaultLeaseMask(leaseType)
    ): ZoneActionResult<ZoneLeaseRecord> {
        if (duration < ZoneService.MIN_DURATION || duration > ZoneService.MAX_LEASE_DURATION) {
            return ZoneActionResult.fail("임대/승선권 기간은 1초 이상 ${ZoneService.MAX_LEASE_DURATION.toDays()}일 이하여야 합니다.")
        }
        if (graceDuration.isNegative || graceDuration > ZoneService.MAX_GRACE_DURATION) {
            return ZoneActionResult.fail("반출 유예 기간은 0초 이상 ${ZoneService.MAX_GRACE_DURATION.toHours()}시간 이하여야 합니다.")
        }
        // Audit C-11 / INV-ZONE-005: Exclusive cabin/dock leases MUST guarantee at least 24h EVICTION_GRACE.
        if (!isAdmin && leaseType.isExclusiveSubzoneLease() && graceDuration < ZoneService.DEFAULT_EVICTION_GRACE) {
            return ZoneActionResult.fail(
                "단독 임대(${leaseType.name})의 반출 유예 기간은 최소 ${ZoneService.DEFAULT_EVICTION_GRACE.toHours()}시간 이상이어야 합니다 (INV-ZONE-005)."
            )
        }
        if (!ZonePermission.isValidMask(permissionsMask) || permissionsMask == 0L) {
            return ZoneActionResult.fail("유효한 임대 권한 비트마스크가 아닙니다.")
        }

        val result = db.dbQuery {
            val jdbc = jdbcConnection()
            // H-17: Global lock DAG users (sorted FOR NO KEY UPDATE) -> guilds (FOR UPDATE) -> zones
            SuitEconomyApi.ensureUserRow(jdbc, actorUuid)
            val usersLocked = if (actorUuid == tenantUuid) {
                SuitEconomyApi.lockUserForNoKeyUpdate(jdbc, tenantUuid)
            } else {
                val userPair = CanonicalUuidPair.of(actorUuid, tenantUuid)
                SuitEconomyApi.lockUsersCanonical(jdbc, listOf(userPair.first, userPair.second))
            }
            if (!usersLocked) {
                return@dbQuery ZoneActionResult.fail("세입자 플레이어 계정을 찾을 수 없습니다.")
            }
            val preGuildId = ZoneSqlSupport.findZoneOwnerGuildId(jdbc, zoneId)
            val leaderUuid = if (preGuildId != null) ZoneSqlSupport.lockGuildLeader(jdbc, preGuildId) else null
            val zone = ZoneSqlSupport.lockZoneForNoKeyUpdate(jdbc, zoneId)
                ?: return@dbQuery ZoneActionResult.fail("존재하지 않는 구역입니다.")
            if (!ZoneSqlSupport.canManageZone(jdbc, actorUuid, isAdmin, zone, leaderUuid)) {
                return@dbQuery ZoneActionResult.fail("임대권/승선권을 발급할 권한이 없습니다.")
            }
            if (leaseType.isExclusiveSubzoneLease()) {
                if (zone.zoneType != ZoneType.GUILD_SUBZONE) {
                    return@dbQuery ZoneActionResult.fail("객실/도크 단독 임대는 하위 구역(GUILD_SUBZONE)에만 발급할 수 있습니다.")
                }
                val validRole = when (leaseType) {
                    LeaseType.CABIN_LEASE -> zone.subzoneRole == SubzoneRole.CABIN || zone.subzoneRole == SubzoneRole.GENERAL
                    LeaseType.DOCK_LEASE -> zone.subzoneRole == SubzoneRole.DOCK
                    LeaseType.BOARDING_PASS -> true
                }
                if (!validRole) {
                    return@dbQuery ZoneActionResult.fail(
                        "${leaseType.name}은(는) ${zone.subzoneRole?.name} 역할 구획(MODULE_BAY/VAULT 등)에 발급할 수 없습니다 (INV-ZONE-004)."
                    )
                }
            }

            // Exclusive subzone lease concurrency guard (INV-ZONE-005): at most 1 active or grace tenant!
            if (leaseType.isExclusiveSubzoneLease()) {
                val occupied = jdbc.prepareStatement(
                    """
                    SELECT 1 FROM zone_leases
                    WHERE zone_id = ?
                      AND lease_type IN ('CABIN_LEASE', 'DOCK_LEASE')
                      AND revoked_at IS NULL
                      AND grace_ends_at > NOW()
                    LIMIT 1
                    """.trimIndent()
                ).use { stmt ->
                    stmt.setObject(1, zoneId)
                    stmt.executeQuery().use { it.next() }
                }
                if (occupied) {
                    return@dbQuery ZoneActionResult.fail("이미 활성 또는 반출 유예 중인 단독 세입자가 존재합니다 (INV-ZONE-005).")
                }
            }

            val leaseId = UUID.randomUUID()
            val (createdAt, expiresAt, graceEndsAt) = jdbc.prepareStatement(
                """
                INSERT INTO zone_leases
                    (lease_id, zone_id, tenant_uuid, lease_type, permissions_mask, granted_by, created_at, expires_at, grace_ends_at, revoked_at, eviction_dispatched_at)
                VALUES (
                    ?, ?, ?, ?, ?, ?,
                    NOW(),
                    NOW() + (? * INTERVAL '1 millisecond'),
                    NOW() + (? * INTERVAL '1 millisecond'),
                    NULL, NULL
                )
                RETURNING created_at, expires_at, grace_ends_at
                """.trimIndent()
            ).use { stmt ->
                stmt.setObject(1, leaseId)
                stmt.setObject(2, zoneId)
                stmt.setObject(3, tenantUuid)
                stmt.setString(4, leaseType.name)
                stmt.setLong(5, permissionsMask)
                stmt.setObject(6, actorUuid)
                stmt.setLong(7, duration.toMillis())
                stmt.setLong(8, duration.plus(graceDuration).toMillis())
                stmt.executeQuery().use { rs ->
                    rs.next()
                    Triple(
                        rs.getTimestamp("created_at").toInstant(),
                        rs.getTimestamp("expires_at").toInstant(),
                        rs.getTimestamp("grace_ends_at").toInstant()
                    )
                }
            }

            ZoneSqlSupport.recordAudit(jdbc, zoneId, "LEASE_GRANTED", actorUuid, tenantUuid, """{"leaseId":"$leaseId","type":"${leaseType.name}"}""")

            ZoneActionResult.ok(
                "임대권/승선권(${leaseType.name})을 발급했습니다.",
                ZoneLeaseRecord(
                    leaseId = leaseId,
                    zoneId = zoneId,
                    tenantUuid = tenantUuid,
                    leaseType = leaseType,
                    permissionsMask = permissionsMask,
                    grantedBy = actorUuid,
                    createdAt = createdAt,
                    expiresAt = expiresAt,
                    graceEndsAt = graceEndsAt,
                    revokedAt = null,
                    evictionDispatchedAt = null
                )
            )
        }
        if (result.success) {
            snapshotCache.refreshBestEffort(db)
        }
        return result
    }

    /**
     * Terminates a lease while strictly enforcing `INV-ZONE-005` anti-rugpull protection:
     * - Tenant self-cancellation, admin override, or non-exclusive `BOARDING_PASS`: immediate revocation (`revoked_at = NOW()`).
     * - Landlord terminating an exclusive `CABIN_LEASE`/`DOCK_LEASE`:
     *   - While `ACTIVE`: transitions immediately into `EVICTION_GRACE` (`expires_at = NOW()`, preserving >= 24h `WITHDRAW_ONLY` grace).
     *   - While already in `EVICTION_GRACE`: REJECTED so the landlord cannot strip the tenant's withdrawal window to loot chests!
     */
    suspend fun revokeLease(actorUuid: UUID, isAdmin: Boolean, leaseId: UUID): ZoneActionResult<Unit> {
        val result: ZoneActionResult<Unit> = db.dbQuery {
            val jdbc = jdbcConnection()
            val preRead = jdbc.prepareStatement(
                "SELECT zone_id, tenant_uuid FROM zone_leases WHERE lease_id = ?"
            ).use { stmt ->
                stmt.setObject(1, leaseId)
                stmt.executeQuery().use { rs ->
                    if (rs.next()) {
                        rs.getObject("zone_id", UUID::class.java) to rs.getObject("tenant_uuid", UUID::class.java)
                    } else {
                        null
                    }
                }
            } ?: return@dbQuery ZoneActionResult.fail("임대권을 찾을 수 없습니다.")

            val (zoneId, tenantUuid) = preRead
            val preGuildId = ZoneSqlSupport.findZoneOwnerGuildId(jdbc, zoneId)
            val leaderUuid = if (preGuildId != null) ZoneSqlSupport.lockGuildLeader(jdbc, preGuildId) else null
            val zone = ZoneSqlSupport.lockZoneForNoKeyUpdate(jdbc, zoneId)
                ?: return@dbQuery ZoneActionResult.fail("구역이 존재하지 않습니다.")

            val isTenant = actorUuid == tenantUuid
            if (!isTenant && !ZoneSqlSupport.canManageZone(jdbc, actorUuid, isAdmin, zone, leaderUuid)) {
                return@dbQuery ZoneActionResult.fail("임대권을 해지할 권한이 없습니다.")
            }

            // Lock and inspect current lease phase under zone lock
            data class LockedLeaseRow(val type: LeaseType, val expiresAt: Instant, val graceEndsAt: Instant, val revokedAt: Instant?)
            val row = jdbc.prepareStatement(
                "SELECT lease_type, expires_at, grace_ends_at, revoked_at FROM zone_leases WHERE lease_id = ? FOR UPDATE"
            ).use { stmt ->
                stmt.setObject(1, leaseId)
                stmt.executeQuery().use { rs ->
                    if (!rs.next()) null else LockedLeaseRow(
                        type = LeaseType.valueOf(rs.getString("lease_type")),
                        expiresAt = rs.getTimestamp("expires_at").toInstant(),
                        graceEndsAt = rs.getTimestamp("grace_ends_at").toInstant(),
                        revokedAt = rs.getTimestamp("revoked_at")?.toInstant()
                    )
                }
            } ?: return@dbQuery ZoneActionResult.fail("임대권을 찾을 수 없습니다.")

            if (row.revokedAt != null) {
                return@dbQuery ZoneActionResult.fail("이미 해지된 임대권입니다.")
            }

            val now = jdbc.fetchDbNow()
            val immediateRevokeAllowed = isTenant || isAdmin || !row.type.isExclusiveSubzoneLease() || !now.isBefore(row.graceEndsAt)
            if (immediateRevokeAllowed) {
                jdbc.prepareStatement("UPDATE zone_leases SET revoked_at = NOW() WHERE lease_id = ?").use { stmt ->
                    stmt.setObject(1, leaseId)
                    stmt.executeUpdate()
                }
                ZoneSqlSupport.recordAudit(jdbc, zoneId, "LEASE_REVOKED", actorUuid, tenantUuid, """{"leaseId":"$leaseId"}""")
                ZoneActionResult.ok("임대권을 해지했습니다.")
            } else if (!now.isBefore(row.expiresAt)) {
                // Already in EVICTION_GRACE: landlord MUST NOT cut short tenant's WITHDRAW_ONLY window!
                ZoneActionResult.fail("세입자 반출 유예(EVICTION_GRACE) 기간 중에는 임대인이 임대를 강제 종료할 수 없습니다 (INV-ZONE-005).")
            } else {
                // Landlord terminating ACTIVE exclusive lease -> cleanly enters EVICTION_GRACE with >= ZoneService.DEFAULT_EVICTION_GRACE
                val contractedGrace = Duration.between(row.expiresAt, row.graceEndsAt)
                val effectiveGrace = if (contractedGrace > ZoneService.DEFAULT_EVICTION_GRACE) contractedGrace else ZoneService.DEFAULT_EVICTION_GRACE
                jdbc.prepareStatement(
                    """
                    UPDATE zone_leases
                    SET expires_at = GREATEST(NOW(), created_at + INTERVAL '1 microsecond'),
                        grace_ends_at = GREATEST(NOW(), created_at + INTERVAL '1 microsecond') + (? * INTERVAL '1 millisecond')
                    WHERE lease_id = ?
                    """.trimIndent()
                ).use { stmt ->
                    stmt.setLong(1, effectiveGrace.toMillis())
                    stmt.setObject(2, leaseId)
                    stmt.executeUpdate()
                }
                ZoneSqlSupport.recordAudit(jdbc, zoneId, "LEASE_EVICTION_STARTED", actorUuid, tenantUuid, """{"leaseId":"$leaseId","graceHours":${effectiveGrace.toHours()}}""")
                ZoneActionResult.ok("단독 임대 조기 종료: 세입자 보호를 위해 ${effectiveGrace.toHours()}시간 반출 유예(WITHDRAW_ONLY) 상태로 전환되었습니다.")
            }
        }
        if (result.success) {
            snapshotCache.refreshBestEffort(db)
        }
        return result
    }

    /**
     * Atomically claims leases whose [LeasePhase.EVICTION_GRACE] window has elapsed (`grace_ends_at <= NOW()`),
     * obeying the global lock DAG (`zones FOR KEY SHARE SKIP LOCKED -> zone_leases FOR UPDATE SKIP LOCKED`, `H-14`),
     * marks `eviction_dispatched_at = NOW()` exactly once, records audit events, and invokes [evictionHandler]
     * outside the DB transaction even if post-commit cache refresh encounters a transient error.
     */
    suspend fun dispatchExpiredLeaseEvictions(
        evictionHandler: ZoneEvictionHandler,
        nowOverride: Instant? = null
    ): List<LeaseEvictionEvent> {
        val claimed = db.dbQuery {
            val jdbc = jdbcConnection()

            // Step 1 (H-14): Non-locking candidate discovery of zones with due evictions
            val candidateZoneIds = ArrayList<UUID>()
            val candidateSql = if (nowOverride != null) {
                """
                SELECT DISTINCT zone_id
                FROM zone_leases
                WHERE revoked_at IS NULL
                  AND eviction_dispatched_at IS NULL
                  AND grace_ends_at <= ?
                LIMIT 64
                """.trimIndent()
            } else {
                """
                SELECT DISTINCT zone_id
                FROM zone_leases
                WHERE revoked_at IS NULL
                  AND eviction_dispatched_at IS NULL
                  AND grace_ends_at <= NOW()
                LIMIT 64
                """.trimIndent()
            }
            jdbc.prepareStatement(candidateSql).use { stmt ->
                if (nowOverride != null) {
                    stmt.setTimestamp(1, Timestamp.from(nowOverride))
                }
                stmt.executeQuery().use { rs ->
                    while (rs.next()) {
                        candidateZoneIds.add(rs.getObject("zone_id", UUID::class.java))
                    }
                }
            }
            if (candidateZoneIds.isEmpty()) return@dbQuery emptyList()

            // Step 2 (H-14): Lock parent zones in canonical order FOR KEY SHARE SKIP LOCKED before child zone_leases
            val lockedZoneIds = ArrayList<UUID>(candidateZoneIds.size)
            val candidateArr = jdbc.createArrayOf("uuid", candidateZoneIds.toTypedArray())
            try {
                jdbc.prepareStatement(
                    "SELECT zone_id FROM zones WHERE zone_id = ANY(?) ORDER BY zone_id FOR KEY SHARE SKIP LOCKED"
                ).use { stmt ->
                    stmt.setArray(1, candidateArr)
                    stmt.executeQuery().use { rs ->
                        while (rs.next()) {
                            lockedZoneIds.add(rs.getObject("zone_id", UUID::class.java))
                        }
                    }
                }
            } finally {
                candidateArr.free()
            }
            if (lockedZoneIds.isEmpty()) return@dbQuery emptyList()

            // Step 3: Lock due leases strictly within the already KEY-SHARE-locked zones
            val events = ArrayList<LeaseEvictionEvent>()
            val lockedArr = jdbc.createArrayOf("uuid", lockedZoneIds.toTypedArray())
            try {
                val querySql = if (nowOverride != null) {
                    """
                    SELECT zl.lease_id, zl.zone_id, z.zone_key, zl.tenant_uuid, zl.lease_type, zl.expires_at, zl.grace_ends_at
                    FROM zone_leases zl
                    JOIN zones z ON z.zone_id = zl.zone_id
                    WHERE zl.zone_id = ANY(?)
                      AND zl.revoked_at IS NULL
                      AND zl.eviction_dispatched_at IS NULL
                      AND zl.grace_ends_at <= ?
                    ORDER BY zl.grace_ends_at ASC, zl.lease_id ASC
                    LIMIT 64
                    FOR UPDATE OF zl SKIP LOCKED
                    """.trimIndent()
                } else {
                    """
                    SELECT zl.lease_id, zl.zone_id, z.zone_key, zl.tenant_uuid, zl.lease_type, zl.expires_at, zl.grace_ends_at
                    FROM zone_leases zl
                    JOIN zones z ON z.zone_id = zl.zone_id
                    WHERE zl.zone_id = ANY(?)
                      AND zl.revoked_at IS NULL
                      AND zl.eviction_dispatched_at IS NULL
                      AND zl.grace_ends_at <= NOW()
                    ORDER BY zl.grace_ends_at ASC, zl.lease_id ASC
                    LIMIT 64
                    FOR UPDATE OF zl SKIP LOCKED
                    """.trimIndent()
                }
                jdbc.prepareStatement(querySql).use { stmt ->
                    stmt.setArray(1, lockedArr)
                    if (nowOverride != null) {
                        stmt.setTimestamp(2, Timestamp.from(nowOverride))
                    }
                    stmt.executeQuery().use { rs ->
                        while (rs.next()) {
                            events.add(
                                LeaseEvictionEvent(
                                    leaseId = rs.getObject("lease_id", UUID::class.java),
                                    zoneId = rs.getObject("zone_id", UUID::class.java),
                                    zoneKey = rs.getString("zone_key"),
                                    tenantUuid = rs.getObject("tenant_uuid", UUID::class.java),
                                    leaseType = LeaseType.valueOf(rs.getString("lease_type")),
                                    expiredAt = rs.getTimestamp("expires_at").toInstant(),
                                    graceEndedAt = rs.getTimestamp("grace_ends_at").toInstant()
                                )
                            )
                        }
                    }
                }
            } finally {
                lockedArr.free()
            }

            for (ev in events) {
                jdbc.prepareStatement(
                    "UPDATE zone_leases SET eviction_dispatched_at = NOW() WHERE lease_id = ?"
                ).use { stmt ->
                    stmt.setObject(1, ev.leaseId)
                    stmt.executeUpdate()
                }
                ZoneSqlSupport.recordAudit(
                    jdbc,
                    ev.zoneId,
                    "LEASE_EVICTION_FINALIZED",
                    null,
                    ev.tenantUuid,
                    """{"leaseId":"${ev.leaseId}","leaseType":"${ev.leaseType.name}"}"""
                )
            }
            events
        }

        if (claimed.isNotEmpty()) {
            // H-14: Decouple evictionHandler dispatch from transient snapshot refresh errors.
            snapshotCache.refreshBestEffort(db)
            for (ev in claimed) {
                try {
                    evictionHandler.onLeaseEvictionFinalized(ev)
                } catch (ex: CancellationException) {
                    throw ex
                } catch (ex: Exception) {
                    ZoneService.logger.error("ZoneEvictionHandler failed for finalized lease {}", ev.leaseId, ex)
                }
            }
        }
        return claimed
    }

    // -------------------------------------------------------------------------
    // Shield Timer Scheduling & Operational State Transitions (INV-ZONE-004)
    // -------------------------------------------------------------------------
}
