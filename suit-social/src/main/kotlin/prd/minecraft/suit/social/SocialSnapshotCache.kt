package prd.minecraft.suit.social

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.slf4j.LoggerFactory
import prd.minecraft.suit.database.DatabaseHandle
import java.sql.Connection
import java.time.Instant
import java.util.Collections
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

data class GuildMemberSnapshot(
    val userUuid: UUID,
    val guildId: UUID,
    val roleId: UUID,
    val permissionsMask: Long,
    val isLeader: Boolean,
    val guildTag: String = ""
) {
    fun hasPermission(permission: GuildPermission): Boolean =
        isLeader || GuildPermission.hasPermission(permissionsMask, permission)
}

data class ActiveMercenaryWindow(
    val employerGuildId: UUID,
    val expiresAt: Instant
) {
    fun isActiveAt(now: Instant): Boolean = now.isBefore(expiresAt)
}

/**
 * Immutable point-in-time snapshot of persisted social relationships for O(1) lock-free
 * server-thread lookups (`INV-SOC-002`, `INV-THR-001`, `O-01`, `O-02`).
 */
data class SocialSnapshot(
    val acceptedFriendsByUser: Map<UUID, Set<UUID>> = emptyMap(),
    val blocksByBlocker: Map<UUID, Set<UUID>> = emptyMap(),
    val guildMemberByUser: Map<UUID, GuildMemberSnapshot> = emptyMap(),
    val diplomacyByPair: Map<CanonicalUuidPair, DiplomacyStatus> = emptyMap(),
    val mercenaryByUser: Map<UUID, List<ActiveMercenaryWindow>> = emptyMap(),
    val loadedAt: Instant = Instant.EPOCH,
    val diplomacyByGuild: Map<UUID, Map<UUID, DiplomacyStatus>> = buildDiplomacyAdjacency(diplomacyByPair),
    val mercenaryExpiresByUser: Map<UUID, Map<UUID, Instant>> = buildMercenaryExpiresMap(mercenaryByUser),
    val guildMembersByGuild: Map<UUID, Set<UUID>> = buildGuildMembersMap(guildMemberByUser),
    val guildInfoById: Map<UUID, GuildSummarySnapshot> = emptyMap(),
    val version: Long = 0L
) {
    fun areFriends(a: UUID, b: UUID): Boolean =
        acceptedFriendsByUser[a]?.contains(b) == true

    fun isBlocked(blockerUuid: UUID, blockedUuid: UUID): Boolean =
        blocksByBlocker[blockerUuid]?.contains(blockedUuid) == true

    fun isBlockedEitherWay(a: UUID, b: UUID): Boolean =
        isBlocked(a, b) || isBlocked(b, a)

    fun memberOf(userUuid: UUID): GuildMemberSnapshot? = guildMemberByUser[userUuid]

    fun guildIdOf(userUuid: UUID): UUID? = guildMemberByUser[userUuid]?.guildId

    fun membersOfGuild(guildId: UUID): Set<UUID> = guildMembersByGuild[guildId] ?: emptySet()

    fun hasGuildPermission(userUuid: UUID, guildId: UUID, permission: GuildPermission): Boolean {
        val member = guildMemberByUser[userUuid] ?: return false
        return member.guildId == guildId && member.hasPermission(permission)
    }

    /**
     * Zero-allocation O(1) guild diplomacy lookup via precomputed adjacency map (`O-01`).
     */
    fun diplomacyBetween(guildA: UUID, guildB: UUID): DiplomacyStatus {
        if (guildA == guildB) return DiplomacyStatus.ALLY
        return diplomacyByGuild[guildA]?.get(guildB) ?: DiplomacyStatus.NEUTRAL
    }

    /**
     * Zero-allocation O(1) guild membership or active mercenary check via [mercenaryExpiresByUser].
     */
    fun isInGuildOrActiveMercenary(userUuid: UUID, guildId: UUID, now: Instant): Boolean {
        if (guildIdOf(userUuid) == guildId) return true
        val expiresAt = mercenaryExpiresByUser[userUuid]?.get(guildId) ?: return false
        return now.isBefore(expiresAt)
    }

    companion object {
        fun buildDiplomacyAdjacency(
            byPair: Map<CanonicalUuidPair, DiplomacyStatus>
        ): Map<UUID, Map<UUID, DiplomacyStatus>> {
            if (byPair.isEmpty()) return emptyMap()
            val adj = HashMap<UUID, HashMap<UUID, DiplomacyStatus>>()
            for ((pair, status) in byPair) {
                if (status == DiplomacyStatus.NEUTRAL) continue
                adj.computeIfAbsent(pair.first) { HashMap() }[pair.second] = status
                adj.computeIfAbsent(pair.second) { HashMap() }[pair.first] = status
            }
            val result = HashMap<UUID, Map<UUID, DiplomacyStatus>>(adj.size)
            for ((guildId, inner) in adj) {
                result[guildId] = Collections.unmodifiableMap(inner)
            }
            return Collections.unmodifiableMap(result)
        }

        fun buildMercenaryExpiresMap(
            mercenaryByUser: Map<UUID, List<ActiveMercenaryWindow>>
        ): Map<UUID, Map<UUID, Instant>> {
            if (mercenaryByUser.isEmpty()) return emptyMap()
            val result = HashMap<UUID, Map<UUID, Instant>>(mercenaryByUser.size)
            for ((userUuid, windows) in mercenaryByUser) {
                if (windows.isEmpty()) continue
                val byGuild = HashMap<UUID, Instant>(windows.size)
                for (w in windows) {
                    val existing = byGuild[w.employerGuildId]
                    if (existing == null || w.expiresAt.isAfter(existing)) {
                        byGuild[w.employerGuildId] = w.expiresAt
                    }
                }
                result[userUuid] = Collections.unmodifiableMap(byGuild)
            }
            return Collections.unmodifiableMap(result)
        }

        fun buildGuildMembersMap(
            guildMemberByUser: Map<UUID, GuildMemberSnapshot>
        ): Map<UUID, Set<UUID>> {
            if (guildMemberByUser.isEmpty()) return emptyMap()
            val byGuild = HashMap<UUID, HashSet<UUID>>()
            for ((userUuid, member) in guildMemberByUser) {
                byGuild.computeIfAbsent(member.guildId) { HashSet() }.add(userUuid)
            }
            val result = HashMap<UUID, Set<UUID>>(byGuild.size)
            for ((guildId, members) in byGuild) {
                result[guildId] = Collections.unmodifiableSet(members)
            }
            return Collections.unmodifiableMap(result)
        }
    }
}

/**
 * Lock-free O(1) read cache for [SocialSnapshot], backed by PostgreSQL SSOT.
 * Concurrent refreshes are serialized and coalesced via monotonic `requestedVersion`/`loadedVersion` (`O-02`)
 * so `K` concurrent commits never trigger `5 * K` redundant full-table scans, `markDirty()` during an in-flight
 * DB load is never lost (`loadedVersion < requestedVersion`), and stale snapshots can never overwrite newer versions.
 */
class SocialSnapshotCache {
    private val current = AtomicReference(SocialSnapshot())
    private val refreshMutex = Mutex()
    private val publishLock = Any()
    private val requestedVersion = AtomicLong(0L)
    private val loadedVersion = AtomicLong(0L)
    internal val refreshDbQueryCount = AtomicLong(0L)

    fun snapshot(): SocialSnapshot = current.get()

    fun isDirty(): Boolean = loadedVersion.get() < requestedVersion.get()

    fun markDirty() {
        requestedVersion.incrementAndGet()
    }

    /**
     * Publishes [snapshot] if its version is monotonic.
     * - If `snapshot.version > 0`: rejects stale snapshots (`snapshot.version < current.version`) without clearing dirty state.
     * - If `snapshot.version == 0` (manual/test fixture): assigns the next monotonic version atomically.
     */
    fun publish(snapshot: SocialSnapshot): Boolean {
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

    private fun publishLoaded(snapshot: SocialSnapshot, versionAtStart: Long): SocialSnapshot {
        synchronized(publishLock) {
            val prev = current.get()
            if (versionAtStart < prev.version) {
                return prev
            }
            val versioned = snapshot.copy(version = versionAtStart)
            current.set(versioned)
            loadedVersion.updateAndGet { maxOf(it, versionAtStart) }
            return versioned
        }
    }

    fun reset() {
        synchronized(publishLock) {
            requestedVersion.set(0L)
            loadedVersion.set(0L)
            current.set(SocialSnapshot())
        }
    }

    suspend fun refreshFromDatabase(db: DatabaseHandle): SocialSnapshot {
        val targetVersion = requestedVersion.incrementAndGet()
        return refreshMutex.withLock {
            if (loadedVersion.get() >= targetVersion) {
                return@withLock current.get()
            }
            val versionAtStart = requestedVersion.get()
            refreshDbQueryCount.incrementAndGet()
            val loaded = db.readOnlyRepeatableReadJdbc { conn ->
                loadSnapshotFromConnection(conn)
            }
            val published = publishLoaded(loaded, versionAtStart)
            prd.minecraft.suit.core.persistence.SuitMetricsRegistry.recordSnapshotRefresh("social")
            published
        }
    }

    /**
     * Best-effort post-commit refresh (`M-01`): if a transient DB failure occurs after commit,
     * marks the cache dirty so periodic [reconcileIfDirty] heals it automatically instead of
     * leaving permissions/IFF permanently stale or failing an already-committed mutation.
     */
    suspend fun refreshBestEffort(db: DatabaseHandle): Boolean = try {
        refreshFromDatabase(db)
        true
    } catch (ex: CancellationException) {
        markDirty()
        throw ex
    } catch (ex: Exception) {
        markDirty()
        logger.warn("SocialSnapshotCache refresh failed; marked dirty for periodic reconciliation", ex)
        false
    }

    suspend fun reconcileIfDirty(db: DatabaseHandle): Boolean {
        if (!isDirty()) return false
        return refreshBestEffort(db)
    }

    companion object {
        private val logger = LoggerFactory.getLogger(SocialSnapshotCache::class.java)

        internal fun loadSnapshotFromConnection(jdbc: Connection): SocialSnapshot {
            // Caller guarantees point-in-time REPEATABLE READ READ ONLY via DatabaseHandle.readOnlyRepeatableReadJdbc.

            val friends = HashMap<UUID, Set<UUID>>()
            jdbc.prepareStatement(
                "SELECT user_a, user_b FROM social_friends WHERE status = 'ACCEPTED'"
            ).use { stmt ->
                stmt.executeQuery().use { rs ->
                    while (rs.next()) {
                        val a = rs.getObject("user_a", UUID::class.java)
                        val b = rs.getObject("user_b", UUID::class.java)
                        (friends.computeIfAbsent(a) { HashSet() } as MutableSet<UUID>).add(b)
                        (friends.computeIfAbsent(b) { HashSet() } as MutableSet<UUID>).add(a)
                    }
                }
            }
            friends.replaceAll { _, v -> Collections.unmodifiableSet(v) }

            val blocks = HashMap<UUID, Set<UUID>>()
            jdbc.prepareStatement(
                "SELECT blocker_uuid, blocked_uuid FROM social_blocks"
            ).use { stmt ->
                stmt.executeQuery().use { rs ->
                    while (rs.next()) {
                        val blocker = rs.getObject("blocker_uuid", UUID::class.java)
                        val blocked = rs.getObject("blocked_uuid", UUID::class.java)
                        (blocks.computeIfAbsent(blocker) { HashSet() } as MutableSet<UUID>).add(blocked)
                    }
                }
            }
            blocks.replaceAll { _, v -> Collections.unmodifiableSet(v) }

            val members = HashMap<UUID, GuildMemberSnapshot>()
            val guildInfos = HashMap<UUID, GuildSummarySnapshot>()
            val guildMembersByGuild = HashMap<UUID, Set<UUID>>()
            jdbc.prepareStatement(
                """
                SELECT gm.user_uuid, gm.guild_id, gm.role_id, gr.permissions_mask,
                       (g.leader_uuid = gm.user_uuid) AS is_leader,
                       g.name AS guild_name, g.tag AS guild_tag
                FROM guild_members gm
                JOIN guild_roles gr ON gr.guild_id = gm.guild_id AND gr.role_id = gm.role_id
                JOIN guilds g ON g.guild_id = gm.guild_id
                """.trimIndent()
            ).use { stmt ->
                stmt.executeQuery().use { rs ->
                    while (rs.next()) {
                        val userUuid = rs.getObject("user_uuid", UUID::class.java)
                        val guildId = rs.getObject("guild_id", UUID::class.java)
                        members[userUuid] = GuildMemberSnapshot(
                            userUuid = userUuid,
                            guildId = guildId,
                            roleId = rs.getObject("role_id", UUID::class.java),
                            permissionsMask = rs.getLong("permissions_mask"),
                            isLeader = rs.getBoolean("is_leader"),
                            guildTag = rs.getString("guild_tag") ?: ""
                        )
                        guildInfos.putIfAbsent(
                            guildId,
                            GuildSummarySnapshot(
                                guildId = guildId,
                                name = rs.getString("guild_name") ?: "",
                                tag = rs.getString("guild_tag") ?: ""
                            )
                        )
                        (guildMembersByGuild.computeIfAbsent(guildId) { HashSet() } as MutableSet<UUID>).add(userUuid)
                    }
                }
            }
            guildMembersByGuild.replaceAll { _, v -> Collections.unmodifiableSet(v) }

            val diplomacy = HashMap<CanonicalUuidPair, DiplomacyStatus>()
            val diplomacyAdj = HashMap<UUID, Map<UUID, DiplomacyStatus>>()
            jdbc.prepareStatement(
                "SELECT guild_a, guild_b, status FROM guild_diplomacy WHERE status <> 'NEUTRAL'"
            ).use { stmt ->
                stmt.executeQuery().use { rs ->
                    while (rs.next()) {
                        val a = rs.getObject("guild_a", UUID::class.java)
                        val b = rs.getObject("guild_b", UUID::class.java)
                        val status = DiplomacyStatus.valueOf(rs.getString("status"))
                        diplomacy[CanonicalUuidPair.of(a, b)] = status
                        (diplomacyAdj.computeIfAbsent(a) { HashMap() } as MutableMap<UUID, DiplomacyStatus>)[b] = status
                        (diplomacyAdj.computeIfAbsent(b) { HashMap() } as MutableMap<UUID, DiplomacyStatus>)[a] = status
                    }
                }
            }
            diplomacyAdj.replaceAll { _, v -> Collections.unmodifiableMap(v) }

            val mercenaryExpires = HashMap<UUID, Map<UUID, Instant>>()
            jdbc.prepareStatement(
                """
                SELECT employer_guild_id, mercenary_uuid, expires_at
                FROM guild_mercenary_contracts
                WHERE status = 'ACCEPTED' AND revoked_at IS NULL AND expires_at > NOW()
                """.trimIndent()
            ).use { stmt ->
                stmt.executeQuery().use { rs ->
                    while (rs.next()) {
                        val mercUuid = rs.getObject("mercenary_uuid", UUID::class.java)
                        val employerGuildId = rs.getObject("employer_guild_id", UUID::class.java)
                        val expiresAt = rs.getTimestamp("expires_at").toInstant()
                        val byGuild = mercenaryExpires.computeIfAbsent(mercUuid) { HashMap() } as MutableMap<UUID, Instant>
                        val existing = byGuild[employerGuildId]
                        if (existing == null || expiresAt.isAfter(existing)) {
                            byGuild[employerGuildId] = expiresAt
                        }
                    }
                }
            }
            mercenaryExpires.replaceAll { _, v -> Collections.unmodifiableMap(v) }

            return SocialSnapshot(
                acceptedFriendsByUser = Collections.unmodifiableMap(friends),
                blocksByBlocker = Collections.unmodifiableMap(blocks),
                guildMemberByUser = Collections.unmodifiableMap(members),
                diplomacyByPair = Collections.unmodifiableMap(diplomacy),
                mercenaryByUser = emptyMap(),
                loadedAt = Instant.now(),
                diplomacyByGuild = Collections.unmodifiableMap(diplomacyAdj),
                mercenaryExpiresByUser = Collections.unmodifiableMap(mercenaryExpires),
                guildMembersByGuild = Collections.unmodifiableMap(guildMembersByGuild),
                guildInfoById = Collections.unmodifiableMap(guildInfos)
            )
        }
    }
}
