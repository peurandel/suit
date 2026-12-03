package prd.minecraft.suit.zone

import kotlinx.coroutines.CancellationException
import org.postgresql.util.PSQLException
import org.slf4j.LoggerFactory
import prd.minecraft.suit.database.DatabaseHandle
import prd.minecraft.suit.social.CanonicalUuidPair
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
    private val snapshotCache: ZoneSnapshotCache,
    private val shieldCombatEngine: ZoneShieldCombatEngine? = null,
    private val duelVerifier: ZoneDuelVerifier = ZoneDuelVerifier.DENY_ALL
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
                // H-17: Global lock DAG users (FOR NO KEY UPDATE) -> guilds (FOR UPDATE) -> zones
                if (actorUuid != null) {
                    ensureUserRow(jdbc, actorUuid)
                }
                if (ownerUserUuid != null && ownerUserUuid != actorUuid) {
                    val userPair = if (actorUuid != null) CanonicalUuidPair.of(actorUuid, ownerUserUuid) else null
                    if (userPair != null) {
                        if (!lockUsersCanonical(jdbc, listOf(userPair.first, userPair.second))) {
                            return@dbQuery ZoneActionResult.fail("소유자 플레이어 계정을 찾을 수 없습니다.")
                        }
                    } else if (!lockUser(jdbc, ownerUserUuid)) {
                        return@dbQuery ZoneActionResult.fail("소유자 플레이어 계정을 찾을 수 없습니다.")
                    }
                } else if (actorUuid != null) {
                    lockUser(jdbc, actorUuid)
                }

                if (ownerGuildId != null) {
                    val leaderUuid = lockGuildLeader(jdbc, ownerGuildId)
                        ?: return@dbQuery ZoneActionResult.fail("소유 길드가 존재하지 않습니다.")
                    if (!isAdmin && (actorUuid == null || !hasGuildPermission(jdbc, actorUuid, ownerGuildId, leaderUuid, GuildPermission.ZONE_MANAGE))) {
                        return@dbQuery ZoneActionResult.fail("길드 구역 관리(ZONE_MANAGE) 권한이 없습니다.")
                    }
                    if (!isAdmin) {
                        val rootCount = countGuildRootZones(jdbc, ownerGuildId)
                        if (rootCount >= MAX_ROOT_ZONES_PER_GUILD) {
                            return@dbQuery ZoneActionResult.fail("길드당 최대 루트 구역 개수(${MAX_ROOT_ZONES_PER_GUILD}개)를 초과할 수 없습니다.")
                        }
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

                // Initialize Protoss Plasma Shield schedule for guild roots & Mothership (Mothership defaults invulnerable until Cataclysm event)
                if (zoneType.isSiegeableGuildRoot() || zoneType == ZoneType.MOTHERSHIP) {
                    val isMothership = zoneType == ZoneType.MOTHERSHIP
                    val initMaxHp = if (isMothership) MOTHERSHIP_DEFAULT_SHIELD_MAX_HP else ZoneShieldEvaluator.DEFAULT_SHIELD_MAX_HP
                    jdbc.prepareStatement(
                        """
                        INSERT INTO zone_shield_schedules
                            (zone_id, active_day_mask, active_start_minute_utc, active_duration_minutes,
                             war_grace_hours, shield_max_hp, shield_hp, shield_invulnerable, updated_by, updated_at)
                        VALUES (?, 127, 720, 120, 24, ?, ?, ?, ?, NOW())
                        """.trimIndent()
                    ).use { stmt ->
                        stmt.setObject(1, zoneId)
                        stmt.setLong(2, initMaxHp)
                        stmt.setLong(3, initMaxHp)
                        stmt.setBoolean(4, isMothership)
                        stmt.setObject(5, actorUuid)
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
            snapshotCache.refreshBestEffort(db)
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
                // H-17: Global lock DAG users (FOR NO KEY UPDATE) -> guilds (FOR UPDATE) -> zones
                ensureUserRow(jdbc, actorUuid)
                lockUser(jdbc, actorUuid)
                // Non-locking pre-read to obtain ownerGuildId so we follow global lock order: users -> guilds -> zones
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
                if (!isAdmin && siblings.size >= MAX_SUBZONES_PER_PARENT) {
                    return@dbQuery ZoneActionResult.fail("부모 구역당 최대 하위 구역 개수(${MAX_SUBZONES_PER_PARENT}개)를 초과할 수 없습니다.")
                }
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
            snapshotCache.refreshBestEffort(db)
        }
        return result
    }

    suspend fun deleteZone(actorUuid: UUID, isAdmin: Boolean, zoneId: UUID): ZoneActionResult<Unit> {
        val result: ZoneActionResult<Unit> = db.dbQuery {
            val jdbc = connection.connection as Connection
            val preGuildId = findZoneOwnerGuildId(jdbc, zoneId)
            val leaderUuid = if (preGuildId != null) lockGuildLeader(jdbc, preGuildId) else null
            // Preserve parent -> child lock DAG before locking the target zone
            val preParentId = findZoneParentId(jdbc, zoneId)
            val lockedParent = if (preParentId != null) lockZoneForUpdate(jdbc, preParentId) else null
            val zone = lockZoneForUpdate(jdbc, zoneId)
                ?: return@dbQuery ZoneActionResult.fail("존재하지 않는 구역입니다.")

            if (!canManageZone(jdbc, actorUuid, isAdmin, zone, leaderUuid)) {
                return@dbQuery ZoneActionResult.fail("이 구역을 삭제할 권한이 없습니다.")
            }
            if (hasActiveOrGraceLease(jdbc, zoneId)) {
                return@dbQuery ZoneActionResult.fail("활성 또는 반출 유예 중인 임대가 남아 있는 구역은 삭제할 수 없습니다.")
            }

            // Audit C-09 / INV-ZONE-004: Non-admins cannot abort sieges, reset shield HP, or dodge 48h timers via deleteZone!
            if (!isAdmin && zone.zoneType.isGuildOwned()) {
                val now = fetchDbNow(jdbc)
                val ownState = if (zone.stateExpiresAt != null && !now.isBefore(zone.stateExpiresAt)) {
                    ZoneOperationalState.SAFE_HARBOR
                } else {
                    zone.operationalState
                }
                val parentState = lockedParent?.let { p ->
                    if (p.stateExpiresAt != null && !now.isBefore(p.stateExpiresAt)) {
                        ZoneOperationalState.SAFE_HARBOR
                    } else {
                        p.operationalState
                    }
                }
                if (ownState == ZoneOperationalState.SHIELD_ENGAGED ||
                    ownState == ZoneOperationalState.BREACHED ||
                    ownState == ZoneOperationalState.DUEL_COMBAT ||
                    parentState == ZoneOperationalState.SHIELD_ENGAGED ||
                    parentState == ZoneOperationalState.BREACHED ||
                    parentState == ZoneOperationalState.DUEL_COMBAT
                ) {
                    return@dbQuery ZoneActionResult.fail(
                        "공성(SHIELD_ENGAGED/BREACHED) 또는 결투(DUEL_COMBAT) 진행 중인 길드 구역은 삭제할 수 없습니다 (INV-ZONE-004)."
                    )
                }
                if (zone.zoneType.isSiegeableGuildRoot()) {
                    if (zone.ownerGuildId != null && hasAnyActiveWar(jdbc, zone.ownerGuildId)) {
                        return@dbQuery ZoneActionResult.fail(
                            "활성 전쟁(WAR) 중인 길드 함선/거점은 삭제할 수 없습니다 (INV-ZONE-004)."
                        )
                    }
                    val schedule = loadShieldSchedule(jdbc, zoneId)
                    if (schedule?.pendingEffectiveAt != null && now.isBefore(schedule.pendingEffectiveAt)) {
                        return@dbQuery ZoneActionResult.fail(
                            "48시간 방어막 취약 시간대 변경이 대기 중인 구역은 삭제할 수 없습니다 (INV-ZONE-004)."
                        )
                    }
                }
            }

            jdbc.prepareStatement("DELETE FROM zones WHERE zone_id = ?").use { stmt ->
                stmt.setObject(1, zoneId)
                stmt.executeUpdate()
            }
            recordAudit(jdbc, null, "ZONE_DELETED", actorUuid, null, """{"zoneId":"$zoneId","zoneKey":"${zone.zoneKey}"}""")
            ZoneActionResult.ok("구역 '${zone.zoneKey}'을(를) 삭제했습니다.")
        }
        if (result.success) {
            snapshotCache.refreshBestEffort(db)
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

            // Audit C-11 / INV-ZONE-005: Prevent landlord rugpull by enabling destructive/PvP flags on zones
            // with active or EVICTION_GRACE exclusive leases (CABIN_LEASE / DOCK_LEASE).
            if (!isAdmin && value == FlagValue.ALLOW && flag in LEASE_PROTECTED_DESTRUCTIVE_FLAGS) {
                if (hasActiveOrGraceExclusiveLeaseInSubtree(jdbc, zoneId)) {
                    return@dbQuery ZoneActionResult.fail(
                        "활성 또는 반출 유예 중인 단독 임대 구획이 있는 구역에서는 ${flag.name} 플래그를 ALLOW로 변경할 수 없습니다 (INV-ZONE-005)."
                    )
                }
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
            snapshotCache.refreshBestEffort(db)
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
            // H-17: Global lock DAG users -> guilds -> zones
            ensureUserRow(jdbc, actorUuid)
            lockUser(jdbc, actorUuid)
            val preGuildId = findZoneOwnerGuildId(jdbc, zoneId)
            val leaderUuid = if (preGuildId != null) lockGuildLeader(jdbc, preGuildId) else null
            val zone = lockZoneForNoKeyUpdate(jdbc, zoneId)
                ?: return@dbQuery ZoneActionResult.fail("존재하지 않는 구역입니다.")
            if (!canManageZone(jdbc, actorUuid, isAdmin, zone, leaderUuid)) {
                return@dbQuery ZoneActionResult.fail("구역 ACL을 관리할 권한이 없습니다.")
            }

            // Audit C-06 / INV-ZONE-005: Prevent landlord from locking out active/grace exclusive tenants via ACL DENY!
            if (!isAdmin && effect == AclEffect.DENY) {
                val blocksActiveTenant = when (subjectType) {
                    ZoneAclSubjectType.PLAYER -> subjectId != null && hasUserExclusiveLeaseInSubtree(jdbc, zoneId, subjectId)
                    else -> hasActiveOrGraceExclusiveLeaseInSubtree(jdbc, zoneId)
                }
                if (blocksActiveTenant) {
                    return@dbQuery ZoneActionResult.fail(
                        "활성 또는 반출 유예 중인 단독 임대 세입자에게는 ACL DENY를 설정할 수 없습니다 (INV-ZONE-005)."
                    )
                }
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
            snapshotCache.refreshBestEffort(db)
        }
        return result
    }

    suspend fun removeAcl(
        actorUuid: UUID,
        isAdmin: Boolean,
        zoneId: UUID,
        subjectType: ZoneAclSubjectType,
        subjectId: UUID?,
        subjectSubId: UUID?,
        effect: AclEffect? = null
    ): ZoneActionResult<Unit> {
        val result: ZoneActionResult<Unit> = db.dbQuery {
            val jdbc = connection.connection as Connection
            val preGuildId = findZoneOwnerGuildId(jdbc, zoneId)
            val leaderUuid = if (preGuildId != null) lockGuildLeader(jdbc, preGuildId) else null
            val zone = lockZoneForUpdate(jdbc, zoneId)
                ?: return@dbQuery ZoneActionResult.fail("존재하지 않는 구역입니다.")
            if (!canManageZone(jdbc, actorUuid, isAdmin, zone, leaderUuid)) {
                return@dbQuery ZoneActionResult.fail("구역 ACL을 제거할 권한이 없습니다.")
            }

            val deleted = if (effect != null) {
                jdbc.prepareStatement(
                    """
                    DELETE FROM zone_acls
                    WHERE zone_id = ?
                      AND subject_type = ?
                      AND subject_id IS NOT DISTINCT FROM ?
                      AND subject_sub_id IS NOT DISTINCT FROM ?
                      AND effect = ?
                    """.trimIndent()
                ).use { stmt ->
                    stmt.setObject(1, zoneId)
                    stmt.setString(2, subjectType.name)
                    stmt.setObject(3, subjectId)
                    stmt.setObject(4, subjectSubId)
                    stmt.setString(5, effect.name)
                    stmt.executeUpdate()
                }
            } else {
                jdbc.prepareStatement(
                    """
                    DELETE FROM zone_acls
                    WHERE zone_id = ?
                      AND subject_type = ?
                      AND subject_id IS NOT DISTINCT FROM ?
                      AND subject_sub_id IS NOT DISTINCT FROM ?
                    """.trimIndent()
                ).use { stmt ->
                    stmt.setObject(1, zoneId)
                    stmt.setString(2, subjectType.name)
                    stmt.setObject(3, subjectId)
                    stmt.setObject(4, subjectSubId)
                    stmt.executeUpdate()
                }
            }
            if (deleted == 0) {
                ZoneActionResult.fail("일치하는 구역 ACL 항목을 찾을 수 없습니다.")
            } else {
                ZoneActionResult.ok("구역 '${zone.zoneKey}'의 ACL 항목(${deleted}건)을 제거했습니다.")
            }
        }
        if (result.success) {
            snapshotCache.refreshBestEffort(db)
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
            // H-17: Global lock DAG users (sorted FOR NO KEY UPDATE) -> guilds -> zones
            ensureUserRow(jdbc, actorUuid)
            val usersLocked = if (actorUuid == targetUserUuid) {
                lockUser(jdbc, targetUserUuid)
            } else {
                val userPair = CanonicalUuidPair.of(actorUuid, targetUserUuid)
                lockUsersCanonical(jdbc, listOf(userPair.first, userPair.second))
            }
            if (!usersLocked) {
                return@dbQuery ZoneActionResult.fail("대상 플레이어 계정을 찾을 수 없습니다.")
            }
            val preGuildId = findZoneOwnerGuildId(jdbc, zoneId)
            val leaderUuid = if (preGuildId != null) lockGuildLeader(jdbc, preGuildId) else null
            val zone = lockZoneForNoKeyUpdate(jdbc, zoneId)
                ?: return@dbQuery ZoneActionResult.fail("존재하지 않는 구역입니다.")
            if (!canManageZone(jdbc, actorUuid, isAdmin, zone, leaderUuid)) {
                return@dbQuery ZoneActionResult.fail("구역 출입 금지를 설정할 권한이 없습니다.")
            }
            if (leaderUuid == targetUserUuid && !isAdmin) {
                return@dbQuery ZoneActionResult.fail("길드장은 자신의 길드 구역에서 추방할 수 없습니다.")
            }
            // Anti-Landlord-Rugpull (INV-ZONE-005): cannot ban an active or EVICTION_GRACE exclusive tenant from the zone or its parent
            if (!isAdmin && hasUserExclusiveLeaseInSubtree(jdbc, zoneId, targetUserUuid)) {
                return@dbQuery ZoneActionResult.fail(
                    "활성 또는 반출 유예 중인 단독 임대 세입자는 물품 회수 기간 동안 추방할 수 없습니다 (INV-ZONE-005)."
                )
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
            snapshotCache.refreshBestEffort(db)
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
            snapshotCache.refreshBestEffort(db)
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
        // Audit C-11 / INV-ZONE-005: Exclusive cabin/dock leases MUST guarantee at least 24h EVICTION_GRACE.
        if (!isAdmin && leaseType.isExclusiveSubzoneLease() && graceDuration < DEFAULT_EVICTION_GRACE) {
            return ZoneActionResult.fail(
                "단독 임대(${leaseType.name})의 반출 유예 기간은 최소 ${DEFAULT_EVICTION_GRACE.toHours()}시간 이상이어야 합니다 (INV-ZONE-005)."
            )
        }
        if (!ZonePermission.isValidMask(permissionsMask) || permissionsMask == 0L) {
            return ZoneActionResult.fail("유효한 임대 권한 비트마스크가 아닙니다.")
        }

        val result = db.dbQuery {
            val jdbc = connection.connection as Connection
            // H-17: Global lock DAG users (sorted FOR NO KEY UPDATE) -> guilds (FOR UPDATE) -> zones
            ensureUserRow(jdbc, actorUuid)
            val usersLocked = if (actorUuid == tenantUuid) {
                lockUser(jdbc, tenantUuid)
            } else {
                val userPair = CanonicalUuidPair.of(actorUuid, tenantUuid)
                lockUsersCanonical(jdbc, listOf(userPair.first, userPair.second))
            }
            if (!usersLocked) {
                return@dbQuery ZoneActionResult.fail("세입자 플레이어 계정을 찾을 수 없습니다.")
            }
            val preGuildId = findZoneOwnerGuildId(jdbc, zoneId)
            val leaderUuid = if (preGuildId != null) lockGuildLeader(jdbc, preGuildId) else null
            val zone = lockZoneForNoKeyUpdate(jdbc, zoneId)
                ?: return@dbQuery ZoneActionResult.fail("존재하지 않는 구역입니다.")
            if (!canManageZone(jdbc, actorUuid, isAdmin, zone, leaderUuid)) {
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
            val zone = lockZoneForNoKeyUpdate(jdbc, zoneId)
                ?: return@dbQuery ZoneActionResult.fail("구역이 존재하지 않습니다.")

            val isTenant = actorUuid == tenantUuid
            if (!isTenant && !canManageZone(jdbc, actorUuid, isAdmin, zone, leaderUuid)) {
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

            val now = fetchDbNow(jdbc)
            val immediateRevokeAllowed = isTenant || isAdmin || !row.type.isExclusiveSubzoneLease() || !now.isBefore(row.graceEndsAt)
            if (immediateRevokeAllowed) {
                jdbc.prepareStatement("UPDATE zone_leases SET revoked_at = NOW() WHERE lease_id = ?").use { stmt ->
                    stmt.setObject(1, leaseId)
                    stmt.executeUpdate()
                }
                recordAudit(jdbc, zoneId, "LEASE_REVOKED", actorUuid, tenantUuid, """{"leaseId":"$leaseId"}""")
                ZoneActionResult.ok("임대권을 해지했습니다.")
            } else if (!now.isBefore(row.expiresAt)) {
                // Already in EVICTION_GRACE: landlord MUST NOT cut short tenant's WITHDRAW_ONLY window!
                ZoneActionResult.fail("세입자 반출 유예(EVICTION_GRACE) 기간 중에는 임대인이 임대를 강제 종료할 수 없습니다 (INV-ZONE-005).")
            } else {
                // Landlord terminating ACTIVE exclusive lease -> cleanly enters EVICTION_GRACE with >= DEFAULT_EVICTION_GRACE
                val contractedGrace = Duration.between(row.expiresAt, row.graceEndsAt)
                val effectiveGrace = if (contractedGrace > DEFAULT_EVICTION_GRACE) contractedGrace else DEFAULT_EVICTION_GRACE
                jdbc.prepareStatement(
                    """
                    UPDATE zone_leases
                    SET expires_at = NOW(),
                        grace_ends_at = NOW() + (? * INTERVAL '1 millisecond')
                    WHERE lease_id = ?
                    """.trimIndent()
                ).use { stmt ->
                    stmt.setLong(1, effectiveGrace.toMillis())
                    stmt.setObject(2, leaseId)
                    stmt.executeUpdate()
                }
                recordAudit(jdbc, zoneId, "LEASE_EVICTION_STARTED", actorUuid, tenantUuid, """{"leaseId":"$leaseId","graceHours":${effectiveGrace.toHours()}}""")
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
            val jdbc = connection.connection as Connection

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
            // H-14: Decouple evictionHandler dispatch from transient snapshot refresh errors.
            snapshotCache.refreshBestEffort(db)
            for (ev in claimed) {
                try {
                    evictionHandler.onLeaseEvictionFinalized(ev)
                } catch (ex: CancellationException) {
                    throw ex
                } catch (ex: Exception) {
                    logger.error("ZoneEvictionHandler failed for finalized lease {}", ev.leaseId, ex)
                }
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
            // H-17: Global lock DAG users -> guilds -> zones
            ensureUserRow(jdbc, actorUuid)
            lockUser(jdbc, actorUuid)
            val preGuildId = findZoneOwnerGuildId(jdbc, zoneId)
            val leaderUuid = if (preGuildId != null) lockGuildLeader(jdbc, preGuildId) else null
            val zone = lockZoneForNoKeyUpdate(jdbc, zoneId)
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
                     war_grace_hours, shield_max_hp, shield_hp, shield_invulnerable, updated_by, updated_at)
                VALUES (?, 127, 720, 120, ?, ?, ?, NOW() + INTERVAL '48 hours', 24, ?, ?, FALSE, ?, NOW())
                ON CONFLICT (zone_id) DO UPDATE
                    SET active_day_mask = CASE
                            WHEN zone_shield_schedules.pending_effective_at IS NOT NULL AND zone_shield_schedules.pending_effective_at <= NOW()
                            THEN zone_shield_schedules.pending_day_mask
                            ELSE zone_shield_schedules.active_day_mask
                        END,
                        active_start_minute_utc = CASE
                            WHEN zone_shield_schedules.pending_effective_at IS NOT NULL AND zone_shield_schedules.pending_effective_at <= NOW()
                            THEN zone_shield_schedules.pending_start_minute_utc
                            ELSE zone_shield_schedules.active_start_minute_utc
                        END,
                        active_duration_minutes = CASE
                            WHEN zone_shield_schedules.pending_effective_at IS NOT NULL AND zone_shield_schedules.pending_effective_at <= NOW()
                            THEN zone_shield_schedules.pending_duration_minutes
                            ELSE zone_shield_schedules.active_duration_minutes
                        END,
                        pending_day_mask = EXCLUDED.pending_day_mask,
                        pending_start_minute_utc = EXCLUDED.pending_start_minute_utc,
                        pending_duration_minutes = EXCLUDED.pending_duration_minutes,
                        pending_effective_at = NOW() + INTERVAL '48 hours',
                        updated_by = EXCLUDED.updated_by,
                        updated_at = NOW()
                RETURNING active_day_mask, active_start_minute_utc, active_duration_minutes,
                          pending_day_mask, pending_start_minute_utc, pending_duration_minutes, pending_effective_at,
                          war_grace_hours, shield_max_hp, shield_hp, shield_reboot_locked_until, shield_invulnerable
                """.trimIndent()
            ).use { stmt ->
                stmt.setObject(1, zoneId)
                stmt.setInt(2, dayMask)
                stmt.setInt(3, startMinuteUtc)
                stmt.setInt(4, durationMinutes)
                stmt.setLong(5, ZoneShieldEvaluator.DEFAULT_SHIELD_MAX_HP)
                stmt.setLong(6, ZoneShieldEvaluator.DEFAULT_SHIELD_MAX_HP)
                stmt.setObject(7, actorUuid)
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
                        warGraceHours = rs.getInt("war_grace_hours"),
                        shieldMaxHp = rs.getLong("shield_max_hp"),
                        shieldHp = rs.getLong("shield_hp"),
                        shieldRebootLockedUntil = rs.getTimestamp("shield_reboot_locked_until")?.toInstant(),
                        shieldInvulnerable = rs.getBoolean("shield_invulnerable")
                    )
                }
            }
            recordAudit(jdbc, zoneId, "SHIELD_SCHEDULE_PENDING", actorUuid, null, """{"dayMask":$dayMask,"startMin":$startMinuteUtc,"durationMin":$durationMinutes}""")
            ZoneActionResult.ok("방어막 취약 시간대 변경이 예약되었습니다 (48시간 후 자동 발효).", updated)
        }
        if (result.success) {
            snapshotCache.refreshBestEffort(db)
        }
        return result
    }

    /**
     * Transitions a zone's [ZoneOperationalState] while strictly enforcing `INV-ZONE-004` & Protoss Plasma Shield rules:
     * - For ANY guild zone (`GUILD_SHIP`, `GUILD_OUTPOST`, `GUILD_SUBZONE`), non-admin `MANUAL` transition to
     *   `SHIELD_ENGAGED` or `BREACHED` is strictly forbidden (subzones inherit parent state; blocks landlord cabin rugpull).
     * - Under `WAR_SHIELD_TIMER`, an enemy warring guild member opens siege into `SHIELD_ENGAGED` (if `shield_hp > 0`)
     *   or `BREACHED` (only once `shield_hp == 0`), always bounded by `remainingVulnerabilityDuration`.
     * - Defenders cannot cancel active `SHIELD_ENGAGED`, `BREACHED`, or `DUEL_COMBAT` early via `MANUAL`.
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

            val isAdminOverride = isAdmin && reason == ZoneStateReason.ADMIN_OVERRIDE

            // Audit C-05 / INV-ZONE-004: Protect active SHIELD_ENGAGED, BREACHED, and DUEL_COMBAT from early cancel,
            // reason overwrite, OR same-state expiry shortening (e.g., 60s siege abortion via `SHIELD_ENGAGED DUEL 1`).
            // Only exceptions for non-admins:
            // (1) Active WAR already ended for a WAR_SHIELD_TIMER siege, or
            // (2) Valid hostile WAR_SHIELD_TIMER -> SHIELD_ENGAGED preempting an active DUEL_COMBAT.
            if ((currentEffectiveState == ZoneOperationalState.SHIELD_ENGAGED ||
                    currentEffectiveState == ZoneOperationalState.BREACHED ||
                    currentEffectiveState == ZoneOperationalState.DUEL_COMBAT) &&
                !isAdminOverride
            ) {
                val warAlreadyEnded = (currentEffectiveState == ZoneOperationalState.BREACHED ||
                        currentEffectiveState == ZoneOperationalState.SHIELD_ENGAGED) &&
                    zone.stateReason == ZoneStateReason.WAR_SHIELD_TIMER &&
                    zone.ownerGuildId != null &&
                    !hasAnyActiveWar(jdbc, zone.ownerGuildId) &&
                    targetState != currentEffectiveState
                val warPreemptingDuel = currentEffectiveState == ZoneOperationalState.DUEL_COMBAT &&
                    targetState == ZoneOperationalState.SHIELD_ENGAGED &&
                    reason == ZoneStateReason.WAR_SHIELD_TIMER
                if (!warAlreadyEnded && !warPreemptingDuel) {
                    return@dbQuery ZoneActionResult.fail(
                        "진행 중인 ${currentEffectiveState.name} 상태는 종료 시각 이전에 수동 해제·덮어쓰기·단축할 수 없습니다 (INV-ZONE-004)."
                    )
                }
            }

            // Subzones inherit siege/combat states from their parent root; forbid non-admin direct siege/duel transitions on subzones!
            if (zone.zoneType == ZoneType.GUILD_SUBZONE &&
                (targetState == ZoneOperationalState.BREACHED ||
                        targetState == ZoneOperationalState.SHIELD_ENGAGED ||
                        targetState == ZoneOperationalState.DUEL_COMBAT) &&
                !isAdminOverride
            ) {
                return@dbQuery ZoneActionResult.fail(
                    "하위 구역(GUILD_SUBZONE)은 직접 ${targetState.name} 상태로 전환할 수 없으며 부모 구역의 상태를 상속합니다 (INV-ZONE-005)."
                )
            }

            var effectiveDuration: Duration? = duration

            val isSiegeTarget = targetState == ZoneOperationalState.BREACHED || targetState == ZoneOperationalState.SHIELD_ENGAGED
            if (isSiegeTarget && zone.zoneType.isSiegeableGuildRoot()) {
                when (reason) {
                    ZoneStateReason.ADMIN_OVERRIDE -> {
                        if (!isAdmin) return@dbQuery ZoneActionResult.fail("관리자만 ADMIN_OVERRIDE를 사용할 수 있습니다.")
                    }
                    ZoneStateReason.DUEL -> {
                        // Audit C-05: DUEL can NEVER directly set BREACHED or SHIELD_ENGAGED (prevents landlord tenant-loot rugpull & siege bypass).
                        return@dbQuery ZoneActionResult.fail(
                            "결투(DUEL) 사유로는 ${targetState.name} 상태를 직접 설정할 수 없습니다. 결투는 검증된 DUEL_COMBAT만 허용됩니다 (INV-ZONE-004, INV-ZONE-005)."
                        )
                    }
                    ZoneStateReason.WAR_SHIELD_TIMER -> {
                        val ownerGuildId = zone.ownerGuildId
                            ?: return@dbQuery ZoneActionResult.fail("길드 소유 구역이 아닙니다.")
                        val schedule = loadShieldSchedule(jdbc, zoneId)
                            ?: return@dbQuery ZoneActionResult.fail("방어막 취약 시간대 스케줄이 설정되지 않았습니다.")
                        val relevantWarUpdatedAt = if (isAdmin) {
                            findOldestActiveWarUpdatedAt(jdbc, ownerGuildId)
                                ?: return@dbQuery ZoneActionResult.fail("활성 전쟁(WAR)이 없어 공성을 개시할 수 없습니다 (INV-ZONE-004).")
                        } else {
                            val caller = actorUuid
                                ?: return@dbQuery ZoneActionResult.fail("전쟁 공성 전환에는 인증된 공격측 길드원 신원이 필요합니다.")
                            findActiveWarUpdatedAtForActor(jdbc, caller, ownerGuildId)
                                ?: return@dbQuery ZoneActionResult.fail("대상 길드와 활성 전쟁(WAR) 중인 적대 길드원만 공성을 개시할 수 있습니다 (INV-ZONE-004).")
                        }
                        if (!ZoneShieldEvaluator.isWarPastGrace(relevantWarUpdatedAt, schedule.warGraceHours, now)) {
                            return@dbQuery ZoneActionResult.fail("전쟁 유예 시간(${schedule.warGraceHours}시간)이 아직 종료되지 않았습니다 (INV-ZONE-004).")
                        }
                        val remainingWindow = ZoneShieldEvaluator.remainingVulnerabilityDuration(schedule, now)
                            ?: return@dbQuery ZoneActionResult.fail("현재 시각은 방어측 방어막 취약 시간대(Shield Timer)가 아닙니다 (INV-ZONE-004).")

                        // Protoss Plasma Shield invariant: cannot jump straight to BREACHED while Shield HP > 0!
                        if (targetState == ZoneOperationalState.BREACHED && !schedule.shieldInvulnerable && schedule.shieldHp > 0L) {
                            return@dbQuery ZoneActionResult.fail(
                                "방어막 잔여 체력(${schedule.shieldHp}/${schedule.shieldMaxHp})이 남아 있습니다. 먼저 SHIELD_ENGAGED로 공성을 개시해 방어막을 파괴하세요!"
                            )
                        }
                        if (schedule.shieldInvulnerable) {
                            return@dbQuery ZoneActionResult.fail("영구 과충전(무적) 방어막 구역은 공성으로 전환할 수 없습니다.")
                        }

                        // Strictly bound siege duration to the remaining Shield Timer window (never permanent NULL!)
                        effectiveDuration = if (duration == null) {
                            remainingWindow
                        } else if (duration > remainingWindow) {
                            remainingWindow
                        } else {
                            duration
                        }
                    }
                    ZoneStateReason.MANUAL -> {
                        return@dbQuery ZoneActionResult.fail("길드 함선/거점은 수동으로 ${targetState.name} 전환할 수 없습니다 (INV-ZONE-004).")
                    }
                }
            } else if (targetState == ZoneOperationalState.DUEL_COMBAT && !isAdminOverride) {
                // Audit C-05: Non-admin DUEL_COMBAT requires DUEL reason, verified mutual-duel SPI, no active WAR, and bounded duration.
                if (reason != ZoneStateReason.DUEL) {
                    return@dbQuery ZoneActionResult.fail(
                        "DUEL_COMBAT 상태는 수동(MANUAL)으로 설정할 수 없으며 상호 합의된 결투(DUEL)를 통해서만 진입할 수 있습니다 (INV-ZONE-004)."
                    )
                }
                if (actorUuid == null || !canManageZone(jdbc, actorUuid, false, zone, leaderUuid)) {
                    return@dbQuery ZoneActionResult.fail("결투 상태 전환 권한이 없습니다.")
                }
                if (zone.ownerGuildId != null && hasAnyActiveWar(jdbc, zone.ownerGuildId)) {
                    return@dbQuery ZoneActionResult.fail("활성 전쟁(WAR) 중인 길드 구역은 결투(DUEL_COMBAT)를 개시할 수 없습니다 (INV-ZONE-004).")
                }
                if (!duelVerifier.isMutualDuelAuthorized(zoneId, actorUuid, now)) {
                    return@dbQuery ZoneActionResult.fail("상호 합의된 유효 결투 계약이 확인되지 않아 DUEL_COMBAT으로 전환할 수 없습니다 (INV-ZONE-004).")
                }
                val requestedDuelDuration = duration ?: DEFAULT_DUEL_DURATION
                if (requestedDuelDuration > MAX_DUEL_DURATION) {
                    return@dbQuery ZoneActionResult.fail(
                        "결투(DUEL_COMBAT) 지속 시간은 최대 ${MAX_DUEL_DURATION.toMinutes()}분 이하여야 합니다 (INV-ZONE-004)."
                    )
                }
                effectiveDuration = requestedDuelDuration
            } else {
                if (!isAdmin && (actorUuid == null || !canManageZone(jdbc, actorUuid, false, zone, leaderUuid))) {
                    return@dbQuery ZoneActionResult.fail("구역 운용 상태를 변경할 권한이 없습니다.")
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
            snapshotCache.refreshBestEffort(db)
        }
        return result
    }

    // -------------------------------------------------------------------------
    // Protoss Plasma Shield HP Persistence, Collapse & Resource-Powered Battery
    // -------------------------------------------------------------------------

    /**
     * Asynchronously checkpoints in-memory shield HP to PostgreSQL (`C-08`).
     * When [expectedEpoch] is provided, enforces BOTH `shield_epoch = ?` AND monotonic downward `shield_hp > ?`
     * so a stale async checkpoint can NEVER overwrite a newer paid Shield Battery recharge or admin config!
     */
    suspend fun persistShieldHpCheckpoint(
        zoneId: UUID,
        currentHp: Long,
        expectedEpoch: Long? = null
    ): Boolean = db.dbQuery {
        val jdbc = connection.connection as Connection
        val clampedHp = currentHp.coerceAtLeast(0L)
        if (expectedEpoch != null) {
            jdbc.prepareStatement(
                """
                UPDATE zone_shield_schedules
                SET shield_hp = LEAST(shield_max_hp, GREATEST(0, ?)),
                    updated_at = NOW()
                WHERE zone_id = ?
                  AND shield_invulnerable = FALSE
                  AND shield_epoch = ?
                  AND shield_hp > LEAST(shield_max_hp, GREATEST(0, ?))
                """.trimIndent()
            ).use { stmt ->
                stmt.setLong(1, clampedHp)
                stmt.setObject(2, zoneId)
                stmt.setLong(3, expectedEpoch)
                stmt.setLong(4, clampedHp)
                stmt.executeUpdate() > 0
            }
        } else {
            jdbc.prepareStatement(
                """
                UPDATE zone_shield_schedules
                SET shield_hp = LEAST(shield_max_hp, GREATEST(0, ?)),
                    updated_at = NOW()
                WHERE zone_id = ?
                  AND shield_invulnerable = FALSE
                  AND shield_hp > LEAST(shield_max_hp, GREATEST(0, ?))
                """.trimIndent()
            ).use { stmt ->
                stmt.setLong(1, clampedHp)
                stmt.setObject(2, zoneId)
                stmt.setLong(3, clampedHp)
                stmt.executeUpdate() > 0
            }
        }
    }

    /**
     * Persists multiple dirty shield HP checkpoints in a single PostgreSQL transaction using JDBC batching (`O-09`),
     * ordered deterministically by `zone_id` to prevent lock-order inversions.
     */
    suspend fun persistShieldHpCheckpointsBatch(
        checkpoints: Map<UUID, ShieldCheckpoint>
    ): Int {
        if (checkpoints.isEmpty()) return 0
        return db.dbQuery {
            val jdbc = connection.connection as Connection
            val ordered = checkpoints.entries.sortedBy { it.key }
            jdbc.prepareStatement(
                """
                UPDATE zone_shield_schedules
                SET shield_hp = LEAST(shield_max_hp, GREATEST(0, ?)),
                    updated_at = NOW()
                WHERE zone_id = ?
                  AND shield_invulnerable = FALSE
                  AND shield_epoch = ?
                  AND shield_hp > LEAST(shield_max_hp, GREATEST(0, ?))
                """.trimIndent()
            ).use { stmt ->
                for ((zoneId, cp) in ordered) {
                    val clampedHp = cp.hp.coerceAtLeast(0L)
                    stmt.setLong(1, clampedHp)
                    stmt.setObject(2, zoneId)
                    stmt.setLong(3, cp.epoch)
                    stmt.setLong(4, clampedHp)
                    stmt.addBatch()
                }
                stmt.executeBatch().count { it > 0 }
            }
        }
    }

    /**
     * Atomically collapses a `SHIELD_ENGAGED` (or `DUEL_COMBAT`) zone to `BREACHED` when Protoss Shield HP reaches 0,
     * setting a 30-second overload reboot lockout (`shield_reboot_locked_until`) and advancing `shield_epoch` (`C-08`).
     */
    suspend fun collapseShieldToBreached(
        zoneId: UUID,
        nowOverride: Instant? = null
    ): ZoneActionResult<ZoneOperationalState> {
        var committedEpoch: Long? = null
        val result: ZoneActionResult<ZoneOperationalState> = db.dbQuery {
            val jdbc = connection.connection as Connection
            val preGuildId = findZoneOwnerGuildId(jdbc, zoneId)
            if (preGuildId != null) lockGuildLeader(jdbc, preGuildId)
            val zone = lockZoneForUpdate(jdbc, zoneId)
                ?: return@dbQuery ZoneActionResult.fail("존재하지 않는 구역입니다.")
            val schedule = loadShieldScheduleForUpdate(jdbc, zoneId)
                ?: return@dbQuery ZoneActionResult.fail("방어막 스케줄이 존재하지 않습니다.")
            if (schedule.shieldInvulnerable) {
                return@dbQuery ZoneActionResult.fail("무적 방어막 구역은 붕괴되지 않습니다.")
            }

            val now = nowOverride ?: fetchDbNow(jdbc)
            val effectiveState = if (zone.stateExpiresAt != null && !now.isBefore(zone.stateExpiresAt)) {
                ZoneOperationalState.SAFE_HARBOR
            } else {
                zone.operationalState
            }
            if (effectiveState != ZoneOperationalState.SHIELD_ENGAGED && effectiveState != ZoneOperationalState.DUEL_COMBAT) {
                return@dbQuery ZoneActionResult.fail("현재 방어막 교전 상태가 아닙니다 (${effectiveState.name}).")
            }

            val lockoutUntil = now.plus(ZoneShieldEvaluator.SHIELD_REBOOT_LOCKOUT)
            committedEpoch = jdbc.prepareStatement(
                """
                UPDATE zone_shield_schedules
                SET shield_hp = 0,
                    shield_epoch = shield_epoch + 1,
                    shield_reboot_locked_until = ?,
                    updated_at = NOW()
                WHERE zone_id = ?
                RETURNING shield_epoch
                """.trimIndent()
            ).use { stmt ->
                stmt.setTimestamp(1, Timestamp.from(lockoutUntil))
                stmt.setObject(2, zoneId)
                stmt.executeQuery().use { rs ->
                    if (rs.next()) rs.getLong("shield_epoch") else schedule.shieldEpoch + 1L
                }
            }

            jdbc.prepareStatement(
                """
                UPDATE zones
                SET operational_state = 'BREACHED',
                    updated_at = NOW()
                WHERE zone_id = ?
                """.trimIndent()
            ).use { stmt ->
                stmt.setObject(1, zoneId)
                stmt.executeUpdate()
            }

            recordAudit(jdbc, zoneId, "SHIELD_COLLAPSED", null, null, """{"lockoutSeconds":${ZoneShieldEvaluator.SHIELD_REBOOT_LOCKOUT.seconds}}""")
            ZoneActionResult.ok("구역 '${zone.zoneKey}'의 프로토스 방어막이 붕괴되어 BREACHED 상태에 진입했습니다!", ZoneOperationalState.BREACHED)
        }
        if (result.success) {
            shieldCombatEngine?.applyAuthoritativeHp(
                zoneId = zoneId,
                newHp = 0L,
                maxHp = shieldCombatEngine.maxHp(zoneId).coerceAtLeast(1L),
                invulnerable = false,
                newEpoch = committedEpoch
            )
            snapshotCache.refreshBestEffort(db)
        }
        return result
    }

    /**
     * Resource-powered Protoss Shield Battery recharge (`ADR-016`, `INV-CNC-002`, `C-08`):
     * - No free auto-regen; defenders spend atomic `users.balance` coins (or future Phase 3B battery cells via [costProvider]).
     * - Global lock DAG strictly preserved: `users` -> `guilds` -> `zones` -> `zone_shield_schedules`.
     * - Advances `shield_epoch = shield_epoch + 1` so stale async checkpoints can never clobber paid HP, and applies
     *   an additive delta to live combat memory so concurrent hits during the DB TX are never erased.
     */
    suspend fun rechargeShieldBattery(
        actorUuid: UUID,
        isAdmin: Boolean,
        zoneId: UUID,
        requestedHp: Long,
        costProvider: ShieldBatteryCostProvider = ShieldBatteryCostProvider.DEFAULT,
        nowOverride: Instant? = null
    ): ZoneActionResult<ShieldRechargeResult> {
        if (requestedHp <= 0L || requestedHp > MAX_SHIELD_HP) {
            return ZoneActionResult.fail("충전할 실드 HP는 1 이상 ${MAX_SHIELD_HP} 이하여야 합니다.")
        }

        val result: ZoneActionResult<ShieldRechargeResult> = db.dbQuery {
            val jdbc = connection.connection as Connection
            // Global lock order: 1. users -> 2. guilds -> 3. zones -> 4. zone_shield_schedules
            val currentBalance = lockUserBalanceForUpdate(jdbc, actorUuid)
                ?: return@dbQuery ZoneActionResult.fail("플레이어 계정을 찾을 수 없습니다.")

            val preGuildId = findZoneOwnerGuildId(jdbc, zoneId)
            val leaderUuid = if (preGuildId != null) lockGuildLeader(jdbc, preGuildId) else null
            val zone = lockZoneForUpdate(jdbc, zoneId)
                ?: return@dbQuery ZoneActionResult.fail("존재하지 않는 구역입니다.")

            val authorized = isAdmin ||
                canManageZone(jdbc, actorUuid, false, zone, leaderUuid) ||
                (zone.ownerGuildId != null && isMemberOfGuild(jdbc, actorUuid, zone.ownerGuildId))
            if (!authorized) {
                return@dbQuery ZoneActionResult.fail("이 구역의 실드 배터리를 충전할 권한이 없습니다.")
            }

            val schedule = loadShieldScheduleForUpdate(jdbc, zoneId)
                ?: return@dbQuery ZoneActionResult.fail("방어막 스케줄이 존재하지 않는 구역입니다.")
            if (schedule.shieldInvulnerable || schedule.shieldMaxHp <= 0L) {
                return@dbQuery ZoneActionResult.fail("영구 과충전(무적) 방어막은 별도 충전이 필요하지 않습니다.")
            }

            // Use the lower of DB HP and live combat HP if combat engine is actively taking hits
            val effectiveCurrentHp = shieldCombatEngine?.currentHp(zoneId)?.coerceIn(0L, schedule.shieldHp) ?: schedule.shieldHp
            val missingHp = (schedule.shieldMaxHp - effectiveCurrentHp).coerceAtLeast(0L)
            if (missingHp <= 0L) {
                return@dbQuery ZoneActionResult.fail("방어막이 이미 최대치(${schedule.shieldMaxHp} HP)입니다.")
            }
            val hpToAdd = requestedHp.coerceAtMost(missingHp)
            val nextHp = effectiveCurrentHp + hpToAdd

            val now = nowOverride ?: fetchDbNow(jdbc)
            val isWindowStillActive = zone.stateExpiresAt == null || now.isBefore(zone.stateExpiresAt)
            val currentEffectiveState = if (!isWindowStillActive) ZoneOperationalState.SAFE_HARBOR else zone.operationalState

            var rebootedState: ZoneOperationalState? = null
            if (currentEffectiveState == ZoneOperationalState.BREACHED) {
                val lockedUntil = schedule.shieldRebootLockedUntil
                if (!isAdmin && lockedUntil != null && now.isBefore(lockedUntil)) {
                    val remainingSec = Duration.between(now, lockedUntil).seconds.coerceAtLeast(1L)
                    return@dbQuery ZoneActionResult.fail(
                        "방어막 붕괴 과부하 락아웃 중입니다 (${remainingSec}초 후 배터리 재가동 가능)."
                    )
                }
                val minReboot = ZoneShieldEvaluator.minRebootHp(schedule.shieldMaxHp)
                if (nextHp < minReboot) {
                    return@dbQuery ZoneActionResult.fail(
                        "붕괴된 방어막을 재가동하려면 최소 ${minReboot} HP(최대 실드의 25%) 이상 일괄 충전해야 합니다."
                    )
                }
                rebootedState = if (isWindowStillActive &&
                    (zone.stateReason == ZoneStateReason.WAR_SHIELD_TIMER || zone.stateReason == ZoneStateReason.DUEL)
                ) {
                    ZoneOperationalState.SHIELD_ENGAGED
                } else {
                    ZoneOperationalState.SAFE_HARBOR
                }
            }

            val coinCost = if (isAdmin) {
                0L
            } else {
                try {
                    costProvider.calculateCoinCost(zone, hpToAdd)
                } catch (_: ArithmeticException) {
                    return@dbQuery ZoneActionResult.fail("실드 배터리 비용 계산 범위를 초과했습니다.")
                }
            }
            if (coinCost < 0L) {
                return@dbQuery ZoneActionResult.fail("실드 배터리 비용이 유효하지 않습니다.")
            }
            if (coinCost > 0L) {
                if (currentBalance < coinCost) {
                    return@dbQuery ZoneActionResult.fail("잔고가 부족합니다 (필요: ${coinCost} 코인, 보유: ${currentBalance} 코인).")
                }
                jdbc.prepareStatement("UPDATE users SET balance = balance - ? WHERE uuid = ? AND balance >= ?").use { stmt ->
                    stmt.setLong(1, coinCost)
                    stmt.setObject(2, actorUuid)
                    stmt.setLong(3, coinCost)
                    val debited = stmt.executeUpdate()
                    if (debited == 0) {
                        return@dbQuery ZoneActionResult.fail("잔고 차감에 실패했습니다.")
                    }
                }
            }

            val nextEpoch = jdbc.prepareStatement(
                """
                UPDATE zone_shield_schedules
                SET shield_hp = ?,
                    shield_epoch = shield_epoch + 1,
                    shield_reboot_locked_until = CASE WHEN ? THEN NULL ELSE shield_reboot_locked_until END,
                    updated_by = ?,
                    updated_at = NOW()
                WHERE zone_id = ?
                RETURNING shield_epoch
                """.trimIndent()
            ).use { stmt ->
                stmt.setLong(1, nextHp)
                stmt.setBoolean(2, rebootedState != null)
                stmt.setObject(3, actorUuid)
                stmt.setObject(4, zoneId)
                stmt.executeQuery().use { rs ->
                    if (rs.next()) rs.getLong("shield_epoch") else schedule.shieldEpoch + 1L
                }
            }

            if (rebootedState != null) {
                jdbc.prepareStatement(
                    """
                    UPDATE zones
                    SET operational_state = ?,
                        updated_at = NOW()
                    WHERE zone_id = ?
                    """.trimIndent()
                ).use { stmt ->
                    stmt.setString(1, rebootedState.name)
                    stmt.setObject(2, zoneId)
                    stmt.executeUpdate()
                }
            }

            val eventType = if (rebootedState != null) "SHIELD_REBOOTED" else "SHIELD_RECHARGED"
            recordAudit(
                jdbc,
                zoneId,
                eventType,
                actorUuid,
                null,
                """{"addedHp":$hpToAdd,"currentHp":$nextHp,"maxHp":${schedule.shieldMaxHp},"cost":$coinCost,"epoch":$nextEpoch,"rebooted":"${rebootedState?.name ?: ""}"}"""
            )

            val msg = if (rebootedState != null) {
                "실드 배터리 ${hpToAdd} HP 충전(${coinCost} 코인)! 방어막이 ${rebootedState.name} 상태로 재가동되었습니다 (${nextHp}/${schedule.shieldMaxHp} HP)."
            } else {
                "실드 배터리 ${hpToAdd} HP 충전 완료(${coinCost} 코인): ${nextHp}/${schedule.shieldMaxHp} HP"
            }
            ZoneActionResult.ok(
                msg,
                ShieldRechargeResult(
                    zoneId = zoneId,
                    previousHp = effectiveCurrentHp,
                    currentHp = nextHp,
                    maxHp = schedule.shieldMaxHp,
                    costPaid = coinCost,
                    rebootedState = rebootedState,
                    addedHp = hpToAdd,
                    shieldEpoch = nextEpoch
                )
            )
        }

        if (result.success && result.data != null) {
            val d = result.data
            // Audit C-08: Use additive recharge delta so combat hits absorbed during the DB TX are never erased.
            shieldCombatEngine?.applyRechargeDelta(
                zoneId = zoneId,
                addedHp = d.addedHp,
                maxHp = d.maxHp,
                newEpoch = d.shieldEpoch,
                invulnerable = false
            )
            snapshotCache.refreshBestEffort(db)
        }
        return result
    }

    /**
     * Admin configuration for Protoss Plasma Shield capacity/invulnerability (also enables `ADR-012` Mothership Cataclysm defense events).
     */
    suspend fun configureShieldParams(
        actorUuid: UUID,
        isAdmin: Boolean,
        zoneId: UUID,
        maxHp: Long,
        currentHp: Long = maxHp,
        invulnerable: Boolean = false
    ): ZoneActionResult<ZoneShieldScheduleRecord> {
        if (!isAdmin) return ZoneActionResult.fail("방어막 용량 및 무적 모드는 관리자만 구성할 수 있습니다.")
        if (maxHp !in 0L..MAX_SHIELD_HP) {
            return ZoneActionResult.fail("최대 실드 HP는 0~${MAX_SHIELD_HP} 사이여야 합니다.")
        }
        val clampedHp = currentHp.coerceIn(0L, maxHp)

        val result = db.dbQuery {
            val jdbc = connection.connection as Connection
            // H-17: Global lock DAG users -> guilds -> zones
            ensureUserRow(jdbc, actorUuid)
            lockUser(jdbc, actorUuid)
            val preGuildId = findZoneOwnerGuildId(jdbc, zoneId)
            if (preGuildId != null) lockGuildLeader(jdbc, preGuildId)
            val zone = lockZoneForNoKeyUpdate(jdbc, zoneId)
                ?: return@dbQuery ZoneActionResult.fail("존재하지 않는 구역입니다.")

            val updated = jdbc.prepareStatement(
                """
                INSERT INTO zone_shield_schedules
                    (zone_id, active_day_mask, active_start_minute_utc, active_duration_minutes,
                     war_grace_hours, shield_max_hp, shield_hp, shield_reboot_locked_until, shield_invulnerable, shield_epoch, updated_by, updated_at)
                VALUES (?, 127, 720, 120, 24, ?, ?, NULL, ?, 1, ?, NOW())
                ON CONFLICT (zone_id) DO UPDATE
                    SET shield_max_hp = EXCLUDED.shield_max_hp,
                        shield_hp = EXCLUDED.shield_hp,
                        shield_reboot_locked_until = NULL,
                        shield_invulnerable = EXCLUDED.shield_invulnerable,
                        shield_epoch = zone_shield_schedules.shield_epoch + 1,
                        updated_by = EXCLUDED.updated_by,
                        updated_at = NOW()
                RETURNING active_day_mask, active_start_minute_utc, active_duration_minutes,
                          pending_day_mask, pending_start_minute_utc, pending_duration_minutes, pending_effective_at,
                          war_grace_hours, shield_max_hp, shield_hp, shield_reboot_locked_until, shield_invulnerable, shield_epoch
                """.trimIndent()
            ).use { stmt ->
                stmt.setObject(1, zoneId)
                stmt.setLong(2, maxHp)
                stmt.setLong(3, clampedHp)
                stmt.setBoolean(4, invulnerable)
                stmt.setObject(5, actorUuid)
                stmt.executeQuery().use { rs ->
                    rs.next()
                    ZoneShieldScheduleRecord(
                        zoneId = zoneId,
                        activeDayMask = rs.getInt("active_day_mask"),
                        activeStartMinuteUtc = rs.getInt("active_start_minute_utc"),
                        activeDurationMinutes = rs.getInt("active_duration_minutes"),
                        pendingDayMask = rs.getObject("pending_day_mask")?.let { (it as Number).toInt() },
                        pendingStartMinuteUtc = rs.getObject("pending_start_minute_utc")?.let { (it as Number).toInt() },
                        pendingDurationMinutes = rs.getObject("pending_duration_minutes")?.let { (it as Number).toInt() },
                        pendingEffectiveAt = rs.getTimestamp("pending_effective_at")?.toInstant(),
                        warGraceHours = rs.getInt("war_grace_hours"),
                        shieldMaxHp = rs.getLong("shield_max_hp"),
                        shieldHp = rs.getLong("shield_hp"),
                        shieldRebootLockedUntil = rs.getTimestamp("shield_reboot_locked_until")?.toInstant(),
                        shieldInvulnerable = rs.getBoolean("shield_invulnerable"),
                        shieldEpoch = rs.getLong("shield_epoch")
                    )
                }
            }
            recordAudit(jdbc, zoneId, "SHIELD_CONFIGURED", actorUuid, null, """{"maxHp":$maxHp,"hp":$clampedHp,"invulnerable":$invulnerable,"epoch":${updated.shieldEpoch}}""")
            ZoneActionResult.ok("구역 '${zone.zoneKey}' 방어막 설정 완료 (${clampedHp}/${maxHp} HP, invulnerable=$invulnerable).", updated)
        }
        if (result.success && result.data != null) {
            shieldCombatEngine?.applyAuthoritativeHp(
                zoneId = zoneId,
                newHp = result.data.shieldHp,
                maxHp = result.data.shieldMaxHp,
                invulnerable = result.data.shieldInvulnerable,
                newEpoch = result.data.shieldEpoch
            )
            snapshotCache.refreshBestEffort(db)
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

    private fun ensureUserRow(jdbc: Connection, userUuid: UUID) {
        jdbc.prepareStatement(
            "INSERT INTO users (uuid, username) VALUES (?, ?) ON CONFLICT (uuid) DO NOTHING"
        ).use { stmt ->
            stmt.setObject(1, userUuid)
            stmt.setString(2, "user_${userUuid.toString().substring(0, 12)}")
            stmt.executeUpdate()
        }
    }

    private fun lockUser(jdbc: Connection, userUuid: UUID): Boolean =
        jdbc.prepareStatement("SELECT uuid FROM users WHERE uuid = ? FOR NO KEY UPDATE").use { stmt ->
            stmt.setObject(1, userUuid)
            stmt.executeQuery().use { it.next() }
        }

    private fun lockUsersCanonical(jdbc: Connection, userUuids: List<UUID>): Boolean {
        val distinct = userUuids.distinct()
        if (distinct.isEmpty()) return true
        var count = 0
        val arr = jdbc.createArrayOf("uuid", distinct.toTypedArray())
        try {
            jdbc.prepareStatement(
                "SELECT uuid FROM users WHERE uuid = ANY(?) ORDER BY uuid FOR NO KEY UPDATE"
            ).use { stmt ->
                stmt.setArray(1, arr)
                stmt.executeQuery().use { rs ->
                    while (rs.next()) count++
                }
            }
        } finally {
            arr.free()
        }
        return count == distinct.size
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

    private fun findZoneParentId(jdbc: Connection, zoneId: UUID): UUID? =
        jdbc.prepareStatement("SELECT parent_zone_id FROM zones WHERE zone_id = ?").use { stmt ->
            stmt.setObject(1, zoneId)
            stmt.executeQuery().use { rs ->
                if (rs.next()) rs.getObject("parent_zone_id", UUID::class.java) else null
            }
        }

    private fun lockZoneForNoKeyUpdate(jdbc: Connection, zoneId: UUID): ZoneRecord? =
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
            FOR NO KEY UPDATE
            """.trimIndent()
        ).use { stmt ->
            stmt.setObject(1, zoneId)
            stmt.executeQuery().use { rs ->
                if (rs.next()) readZoneRecord(rs) else null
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

    private fun lockUserBalanceForUpdate(jdbc: Connection, userUuid: UUID): Long? =
        jdbc.prepareStatement("SELECT balance FROM users WHERE uuid = ? FOR NO KEY UPDATE").use { stmt ->
            stmt.setObject(1, userUuid)
            stmt.executeQuery().use { rs ->
                if (rs.next()) rs.getLong("balance") else null
            }
        }

    private fun countGuildRootZones(jdbc: Connection, guildId: UUID): Int =
        jdbc.prepareStatement(
            "SELECT COUNT(*) AS cnt FROM zones WHERE owner_guild_id = ? AND parent_zone_id IS NULL"
        ).use { stmt ->
            stmt.setObject(1, guildId)
            stmt.executeQuery().use { rs ->
                if (rs.next()) rs.getInt("cnt") else 0
            }
        }

    private fun hasUserExclusiveLeaseInSubtree(jdbc: Connection, zoneId: UUID, tenantUuid: UUID): Boolean =
        jdbc.prepareStatement(
            """
            SELECT 1 FROM zone_leases
            WHERE tenant_uuid = ?
              AND lease_type IN ('CABIN_LEASE', 'DOCK_LEASE')
              AND revoked_at IS NULL
              AND grace_ends_at > NOW()
              AND (zone_id = ? OR zone_id IN (SELECT zone_id FROM zones WHERE parent_zone_id = ?))
            LIMIT 1
            """.trimIndent()
        ).use { stmt ->
            stmt.setObject(1, tenantUuid)
            stmt.setObject(2, zoneId)
            stmt.setObject(3, zoneId)
            stmt.executeQuery().use { it.next() }
        }

    private fun hasActiveOrGraceExclusiveLeaseInSubtree(jdbc: Connection, zoneId: UUID): Boolean =
        jdbc.prepareStatement(
            """
            SELECT 1 FROM zone_leases
            WHERE lease_type IN ('CABIN_LEASE', 'DOCK_LEASE')
              AND revoked_at IS NULL
              AND grace_ends_at > NOW()
              AND (zone_id = ? OR zone_id IN (SELECT zone_id FROM zones WHERE parent_zone_id = ?))
            LIMIT 1
            """.trimIndent()
        ).use { stmt ->
            stmt.setObject(1, zoneId)
            stmt.setObject(2, zoneId)
            stmt.executeQuery().use { it.next() }
        }

    private fun isMemberOfGuild(jdbc: Connection, userUuid: UUID, guildId: UUID): Boolean =
        jdbc.prepareStatement("SELECT 1 FROM guild_members WHERE guild_id = ? AND user_uuid = ? LIMIT 1").use { stmt ->
            stmt.setObject(1, guildId)
            stmt.setObject(2, userUuid)
            stmt.executeQuery().use { it.next() }
        }

    private fun loadShieldSchedule(jdbc: Connection, zoneId: UUID): ZoneShieldScheduleRecord? =
        loadShieldScheduleInternal(jdbc, zoneId, forUpdate = false)

    private fun loadShieldScheduleForUpdate(jdbc: Connection, zoneId: UUID): ZoneShieldScheduleRecord? =
        loadShieldScheduleInternal(jdbc, zoneId, forUpdate = true)

    private fun loadShieldScheduleInternal(jdbc: Connection, zoneId: UUID, forUpdate: Boolean): ZoneShieldScheduleRecord? {
        val lockClause = if (forUpdate) " FOR UPDATE" else ""
        return jdbc.prepareStatement(
            """
            SELECT active_day_mask, active_start_minute_utc, active_duration_minutes,
                   pending_day_mask, pending_start_minute_utc, pending_duration_minutes, pending_effective_at,
                   war_grace_hours, shield_max_hp, shield_hp, shield_reboot_locked_until, shield_invulnerable, shield_epoch
            FROM zone_shield_schedules
            WHERE zone_id = ?$lockClause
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
                    warGraceHours = rs.getInt("war_grace_hours"),
                    shieldMaxHp = rs.getLong("shield_max_hp"),
                    shieldHp = rs.getLong("shield_hp"),
                    shieldRebootLockedUntil = rs.getTimestamp("shield_reboot_locked_until")?.toInstant(),
                    shieldInvulnerable = rs.getBoolean("shield_invulnerable"),
                    shieldEpoch = rs.getLong("shield_epoch")
                )
            }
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
        private val logger = LoggerFactory.getLogger(ZoneService::class.java)
        private val ZONE_KEY_REGEX = Regex("^[a-z0-9][a-z0-9._-]{1,63}$")

        /**
         * `:zone-protection` implementation of [prd.minecraft.suit.social.GuildDisbandGuard] (`H-05`).
         * Runs inside `SocialService.disbandGuild`'s transaction after `guilds(guildId)` is locked `FOR UPDATE`.
         *
         * - Rejects disbanding if any guild-owned zone/subzone still has an active or `EVICTION_GRACE` lease (`INV-ZONE-005`),
         *   or is in active `SHIELD_ENGAGED`/`BREACHED`/`DUEL_COMBAT`, or if the guild has an active `WAR` (`INV-ZONE-004`).
         * - If only peaceful, unleased empty zones remain, records audit events and deletes them cleanly inside the same TX.
         */
        fun validateAndPrepareGuildDisband(jdbc: Connection, guildId: UUID): String? {
            data class LockedGuildZone(
                val zoneId: UUID,
                val zoneKey: String,
                val operationalState: ZoneOperationalState,
                val stateExpiresAt: Instant?
            )
            // Obey global lock DAG: guilds -> zones (parent first, then zone_id ASC, FOR UPDATE)
            val ownedZones = ArrayList<LockedGuildZone>()
            jdbc.prepareStatement(
                """
                SELECT zone_id, zone_key, operational_state, state_expires_at
                FROM zones
                WHERE owner_guild_id = ?
                ORDER BY (parent_zone_id IS NOT NULL) ASC, zone_id ASC
                FOR UPDATE
                """.trimIndent()
            ).use { stmt ->
                stmt.setObject(1, guildId)
                stmt.executeQuery().use { rs ->
                    while (rs.next()) {
                        ownedZones.add(
                            LockedGuildZone(
                                zoneId = rs.getObject("zone_id", UUID::class.java),
                                zoneKey = rs.getString("zone_key"),
                                operationalState = ZoneOperationalState.valueOf(rs.getString("operational_state")),
                                stateExpiresAt = rs.getTimestamp("state_expires_at")?.toInstant()
                            )
                        )
                    }
                }
            }
            if (ownedZones.isEmpty()) return null

            val hasActiveOrGraceLease = jdbc.prepareStatement(
                """
                SELECT 1
                FROM zone_leases zl
                JOIN zones z ON z.zone_id = zl.zone_id
                WHERE (z.owner_guild_id = ? OR z.parent_zone_id IN (SELECT zone_id FROM zones WHERE owner_guild_id = ?))
                  AND zl.revoked_at IS NULL
                  AND zl.grace_ends_at > NOW()
                LIMIT 1
                """.trimIndent()
            ).use { stmt ->
                stmt.setObject(1, guildId)
                stmt.setObject(2, guildId)
                stmt.executeQuery().use { it.next() }
            }
            if (hasActiveOrGraceLease) {
                return "활성 또는 반출 유예 중인 임대가 남아 있는 구역이 있어 길드를 해산할 수 없습니다 (INV-ZONE-005)."
            }

            val now = jdbc.prepareStatement("SELECT NOW() AS now_ts").use { stmt ->
                stmt.executeQuery().use { rs ->
                    rs.next()
                    rs.getTimestamp("now_ts").toInstant()
                }
            }
            val underActiveCombat = ownedZones.any { z ->
                val effective = if (z.stateExpiresAt != null && !now.isBefore(z.stateExpiresAt)) {
                    ZoneOperationalState.SAFE_HARBOR
                } else {
                    z.operationalState
                }
                effective == ZoneOperationalState.SHIELD_ENGAGED ||
                    effective == ZoneOperationalState.BREACHED ||
                    effective == ZoneOperationalState.DUEL_COMBAT
            }
            if (underActiveCombat) {
                return "공성(SHIELD_ENGAGED/BREACHED) 또는 결투(DUEL_COMBAT) 진행 중인 구역이 있어 길드를 해산할 수 없습니다 (INV-ZONE-004)."
            }

            val hasActiveWar = jdbc.prepareStatement(
                "SELECT 1 FROM guild_diplomacy WHERE (guild_a = ? OR guild_b = ?) AND status = 'WAR' LIMIT 1"
            ).use { stmt ->
                stmt.setObject(1, guildId)
                stmt.setObject(2, guildId)
                stmt.executeQuery().use { it.next() }
            }
            if (hasActiveWar) {
                return "활성 전쟁(WAR) 진행 중이며 방어 구역이 남아 있어 길드를 해산할 수 없습니다 (INV-ZONE-004)."
            }

            // Peaceful unleased zones only: record audit events and delete explicitly before DELETE FROM guilds
            for (z in ownedZones) {
                jdbc.prepareStatement(
                    """
                    INSERT INTO zone_audit_events (event_id, zone_id, event_type, actor_uuid, target_uuid, payload_json, created_at)
                    VALUES (?, NULL, 'ZONE_DELETED_BY_GUILD_DISBAND', NULL, NULL, ?, NOW())
                    """.trimIndent()
                ).use { stmt ->
                    stmt.setObject(1, UUID.randomUUID())
                    stmt.setString(2, """{"zoneId":"${z.zoneId}","zoneKey":"${z.zoneKey}","guildId":"$guildId"}""")
                    stmt.executeUpdate()
                }
            }
            jdbc.prepareStatement("DELETE FROM zones WHERE owner_guild_id = ?").use { stmt ->
                stmt.setObject(1, guildId)
                stmt.executeUpdate()
            }
            return null
        }
        val LEASE_PROTECTED_DESTRUCTIVE_FLAGS: Set<ZoneFlag> = setOf(
            ZoneFlag.EXPLOSION_BLOCK_DAMAGE,
            ZoneFlag.EXPLOSION_ENTITY_DAMAGE,
            ZoneFlag.FIRE_SPREAD,
            ZoneFlag.FLUID_FLOW,
            ZoneFlag.PISTON_CROSS_BOUNDARY,
            ZoneFlag.PVP_DAMAGE,
            ZoneFlag.BLOCK_BREAK,
            ZoneFlag.BLOCK_PLACE,
            ZoneFlag.CONTAINER_ACCESS
        )
        val MIN_DURATION: Duration = Duration.ofSeconds(1)
        val MAX_LEASE_DURATION: Duration = Duration.ofDays(90)
        val DEFAULT_EVICTION_GRACE: Duration = Duration.ofHours(24)
        val MAX_GRACE_DURATION: Duration = Duration.ofDays(7)
        val MAX_BAN_DURATION: Duration = Duration.ofDays(365)
        val MAX_STATE_DURATION: Duration = Duration.ofDays(7)
        val DEFAULT_DUEL_DURATION: Duration = Duration.ofMinutes(30)
        val MAX_DUEL_DURATION: Duration = Duration.ofHours(2)

        const val MAX_ROOT_ZONES_PER_GUILD: Int = 8
        const val MAX_SUBZONES_PER_PARENT: Int = 64
        const val MAX_SHIELD_HP: Long = 10_000_000L
        const val MOTHERSHIP_DEFAULT_SHIELD_MAX_HP: Long = 50_000L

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
