package prd.minecraft.suit.zone

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.slf4j.LoggerFactory
import prd.minecraft.suit.database.DatabaseHandle
import java.sql.Connection
import java.time.Instant
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Fallback specification supplied by `:suit-game` (`mothership.safezone.*` dynamic parameters)
 * when PostgreSQL has no explicit `MOTHERSHIP` zone registered yet (`ADR-016` backwards-compatible bridge).
 */
data class VirtualMothershipFallback(
    val enabled: Boolean,
    val dimensionId: String,
    val centerX: Double,
    val centerZ: Double,
    val radius: Double,
    val protectBlocks: Boolean
)

/**
 * Immutable O(1) spatial & policy snapshot of all zones (`INV-ZONE-003`, `INV-THR-001`).
 */
data class ZoneSnapshot(
    val zonesById: Map<UUID, ZoneRecord> = emptyMap(),
    val zonesByKey: Map<String, ZoneRecord> = emptyMap(),
    val childZoneIdsByParent: Map<UUID, List<UUID>> = emptyMap(),
    val depthByZoneId: Map<UUID, Int> = emptyMap(),
    val dimensionZonesByDim: Map<String, List<ZoneRecord>> = emptyMap(),
    val chunkIndexByDim: Map<String, Map<Long, List<ZoneRecord>>> = emptyMap(),
    val hasExplicitMothershipByDim: Set<String> = emptySet(),
    val flagsByZone: Map<UUID, Map<ZoneFlag, FlagValue>> = emptyMap(),
    val aclsByZone: Map<UUID, List<ZoneAclRecord>> = emptyMap(),
    val leasesByZone: Map<UUID, List<ZoneLeaseRecord>> = emptyMap(),
    val bansByZoneAndUser: Map<Pair<UUID, UUID>, ZoneBanRecord> = emptyMap(),
    val shieldSchedulesByZone: Map<UUID, ZoneShieldScheduleRecord> = emptyMap(),
    val loadedAt: Instant = Instant.EPOCH
) {
    fun zoneByKey(key: String): ZoneRecord? = zonesByKey[key.lowercase()]

    fun hierarchyDepth(zoneId: UUID): Int = depthByZoneId[zoneId] ?: 0

    fun activeBan(zoneId: UUID, userUuid: UUID, now: Instant): ZoneBanRecord? =
        bansByZoneAndUser[zoneId to userUuid]?.takeIf { it.isActiveAt(now) }

    fun leasesForZone(zoneId: UUID): List<ZoneLeaseRecord> = leasesByZone[zoneId].orEmpty()

    /**
     * Returns all zones containing `(x, y, z)` in [dimensionId], sorted deterministically by
     * `priority DESC, hierarchyDepth DESC, zoneId ASC` so highest-priority / deepest subzones evaluate first.
     *
     * Runs strictly in-memory in O(1) chunk hash lookup (`INV-ZONE-003`).
     */
    fun zonesAt(
        dimensionId: String,
        x: Double,
        y: Double,
        z: Double,
        virtualMothership: VirtualMothershipFallback? = null
    ): List<ZoneRecord> {
        val cx = ZoneBounds.chunkCoord(x)
        val cz = ZoneBounds.chunkCoord(z)
        val chunkKey = ZoneBounds.packChunkKey(cx, cz)
        val chunkCandidates = chunkIndexByDim[dimensionId]?.get(chunkKey)
        val dimCandidates = dimensionZonesByDim[dimensionId]

        var matched: MutableList<ZoneRecord>? = null

        if (chunkCandidates != null) {
            for (zone in chunkCandidates) {
                if (zone.bounds.contains(x, y, z)) {
                    if (matched == null) matched = ArrayList(4)
                    matched.add(zone)
                }
            }
        }

        // Virtual backwards-compatible Mothership projection when no explicit DB MOTHERSHIP exists in this dimension
        if (virtualMothership != null &&
            virtualMothership.enabled &&
            virtualMothership.radius > 0.0 &&
            virtualMothership.dimensionId == dimensionId &&
            !hasExplicitMothershipByDim.contains(dimensionId)
        ) {
            val dx = x - virtualMothership.centerX
            val dz = z - virtualMothership.centerZ
            if ((dx * dx + dz * dz) <= virtualMothership.radius * virtualMothership.radius) {
                val virtualZone = buildVirtualMothershipZone(virtualMothership)
                if (matched == null) matched = ArrayList(2)
                matched.add(virtualZone)
            }
        }

        if (dimCandidates != null) {
            for (zone in dimCandidates) {
                if (matched == null) matched = ArrayList(2)
                matched.add(zone)
            }
        }

        if (matched == null) return emptyList()
        if (matched.size > 1) {
            matched.sortWith(zoneComparator(depthByZoneId))
        }
        return matched
    }

    fun flagOf(
        zone: ZoneRecord,
        flag: ZoneFlag,
        virtualMothership: VirtualMothershipFallback? = null
    ): FlagValue {
        if (zone.isVirtualFallback && virtualMothership != null) {
            return when (flag) {
                ZoneFlag.BLOCK_BREAK, ZoneFlag.BLOCK_PLACE ->
                    if (virtualMothership.protectBlocks) FlagValue.DENY else FlagValue.ALLOW
                ZoneFlag.PVP_DAMAGE,
                ZoneFlag.PVE_DAMAGE,
                ZoneFlag.NON_HOSTILE_ENTITY_PROTECT,
                ZoneFlag.EXPLOSION_BLOCK_DAMAGE,
                ZoneFlag.EXPLOSION_ENTITY_DAMAGE,
                ZoneFlag.FIRE_SPREAD,
                ZoneFlag.FLUID_FLOW,
                ZoneFlag.PISTON_CROSS_BOUNDARY,
                ZoneFlag.PROJECTILE_ENTRY,
                ZoneFlag.CHORUS_PEARL_TELEPORT -> FlagValue.DENY
                ZoneFlag.ARMORY_STATION,
                ZoneFlag.ENTRY,
                ZoneFlag.INTERACT,
                ZoneFlag.CONTAINER_ACCESS,
                ZoneFlag.ITEM_PICKUP_DROP,
                ZoneFlag.SUIT_FLIGHT,
                ZoneFlag.SUIT_COMBAT_MODE -> FlagValue.ALLOW
            }
        }
        return flagsByZone[zone.zoneId]?.get(flag) ?: FlagValue.INHERIT
    }

    companion object {
        val VIRTUAL_MOTHERSHIP_ID: UUID = UUID.fromString("00000000-0000-4000-8000-501700000001")

        fun buildVirtualMothershipZone(cfg: VirtualMothershipFallback): ZoneRecord = ZoneRecord(
            zoneId = VIRTUAL_MOTHERSHIP_ID,
            zoneKey = "mothership_default",
            displayName = "Mothership Safezone",
            zoneType = ZoneType.MOTHERSHIP,
            subzoneRole = null,
            parentZoneId = null,
            ownerGuildId = null,
            ownerUserUuid = null,
            dimensionId = cfg.dimensionId,
            bounds = ZoneBounds.CylinderY(
                centerX = cfg.centerX,
                centerZ = cfg.centerZ,
                radius = cfg.radius,
                minY = -2048,
                maxY = 2048
            ),
            priority = 50,
            operationalState = ZoneOperationalState.SAFE_HARBOR,
            stateReason = ZoneStateReason.MANUAL,
            stateExpiresAt = null,
            trespassPolicy = TrespassPolicy.ALLOW_PASS,
            trespassGraceSeconds = 0,
            evictionPoint = null,
            isVirtualFallback = true
        )

        fun buildFromRecords(
            zones: List<ZoneRecord>,
            flagsByZone: Map<UUID, Map<ZoneFlag, FlagValue>> = emptyMap(),
            aclsByZone: Map<UUID, List<ZoneAclRecord>> = emptyMap(),
            leasesByZone: Map<UUID, List<ZoneLeaseRecord>> = emptyMap(),
            bans: List<ZoneBanRecord> = emptyList(),
            shieldSchedules: Map<UUID, ZoneShieldScheduleRecord> = emptyMap(),
            loadedAt: Instant = Instant.now()
        ): ZoneSnapshot {
            val zonesById = HashMap<UUID, ZoneRecord>(zones.size)
            val zonesByKey = HashMap<String, ZoneRecord>(zones.size)
            val childrenByParent = HashMap<UUID, MutableList<UUID>>()
            val mothershipDims = HashSet<String>()
            for (z in zones) {
                zonesById[z.zoneId] = z
                zonesByKey[z.zoneKey.lowercase()] = z
                z.parentZoneId?.let { parentId ->
                    childrenByParent.computeIfAbsent(parentId) { ArrayList() }.add(z.zoneId)
                }
                if (z.zoneType == ZoneType.MOTHERSHIP) {
                    mothershipDims.add(z.dimensionId)
                }
            }

            // Compute hierarchy depth safely (guarding against any hypothetical cycles)
            val depthById = HashMap<UUID, Int>(zones.size)
            for (z in zones) {
                var depth = 0
                var cursor = z.parentZoneId
                val visited = HashSet<UUID>()
                visited.add(z.zoneId)
                while (cursor != null && visited.add(cursor)) {
                    depth++
                    cursor = zonesById[cursor]?.parentZoneId
                }
                depthById[z.zoneId] = depth
            }

            val comp = zoneComparator(depthById)
            val dimZones = HashMap<String, MutableList<ZoneRecord>>()
            val chunkIndex = HashMap<String, HashMap<Long, MutableList<ZoneRecord>>>()

            for (z in zones) {
                if (z.bounds is ZoneBounds.Dimension) {
                    dimZones.computeIfAbsent(z.dimensionId) { ArrayList() }.add(z)
                } else {
                    val dimChunks = chunkIndex.computeIfAbsent(z.dimensionId) { HashMap() }
                    for (chunkKey in z.bounds.chunkKeys()) {
                        dimChunks.computeIfAbsent(chunkKey) { ArrayList() }.add(z)
                    }
                }
            }

            val sortedDimZones = dimZones.mapValues { (_, list) -> list.sortedWith(comp) }
            val sortedChunkIndex = chunkIndex.mapValues { (_, byChunk) ->
                byChunk.mapValues { (_, list) -> list.sortedWith(comp) }
            }

            val bansMap = HashMap<Pair<UUID, UUID>, ZoneBanRecord>(bans.size)
            for (ban in bans) {
                bansMap[ban.zoneId to ban.bannedUserUuid] = ban
            }

            return ZoneSnapshot(
                zonesById = zonesById,
                zonesByKey = zonesByKey,
                childZoneIdsByParent = childrenByParent.mapValues { (_, v) -> v.toList() },
                depthByZoneId = depthById,
                dimensionZonesByDim = sortedDimZones,
                chunkIndexByDim = sortedChunkIndex,
                hasExplicitMothershipByDim = mothershipDims,
                flagsByZone = flagsByZone,
                aclsByZone = aclsByZone,
                leasesByZone = leasesByZone,
                bansByZoneAndUser = bansMap,
                shieldSchedulesByZone = shieldSchedules,
                loadedAt = loadedAt
            )
        }

        internal fun zoneComparator(depthById: Map<UUID, Int>): Comparator<ZoneRecord> =
            Comparator { a, b ->
                val p = b.priority.compareTo(a.priority)
                if (p != 0) return@Comparator p
                val d = (depthById[b.zoneId] ?: 0).compareTo(depthById[a.zoneId] ?: 0)
                if (d != 0) return@Comparator d
                a.zoneId.toString().compareTo(b.zoneId.toString())
            }
    }
}

/**
 * Lock-free O(1) spatial snapshot cache backed by PostgreSQL SSOT (`INV-ZONE-003`, `INV-THR-001`).
 */
class ZoneSnapshotCache {
    private val current = AtomicReference(ZoneSnapshot())
    private val refreshMutex = Mutex()
    private val dirty = AtomicBoolean(false)
    private val publishListeners = java.util.concurrent.CopyOnWriteArrayList<(ZoneSnapshot) -> Unit>()

    @Volatile
    private var virtualMothershipProvider: () -> VirtualMothershipFallback? = { null }

    fun addPublishListener(listener: (ZoneSnapshot) -> Unit) {
        publishListeners.add(listener)
    }

    fun setVirtualMothershipProvider(provider: () -> VirtualMothershipFallback?) {
        virtualMothershipProvider = provider
    }

    fun currentVirtualMothership(): VirtualMothershipFallback? = virtualMothershipProvider()

    fun snapshot(): ZoneSnapshot = current.get()

    fun isDirty(): Boolean = dirty.get()

    fun markDirty() {
        dirty.set(true)
    }

    fun publish(snapshot: ZoneSnapshot) {
        current.set(snapshot)
        dirty.set(false)
        for (listener in publishListeners) {
            listener(snapshot)
        }
    }

    fun reset() {
        publish(ZoneSnapshot())
    }

    suspend fun refreshFromDatabase(db: DatabaseHandle): ZoneSnapshot = refreshMutex.withLock {
        dirty.set(false)
        try {
            val loaded = db.dbQuery {
                val jdbc = connection.connection as Connection
                loadSnapshotFromConnection(jdbc)
            }
            publish(loaded)
            loaded
        } catch (ex: Throwable) {
            dirty.set(true)
            throw ex
        }
    }

    /**
     * Best-effort post-commit refresh (`M-17`): if a transient DB failure occurs after commit,
     * marks the cache dirty so periodic [reconcileIfDirty] heals it automatically instead of
     * leaving deleted zones, bans, revoked leases, or `BREACHED` state stale indefinitely.
     */
    suspend fun refreshBestEffort(db: DatabaseHandle): Boolean = try {
        refreshFromDatabase(db)
        true
    } catch (ex: CancellationException) {
        dirty.set(true)
        throw ex
    } catch (ex: Exception) {
        dirty.set(true)
        logger.warn("ZoneSnapshotCache refresh failed; marked dirty for periodic reconciliation", ex)
        false
    }

    suspend fun reconcileIfDirty(db: DatabaseHandle): Boolean {
        if (!dirty.get()) return false
        return refreshBestEffort(db)
    }

    companion object {
        private val logger = LoggerFactory.getLogger(ZoneSnapshotCache::class.java)
        /**
         * Loads a point-in-time consistent [ZoneSnapshot] under `REPEATABLE READ READ ONLY`.
         * Must be invoked as the first statement of a PostgreSQL transaction.
         */
        internal fun loadSnapshotFromConnection(jdbc: Connection): ZoneSnapshot {
            jdbc.createStatement().use { stmt ->
                stmt.execute("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ READ ONLY")
            }

            val zones = ArrayList<ZoneRecord>()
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
                """.trimIndent()
            ).use { stmt ->
                stmt.executeQuery().use { rs ->
                    while (rs.next()) {
                        val shapeType = ZoneShapeType.valueOf(rs.getString("shape_type"))
                        val bounds = when (shapeType) {
                            ZoneShapeType.DIMENSION -> ZoneBounds.Dimension
                            ZoneShapeType.AABB_3D -> ZoneBounds.Aabb3D(
                                minX = rs.getInt("min_x"),
                                minY = rs.getInt("min_y"),
                                minZ = rs.getInt("min_z"),
                                maxX = rs.getInt("max_x"),
                                maxY = rs.getInt("max_y"),
                                maxZ = rs.getInt("max_z")
                            )
                            ZoneShapeType.CYLINDER_Y -> ZoneBounds.CylinderY(
                                centerX = rs.getDouble("center_x"),
                                centerZ = rs.getDouble("center_z"),
                                radius = rs.getDouble("radius"),
                                minY = rs.getInt("min_y"),
                                maxY = rs.getInt("max_y")
                            )
                            ZoneShapeType.POLYGON_2D_WITH_Y -> ZoneBounds.Polygon2DWithY.parseJson(
                                json = rs.getString("polygon_points_json"),
                                minY = rs.getInt("min_y"),
                                maxY = rs.getInt("max_y")
                            )
                        }
                        val evictDim = rs.getString("evict_dimension_id")
                        val evictPoint = if (evictDim != null) {
                            EvictionPoint(
                                dimensionId = evictDim,
                                x = rs.getDouble("evict_x"),
                                y = rs.getDouble("evict_y"),
                                z = rs.getDouble("evict_z")
                            )
                        } else {
                            null
                        }
                        zones.add(
                            ZoneRecord(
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
                        )
                    }
                }
            }

            val flags = HashMap<UUID, MutableMap<ZoneFlag, FlagValue>>()
            jdbc.prepareStatement("SELECT zone_id, flag_name, flag_value FROM zone_flags").use { stmt ->
                stmt.executeQuery().use { rs ->
                    while (rs.next()) {
                        val flag = ZoneFlag.fromNameOrNull(rs.getString("flag_name")) ?: continue
                        val zoneId = rs.getObject("zone_id", UUID::class.java)
                        flags.computeIfAbsent(zoneId) { HashMap() }[flag] = FlagValue.valueOf(rs.getString("flag_value"))
                    }
                }
            }

            val acls = HashMap<UUID, MutableList<ZoneAclRecord>>()
            jdbc.prepareStatement(
                "SELECT acl_id, zone_id, subject_type, subject_id, subject_sub_id, permissions_mask, effect FROM zone_acls"
            ).use { stmt ->
                stmt.executeQuery().use { rs ->
                    while (rs.next()) {
                        val zoneId = rs.getObject("zone_id", UUID::class.java)
                        acls.computeIfAbsent(zoneId) { ArrayList() }.add(
                            ZoneAclRecord(
                                aclId = rs.getObject("acl_id", UUID::class.java),
                                zoneId = zoneId,
                                subjectType = ZoneAclSubjectType.valueOf(rs.getString("subject_type")),
                                subjectId = rs.getObject("subject_id", UUID::class.java),
                                subjectSubId = rs.getObject("subject_sub_id", UUID::class.java),
                                permissionsMask = rs.getLong("permissions_mask"),
                                effect = AclEffect.valueOf(rs.getString("effect"))
                            )
                        )
                    }
                }
            }

            val leases = HashMap<UUID, MutableList<ZoneLeaseRecord>>()
            jdbc.prepareStatement(
                """
                SELECT lease_id, zone_id, tenant_uuid, lease_type, permissions_mask,
                       granted_by, created_at, expires_at, grace_ends_at, revoked_at, eviction_dispatched_at
                FROM zone_leases
                WHERE revoked_at IS NULL AND grace_ends_at > NOW()
                """.trimIndent()
            ).use { stmt ->
                stmt.executeQuery().use { rs ->
                    while (rs.next()) {
                        val zoneId = rs.getObject("zone_id", UUID::class.java)
                        leases.computeIfAbsent(zoneId) { ArrayList() }.add(
                            ZoneLeaseRecord(
                                leaseId = rs.getObject("lease_id", UUID::class.java),
                                zoneId = zoneId,
                                tenantUuid = rs.getObject("tenant_uuid", UUID::class.java),
                                leaseType = LeaseType.valueOf(rs.getString("lease_type")),
                                permissionsMask = rs.getLong("permissions_mask"),
                                grantedBy = rs.getObject("granted_by", UUID::class.java),
                                createdAt = rs.getTimestamp("created_at").toInstant(),
                                expiresAt = rs.getTimestamp("expires_at").toInstant(),
                                graceEndsAt = rs.getTimestamp("grace_ends_at").toInstant(),
                                revokedAt = rs.getTimestamp("revoked_at")?.toInstant(),
                                evictionDispatchedAt = rs.getTimestamp("eviction_dispatched_at")?.toInstant()
                            )
                        )
                    }
                }
            }

            val bans = ArrayList<ZoneBanRecord>()
            jdbc.prepareStatement(
                """
                SELECT zone_id, banned_user_uuid, banned_by, reason, created_at, expires_at
                FROM zone_bans
                WHERE expires_at IS NULL OR expires_at > NOW()
                """.trimIndent()
            ).use { stmt ->
                stmt.executeQuery().use { rs ->
                    while (rs.next()) {
                        bans.add(
                            ZoneBanRecord(
                                zoneId = rs.getObject("zone_id", UUID::class.java),
                                bannedUserUuid = rs.getObject("banned_user_uuid", UUID::class.java),
                                bannedBy = rs.getObject("banned_by", UUID::class.java),
                                reason = rs.getString("reason"),
                                createdAt = rs.getTimestamp("created_at").toInstant(),
                                expiresAt = rs.getTimestamp("expires_at")?.toInstant()
                            )
                        )
                    }
                }
            }

            val schedules = HashMap<UUID, ZoneShieldScheduleRecord>()
            jdbc.prepareStatement(
                """
                SELECT zone_id, active_day_mask, active_start_minute_utc, active_duration_minutes,
                       pending_day_mask, pending_start_minute_utc, pending_duration_minutes, pending_effective_at,
                       war_grace_hours, shield_max_hp, shield_hp, shield_reboot_locked_until, shield_invulnerable, shield_epoch
                FROM zone_shield_schedules
                """.trimIndent()
            ).use { stmt ->
                stmt.executeQuery().use { rs ->
                    while (rs.next()) {
                        val zoneId = rs.getObject("zone_id", UUID::class.java)
                        schedules[zoneId] = ZoneShieldScheduleRecord(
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

            return ZoneSnapshot.buildFromRecords(
                zones = zones,
                flagsByZone = flags,
                aclsByZone = acls,
                leasesByZone = leases,
                bans = bans,
                shieldSchedules = schedules,
                loadedAt = Instant.now()
            )
        }
    }
}
