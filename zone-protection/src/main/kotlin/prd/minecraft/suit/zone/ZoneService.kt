package prd.minecraft.suit.zone

import org.postgresql.util.PSQLException
import prd.minecraft.suit.database.DatabaseHandle
import prd.minecraft.suit.social.GuildPermission
import java.sql.Connection
import java.sql.Timestamp
import java.sql.Types
import java.time.Duration
import java.time.Instant
import java.util.UUID

/**
 * PostgreSQL SSOT service for `:zone-protection` (`ADR-014` / `ADR-015` / `ADR-016`, `INV-ZONE-001 ~ 005`).
 *
 * Global PostgreSQL lock DAG (extends `:social` with zero lock cycles):
 * 1. `users` (`FOR NO KEY UPDATE`)
 * 2. `guilds` (`ORDER BY guild_id FOR UPDATE`)
 * 3. `zones` (`parent -> child` or `ORDER BY zone_id FOR UPDATE`)
 * 4. Child zone tables (`zone_flags`, `zone_acls`, `zone_leases`, `zone_bans`, `zone_shield_schedules`, `zone_audit_events`)
 */
class ZoneService(
    private val db: DatabaseHandle,
    private val snapshotCache: ZoneSnapshotCache
) {
    // -------------------------------------------------------------------------
    // Zone Creation & Subzone Subdivision (INV-ZONE-005)
    // -------------------------------------------------------------------------

    suspend fun createRootZone(
        actorUuid: UUID?,
        isAdmin: Boolean,
        rawZoneKey: String,
        rawDisplayName: String,
        zoneType: ZoneType,
        dimensionId: String,
        bounds: ZoneBounds,
        ownerGuildId: UUID? = null,
        ownerUserUuid: UUID? = null,
        priority: Int = defaultPriorityFor(zoneType),
        trespassPolicy: TrespassPolicy = defaultTrespassPolicyFor(zoneType),
        trespassGraceSeconds: Int = 10,
        evictionPoint: EvictionPoint? = null
    ): ZoneActionResult<ZoneRecord> {
        if (zoneType == ZoneType.GUILD_SUBZONE) {
            return ZoneActionResult.fail("하위 구역(GUILD_SUBZONE)은 createSubzone을 사용해야 합니다.")
        }
        val zoneKey = rawZoneKey.trim().lowercase()
        val displayName = rawDisplayName.trim()
        validateZoneKey(zoneKey)?.let { return ZoneActionResult.fail(it) }
        validateDisplayName(displayName)?.let { return ZoneActionResult.fail(it) }
        if (dimensionId.isBlank() || dimensionId.length > 128) {
            return ZoneActionResult.fail("유효한 차원 ID가 아닙니다.")
        }
        if (trespassGraceSeconds !in 0..300) {
            return ZoneActionResult.fail("무단 침입 유예 시간은 0~300초 사이여야 합니다.")
        }
        if (zoneType == ZoneType.DIMENSION && bounds !is ZoneBounds.Dimension) {
            return ZoneActionResult.fail("DIMENSION 구역은 Dimension 형상만 사용할 수 있습니다.")
        }
        if (zoneType != ZoneType.DIMENSION && bounds is ZoneBounds.Dimension) {
            return ZoneActionResult.fail("비차원 구역은 유한 3D 경계(AABB_3D/CYLINDER_Y/POLYGON_2D_WITH_Y)가 필요합니다.")
        }
        if (zoneType.isGuildOwned() && ownerGuildId == null) {
            return ZoneActionResult.fail("길드 구역은 소유 길드 ID가 필수입니다.")
        }
        if (!zoneType.isGuildOwned() && !isAdmin) {
            return ZoneActionResult.fail("행정/모선/차원 구역은 관리자만 생성할 수 있습니다.")
        }
        validateBoundsLimits(bounds, isAdmin)?.let { return ZoneActionResult.fail(it) }

        val effectivePriority = if (isAdmin) priority else defaultPriorityFor(zoneType)

        val result = try {
            db.dbQuery {
                val jdbc = connection.connection as Connection
                if (ownerGuildId != null) {
                    val leaderUuid = lockGuildLeader(jdbc, ownerGuildId)
                        ?: return@dbQuery ZoneActionResult.fail("소유 길드가 존재하지 않습니다.")
                    if (!isAdmin && (actorUuid == null || !hasGuildPermission(jdbc, actorUuid, ownerGuildId, leaderUuid, GuildPermission.ZONE_MANAGE))) {
                        return@dbQuery ZoneActionResult.fail("길드 구역 관리(ZONE_MANAGE) 권한이 없습니다.")
                    }
                }

                // Serialize bounded root-zone creation per dimension and forbid 3D overlap across root zones (INV-ZONE-005)
                if (zoneType != ZoneType.DIMENSION) {
                    acquireDimensionRootLock(jdbc, dimensionId)
                    val existingRoots = loadBoundedRootZonesInDimension(jdbc, dimensionId)
                    var hasExplicitMothership = false
                    for (existing in existingRoots) {
                        if (existing.zoneType == ZoneType.MOTHERSHIP) {
                            hasExplicitMothership = true
                        }
                        if (existing.bounds.overlaps(bounds)) {
                            return@dbQuery ZoneActionResult.fail(
                                "새 구역이 기존 루트 구역('${existing.zoneKey}')과 3D 공간에서 겹칩니다 (INV-ZONE-005)."
                            )
                        }
                    }
                    // Guard virtual Mothership fallback when no explicit DB MOTHERSHIP exists yet
                    if (!isAdmin && !hasExplicitMothership) {
                        val virtualMs = snapshotCache.currentVirtualMothership()
                        if (virtualMs != null && virtualMs.enabled && virtualMs.radius > 0.0 && virtualMs.dimensionId == dimensionId) {
                            val virtualBounds = ZoneBounds.CylinderY(
                                centerX = virtualMs.centerX,
                                centerZ = virtualMs.centerZ,
                                radius = virtualMs.radius,
                                minY = -2048,
                                maxY = 2048
                            )
                            if (virtualBounds.overlaps(bounds)) {
                                return@dbQuery ZoneActionResult.fail(
                                    "모선 안전구역(Mothership) 영역과 겹쳐서 길드 구역을 생성할 수 없습니다 (INV-ZONE-005)."
                                )
                            }
                        }
                    }
                }

                val zoneId = UUID.randomUUID()
                insertZoneRow(
                    jdbc = jdbc,
                    zoneId = zoneId,
                    zoneKey = zoneKey,
                    displayName = displayName,
                    zoneType = zoneType,
                    subzoneRole = null,
                    parentZoneId = null,
                    ownerGuildId = ownerGuildId,
                    ownerUserUuid = ownerUserUuid,
                    dimensionId = dimensionId,
                    bounds = bounds,
                    priority = effectivePriority,
                    trespassPolicy = trespassPolicy,
                    trespassGraceSeconds = trespassGraceSeconds,
                    evictionPoint = evictionPoint,
                    createdBy = actorUuid
                )

                // Initialize default Shield Timer schedule for siegeable guild roots (GUILD_SHIP / GUILD_OUTPOST)
                if (zoneType.isSiegeableGuildRoot()) {
                    jdbc.prepareStatement(
                        """
                        INSERT INTO zone_shield_schedules
                            (zone_id, active_day_mask, active_start_minute_utc, active_duration_minutes, war_grace_hours, updated_by, updated_at)
                        VALUES (?, 127, 720, 120, 24, ?, NOW())
                        """.trimIndent()
                    ).use { stmt ->
                        stmt.setObject(1, zoneId)
                        stmt.setObject(2, actorUuid)
                        stmt.executeUpdate()
                    }
                }

                recordAudit(jdbc, zoneId, "ZONE_CREATED", actorUuid, null, """{"zoneKey":"$zoneKey","type":"${zoneType.name}"}""")

                ZoneActionResult.ok(
                    "구역 '$displayName' ($zoneKey)을(를) 생성했습니다.",
                    ZoneRecord(
                        zoneId = zoneId,
                        zoneKey = zoneKey,
                        displayName = displayName,
                        zoneType = zoneType,
                        subzoneRole = null,
                        parentZoneId = null,
                        ownerGuildId = ownerGuildId,
                        ownerUserUuid = ownerUserUuid,
                        dimensionId = dimensionId,
                        bounds = bounds,
                        priority = effectivePriority,
                        operationalState = ZoneOperationalState.SAFE_HARBOR,
                        stateReason = null,
                        stateExpiresAt = null,
                        trespassPolicy = trespassPolicy,
                        trespassGraceSeconds = trespassGraceSeconds,
                        evictionPoint = evictionPoint
                    )
                )
            }
        } catch (ex: Exception) {
            if (isUniqueViolation(ex)) {
                ZoneActionResult.fail("이미 사용 중인 구역 키('$zoneKey')입니다.")
            } else {
                throw ex
            }
        }

        if (result.success) {
            snapshotCache.refreshFromDatabase(db)
        }
        return result
    }

    /**
     * Subdivides a guild root zone into a child [ZoneType.GUILD_SUBZONE] (`ADR-016`, `INV-ZONE-005`).
     * Locks owning guild -> parent zone `FOR UPDATE` to atomically enforce:
     * 1. Actor holds `GuildPermission.ZONE_MANAGE` (or admin override)
     * 2. Child bounds lie 100% inside parent bounds
     * 3. Zero 3D overlap with any existing sibling subzone under the same parent.
     */
    suspend fun createSubzone(
        actorUuid: UUID,
        isAdmin: Boolean,
        parentZoneId: UUID,
        rawZoneKey: String,
        rawDisplayName: String,
        subzoneRole: SubzoneRole,
        bounds: ZoneBounds,
        priority: Int? = null,
        trespassPolicy: TrespassPolicy = TrespassPolicy.EVICT_TO_POINT,
        trespassGraceSeconds: Int = 10,
        evictionPoint: EvictionPoint? = null
    ): ZoneActionResult<ZoneRecord> {
        val zoneKey = rawZoneKey.trim().lowercase()
        val displayName = rawDisplayName.trim()
        validateZoneKey(zoneKey)?.let { return ZoneActionResult.fail(it) }
        validateDisplayName(displayName)?.let { return ZoneActionResult.fail(it) }
        if (bounds is ZoneBounds.Dimension) {
            return ZoneActionResult.fail("하위 구역은 유한 3D 경계가 필요합니다.")
        }
        if (trespassGraceSeconds !in 0..300) {
            return ZoneActionResult.fail("무단 침입 유예 시간은 0~300초 사이여야 합니다.")
        }
        validateBoundsLimits(bounds, isAdmin)?.let { return ZoneActionResult.fail(it) }

        val result = try {
            db.dbQuery {
                val jdbc = connection.connection as Connection
                // Non-locking pre-read to obtain ownerGuildId so we follow global lock order: guilds -> zones
                val preParentGuildId = jdbc.prepareStatement(
                    "SELECT owner_guild_id FROM zones WHERE zone_id = ?"
                ).use { stmt ->
                    stmt.setObject(1, parentZoneId)
                    stmt.executeQuery().use { rs ->
                        if (rs.next()) rs.getObject("owner_guild_id", UUID::class.java) else null
                    }
                }
                val leaderUuid = if (preParentGuildId != null) lockGuildLeader(jdbc, preParentGuildId) else null

                val parent = lockZoneForUpdate(jdbc, parentZoneId)
                    ?: return@dbQuery ZoneActionResult.fail("부모 구역이 존재하지 않습니다.")
                if (parent.zoneType == ZoneType.GUILD_SUBZONE) {
                    return@dbQuery ZoneActionResult.fail("하위 구역 아래에 중첩 하위 구역을 생성할 수 없습니다.")
                }
                val ownerGuildId = parent.ownerGuildId
                    ?: return@dbQuery ZoneActionResult.fail("길드 소유 부모 구역에서만 자치 하위 구역을 분할할 수 있습니다.")

                if (!isAdmin && (leaderUuid == null || !hasGuildPermission(jdbc, actorUuid, ownerGuildId, leaderUuid, GuildPermission.ZONE_MANAGE))) {
                    return@dbQuery ZoneActionResult.fail("길드 구역 관리(ZONE_MANAGE) 권한이 없습니다.")
                }

                if (!parent.bounds.fullyContains(bounds)) {
                    return@dbQuery ZoneActionResult.fail("하위 구역 경계가 부모 구역 경계 내부에 완전히 포함되어야 합니다 (INV-ZONE-005).")
                }

                val siblings = loadChildZones(jdbc, parentZoneId)
                for (sibling in siblings) {
                    if (sibling.bounds.overlaps(bounds)) {
                        return@dbQuery ZoneActionResult.fail(
                            "하위 구역이 기존 형제 구역('${sibling.zoneKey}')과 3D 공간에서 겹칩니다 (INV-ZONE-005)."
                        )
                    }
                }

                val effectivePriority = if (isAdmin) (priority ?: (parent.priority + 50)) else (parent.priority + 50)
                val effectiveEvict = evictionPoint ?: parent.evictionPoint
                val zoneId = UUID.randomUUID()

                insertZoneRow(
                    jdbc = jdbc,
                    zoneId = zoneId,
                    zoneKey = zoneKey,
                    displayName = displayName,
                    zoneType = ZoneType.GUILD_SUBZONE,
                    subzoneRole = subzoneRole,
                    parentZoneId = parentZoneId,
                    ownerGuildId = ownerGuildId,
                    ownerUserUuid = null,
                    dimensionId = parent.dimensionId,
                    bounds = bounds,
                    priority = effectivePriority,
                    trespassPolicy = trespassPolicy,
                    trespassGraceSeconds = trespassGraceSeconds,
                    evictionPoint = effectiveEvict,
                    createdBy = actorUuid
                )

                recordAudit(
                    jdbc,
                    zoneId,
                    "SUBZONE_CREATED",
                    actorUuid,
                    null,
                    """{"parentZoneId":"$parentZoneId","zoneKey":"$zoneKey","role":"${subzoneRole.name}"}"""
                )

                ZoneActionResult.ok(
                    "하위 구역 '$displayName' ($zoneKey, ${subzoneRole.name})을(를) 생성했습니다.",
                    ZoneRecord(
                        zoneId = zoneId,
                        zoneKey = zoneKey,
                        displayName = displayName,
                        zoneType = ZoneType.GUILD_SUBZONE,
                        subzoneRole = subzoneRole,
                        parentZoneId = parentZoneId,
                        ownerGuildId = ownerGuildId,
                        ownerUserUuid = null,
                        dimensionId = parent.dimensionId,
                        bounds = bounds,
                        priority = effectivePriority,
                        operationalState = ZoneOperationalState.SAFE_HARBOR,
                        stateReason = null,
                        stateExpiresAt = null,
                        trespassPolicy = trespassPolicy,
                        trespassGraceSeconds = trespassGraceSeconds,
                        evictionPoint = effectiveEvict
                    )
                )
            }
        } catch (ex: Exception) {
            if (isUniqueViolation(ex)) {
                ZoneActionResult.fail("이미 사용 중인 구역 키('$zoneKey')입니다.")
            } else {
                throw ex
            }
        }

        if (result.success) {
            snapshotCache.refreshFromDatabase(db)
        }
        return result
    }

    suspend fun deleteZone(actorUuid: UUID, isAdmin: Boolean, zoneId: UUID): ZoneActionResult<Unit> {
        val result: ZoneActionResult<Unit> = db.dbQuery {
            val jdbc = connection.connection as Connection
            val preGuildId = findZoneOwnerGuildId(jdbc, zoneId)
            val leaderUuid = if (preGuildId != null) lockGuildLeader(jdbc, preGuildId) else null
            val zone = lockZoneForUpdate(jdbc, zoneId)
                ?: return@dbQuery ZoneActionResult.fail("존재하지 않는 구역입니다.")

            if (!canManageZone(jdbc, actorUuid, isAdmin, zone, leaderUuid)) {
                return@dbQuery ZoneActionResult.fail("이 구역을 삭제할 권한이 없습니다.")
            }
            if (hasActiveOrGraceLease(jdbc, zoneId)) {
                return@dbQuery ZoneActionResult.fail("활성 또는 반출 유예 중인 임대가 남아 있는 구역은 삭제할 수 없습니다.")
            }

            jdbc.prepareStatement("DELETE FROM zones WHERE zone_id = ?").use { stmt ->
                stmt.setObject(1, zoneId)
                stmt.executeUpdate()
            }
            recordAudit(jdbc, null, "ZONE_DELETED", actorUuid, null, """{"zoneId":"$zoneId","zoneKey":"${zone.zoneKey}"}""")
            ZoneActionResult.ok("구역 '${zone.zoneKey}'을(를) 삭제했습니다.")
        }
        if (result.success) {
            snapshotCache.refreshFromDatabase(db)
        }
        return result
    }

    // -------------------------------------------------------------------------
    // Flags, ACLs & Checkpoint Bans
    // -------------------------------------------------------------------------

    suspend fun setFlag(
        actorUuid: UUID,
        isAdmin: Boolean,
        zoneId: UUID,
        flag: ZoneFlag,
        value: FlagValue
    ): ZoneActionResult<Unit> {
        val result: ZoneActionResult<Unit> = db.dbQuery {
            val jdbc = connection.connection as Connection
            val preGuildId = findZoneOwnerGuildId(jdbc, zoneId)
            val leaderUuid = if (preGuildId != null) lockGuildLeader(jdbc, preGuildId) else null
            val zone = lockZoneForUpdate(jdbc, zoneId)
                ?: return@dbQuery ZoneActionResult.fail("존재하지 않는 구역입니다.")
            if (!canManageZone(jdbc, actorUuid, isAdmin, zone, leaderUuid)) {
                return@dbQuery ZoneActionResult.fail("구역 플래그를 변경할 권한이 없습니다.")
            }

            if (value == FlagValue.INHERIT) {
                jdbc.prepareStatement("DELETE FROM zone_flags WHERE zone_id = ? AND flag_name = ?").use { stmt ->
                    stmt.setObject(1, zoneId)
                    stmt.setString(2, flag.name)
                    stmt.executeUpdate()
                }
            } else {
                jdbc.prepareStatement(
                    """
                    INSERT INTO zone_flags (zone_id, flag_name, flag_value, updated_at)
                    VALUES (?, ?, ?, NOW())
                    ON CONFLICT (zone_id, flag_name) DO UPDATE
                        SET flag_value = EXCLUDED.flag_value,
                            updated_at = NOW()
                    """.trimIndent()
                ).use { stmt ->
                    stmt.setObject(1, zoneId)
                    stmt.setString(2, flag.name)
                    stmt.setString(3, value.name)
                    stmt.executeUpdate()
                }
            }
            ZoneActionResult.ok("구역 '${zone.zoneKey}'의 ${flag.name} 플래그를 ${value.name}(으)로 설정했습니다.")
        }
        if (result.success) {
            snapshotCache.refreshFromDatabase(db)
        }
        return result
    }

    suspend fun setAcl(
        actorUuid: UUID,
        isAdmin: Boolean,
        zoneId: UUID,
        subjectType: ZoneAclSubjectType,
        subjectId: UUID?,
        subjectSubId: UUID?,
        permissionsMask: Long,
        effect: AclEffect = AclEffect.ALLOW
    ): ZoneActionResult<ZoneAclRecord> {
        if (!ZonePermission.isValidMask(permissionsMask) || permissionsMask == 0L) {
            return ZoneActionResult.fail("유효한 구역 권한 비트마스크를 지정해야 합니다.")
        }
        when (subjectType) {
            ZoneAclSubjectType.EVERYONE -> if (subjectId != null || subjectSubId != null) {
                return ZoneActionResult.fail("EVERYONE ACL에는 subjectId가 필요하지 않습니다.")
            }
            ZoneAclSubjectType.GUILD_ROLE -> if (subjectId == null || subjectSubId == null) {
                return ZoneActionResult.fail("GUILD_ROLE ACL에는 길드 ID와 역할 ID가 모두 필요합니다.")
            }
            else -> if (subjectId == null || subjectSubId != null) {
                return ZoneActionResult.fail("${subjectType.name} ACL에는 subjectId가 필요합니다.")
            }
        }

        val result = db.dbQuery {
            val jdbc = connection.connection as Connection
            val preGuildId = findZoneOwnerGuildId(jdbc, zoneId)
            val leaderUuid = if (preGuildId != null) lockGuildLeader(jdbc, preGuildId) else null
            val zone = lockZoneForUpdate(jdbc, zoneId)
                ?: return@dbQuery ZoneActionResult.fail("존재하지 않는 구역입니다.")
            if (!canManageZone(jdbc, actorUuid, isAdmin, zone, leaderUuid)) {
                return@dbQuery ZoneActionResult.fail("구역 ACL을 관리할 권한이 없습니다.")
            }

            val aclId = UUID.randomUUID()
            val savedId = jdbc.prepareStatement(
                """
                INSERT INTO zone_acls (acl_id, zone_id, subject_type, subject_id, subject_sub_id, permissions_mask, effect, created_by, created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, NOW())
                ON CONFLICT (zone_id, subject_type, subject_id, subject_sub_id, effect) DO UPDATE
                    SET permissions_mask = EXCLUDED.permissions_mask
                RETURNING acl_id
                """.trimIndent()
            ).use { stmt ->
                stmt.setObject(1, aclId)
                stmt.setObject(2, zoneId)
                stmt.setString(3, subjectType.name)
                stmt.setObject(4, subjectId)
                stmt.setObject(5, subjectSubId)
                stmt.setLong(6, permissionsMask)
                stmt.setString(7, effect.name)
                stmt.setObject(8, actorUuid)
                stmt.executeQuery().use { rs ->
                    rs.next()
                    rs.getObject("acl_id", UUID::class.java)
                }
            }
            ZoneActionResult.ok(
                "구역 ACL을 저장했습니다.",
                ZoneAclRecord(savedId, zoneId, subjectType, subjectId, subjectSubId, permissionsMask, effect)
            )
        }
        if (result.success) {
            snapshotCache.refreshFromDatabase(db)
        }
        return result
    }

    suspend fun banPlayer(
        actorUuid: UUID,
        isAdmin: Boolean,
        zoneId: UUID,
        targetUserUuid: UUID,
        reason: String,
        duration: Duration? = null
    ): ZoneActionResult<Unit> {
        if (duration != null && (duration < MIN_DURATION || duration > MAX_BAN_DURATION)) {
            return ZoneActionResult.fail("추방 기간은 1초 이상 ${MAX_BAN_DURATION.toDays()}일 이하여야 합니다.")
        }
        val cleanReason = reason.trim().take(160)
        val result: ZoneActionResult<Unit> = db.dbQuery {
            val jdbc = connection.connection as Connection
            if (!lockUser(jdbc, targetUserUuid)) {
                return@dbQuery ZoneActionResult.fail("대상 플레이어 계정을 찾을 수 없습니다.")
            }
            val preGuildId = findZoneOwnerGuildId(jdbc, zoneId)
            val leaderUuid = if (preGuildId != null) lockGuildLeader(jdbc, preGuildId) else null
            val zone = lockZoneForUpdate(jdbc, zoneId)
                ?: return@dbQuery ZoneActionResult.fail("존재하지 않는 구역입니다.")
            if (!canManageZone(jdbc, actorUuid, isAdmin, zone, leaderUuid)) {
                return@dbQuery ZoneActionResult.fail("구역 출입 금지를 설정할 권한이 없습니다.")
            }
            if (leaderUuid == targetUserUuid && !isAdmin) {
                return@dbQuery ZoneActionResult.fail("길드장은 자신의 길드 구역에서 추방할 수 없습니다.")
            }

            if (duration == null) {
                jdbc.prepareStatement(
                    """
                    INSERT INTO zone_bans (zone_id, banned_user_uuid, banned_by, reason, created_at, expires_at)
                    VALUES (?, ?, ?, ?, NOW(), NULL)
                    ON CONFLICT (zone_id, banned_user_uuid) DO UPDATE
                        SET banned_by = EXCLUDED.banned_by,
                            reason = EXCLUDED.reason,
                            created_at = NOW(),
                            expires_at = NULL
                    """.trimIndent()
                ).use { stmt ->
                    stmt.setObject(1, zoneId)
                    stmt.setObject(2, targetUserUuid)
                    stmt.setObject(3, actorUuid)
                    stmt.setString(4, cleanReason)
                    stmt.executeUpdate()
                }
            } else {
                jdbc.prepareStatement(
                    """
                    INSERT INTO zone_bans (zone_id, banned_user_uuid, banned_by, reason, created_at, expires_at)
                    VALUES (?, ?, ?, ?, NOW(), NOW() + (? * INTERVAL '1 millisecond'))
                    ON CONFLICT (zone_id, banned_user_uuid) DO UPDATE
                        SET banned_by = EXCLUDED.banned_by,
                            reason = EXCLUDED.reason,
                            created_at = NOW(),
                            expires_at = EXCLUDED.expires_at
                    """.trimIndent()
                ).use { stmt ->
                    stmt.setObject(1, zoneId)
                    stmt.setObject(2, targetUserUuid)
                    stmt.setObject(3, actorUuid)
                    stmt.setString(4, cleanReason)
                    stmt.setLong(5, duration.toMillis())
                    stmt.executeUpdate()
                }
            }
            recordAudit(jdbc, zoneId, "ZONE_BAN", actorUuid, targetUserUuid, """{"reason":"${escapeJson(cleanReason)}"}""")
            ZoneActionResult.ok("플레이어를 구역 '${zone.zoneKey}'에서 출입 금지했습니다.")
        }
        if (result.success) {
            snapshotCache.refreshFromDatabase(db)
        }
        return result
    }

    suspend fun unbanPlayer(actorUuid: UUID, isAdmin: Boolean, zoneId: UUID, targetUserUuid: UUID): ZoneActionResult<Unit> {
        val result: ZoneActionResult<Unit> = db.dbQuery {
            val jdbc = connection.connection as Connection
            val preGuildId = findZoneOwnerGuildId(jdbc, zoneId)
            val leaderUuid = if (preGuildId != null) lockGuildLeader(jdbc, preGuildId) else null
            val zone = lockZoneForUpdate(jdbc, zoneId)
                ?: return@dbQuery ZoneActionResult.fail("존재하지 않는 구역입니다.")
            if (!canManageZone(jdbc, actorUuid, isAdmin, zone, leaderUuid)) {
                return@dbQuery ZoneActionResult.fail("구역 출입 금지를 해제할 권한이 없습니다.")
            }
            val deleted = jdbc.prepareStatement(
                "DELETE FROM zone_bans WHERE zone_id = ? AND banned_user_uuid = ?"
            ).use { stmt ->
                stmt.setObject(1, zoneId)
                stmt.setObject(2, targetUserUuid)
                stmt.executeUpdate()
            }
            if (deleted == 0) {
                ZoneActionResult.fail("해당 플레이어는 출입 금지 목록에 없습니다.")
            } else {
                ZoneActionResult.ok("구역 출입 금지를 해제했습니다.")
            }
        }
        if (result.success) {
            snapshotCache.refreshFromDatabase(db)
        }
        return result
    }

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
        graceDuration: Duration = if (leaseType.isExclusiveSubzoneLease()) DEFAULT_EVICTION_GRACE else Duration.ZERO,
        permissionsMask: Long = defaultLeaseMask(leaseType)
    ): ZoneActionResult<ZoneLeaseRecord> {
        if (duration < MIN_DURATION || duration > MAX_LEASE_DURATION) {
            return ZoneActionResult.fail("임대/승선권 기간은 1초 이상 ${MAX_LEASE_DURATION.toDays()}일 이하여야 합니다.")
        }
        if (graceDuration.isNegative || graceDuration > MAX_GRACE_DURATION) {
            return ZoneActionResult.fail("반출 유예 기간은 0초 이상 ${MAX_GRACE_DURATION.toHours()}시간 이하여야 합니다.")
        }
        if (!ZonePermission.isValidMask(permissionsMask) || permissionsMask == 0L) {
            return ZoneActionResult.fail("유효한 임대 권한 비트마스크가 아닙니다.")
        }

        val result = db.dbQuery {
            val jdbc = connection.connection as Connection
            // Global lock order: users (FOR NO KEY UPDATE) -> guilds (FOR UPDATE) -> zones (FOR UPDATE)
            if (!lockUser(jdbc, tenantUuid)) {
                return@dbQuery ZoneActionResult.fail("세입자 플레이어 계정을 찾을 수 없습니다.")
            }
            val preGuildId = findZoneOwnerGuildId(jdbc, zoneId)
            val leaderUuid = if (preGuildId != null) lockGuildLeader(jdbc, preGuildId) else null
            val zone = lockZoneForUpdate(jdbc, zoneId)
                ?: return@dbQuery ZoneActionResult.fail("존재하지 않는 구역입니다.")
            if (!canManageZone(jdbc, actorUuid, isAdmin, zone, leaderUuid)) {
                return@dbQuery ZoneActionResult.fail("임대권/승선권을 발급할 권한이 없습니다.")
            }
            if (leaseType.isExclusiveSubzoneLease() && zone.zoneType != ZoneType.GUILD_SUBZONE) {
                return@dbQuery ZoneActionResult.fail("객실/도크 단독 임대는 하위 구역(GUILD_SUBZONE)에만 발급할 수 있습니다.")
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

            recordAudit(jdbc, zoneId, "LEASE_GRANTED", actorUuid, tenantUuid, """{"leaseId":"$leaseId","type":"${leaseType.name}"}""")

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
            snapshotCache.refreshFromDatabase(db)
        }
        return result
    }

    suspend fun revokeLease(actorUuid: UUID, isAdmin: Boolean, leaseId: UUID): ZoneActionResult<Unit> {
        val result: ZoneActionResult<Unit> = db.dbQuery {
            val jdbc = connection.connection as Connection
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
            val preGuildId = findZoneOwnerGuildId(jdbc, zoneId)
            val leaderUuid = if (preGuildId != null) lockGuildLeader(jdbc, preGuildId) else null
            val zone = lockZoneForUpdate(jdbc, zoneId)
                ?: return@dbQuery ZoneActionResult.fail("구역이 존재하지 않습니다.")

            val isTenant = actorUuid == tenantUuid
            if (!isTenant && !canManageZone(jdbc, actorUuid, isAdmin, zone, leaderUuid)) {
                return@dbQuery ZoneActionResult.fail("임대권을 해지할 권한이 없습니다.")
            }

            val updated = jdbc.prepareStatement(
                "UPDATE zone_leases SET revoked_at = NOW() WHERE lease_id = ? AND revoked_at IS NULL"
            ).use { stmt ->
                stmt.setObject(1, leaseId)
                stmt.executeUpdate()
            }
            if (updated == 0) {
                ZoneActionResult.fail("이미 해지된 임대권입니다.")
            } else {
                recordAudit(jdbc, zoneId, "LEASE_REVOKED", actorUuid, tenantUuid, """{"leaseId":"$leaseId"}""")
                ZoneActionResult.ok("임대권을 해지했습니다.")
            }
        }
        if (result.success) {
            snapshotCache.refreshFromDatabase(db)
        }
        return result
    }

    /**
     * Atomically claims leases whose [LeasePhase.EVICTION_GRACE] window has elapsed (`grace_ends_at <= NOW()`)
     * using `FOR UPDATE SKIP LOCKED`, marks `eviction_dispatched_at = NOW()` exactly once, records audit events,
     * and invokes [evictionHandler] SPI outside the DB transaction.
     */
    suspend fun dispatchExpiredLeaseEvictions(
        evictionHandler: ZoneEvictionHandler,
        nowOverride: Instant? = null
    ): List<LeaseEvictionEvent> {
        val claimed = db.dbQuery {
            val jdbc = connection.connection as Connection
            val events = ArrayList<LeaseEvictionEvent>()
            val querySql = if (nowOverride != null) {
                """
                SELECT zl.lease_id, zl.zone_id, z.zone_key, zl.tenant_uuid, zl.lease_type, zl.expires_at, zl.grace_ends_at
                FROM zone_leases zl
                JOIN zones z ON z.zone_id = zl.zone_id
                WHERE zl.revoked_at IS NULL
                  AND zl.eviction_dispatched_at IS NULL
                  AND zl.grace_ends_at <= ?
                ORDER BY zl.grace_ends_at ASC
                LIMIT 64
                FOR UPDATE OF zl SKIP LOCKED
                """.trimIndent()
            } else {
                """
                SELECT zl.lease_id, zl.zone_id, z.zone_key, zl.tenant_uuid, zl.lease_type, zl.expires_at, zl.grace_ends_at
                FROM zone_leases zl
                JOIN zones z ON z.zone_id = zl.zone_id
                WHERE zl.revoked_at IS NULL
                  AND zl.eviction_dispatched_at IS NULL
                  AND zl.grace_ends_at <= NOW()
                ORDER BY zl.grace_ends_at ASC
                LIMIT 64
                FOR UPDATE OF zl SKIP LOCKED
                """.trimIndent()
            }
            jdbc.prepareStatement(querySql).use { stmt ->
                if (nowOverride != null) {
                    stmt.setTimestamp(1, Timestamp.from(nowOverride))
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

            for (ev in events) {
                jdbc.prepareStatement(
                    "UPDATE zone_leases SET eviction_dispatched_at = NOW() WHERE lease_id = ?"
                ).use { stmt ->
                    stmt.setObject(1, ev.leaseId)
                    stmt.executeUpdate()
                }
                recordAudit(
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
            snapshotCache.refreshFromDatabase(db)
            for (ev in claimed) {
                evictionHandler.onLeaseEvictionFinalized(ev)
            }
        }
        return claimed
    }

    // -------------------------------------------------------------------------
    // Shield Timer Scheduling & Operational State Transitions (INV-ZONE-004)
    // -------------------------------------------------------------------------

    /**
     * Schedules a Shield Timer vulnerability window update with a mandatory 48-hour maturation delay (`ADR-016`).
     * Strictly rejected if the owning guild currently has any active `WAR` diplomacy (anti-Timer-Dodge).
     */
    suspend fun scheduleShieldWindow(
        actorUuid: UUID,
        isAdmin: Boolean,
        zoneId: UUID,
        dayMask: Int,
        startMinuteUtc: Int,
        durationMinutes: Int
    ): ZoneActionResult<ZoneShieldScheduleRecord> {
        if (dayMask !in 1..ZoneShieldEvaluator.ALL_DAYS_MASK) {
            return ZoneActionResult.fail("요일 마스크는 1~127 사이여야 합니다.")
        }
        if (startMinuteUtc !in 0..1439) {
            return ZoneActionResult.fail("시작 시각(UTC 분)은 0~1439 사이여야 합니다.")
        }
        if (durationMinutes !in ZoneShieldEvaluator.MIN_DURATION_MINUTES..ZoneShieldEvaluator.MAX_DURATION_MINUTES) {
            return ZoneActionResult.fail("취약 시간대 지속 시간은 ${ZoneShieldEvaluator.MIN_DURATION_MINUTES}~${ZoneShieldEvaluator.MAX_DURATION_MINUTES}분이어야 합니다.")
        }

        val result = db.dbQuery {
            val jdbc = connection.connection as Connection
            val preGuildId = findZoneOwnerGuildId(jdbc, zoneId)
            val leaderUuid = if (preGuildId != null) lockGuildLeader(jdbc, preGuildId) else null
            val zone = lockZoneForUpdate(jdbc, zoneId)
                ?: return@dbQuery ZoneActionResult.fail("존재하지 않는 구역입니다.")
            if (!zone.zoneType.isSiegeableGuildRoot() || zone.ownerGuildId == null) {
                return@dbQuery ZoneActionResult.fail("방어막 취약 시간대는 길드 함선/행성 거점에만 설정할 수 있습니다.")
            }
            if (!canManageZone(jdbc, actorUuid, isAdmin, zone, leaderUuid)) {
                return@dbQuery ZoneActionResult.fail("방어막 시간대를 변경할 권한(ZONE_MANAGE)이 없습니다.")
            }

            // Anti-Timer-Dodge: forbid changing Shield Timer while guild has any active WAR
            if (!isAdmin && hasAnyActiveWar(jdbc, zone.ownerGuildId)) {
                return@dbQuery ZoneActionResult.fail("전쟁(WAR) 진행 중에는 방어막 취약 시간대를 변경할 수 없습니다 (INV-ZONE-004).")
            }

            val updated = jdbc.prepareStatement(
                """
                INSERT INTO zone_shield_schedules
                    (zone_id, active_day_mask, active_start_minute_utc, active_duration_minutes,
                     pending_day_mask, pending_start_minute_utc, pending_duration_minutes, pending_effective_at,
                     war_grace_hours, updated_by, updated_at)
                VALUES (?, 127, 720, 120, ?, ?, ?, NOW() + INTERVAL '48 hours', 24, ?, NOW())
                ON CONFLICT (zone_id) DO UPDATE
                    SET pending_day_mask = EXCLUDED.pending_day_mask,
                        pending_start_minute_utc = EXCLUDED.pending_start_minute_utc,
                        pending_duration_minutes = EXCLUDED.pending_duration_minutes,
                        pending_effective_at = NOW() + INTERVAL '48 hours',
                        updated_by = EXCLUDED.updated_by,
                        updated_at = NOW()
                RETURNING active_day_mask, active_start_minute_utc, active_duration_minutes,
                          pending_day_mask, pending_start_minute_utc, pending_duration_minutes, pending_effective_at, war_grace_hours
                """.trimIndent()
            ).use { stmt ->
                stmt.setObject(1, zoneId)
                stmt.setInt(2, dayMask)
                stmt.setInt(3, startMinuteUtc)
                stmt.setInt(4, durationMinutes)
                stmt.setObject(5, actorUuid)
                stmt.executeQuery().use { rs ->
                    rs.next()
                    ZoneShieldScheduleRecord(
                        zoneId = zoneId,
                        activeDayMask = rs.getInt("active_day_mask"),
                        activeStartMinuteUtc = rs.getInt("active_start_minute_utc"),
                        activeDurationMinutes = rs.getInt("active_duration_minutes"),
                        pendingDayMask = rs.getInt("pending_day_mask"),
                        pendingStartMinuteUtc = rs.getInt("pending_start_minute_utc"),
                        pendingDurationMinutes = rs.getInt("pending_duration_minutes"),
                        pendingEffectiveAt = rs.getTimestamp("pending_effective_at").toInstant(),
                        warGraceHours = rs.getInt("war_grace_hours")
                    )
                }
            }
            recordAudit(jdbc, zoneId, "SHIELD_SCHEDULE_PENDING", actorUuid, null, """{"dayMask":$dayMask,"startMin":$startMinuteUtc,"durationMin":$durationMinutes}""")
            ZoneActionResult.ok("방어막 취약 시간대 변경이 예약되었습니다 (48시간 후 자동 발효).", updated)
        }
        if (result.success) {
            snapshotCache.refreshFromDatabase(db)
        }
        return result
    }

    /**
     * Transitions a zone's [ZoneOperationalState] while strictly enforcing `INV-ZONE-004`:
     * - For `GUILD_SHIP`/`GUILD_OUTPOST`, entering [ZoneOperationalState.BREACHED] is ONLY permitted via:
     *   1. `ZoneStateReason.DUEL` (explicit stake duel), OR
     *   2. `ZoneStateReason.WAR_SHIELD_TIMER` verified in PostgreSQL against `guild_diplomacy` (`WAR` past `war_grace_hours`)
     *      AND `zone_shield_schedules` (current UTC time inside active vulnerability window), OR
     *   3. `ZoneStateReason.ADMIN_OVERRIDE` with `isAdmin = true`.
     */
    suspend fun transitionOperationalState(
        actorUuid: UUID?,
        isAdmin: Boolean,
        zoneId: UUID,
        targetState: ZoneOperationalState,
        reason: ZoneStateReason,
        duration: Duration? = null,
        evaluationNow: Instant? = null
    ): ZoneActionResult<ZoneOperationalState> {
        if (duration != null && (duration < MIN_DURATION || duration > MAX_STATE_DURATION)) {
            return ZoneActionResult.fail("상태 지속 시간이 유효하지 않습니다.")
        }
        val result = db.dbQuery {
            val jdbc = connection.connection as Connection
            val preGuildId = findZoneOwnerGuildId(jdbc, zoneId)
            val leaderUuid = if (preGuildId != null) lockGuildLeader(jdbc, preGuildId) else null
            val zone = lockZoneForUpdate(jdbc, zoneId)
                ?: return@dbQuery ZoneActionResult.fail("존재하지 않는 구역입니다.")

            val now = evaluationNow ?: fetchDbNow(jdbc)
            val currentEffectiveState = if (zone.stateExpiresAt != null && !now.isBefore(zone.stateExpiresAt)) {
                ZoneOperationalState.SAFE_HARBOR
            } else {
                zone.operationalState
            }

            // Prevent defenders from canceling an active BREACHED or DUEL_COMBAT state early via MANUAL override (INV-ZONE-004)
            if ((currentEffectiveState == ZoneOperationalState.BREACHED || currentEffectiveState == ZoneOperationalState.DUEL_COMBAT) &&
                targetState != currentEffectiveState &&
                !(isAdmin && reason == ZoneStateReason.ADMIN_OVERRIDE)
            ) {
                val warAlreadyEnded = currentEffectiveState == ZoneOperationalState.BREACHED &&
                    zone.stateReason == ZoneStateReason.WAR_SHIELD_TIMER &&
                    zone.ownerGuildId != null &&
                    !hasAnyActiveWar(jdbc, zone.ownerGuildId)
                if (!warAlreadyEnded) {
                    return@dbQuery ZoneActionResult.fail(
                        "진행 중인 ${currentEffectiveState.name} 상태는 종료 시각 이전에 수동으로 해제할 수 없습니다 (INV-ZONE-004)."
                    )
                }
            }

            var effectiveDuration: Duration? = duration

            if (targetState == ZoneOperationalState.BREACHED && zone.zoneType.isSiegeableGuildRoot()) {
                when (reason) {
                    ZoneStateReason.ADMIN_OVERRIDE -> {
                        if (!isAdmin) return@dbQuery ZoneActionResult.fail("관리자만 ADMIN_OVERRIDE를 사용할 수 있습니다.")
                    }
                    ZoneStateReason.DUEL -> {
                        if (!isAdmin && (actorUuid == null || !canManageZone(jdbc, actorUuid, false, zone, leaderUuid))) {
                            return@dbQuery ZoneActionResult.fail("결투 상태 전환 권한이 없습니다.")
                        }
                        effectiveDuration = duration ?: DEFAULT_DUEL_DURATION
                    }
                    ZoneStateReason.WAR_SHIELD_TIMER -> {
                        val ownerGuildId = zone.ownerGuildId
                            ?: return@dbQuery ZoneActionResult.fail("길드 소유 구역이 아닙니다.")
                        val schedule = loadShieldSchedule(jdbc, zoneId)
                            ?: return@dbQuery ZoneActionResult.fail("방어막 취약 시간대 스케줄이 설정되지 않았습니다.")
                        val relevantWarUpdatedAt = if (isAdmin) {
                            findOldestActiveWarUpdatedAt(jdbc, ownerGuildId)
                                ?: return@dbQuery ZoneActionResult.fail("활성 전쟁(WAR)이 없어 BREACHED로 전환할 수 없습니다 (INV-ZONE-004).")
                        } else {
                            val caller = actorUuid
                                ?: return@dbQuery ZoneActionResult.fail("전쟁 공성 전환에는 인증된 공격측 길드원 신원이 필요합니다.")
                            findActiveWarUpdatedAtForActor(jdbc, caller, ownerGuildId)
                                ?: return@dbQuery ZoneActionResult.fail("대상 길드와 활성 전쟁(WAR) 중인 적대 길드원만 BREACHED 공성을 개시할 수 있습니다 (INV-ZONE-004).")
                        }
                        if (!ZoneShieldEvaluator.isWarPastGrace(relevantWarUpdatedAt, schedule.warGraceHours, now)) {
                            return@dbQuery ZoneActionResult.fail("전쟁 유예 시간(${schedule.warGraceHours}시간)이 아직 종료되지 않았습니다 (INV-ZONE-004).")
                        }
                        val remainingWindow = ZoneShieldEvaluator.remainingVulnerabilityDuration(schedule, now)
                            ?: return@dbQuery ZoneActionResult.fail("현재 시각은 방어측 방어막 취약 시간대(Shield Timer)가 아닙니다 (INV-ZONE-004).")
                        // Strictly bound BREACHED duration to the remaining Shield Timer window (never permanent NULL!)
                        effectiveDuration = if (duration == null) {
                            remainingWindow
                        } else if (duration > remainingWindow) {
                            remainingWindow
                        } else {
                            duration
                        }
                    }
                    ZoneStateReason.MANUAL -> {
                        return@dbQuery ZoneActionResult.fail("길드 함선/거점은 수동으로 BREACHED 전환할 수 없습니다 (INV-ZONE-004).")
                    }
                }
            } else {
                if (!isAdmin && (actorUuid == null || !canManageZone(jdbc, actorUuid, false, zone, leaderUuid))) {
                    return@dbQuery ZoneActionResult.fail("구역 운용 상태를 변경할 권한이 없습니다.")
                }
                if (targetState == ZoneOperationalState.DUEL_COMBAT && effectiveDuration == null && !isAdmin) {
                    effectiveDuration = DEFAULT_DUEL_DURATION
                }
            }

            if (effectiveDuration == null) {
                jdbc.prepareStatement(
                    """
                    UPDATE zones
                    SET operational_state = ?, state_reason = ?, state_expires_at = NULL, updated_at = NOW()
                    WHERE zone_id = ?
                    """.trimIndent()
                ).use { stmt ->
                    stmt.setString(1, targetState.name)
                    stmt.setString(2, reason.name)
                    stmt.setObject(3, zoneId)
                    stmt.executeUpdate()
                }
            } else if (evaluationNow != null) {
                jdbc.prepareStatement(
                    """
                    UPDATE zones
                    SET operational_state = ?, state_reason = ?, state_expires_at = ?, updated_at = NOW()
                    WHERE zone_id = ?
                    """.trimIndent()
                ).use { stmt ->
                    stmt.setString(1, targetState.name)
                    stmt.setString(2, reason.name)
                    stmt.setTimestamp(3, Timestamp.from(evaluationNow.plus(effectiveDuration)))
                    stmt.setObject(4, zoneId)
                    stmt.executeUpdate()
                }
            } else {
                jdbc.prepareStatement(
                    """
                    UPDATE zones
                    SET operational_state = ?, state_reason = ?, state_expires_at = NOW() + (? * INTERVAL '1 millisecond'), updated_at = NOW()
                    WHERE zone_id = ?
                    """.trimIndent()
                ).use { stmt ->
                    stmt.setString(1, targetState.name)
                    stmt.setString(2, reason.name)
                    stmt.setLong(3, effectiveDuration.toMillis())
                    stmt.setObject(4, zoneId)
                    stmt.executeUpdate()
                }
            }

            recordAudit(jdbc, zoneId, "STATE_CHANGED", actorUuid, null, """{"state":"${targetState.name}","reason":"${reason.name}"}""")
            ZoneActionResult.ok("구역 '${zone.zoneKey}'의 상태를 ${targetState.name}(으)로 전환했습니다.", targetState)
        }
        if (result.success) {
            snapshotCache.refreshFromDatabase(db)
        }
        return result
    }

    // -------------------------------------------------------------------------
    // Internal JDBC Helpers
    // -------------------------------------------------------------------------

    private fun validateZoneKey(key: String): String? {
        if (key.length !in 2..64 || !ZONE_KEY_REGEX.matches(key)) {
            return "구역 키는 소문자 영문/숫자/점/밑줄/하이픈 2~64자여야 합니다."
        }
        return null
    }

    private fun validateDisplayName(name: String): String? {
        if (name.length !in 2..64) return "구역 이름은 2~64자여야 합니다."
        if (name.any { it == '§' || it.isISOControl() }) return "구역 이름에 제어 문자나 색상 코드(§)를 포함할 수 없습니다."
        return null
    }

    private fun lockUser(jdbc: Connection, userUuid: UUID): Boolean =
        jdbc.prepareStatement("SELECT uuid FROM users WHERE uuid = ? FOR NO KEY UPDATE").use { stmt ->
            stmt.setObject(1, userUuid)
            stmt.executeQuery().use { it.next() }
        }

    private fun lockGuildLeader(jdbc: Connection, guildId: UUID): UUID? =
        jdbc.prepareStatement("SELECT leader_uuid FROM guilds WHERE guild_id = ? FOR UPDATE").use { stmt ->
            stmt.setObject(1, guildId)
            stmt.executeQuery().use { rs ->
                if (rs.next()) rs.getObject("leader_uuid", UUID::class.java) else null
            }
        }

    private fun findZoneOwnerGuildId(jdbc: Connection, zoneId: UUID): UUID? =
        jdbc.prepareStatement("SELECT owner_guild_id FROM zones WHERE zone_id = ?").use { stmt ->
            stmt.setObject(1, zoneId)
            stmt.executeQuery().use { rs ->
                if (rs.next()) rs.getObject("owner_guild_id", UUID::class.java) else null
            }
        }

    private fun lockZoneForUpdate(jdbc: Connection, zoneId: UUID): ZoneRecord? =
        jdbc.prepareStatement(
            """
            SELECT zone_id, zone_key, display_name, zone_type, subzone_role, parent_zone_id,
                   owner_guild_id, owner_user_uuid, dimension_id, shape_type,
                   min_x, min_y, min_z, max_x, max_y, max_z,
                   center_x, center_z, radius, polygon_points_json,
                   priority, operational_state, state_reason, state_expires_at,
                   trespass_policy, trespass_grace_seconds,
                   evict_dimension_id, evict_x, evict_y, evict_z
            FROM zones
            WHERE zone_id = ?
            FOR UPDATE
            """.trimIndent()
        ).use { stmt ->
            stmt.setObject(1, zoneId)
            stmt.executeQuery().use { rs ->
                if (rs.next()) readZoneRecord(rs) else null
            }
        }

    private fun loadChildZones(jdbc: Connection, parentZoneId: UUID): List<ZoneRecord> {
        val list = ArrayList<ZoneRecord>()
        jdbc.prepareStatement(
            """
            SELECT zone_id, zone_key, display_name, zone_type, subzone_role, parent_zone_id,
                   owner_guild_id, owner_user_uuid, dimension_id, shape_type,
                   min_x, min_y, min_z, max_x, max_y, max_z,
                   center_x, center_z, radius, polygon_points_json,
                   priority, operational_state, state_reason, state_expires_at,
                   trespass_policy, trespass_grace_seconds,
                   evict_dimension_id, evict_x, evict_y, evict_z
            FROM zones
            WHERE parent_zone_id = ?
            """.trimIndent()
        ).use { stmt ->
            stmt.setObject(1, parentZoneId)
            stmt.executeQuery().use { rs ->
                while (rs.next()) list.add(readZoneRecord(rs))
            }
        }
        return list
    }

    private fun readZoneRecord(rs: java.sql.ResultSet): ZoneRecord {
        val shapeType = ZoneShapeType.valueOf(rs.getString("shape_type"))
        val bounds = when (shapeType) {
            ZoneShapeType.DIMENSION -> ZoneBounds.Dimension
            ZoneShapeType.AABB_3D -> ZoneBounds.Aabb3D(
                rs.getInt("min_x"), rs.getInt("min_y"), rs.getInt("min_z"),
                rs.getInt("max_x"), rs.getInt("max_y"), rs.getInt("max_z")
            )
            ZoneShapeType.CYLINDER_Y -> ZoneBounds.CylinderY(
                rs.getDouble("center_x"), rs.getDouble("center_z"), rs.getDouble("radius"),
                rs.getInt("min_y"), rs.getInt("max_y")
            )
            ZoneShapeType.POLYGON_2D_WITH_Y -> ZoneBounds.Polygon2DWithY.parseJson(
                rs.getString("polygon_points_json"), rs.getInt("min_y"), rs.getInt("max_y")
            )
        }
        val evictDim = rs.getString("evict_dimension_id")
        val evictPoint = if (evictDim != null) {
            EvictionPoint(evictDim, rs.getDouble("evict_x"), rs.getDouble("evict_y"), rs.getDouble("evict_z"))
        } else {
            null
        }
        return ZoneRecord(
            zoneId = rs.getObject("zone_id", UUID::class.java),
            zoneKey = rs.getString("zone_key"),
            displayName = rs.getString("display_name"),
            zoneType = ZoneType.valueOf(rs.getString("zone_type")),
            subzoneRole = rs.getString("subzone_role")?.let { SubzoneRole.valueOf(it) },
            parentZoneId = rs.getObject("parent_zone_id", UUID::class.java),
            ownerGuildId = rs.getObject("owner_guild_id", UUID::class.java),
            ownerUserUuid = rs.getObject("owner_user_uuid", UUID::class.java),
            dimensionId = rs.getString("dimension_id"),
            bounds = bounds,
            priority = rs.getInt("priority"),
            operationalState = ZoneOperationalState.valueOf(rs.getString("operational_state")),
            stateReason = rs.getString("state_reason")?.let { ZoneStateReason.valueOf(it) },
            stateExpiresAt = rs.getTimestamp("state_expires_at")?.toInstant(),
            trespassPolicy = TrespassPolicy.valueOf(rs.getString("trespass_policy")),
            trespassGraceSeconds = rs.getInt("trespass_grace_seconds"),
            evictionPoint = evictPoint
        )
    }

    private fun insertZoneRow(
        jdbc: Connection,
        zoneId: UUID,
        zoneKey: String,
        displayName: String,
        zoneType: ZoneType,
        subzoneRole: SubzoneRole?,
        parentZoneId: UUID?,
        ownerGuildId: UUID?,
        ownerUserUuid: UUID?,
        dimensionId: String,
        bounds: ZoneBounds,
        priority: Int,
        trespassPolicy: TrespassPolicy,
        trespassGraceSeconds: Int,
        evictionPoint: EvictionPoint?,
        createdBy: UUID?
    ) {
        jdbc.prepareStatement(
            """
            INSERT INTO zones (
                zone_id, zone_key, display_name, zone_type, subzone_role, parent_zone_id,
                owner_guild_id, owner_user_uuid, dimension_id, shape_type,
                min_x, min_y, min_z, max_x, max_y, max_z,
                center_x, center_z, radius, polygon_points_json,
                priority, operational_state, trespass_policy, trespass_grace_seconds,
                evict_dimension_id, evict_x, evict_y, evict_z, created_by, created_at, updated_at
            ) VALUES (
                ?, ?, ?, ?, ?, ?,
                ?, ?, ?, ?,
                ?, ?, ?, ?, ?, ?,
                ?, ?, ?, ?,
                ?, 'SAFE_HARBOR', ?, ?,
                ?, ?, ?, ?, ?, NOW(), NOW()
            )
            """.trimIndent()
        ).use { stmt ->
            stmt.setObject(1, zoneId)
            stmt.setString(2, zoneKey)
            stmt.setString(3, displayName)
            stmt.setString(4, zoneType.name)
            if (subzoneRole != null) stmt.setString(5, subzoneRole.name) else stmt.setNull(5, Types.VARCHAR)
            stmt.setObject(6, parentZoneId)
            stmt.setObject(7, ownerGuildId)
            stmt.setObject(8, ownerUserUuid)
            stmt.setString(9, dimensionId)
            stmt.setString(10, bounds.shapeType.name)

            when (bounds) {
                is ZoneBounds.Dimension -> {
                    for (idx in 11..20) stmt.setNull(idx, Types.NULL)
                }
                is ZoneBounds.Aabb3D -> {
                    stmt.setInt(11, bounds.minX)
                    stmt.setInt(12, bounds.minY)
                    stmt.setInt(13, bounds.minZ)
                    stmt.setInt(14, bounds.maxX)
                    stmt.setInt(15, bounds.maxY)
                    stmt.setInt(16, bounds.maxZ)
                    for (idx in 17..20) stmt.setNull(idx, Types.NULL)
                }
                is ZoneBounds.CylinderY -> {
                    stmt.setNull(11, Types.INTEGER)
                    stmt.setInt(12, bounds.minY)
                    stmt.setNull(13, Types.INTEGER)
                    stmt.setNull(14, Types.INTEGER)
                    stmt.setInt(15, bounds.maxY)
                    stmt.setNull(16, Types.INTEGER)
                    stmt.setDouble(17, bounds.centerX)
                    stmt.setDouble(18, bounds.centerZ)
                    stmt.setDouble(19, bounds.radius)
                    stmt.setNull(20, Types.VARCHAR)
                }
                is ZoneBounds.Polygon2DWithY -> {
                    stmt.setInt(11, bounds.minBlockX)
                    stmt.setInt(12, bounds.minY)
                    stmt.setInt(13, bounds.minBlockZ)
                    stmt.setInt(14, bounds.maxBlockX)
                    stmt.setInt(15, bounds.maxY)
                    stmt.setInt(16, bounds.maxBlockZ)
                    stmt.setNull(17, Types.DOUBLE)
                    stmt.setNull(18, Types.DOUBLE)
                    stmt.setNull(19, Types.DOUBLE)
                    stmt.setString(20, bounds.toJson())
                }
            }

            stmt.setInt(21, priority)
            stmt.setString(22, trespassPolicy.name)
            stmt.setInt(23, trespassGraceSeconds)
            if (evictionPoint != null) {
                stmt.setString(24, evictionPoint.dimensionId)
                stmt.setDouble(25, evictionPoint.x)
                stmt.setDouble(26, evictionPoint.y)
                stmt.setDouble(27, evictionPoint.z)
            } else {
                stmt.setNull(24, Types.VARCHAR)
                stmt.setNull(25, Types.DOUBLE)
                stmt.setNull(26, Types.DOUBLE)
                stmt.setNull(27, Types.DOUBLE)
            }
            stmt.setObject(28, createdBy)
            stmt.executeUpdate()
        }
    }

    private fun canManageZone(
        jdbc: Connection,
        actorUuid: UUID,
        isAdmin: Boolean,
        zone: ZoneRecord,
        leaderUuid: UUID?
    ): Boolean {
        if (isAdmin) return true
        if (zone.ownerUserUuid == actorUuid) return true
        val ownerGuildId = zone.ownerGuildId ?: return false
        return leaderUuid != null && hasGuildPermission(jdbc, actorUuid, ownerGuildId, leaderUuid, GuildPermission.ZONE_MANAGE)
    }

    private fun hasGuildPermission(
        jdbc: Connection,
        actorUuid: UUID,
        guildId: UUID,
        leaderUuid: UUID,
        permission: GuildPermission
    ): Boolean {
        if (actorUuid == leaderUuid) return true
        return jdbc.prepareStatement(
            """
            SELECT gr.permissions_mask
            FROM guild_members gm
            JOIN guild_roles gr ON gr.guild_id = gm.guild_id AND gr.role_id = gm.role_id
            WHERE gm.guild_id = ? AND gm.user_uuid = ?
            """.trimIndent()
        ).use { stmt ->
            stmt.setObject(1, guildId)
            stmt.setObject(2, actorUuid)
            stmt.executeQuery().use { rs ->
                rs.next() && GuildPermission.hasPermission(rs.getLong("permissions_mask"), permission)
            }
        }
    }

    private fun validateBoundsLimits(bounds: ZoneBounds, isAdmin: Boolean): String? {
        if (bounds is ZoneBounds.Dimension) return null
        val maxHorizontal = if (isAdmin) ADMIN_MAX_HORIZONTAL_SPAN else GUILD_MAX_HORIZONTAL_SPAN
        val maxVertical = if (isAdmin) ADMIN_MAX_VERTICAL_SPAN else GUILD_MAX_VERTICAL_SPAN
        val maxChunks = if (isAdmin) ADMIN_MAX_BOUNDING_CHUNKS else GUILD_MAX_BOUNDING_CHUNKS
        val maxRadius = if (isAdmin) ADMIN_MAX_CYLINDER_RADIUS else GUILD_MAX_CYLINDER_RADIUS

        if (bounds is ZoneBounds.CylinderY && bounds.radius > maxRadius) {
            return "원통 구역 반지름은 최대 ${maxRadius.toInt()}블록을 초과할 수 없습니다."
        }
        if (bounds is ZoneBounds.Polygon2DWithY && bounds.vertices.size > MAX_POLYGON_VERTICES) {
            return "다각형 구역 꼭짓점은 최대 ${MAX_POLYGON_VERTICES}개 이하여야 합니다."
        }
        if (bounds.spanX() > maxHorizontal || bounds.spanZ() > maxHorizontal) {
            return "구역의 수평(X/Z) 크기는 최대 ${maxHorizontal}블록을 초과할 수 없습니다."
        }
        if (bounds.spanY() > maxVertical) {
            return "구역의 수직(Y) 높이는 최대 ${maxVertical}블록을 초과할 수 없습니다."
        }
        if (bounds.boundingChunkCount() > maxChunks) {
            return "구역이 점유하는 청크 면적(${bounds.boundingChunkCount()})이 허용 상한(${maxChunks}청크)을 초과합니다."
        }
        return null
    }

    private fun acquireDimensionRootLock(jdbc: Connection, dimensionId: String) {
        jdbc.prepareStatement("SELECT pg_advisory_xact_lock(hashtext(?))").use { stmt ->
            stmt.setString(1, "suit:zone:root:$dimensionId")
            stmt.executeQuery().use { it.next() }
        }
    }

    private fun loadBoundedRootZonesInDimension(jdbc: Connection, dimensionId: String): List<ZoneRecord> {
        val list = ArrayList<ZoneRecord>()
        jdbc.prepareStatement(
            """
            SELECT zone_id, zone_key, display_name, zone_type, subzone_role, parent_zone_id,
                   owner_guild_id, owner_user_uuid, dimension_id, shape_type,
                   min_x, min_y, min_z, max_x, max_y, max_z,
                   center_x, center_z, radius, polygon_points_json,
                   priority, operational_state, state_reason, state_expires_at,
                   trespass_policy, trespass_grace_seconds,
                   evict_dimension_id, evict_x, evict_y, evict_z
            FROM zones
            WHERE dimension_id = ?
              AND parent_zone_id IS NULL
              AND zone_type <> 'DIMENSION'
            """.trimIndent()
        ).use { stmt ->
            stmt.setString(1, dimensionId)
            stmt.executeQuery().use { rs ->
                while (rs.next()) list.add(readZoneRecord(rs))
            }
        }
        return list
    }

    private fun hasActiveOrGraceLease(jdbc: Connection, zoneId: UUID): Boolean =
        jdbc.prepareStatement(
            """
            SELECT 1 FROM zone_leases
            WHERE revoked_at IS NULL
              AND grace_ends_at > NOW()
              AND (zone_id = ? OR zone_id IN (SELECT zone_id FROM zones WHERE parent_zone_id = ?))
            LIMIT 1
            """.trimIndent()
        ).use { stmt ->
            stmt.setObject(1, zoneId)
            stmt.setObject(2, zoneId)
            stmt.executeQuery().use { it.next() }
        }

    private fun hasAnyActiveWar(jdbc: Connection, guildId: UUID): Boolean =
        jdbc.prepareStatement(
            """
            SELECT 1 FROM guild_diplomacy
            WHERE status = 'WAR' AND (guild_a = ? OR guild_b = ?)
            LIMIT 1
            """.trimIndent()
        ).use { stmt ->
            stmt.setObject(1, guildId)
            stmt.setObject(2, guildId)
            stmt.executeQuery().use { it.next() }
        }

    private fun findOldestActiveWarUpdatedAt(jdbc: Connection, guildId: UUID): Instant? =
        jdbc.prepareStatement(
            """
            SELECT MIN(updated_at) AS oldest_war
            FROM guild_diplomacy
            WHERE status = 'WAR' AND (guild_a = ? OR guild_b = ?)
            """.trimIndent()
        ).use { stmt ->
            stmt.setObject(1, guildId)
            stmt.setObject(2, guildId)
            stmt.executeQuery().use { rs ->
                if (rs.next()) rs.getTimestamp("oldest_war")?.toInstant() else null
            }
        }

    private fun findActiveWarUpdatedAtForActor(jdbc: Connection, actorUuid: UUID, defenderGuildId: UUID): Instant? =
        jdbc.prepareStatement(
            """
            SELECT gd.updated_at
            FROM guild_members gm
            JOIN guild_diplomacy gd
              ON gd.status = 'WAR'
             AND (
                 (gd.guild_a = gm.guild_id AND gd.guild_b = ?)
                 OR (gd.guild_b = gm.guild_id AND gd.guild_a = ?)
             )
            WHERE gm.user_uuid = ?
            LIMIT 1
            """.trimIndent()
        ).use { stmt ->
            stmt.setObject(1, defenderGuildId)
            stmt.setObject(2, defenderGuildId)
            stmt.setObject(3, actorUuid)
            stmt.executeQuery().use { rs ->
                if (rs.next()) rs.getTimestamp("updated_at")?.toInstant() else null
            }
        }

    private fun loadShieldSchedule(jdbc: Connection, zoneId: UUID): ZoneShieldScheduleRecord? =
        jdbc.prepareStatement(
            """
            SELECT active_day_mask, active_start_minute_utc, active_duration_minutes,
                   pending_day_mask, pending_start_minute_utc, pending_duration_minutes, pending_effective_at,
                   war_grace_hours
            FROM zone_shield_schedules
            WHERE zone_id = ?
            """.trimIndent()
        ).use { stmt ->
            stmt.setObject(1, zoneId)
            stmt.executeQuery().use { rs ->
                if (!rs.next()) return null
                ZoneShieldScheduleRecord(
                    zoneId = zoneId,
                    activeDayMask = rs.getInt("active_day_mask"),
                    activeStartMinuteUtc = rs.getInt("active_start_minute_utc"),
                    activeDurationMinutes = rs.getInt("active_duration_minutes"),
                    pendingDayMask = rs.getObject("pending_day_mask")?.let { (it as Number).toInt() },
                    pendingStartMinuteUtc = rs.getObject("pending_start_minute_utc")?.let { (it as Number).toInt() },
                    pendingDurationMinutes = rs.getObject("pending_duration_minutes")?.let { (it as Number).toInt() },
                    pendingEffectiveAt = rs.getTimestamp("pending_effective_at")?.toInstant(),
                    warGraceHours = rs.getInt("war_grace_hours")
                )
            }
        }

    private fun fetchDbNow(jdbc: Connection): Instant =
        jdbc.prepareStatement("SELECT NOW() AS db_now").use { stmt ->
            stmt.executeQuery().use { rs ->
                rs.next()
                rs.getTimestamp("db_now").toInstant()
            }
        }

    private fun recordAudit(
        jdbc: Connection,
        zoneId: UUID?,
        eventType: String,
        actorUuid: UUID?,
        targetUuid: UUID?,
        payloadJson: String
    ) {
        jdbc.prepareStatement(
            """
            INSERT INTO zone_audit_events (event_id, zone_id, event_type, actor_uuid, target_uuid, payload_json, created_at)
            VALUES (?, ?, ?, ?, ?, ?, NOW())
            """.trimIndent()
        ).use { stmt ->
            stmt.setObject(1, UUID.randomUUID())
            stmt.setObject(2, zoneId)
            stmt.setString(3, eventType)
            stmt.setObject(4, actorUuid)
            stmt.setObject(5, targetUuid)
            stmt.setString(6, payloadJson)
            stmt.executeUpdate()
        }
    }

    private fun escapeJson(raw: String): String =
        raw.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n")

    private fun isUniqueViolation(ex: Throwable): Boolean {
        var cur: Throwable? = ex
        while (cur != null) {
            if (cur is PSQLException && cur.sqlState == "23505") return true
            cur = cur.cause
        }
        return false
    }

    companion object {
        private val ZONE_KEY_REGEX = Regex("^[a-z0-9][a-z0-9._-]{1,63}$")
        val MIN_DURATION: Duration = Duration.ofSeconds(1)
        val MAX_LEASE_DURATION: Duration = Duration.ofDays(90)
        val DEFAULT_EVICTION_GRACE: Duration = Duration.ofHours(24)
        val MAX_GRACE_DURATION: Duration = Duration.ofDays(7)
        val MAX_BAN_DURATION: Duration = Duration.ofDays(365)
        val MAX_STATE_DURATION: Duration = Duration.ofDays(7)
        val DEFAULT_DUEL_DURATION: Duration = Duration.ofMinutes(30)

        const val GUILD_MAX_HORIZONTAL_SPAN: Long = 256L
        const val GUILD_MAX_VERTICAL_SPAN: Long = 384L
        const val GUILD_MAX_BOUNDING_CHUNKS: Long = 512L
        const val GUILD_MAX_CYLINDER_RADIUS: Double = 128.0

        const val ADMIN_MAX_HORIZONTAL_SPAN: Long = 2048L
        const val ADMIN_MAX_VERTICAL_SPAN: Long = 4096L
        const val ADMIN_MAX_BOUNDING_CHUNKS: Long = 16384L
        const val ADMIN_MAX_CYLINDER_RADIUS: Double = 1024.0
        const val MAX_POLYGON_VERTICES: Int = 64

        fun defaultPriorityFor(zoneType: ZoneType): Int = when (zoneType) {
            ZoneType.DIMENSION -> 0
            ZoneType.MOTHERSHIP -> 50
            ZoneType.ADMIN_PUBLIC -> 40
            ZoneType.GUILD_SHIP -> 20
            ZoneType.GUILD_OUTPOST -> 30
            ZoneType.GUILD_SUBZONE -> 80
        }

        fun defaultTrespassPolicyFor(zoneType: ZoneType): TrespassPolicy = when (zoneType) {
            ZoneType.DIMENSION -> TrespassPolicy.ALLOW_PASS
            ZoneType.MOTHERSHIP, ZoneType.ADMIN_PUBLIC -> TrespassPolicy.EVICT_TO_POINT
            ZoneType.GUILD_SHIP, ZoneType.GUILD_OUTPOST, ZoneType.GUILD_SUBZONE -> TrespassPolicy.MARK_TRESPASSER
        }

        fun defaultLeaseMask(leaseType: LeaseType): Long = when (leaseType) {
            LeaseType.BOARDING_PASS -> ZonePermission.BOARDING_PASS_DEFAULT_MASK
            LeaseType.CABIN_LEASE -> ZonePermission.CABIN_LEASE_DEFAULT_MASK
            LeaseType.DOCK_LEASE -> ZonePermission.DOCK_LEASE_DEFAULT_MASK
        }
    }
}
