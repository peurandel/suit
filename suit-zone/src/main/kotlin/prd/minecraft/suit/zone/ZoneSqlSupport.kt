package prd.minecraft.suit.zone

import prd.minecraft.suit.core.economy.SuitEconomyApi
import prd.minecraft.suit.social.CanonicalUuidPair
import prd.minecraft.suit.social.GuildPermission
import java.sql.Connection
import java.sql.Timestamp
import java.sql.Types
import java.time.Instant
import java.util.UUID

/**
 * Shared PostgreSQL JDBC, validation, audit, and lock-DAG helpers for [ZoneService] (`ADR-020` M1).
 */
internal object ZoneSqlSupport {
    private val ZONE_KEY_REGEX = Regex("^[a-z0-9][a-z0-9._-]{1,63}$")

    fun validateZoneKey(key: String): String? {
        if (key.length !in 2..64 || !ZONE_KEY_REGEX.matches(key)) {
            return "구역 키는 소문자 영문/숫자/점/밑줄/하이픈 2~64자여야 합니다."
        }
        return null
    }

    fun validateDisplayName(name: String): String? {
        if (name.length !in 2..64) return "구역 이름은 2~64자여야 합니다."
        if (name.any { it == '§' || it.isISOControl() }) return "구역 이름에 제어 문자나 색상 코드(§)를 포함할 수 없습니다."
        return null
    }

    fun lockGuildLeader(jdbc: Connection, guildId: UUID): UUID? =
        jdbc.prepareStatement("SELECT leader_uuid FROM guilds WHERE guild_id = ? FOR UPDATE").use { stmt ->
            stmt.setObject(1, guildId)
            stmt.executeQuery().use { rs ->
                if (rs.next()) rs.getObject("leader_uuid", UUID::class.java) else null
            }
        }

    fun findZoneOwnerGuildId(jdbc: Connection, zoneId: UUID): UUID? =
        jdbc.prepareStatement("SELECT owner_guild_id FROM zones WHERE zone_id = ?").use { stmt ->
            stmt.setObject(1, zoneId)
            stmt.executeQuery().use { rs ->
                if (rs.next()) rs.getObject("owner_guild_id", UUID::class.java) else null
            }
        }

    fun findZoneParentId(jdbc: Connection, zoneId: UUID): UUID? =
        jdbc.prepareStatement("SELECT parent_zone_id FROM zones WHERE zone_id = ?").use { stmt ->
            stmt.setObject(1, zoneId)
            stmt.executeQuery().use { rs ->
                if (rs.next()) rs.getObject("parent_zone_id", UUID::class.java) else null
            }
        }

    fun lockZoneForNoKeyUpdate(jdbc: Connection, zoneId: UUID): ZoneRecord? =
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

    fun lockZoneForUpdate(jdbc: Connection, zoneId: UUID): ZoneRecord? =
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

    fun loadChildZones(jdbc: Connection, parentZoneId: UUID): List<ZoneRecord> {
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

    fun readZoneRecord(rs: java.sql.ResultSet): ZoneRecord {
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

    fun insertZoneRow(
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

    fun canManageZone(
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

    fun hasGuildPermission(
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

    fun validateBoundsLimits(bounds: ZoneBounds, isAdmin: Boolean): String? {
        if (bounds is ZoneBounds.Dimension) return null
        val maxHorizontal = if (isAdmin) ZoneService.ADMIN_MAX_HORIZONTAL_SPAN else ZoneService.GUILD_MAX_HORIZONTAL_SPAN
        val maxVertical = if (isAdmin) ZoneService.ADMIN_MAX_VERTICAL_SPAN else ZoneService.GUILD_MAX_VERTICAL_SPAN
        val maxChunks = if (isAdmin) ZoneService.ADMIN_MAX_BOUNDING_CHUNKS else ZoneService.GUILD_MAX_BOUNDING_CHUNKS
        val maxRadius = if (isAdmin) ZoneService.ADMIN_MAX_CYLINDER_RADIUS else ZoneService.GUILD_MAX_CYLINDER_RADIUS

        if (bounds is ZoneBounds.CylinderY && bounds.radius > maxRadius) {
            return "원통 구역 반지름은 최대 ${maxRadius.toInt()}블록을 초과할 수 없습니다."
        }
        if (bounds is ZoneBounds.Polygon2DWithY && bounds.vertices.size > ZoneService.MAX_POLYGON_VERTICES) {
            return "다각형 구역 꼭짓점은 최대 ${ZoneService.MAX_POLYGON_VERTICES}개 이하여야 합니다."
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

    fun acquireDimensionRootLock(jdbc: Connection, dimensionId: String) {
        jdbc.prepareStatement("SELECT pg_advisory_xact_lock(hashtext(?))").use { stmt ->
            stmt.setString(1, "suit:zone:root:$dimensionId")
            stmt.executeQuery().use { it.next() }
        }
    }

    fun loadBoundedRootZonesInDimension(jdbc: Connection, dimensionId: String): List<ZoneRecord> {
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

    fun hasActiveOrGraceLease(jdbc: Connection, zoneId: UUID): Boolean =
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

    fun hasAnyActiveWar(jdbc: Connection, guildId: UUID): Boolean =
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

    fun findOldestActiveWarUpdatedAt(jdbc: Connection, guildId: UUID): Instant? =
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

    fun findActiveWarUpdatedAtForActor(jdbc: Connection, actorUuid: UUID, defenderGuildId: UUID): Instant? =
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

    fun lockUserBalanceForUpdate(jdbc: Connection, userUuid: UUID): Long? =
        SuitEconomyApi.lockBalanceForNoKeyUpdate(jdbc, userUuid)

    fun countGuildRootZones(jdbc: Connection, guildId: UUID): Int =
        jdbc.prepareStatement(
            "SELECT COUNT(*) AS cnt FROM zones WHERE owner_guild_id = ? AND parent_zone_id IS NULL"
        ).use { stmt ->
            stmt.setObject(1, guildId)
            stmt.executeQuery().use { rs ->
                if (rs.next()) rs.getInt("cnt") else 0
            }
        }

    fun hasUserExclusiveLeaseInSubtree(jdbc: Connection, zoneId: UUID, tenantUuid: UUID): Boolean =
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

    fun hasActiveOrGraceExclusiveLeaseInSubtree(jdbc: Connection, zoneId: UUID): Boolean =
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

    fun isMemberOfGuild(jdbc: Connection, userUuid: UUID, guildId: UUID): Boolean =
        jdbc.prepareStatement("SELECT 1 FROM guild_members WHERE guild_id = ? AND user_uuid = ? LIMIT 1").use { stmt ->
            stmt.setObject(1, guildId)
            stmt.setObject(2, userUuid)
            stmt.executeQuery().use { it.next() }
        }

    fun loadShieldSchedule(jdbc: Connection, zoneId: UUID): ZoneShieldScheduleRecord? =
        loadShieldScheduleInternal(jdbc, zoneId, forUpdate = false)

    fun loadShieldScheduleForUpdate(jdbc: Connection, zoneId: UUID): ZoneShieldScheduleRecord? =
        loadShieldScheduleInternal(jdbc, zoneId, forUpdate = true)

    fun loadShieldScheduleInternal(jdbc: Connection, zoneId: UUID, forUpdate: Boolean): ZoneShieldScheduleRecord? {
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

    fun recordAudit(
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

    fun escapeJson(raw: String): String =
        raw.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n")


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
        jdbc.prepareStatement("DELETE FROM zones WHERE zone_id IN (SELECT zone_id FROM zones WHERE owner_guild_id = ? ORDER BY zone_id ASC)").use { stmt ->
            stmt.setObject(1, guildId)
            stmt.executeUpdate()
        }
        return null
    }
}
