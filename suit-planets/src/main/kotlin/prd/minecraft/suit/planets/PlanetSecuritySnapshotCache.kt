package prd.minecraft.suit.planets

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.slf4j.LoggerFactory
import prd.minecraft.suit.core.persistence.SuitMetricsRegistry
import prd.minecraft.suit.database.DatabaseHandle
import java.sql.Connection
import java.time.Instant
import java.util.Collections
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Immutable point-in-time snapshot of planets, Mothership orbital anchor, personal security standings,
 * active enlistments, and vulnerable Cataclysm supply outpost zones for zero-DB-I/O 20 TPS checks (`INV-SEC-001`, `INV-THR-001`).
 */
data class PlanetSecuritySnapshot(
    val planetsByKey: Map<String, PlanetRecord> = emptyMap(),
    val planetsByDimension: Map<String, PlanetRecord> = emptyMap(),
    val orbitalDimensions: Set<String> = emptySet(),
    val orbitedPlanetKey: String? = null,
    val orbitedDimensionId: String? = null,
    val standingsByUser: Map<UUID, PlayerSecurityRecord> = emptyMap(),
    val activeEnlistmentByUser: Map<UUID, SecurityEnlistmentRecord> = emptyMap(),
    val activeCataclysmStatus: CataclysmStatus? = null,
    val vulnerableSabotageZoneIds: Set<UUID> = emptySet(),
    val loadedAt: Instant = Instant.EPOCH,
    val version: Long = 0L
)

/**
 * Lock-free O(1) read cache with monotonic version coalescing and dirty self-healing (`INV-SEC-001`, `INV-THR-001`).
 */
class PlanetSecuritySnapshotCache {
    private val logger = LoggerFactory.getLogger(PlanetSecuritySnapshotCache::class.java)
    private val current = AtomicReference(PlanetSecuritySnapshot())
    private val refreshMutex = Mutex()
    private val publishLock = Any()
    private val requestedVersion = AtomicLong(0L)
    private val loadedVersion = AtomicLong(0L)

    fun snapshot(): PlanetSecuritySnapshot = current.get()

    fun isDirty(): Boolean = loadedVersion.get() < requestedVersion.get()

    fun markDirty() {
        requestedVersion.incrementAndGet()
    }

    fun publish(snapshot: PlanetSecuritySnapshot): Boolean {
        synchronized(publishLock) {
            val prev = current.get()
            if (snapshot.version > 0L) {
                if (snapshot.version < prev.version) return false
                current.set(snapshot)
                requestedVersion.updateAndGet { maxOf(it, snapshot.version) }
                loadedVersion.updateAndGet { maxOf(it, snapshot.version) }
                return true
            }
            val nextVersion = requestedVersion.incrementAndGet()
            current.set(snapshot.copy(version = nextVersion))
            loadedVersion.updateAndGet { maxOf(it, nextVersion) }
            return true
        }
    }

    private fun publishLoaded(snapshot: PlanetSecuritySnapshot, versionAtStart: Long): PlanetSecuritySnapshot {
        synchronized(publishLock) {
            val prev = current.get()
            if (versionAtStart < prev.version) return prev
            val versioned = snapshot.copy(version = versionAtStart)
            current.set(versioned)
            loadedVersion.updateAndGet { maxOf(it, versionAtStart) }
            return versioned
        }
    }

    fun reset() {
        synchronized(publishLock) {
            val next = requestedVersion.incrementAndGet()
            loadedVersion.updateAndGet { maxOf(it, next) }
            current.set(PlanetSecuritySnapshot(version = next))
        }
    }

    suspend fun refreshFromDatabase(db: DatabaseHandle): PlanetSecuritySnapshot {
        val targetVersion = requestedVersion.incrementAndGet()
        return refreshMutex.withLock {
            var latestSnap = current.get()
            while (loadedVersion.get() < maxOf(targetVersion, requestedVersion.get())) {
                val versionAtStart = requestedVersion.get()
                val loaded = db.readOnlyRepeatableReadJdbc { loadSnapshotFromConnection(it) }
                latestSnap = publishLoaded(loaded, versionAtStart)
                SuitMetricsRegistry.recordSnapshotRefresh("planets")
            }
            latestSnap
        }
    }

    suspend fun refreshBestEffort(db: DatabaseHandle): Boolean = try {
        refreshFromDatabase(db)
        true
    } catch (ce: CancellationException) {
        markDirty()
        throw ce
    } catch (ex: Exception) {
        markDirty()
        logger.warn("PlanetSecuritySnapshotCache refresh failed; marked dirty for periodic reconciliation", ex)
        false
    }

    suspend fun reconcileIfDirty(db: DatabaseHandle): Boolean =
        if (isDirty()) refreshBestEffort(db) else false

    companion object {
        internal fun loadSnapshotFromConnection(conn: Connection): PlanetSecuritySnapshot {
            conn.createStatement().use { st ->
                st.execute("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ READ ONLY")
            }

            val byKey = HashMap<String, PlanetRecord>()
            val byDim = HashMap<String, PlanetRecord>()
            val orbitDims = HashSet<String>()
            conn.prepareStatement("SELECT * FROM planet_registry WHERE enabled = TRUE").use { st ->
                st.executeQuery().use { rs ->
                    while (rs.next()) {
                        val rec = PlanetRecord(
                            planetKey = rs.getString("planet_key"),
                            dimensionId = rs.getString("dimension_id"),
                            displayName = rs.getString("display_name"),
                            resourceTier = PlanetResourceTier.valueOf(rs.getString("resource_tier")),
                            baseSecurityMilli = rs.getInt("base_security_milli"),
                            minSecurityMilli = rs.getInt("min_security_milli"),
                            maxSecurityMilli = rs.getInt("max_security_milli"),
                            orbitalAltitudeY = rs.getDouble("orbital_altitude_y"),
                            orbitalDimensionId = rs.getString("orbital_dimension_id")?.takeIf { it.isNotBlank() },
                            warpX = rs.getDouble("warp_x"),
                            warpY = rs.getDouble("warp_y"),
                            warpZ = rs.getDouble("warp_z"),
                            enabled = rs.getBoolean("enabled"),
                            updatedByProposalId = rs.getObject("updated_by_proposal_id", UUID::class.java),
                            updatedAt = rs.getTimestamp("updated_at").toInstant()
                        )
                        byKey[rec.planetKey] = rec
                        byDim[rec.dimensionId] = rec
                        rec.orbitalDimensionId?.let { orbitDims.add(it) }
                    }
                }
            }

            var orbitedKey: String? = null
            var orbitedDim: String? = null
            conn.prepareStatement("SELECT orbited_planet_key, orbited_dimension_id FROM mothership_state WHERE state_id = 'MAIN'").use { st ->
                st.executeQuery().use { rs ->
                    if (rs.next()) {
                        orbitedKey = rs.getString("orbited_planet_key")
                        orbitedDim = rs.getString("orbited_dimension_id")
                    }
                }
            }

            val standings = HashMap<UUID, PlayerSecurityRecord>()
            conn.prepareStatement("SELECT * FROM player_security_standings").use { st ->
                st.executeQuery().use { rs ->
                    while (rs.next()) {
                        val u = rs.getObject("user_uuid", UUID::class.java)
                        standings[u] = PlayerSecurityRecord(
                            userUuid = u,
                            standingMilli = rs.getInt("standing_milli"),
                            safetyPinEnabled = rs.getBoolean("safety_pin_enabled"),
                            criminalFlagUntil = rs.getTimestamp("criminal_flag_until")?.toInstant(),
                            outlawSince = rs.getTimestamp("outlaw_since")?.toInstant(),
                            fineCountToday = rs.getInt("fine_count_today"),
                            fineWindowStartedAt = rs.getTimestamp("fine_window_started_at")?.toInstant(),
                            lastFineAt = rs.getTimestamp("last_fine_at")?.toInstant(),
                            totalFineRecoveries = rs.getInt("total_fine_recoveries"),
                            enlistmentPermanentlyBanned = rs.getBoolean("enlistment_permanently_banned"),
                            updatedAt = rs.getTimestamp("updated_at").toInstant()
                        )
                    }
                }
            }

            val enlistments = HashMap<UUID, SecurityEnlistmentRecord>()
            conn.prepareStatement("SELECT * FROM security_enlistments WHERE status = 'ACTIVE'").use { st ->
                st.executeQuery().use { rs ->
                    while (rs.next()) {
                        val u = rs.getObject("user_uuid", UUID::class.java)
                        enlistments[u] = SecurityEnlistmentRecord(
                            enlistmentId = rs.getObject("enlistment_id", UUID::class.java),
                            userUuid = u,
                            status = EnlistmentStatus.valueOf(rs.getString("status")),
                            startingStandingMilli = rs.getInt("starting_standing_milli"),
                            minServiceEndsAt = rs.getTimestamp("min_service_ends_at").toInstant(),
                            quotaRequired = rs.getInt("quota_required"),
                            quotaCompleted = rs.getInt("quota_completed"),
                            tempPassMinSecurityMilli = rs.getInt("temp_pass_min_security_milli"),
                            createdAt = rs.getTimestamp("created_at").toInstant(),
                            completedAt = rs.getTimestamp("completed_at")?.toInstant(),
                            dischargedReason = rs.getString("discharged_reason") ?: ""
                        )
                    }
                }
            }

            var activeStatus: CataclysmStatus? = null
            var activeCampaignId: UUID? = null
            conn.prepareStatement(
                "SELECT campaign_id, status FROM cataclysm_campaigns WHERE status NOT IN ('CONCLUDED', 'ABORTED') LIMIT 1"
            ).use { st ->
                st.executeQuery().use { rs ->
                    if (rs.next()) {
                        activeCampaignId = rs.getObject("campaign_id", UUID::class.java)
                        activeStatus = CataclysmStatus.valueOf(rs.getString("status"))
                    }
                }
            }

            val vulnZones = HashSet<UUID>()
            if (activeCampaignId != null && (activeStatus == CataclysmStatus.CATACLYSM_PREP || activeStatus == CataclysmStatus.CATACLYSM_ACTIVE)) {
                conn.prepareStatement(
                    "SELECT zone_id FROM cataclysm_sabotage_nodes WHERE campaign_id = ? AND status IN ('VULNERABLE', 'REPAIRED') AND zone_id IS NOT NULL"
                ).use { st ->
                    st.setObject(1, activeCampaignId)
                    st.executeQuery().use { rs ->
                        while (rs.next()) {
                            rs.getObject("zone_id", UUID::class.java)?.let { vulnZones.add(it) }
                        }
                    }
                }
            }

            return PlanetSecuritySnapshot(
                planetsByKey = Collections.unmodifiableMap(byKey),
                planetsByDimension = Collections.unmodifiableMap(byDim),
                orbitalDimensions = Collections.unmodifiableSet(orbitDims),
                orbitedPlanetKey = orbitedKey,
                orbitedDimensionId = orbitedDim,
                standingsByUser = Collections.unmodifiableMap(standings),
                activeEnlistmentByUser = Collections.unmodifiableMap(enlistments),
                activeCataclysmStatus = activeStatus,
                vulnerableSabotageZoneIds = Collections.unmodifiableSet(vulnZones),
                loadedAt = Instant.now()
            )
        }
    }
}
