package prd.minecraft.suit.zone

import prd.minecraft.suit.core.economy.SuitEconomyApi
import prd.minecraft.suit.database.DatabaseHandle
import prd.minecraft.suit.database.fetchDbNow
import prd.minecraft.suit.database.isPostgresUniqueViolation
import prd.minecraft.suit.database.jdbcConnection
import prd.minecraft.suit.social.CanonicalUuidPair
import prd.minecraft.suit.social.GuildPermission
import java.sql.Timestamp
import java.sql.Types
import java.time.Duration
import java.time.Instant
import java.util.UUID

/**
 * Root/subzone CRUD, flag, ACL, and ban operations extracted from [ZoneService] (`ADR-020` M1).
 */
internal class ZoneCrudService(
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
        priority: Int = ZoneService.defaultPriorityFor(zoneType),
        trespassPolicy: TrespassPolicy = ZoneService.defaultTrespassPolicyFor(zoneType),
        trespassGraceSeconds: Int = 10,
        evictionPoint: EvictionPoint? = null
    ): ZoneActionResult<ZoneRecord> {
        if (zoneType == ZoneType.GUILD_SUBZONE) {
            return ZoneActionResult.fail("하위 구역(GUILD_SUBZONE)은 createSubzone을 사용해야 합니다.")
        }
        val zoneKey = rawZoneKey.trim().lowercase()
        val displayName = rawDisplayName.trim()
        ZoneSqlSupport.validateZoneKey(zoneKey)?.let { return ZoneActionResult.fail(it) }
        ZoneSqlSupport.validateDisplayName(displayName)?.let { return ZoneActionResult.fail(it) }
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
        ZoneSqlSupport.validateBoundsLimits(bounds, isAdmin)?.let { return ZoneActionResult.fail(it) }

        val effectivePriority = if (isAdmin) priority else ZoneService.defaultPriorityFor(zoneType)

        val result = try {
            db.dbQuery {
                val jdbc = jdbcConnection()
                // H-17: Global lock DAG users (FOR NO KEY UPDATE) -> guilds (FOR UPDATE) -> zones
                if (actorUuid != null) {
                    SuitEconomyApi.ensureUserRow(jdbc, actorUuid)
                }
                if (ownerUserUuid != null && ownerUserUuid != actorUuid) {
                    val userPair = if (actorUuid != null) CanonicalUuidPair.of(actorUuid, ownerUserUuid) else null
                    if (userPair != null) {
                        if (!SuitEconomyApi.lockUsersCanonical(jdbc, listOf(userPair.first, userPair.second))) {
                            return@dbQuery ZoneActionResult.fail("소유자 플레이어 계정을 찾을 수 없습니다.")
                        }
                    } else if (!SuitEconomyApi.lockUserForNoKeyUpdate(jdbc, ownerUserUuid)) {
                        return@dbQuery ZoneActionResult.fail("소유자 플레이어 계정을 찾을 수 없습니다.")
                    }
                } else if (actorUuid != null) {
                    SuitEconomyApi.lockUserForNoKeyUpdate(jdbc, actorUuid)
                }

                if (ownerGuildId != null) {
                    val leaderUuid = ZoneSqlSupport.lockGuildLeader(jdbc, ownerGuildId)
                        ?: return@dbQuery ZoneActionResult.fail("소유 길드가 존재하지 않습니다.")
                    if (!isAdmin && (actorUuid == null || !ZoneSqlSupport.hasGuildPermission(jdbc, actorUuid, ownerGuildId, leaderUuid, GuildPermission.ZONE_MANAGE))) {
                        return@dbQuery ZoneActionResult.fail("길드 구역 관리(ZONE_MANAGE) 권한이 없습니다.")
                    }
                    if (!isAdmin) {
                        val rootCount = ZoneSqlSupport.countGuildRootZones(jdbc, ownerGuildId)
                        if (rootCount >= ZoneService.MAX_ROOT_ZONES_PER_GUILD) {
                            return@dbQuery ZoneActionResult.fail("길드당 최대 루트 구역 개수(${ZoneService.MAX_ROOT_ZONES_PER_GUILD}개)를 초과할 수 없습니다.")
                        }
                    }
                }

                // Serialize bounded root-zone creation per dimension and forbid 3D overlap across root zones (INV-ZONE-005)
                if (zoneType != ZoneType.DIMENSION) {
                    ZoneSqlSupport.acquireDimensionRootLock(jdbc, dimensionId)
                    val existingRoots = ZoneSqlSupport.loadBoundedRootZonesInDimension(jdbc, dimensionId)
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
                ZoneSqlSupport.insertZoneRow(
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
                    val initMaxHp = if (isMothership) ZoneService.MOTHERSHIP_DEFAULT_SHIELD_MAX_HP else ZoneShieldEvaluator.DEFAULT_SHIELD_MAX_HP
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

                ZoneSqlSupport.recordAudit(jdbc, zoneId, "ZONE_CREATED", actorUuid, null, """{"zoneKey":"$zoneKey","type":"${zoneType.name}"}""")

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
            if (isPostgresUniqueViolation(ex)) {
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
        ZoneSqlSupport.validateZoneKey(zoneKey)?.let { return ZoneActionResult.fail(it) }
        ZoneSqlSupport.validateDisplayName(displayName)?.let { return ZoneActionResult.fail(it) }
        if (bounds is ZoneBounds.Dimension) {
            return ZoneActionResult.fail("하위 구역은 유한 3D 경계가 필요합니다.")
        }
        if (trespassGraceSeconds !in 0..300) {
            return ZoneActionResult.fail("무단 침입 유예 시간은 0~300초 사이여야 합니다.")
        }
        ZoneSqlSupport.validateBoundsLimits(bounds, isAdmin)?.let { return ZoneActionResult.fail(it) }

        val result = try {
            db.dbQuery {
                val jdbc = jdbcConnection()
                // H-17: Global lock DAG users (FOR NO KEY UPDATE) -> guilds (FOR UPDATE) -> zones
                SuitEconomyApi.ensureUserRow(jdbc, actorUuid)
                SuitEconomyApi.lockUserForNoKeyUpdate(jdbc, actorUuid)
                // Non-locking pre-read to obtain ownerGuildId so we follow global lock order: users -> guilds -> zones
                val preParentGuildId = jdbc.prepareStatement(
                    "SELECT owner_guild_id FROM zones WHERE zone_id = ?"
                ).use { stmt ->
                    stmt.setObject(1, parentZoneId)
                    stmt.executeQuery().use { rs ->
                        if (rs.next()) rs.getObject("owner_guild_id", UUID::class.java) else null
                    }
                }
                val leaderUuid = if (preParentGuildId != null) ZoneSqlSupport.lockGuildLeader(jdbc, preParentGuildId) else null

                val parent = ZoneSqlSupport.lockZoneForUpdate(jdbc, parentZoneId)
                    ?: return@dbQuery ZoneActionResult.fail("부모 구역이 존재하지 않습니다.")
                if (parent.zoneType == ZoneType.GUILD_SUBZONE) {
                    return@dbQuery ZoneActionResult.fail("하위 구역 아래에 중첩 하위 구역을 생성할 수 없습니다.")
                }
                val ownerGuildId = parent.ownerGuildId
                    ?: return@dbQuery ZoneActionResult.fail("길드 소유 부모 구역에서만 자치 하위 구역을 분할할 수 있습니다.")

                if (!isAdmin && (leaderUuid == null || !ZoneSqlSupport.hasGuildPermission(jdbc, actorUuid, ownerGuildId, leaderUuid, GuildPermission.ZONE_MANAGE))) {
                    return@dbQuery ZoneActionResult.fail("길드 구역 관리(ZONE_MANAGE) 권한이 없습니다.")
                }

                if (!parent.bounds.fullyContains(bounds)) {
                    return@dbQuery ZoneActionResult.fail("하위 구역 경계가 부모 구역 경계 내부에 완전히 포함되어야 합니다 (INV-ZONE-005).")
                }

                val siblings = ZoneSqlSupport.loadChildZones(jdbc, parentZoneId)
                if (!isAdmin && siblings.size >= ZoneService.MAX_SUBZONES_PER_PARENT) {
                    return@dbQuery ZoneActionResult.fail("부모 구역당 최대 하위 구역 개수(${ZoneService.MAX_SUBZONES_PER_PARENT}개)를 초과할 수 없습니다.")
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

                ZoneSqlSupport.insertZoneRow(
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

                ZoneSqlSupport.recordAudit(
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
            if (isPostgresUniqueViolation(ex)) {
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
            val jdbc = jdbcConnection()
            val preGuildId = ZoneSqlSupport.findZoneOwnerGuildId(jdbc, zoneId)
            val leaderUuid = if (preGuildId != null) ZoneSqlSupport.lockGuildLeader(jdbc, preGuildId) else null
            // Preserve parent -> child lock DAG before locking the target zone
            val preParentId = ZoneSqlSupport.findZoneParentId(jdbc, zoneId)
            val lockedParent = if (preParentId != null) ZoneSqlSupport.lockZoneForUpdate(jdbc, preParentId) else null
            val zone = ZoneSqlSupport.lockZoneForUpdate(jdbc, zoneId)
                ?: return@dbQuery ZoneActionResult.fail("존재하지 않는 구역입니다.")

            if (!ZoneSqlSupport.canManageZone(jdbc, actorUuid, isAdmin, zone, leaderUuid)) {
                return@dbQuery ZoneActionResult.fail("이 구역을 삭제할 권한이 없습니다.")
            }
            if (ZoneSqlSupport.hasActiveOrGraceLease(jdbc, zoneId)) {
                return@dbQuery ZoneActionResult.fail("활성 또는 반출 유예 중인 임대가 남아 있는 구역은 삭제할 수 없습니다.")
            }

            // Audit C-09 / INV-ZONE-004: Non-admins cannot abort sieges, reset shield HP, or dodge 48h timers via deleteZone!
            if (!isAdmin && zone.zoneType.isGuildOwned()) {
                val now = jdbc.fetchDbNow()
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
                    if (zone.ownerGuildId != null && ZoneSqlSupport.hasAnyActiveWar(jdbc, zone.ownerGuildId)) {
                        return@dbQuery ZoneActionResult.fail(
                            "활성 전쟁(WAR) 중인 길드 함선/거점은 삭제할 수 없습니다 (INV-ZONE-004)."
                        )
                    }
                    val schedule = ZoneSqlSupport.loadShieldSchedule(jdbc, zoneId)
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
            ZoneSqlSupport.recordAudit(jdbc, null, "ZONE_DELETED", actorUuid, null, """{"zoneId":"$zoneId","zoneKey":"${zone.zoneKey}"}""")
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
            val jdbc = jdbcConnection()
            val preGuildId = ZoneSqlSupport.findZoneOwnerGuildId(jdbc, zoneId)
            val leaderUuid = if (preGuildId != null) ZoneSqlSupport.lockGuildLeader(jdbc, preGuildId) else null
            val zone = ZoneSqlSupport.lockZoneForUpdate(jdbc, zoneId)
                ?: return@dbQuery ZoneActionResult.fail("존재하지 않는 구역입니다.")
            if (!ZoneSqlSupport.canManageZone(jdbc, actorUuid, isAdmin, zone, leaderUuid)) {
                return@dbQuery ZoneActionResult.fail("구역 플래그를 변경할 권한이 없습니다.")
            }

            // Audit C-11 / AUD-18 / INV-ZONE-005: Prevent landlord rugpull by enabling destructive/PvP flags,
            // disabling NON_HOSTILE_ENTITY_PROTECT, or inheriting a permissive parent flag on zones
            // with active or EVICTION_GRACE exclusive leases (CABIN_LEASE / DOCK_LEASE).
            if (!isAdmin && ZoneSqlSupport.hasActiveOrGraceExclusiveLeaseInSubtree(jdbc, zoneId)) {
                val resolvesPermissiveDestructive = flag in ZoneService.LEASE_PROTECTED_DESTRUCTIVE_FLAGS && (
                    value == FlagValue.ALLOW ||
                        (value == FlagValue.INHERIT && resolveInheritedFlagForZoneTx(jdbc, zone, flag))
                    )
                val weakensNonHostileProtect = flag == ZoneFlag.NON_HOSTILE_ENTITY_PROTECT && (
                    value == FlagValue.DENY ||
                        (value == FlagValue.INHERIT && !resolveInheritedFlagForZoneTx(jdbc, zone, flag))
                    )
                if (resolvesPermissiveDestructive || weakensNonHostileProtect) {
                    return@dbQuery ZoneActionResult.fail(
                        "활성 또는 반출 유예 중인 단독 임대 구획이 있는 구역에서는 ${flag.name} 보호 플래그를 완화할 수 없습니다 (INV-ZONE-005)."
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
            val jdbc = jdbcConnection()
            // H-17: Global lock DAG users -> guilds -> zones
            SuitEconomyApi.ensureUserRow(jdbc, actorUuid)
            SuitEconomyApi.lockUserForNoKeyUpdate(jdbc, actorUuid)
            val preGuildId = ZoneSqlSupport.findZoneOwnerGuildId(jdbc, zoneId)
            val leaderUuid = if (preGuildId != null) ZoneSqlSupport.lockGuildLeader(jdbc, preGuildId) else null
            val zone = ZoneSqlSupport.lockZoneForNoKeyUpdate(jdbc, zoneId)
                ?: return@dbQuery ZoneActionResult.fail("존재하지 않는 구역입니다.")
            if (!ZoneSqlSupport.canManageZone(jdbc, actorUuid, isAdmin, zone, leaderUuid)) {
                return@dbQuery ZoneActionResult.fail("구역 ACL을 관리할 권한이 없습니다.")
            }

            // Audit C-06 / INV-ZONE-005: Prevent landlord from locking out active/grace exclusive tenants via ACL DENY!
            if (!isAdmin && effect == AclEffect.DENY) {
                val blocksActiveTenant = when (subjectType) {
                    ZoneAclSubjectType.PLAYER -> subjectId != null && ZoneSqlSupport.hasUserExclusiveLeaseInSubtree(jdbc, zoneId, subjectId)
                    else -> ZoneSqlSupport.hasActiveOrGraceExclusiveLeaseInSubtree(jdbc, zoneId)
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
            val jdbc = jdbcConnection()
            val preGuildId = ZoneSqlSupport.findZoneOwnerGuildId(jdbc, zoneId)
            val leaderUuid = if (preGuildId != null) ZoneSqlSupport.lockGuildLeader(jdbc, preGuildId) else null
            val zone = ZoneSqlSupport.lockZoneForUpdate(jdbc, zoneId)
                ?: return@dbQuery ZoneActionResult.fail("존재하지 않는 구역입니다.")
            if (!ZoneSqlSupport.canManageZone(jdbc, actorUuid, isAdmin, zone, leaderUuid)) {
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
        if (duration != null && (duration < ZoneService.MIN_DURATION || duration > ZoneService.MAX_BAN_DURATION)) {
            return ZoneActionResult.fail("추방 기간은 1초 이상 ${ZoneService.MAX_BAN_DURATION.toDays()}일 이하여야 합니다.")
        }
        val cleanReason = reason.trim().take(160)
        val result: ZoneActionResult<Unit> = db.dbQuery {
            val jdbc = jdbcConnection()
            // H-17: Global lock DAG users (sorted FOR NO KEY UPDATE) -> guilds -> zones
            SuitEconomyApi.ensureUserRow(jdbc, actorUuid)
            val usersLocked = if (actorUuid == targetUserUuid) {
                SuitEconomyApi.lockUserForNoKeyUpdate(jdbc, targetUserUuid)
            } else {
                val userPair = CanonicalUuidPair.of(actorUuid, targetUserUuid)
                SuitEconomyApi.lockUsersCanonical(jdbc, listOf(userPair.first, userPair.second))
            }
            if (!usersLocked) {
                return@dbQuery ZoneActionResult.fail("대상 플레이어 계정을 찾을 수 없습니다.")
            }
            val preGuildId = ZoneSqlSupport.findZoneOwnerGuildId(jdbc, zoneId)
            val leaderUuid = if (preGuildId != null) ZoneSqlSupport.lockGuildLeader(jdbc, preGuildId) else null
            val zone = ZoneSqlSupport.lockZoneForNoKeyUpdate(jdbc, zoneId)
                ?: return@dbQuery ZoneActionResult.fail("존재하지 않는 구역입니다.")
            if (!ZoneSqlSupport.canManageZone(jdbc, actorUuid, isAdmin, zone, leaderUuid)) {
                return@dbQuery ZoneActionResult.fail("구역 출입 금지를 설정할 권한이 없습니다.")
            }
            if (leaderUuid == targetUserUuid && !isAdmin) {
                return@dbQuery ZoneActionResult.fail("길드장은 자신의 길드 구역에서 추방할 수 없습니다.")
            }
            // Anti-Landlord-Rugpull (INV-ZONE-005): cannot ban an active or EVICTION_GRACE exclusive tenant from the zone or its parent
            if (!isAdmin && ZoneSqlSupport.hasUserExclusiveLeaseInSubtree(jdbc, zoneId, targetUserUuid)) {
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
            ZoneSqlSupport.recordAudit(jdbc, zoneId, "ZONE_BAN", actorUuid, targetUserUuid, """{"reason":"${ZoneSqlSupport.escapeJson(cleanReason)}"}""")
            ZoneActionResult.ok("플레이어를 구역 '${zone.zoneKey}'에서 출입 금지했습니다.")
        }
        if (result.success) {
            snapshotCache.refreshBestEffort(db)
        }
        return result
    }

    suspend fun unbanPlayer(actorUuid: UUID, isAdmin: Boolean, zoneId: UUID, targetUserUuid: UUID): ZoneActionResult<Unit> {
        val result: ZoneActionResult<Unit> = db.dbQuery {
            val jdbc = jdbcConnection()
            val preGuildId = ZoneSqlSupport.findZoneOwnerGuildId(jdbc, zoneId)
            val leaderUuid = if (preGuildId != null) ZoneSqlSupport.lockGuildLeader(jdbc, preGuildId) else null
            val zone = ZoneSqlSupport.lockZoneForUpdate(jdbc, zoneId)
                ?: return@dbQuery ZoneActionResult.fail("존재하지 않는 구역입니다.")
            if (!ZoneSqlSupport.canManageZone(jdbc, actorUuid, isAdmin, zone, leaderUuid)) {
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

    private fun resolveInheritedFlagForZoneTx(
        jdbc: java.sql.Connection,
        zone: ZoneRecord,
        flag: ZoneFlag
    ): Boolean {
        var parentId = zone.parentZoneId
        val visited = HashSet<UUID>(4)
        visited.add(zone.zoneId)
        while (parentId != null && visited.add(parentId)) {
            val flagVal = jdbc.prepareStatement(
                "SELECT flag_value FROM zone_flags WHERE zone_id = ? AND flag_name = ?"
            ).use { stmt ->
                stmt.setObject(1, parentId)
                stmt.setString(2, flag.name)
                stmt.executeQuery().use { rs ->
                    if (rs.next()) FlagValue.valueOf(rs.getString("flag_value")) else null
                }
            }
            if (flagVal == FlagValue.ALLOW) return true
            if (flagVal == FlagValue.DENY) return false
            parentId = jdbc.prepareStatement(
                "SELECT parent_zone_id FROM zones WHERE zone_id = ?"
            ).use { stmt ->
                stmt.setObject(1, parentId)
                stmt.executeQuery().use { rs ->
                    if (rs.next()) rs.getObject("parent_zone_id") as UUID? else null
                }
            }
        }
        return ZonePolicyEvaluator.defaultFlagForZoneType(zone.zoneType, flag)
    }

}
