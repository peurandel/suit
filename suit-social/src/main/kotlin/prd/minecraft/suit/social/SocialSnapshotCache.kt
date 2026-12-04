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
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

data class GuildMemberSnapshot(
    val userUuid: UUID,
    val guildId: UUID,
    val roleId: UUID,
    val permissionsMask: Long,
    val isLeader: Boolean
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
    val diplomacyByGuild: Map<UUID, Map<UUID, DiplomacyStatus>> = buildDiplomacyAdjacency(diplomacyByPair)
) {
    fun areFriends(a: UUID, b: UUID): Boolean =
        acceptedFriendsByUser[a]?.contains(b) == true

    fun isBlocked(blockerUuid: UUID, blockedUuid: UUID): Boolean =
        blocksByBlocker[blockerUuid]?.contains(blockedUuid) == true

    fun isBlockedEitherWay(a: UUID, b: UUID): Boolean =
        isBlocked(a, b) || isBlocked(b, a)

    fun memberOf(userUuid: UUID): GuildMemberSnapshot? = guildMemberByUser[userUuid]

    fun guildIdOf(userUuid: UUID): UUID? = guildMemberByUser[userUuid]?.guildId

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

    fun activeMercenaryGuilds(userUuid: UUID, now: Instant): Set<UUID> {
        val windows = mercenaryByUser[userUuid] ?: return emptySet()
        if (windows.isEmpty()) return emptySet()
        val active = HashSet<UUID>(windows.size)
        for (window in windows) {
            if (window.isActiveAt(now)) {
                active.add(window.employerGuildId)
            }
        }
        return active
    }

    /**
     * Returns all guild IDs the player is currently affiliated with (own guild + active mercenary employers).
     */
    fun affiliatedGuildIds(userUuid: UUID, now: Instant): Set<UUID> {
        val ownGuild = guildIdOf(userUuid)
        val mercs = activeMercenaryGuilds(userUuid, now)
        if (ownGuild == null) return mercs
        if (mercs.isEmpty()) return setOf(ownGuild)
        return HashSet<UUID>(mercs.size + 1).apply {
            add(ownGuild)
            addAll(mercs)
        }
    }

    fun isInGuildOrActiveMercenary(userUuid: UUID, guildId: UUID, now: Instant): Boolean {
        if (guildIdOf(userUuid) == guildId) return true
        val windows = mercenaryByUser[userUuid] ?: return false
        for (i in 0 until windows.size) {
            val w = windows[i]
            if (w.employerGuildId == guildId && w.isActiveAt(now)) return true
        }
        return false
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
    }
}

/**
 * Lock-free O(1) read cache for [SocialSnapshot], backed by PostgreSQL SSOT.
 * Concurrent refreshes are serialized and coalesced via monotonic `requestedVersion`/`loadedVersion` (`O-02`)
 * so `K` concurrent commits never trigger `5 * K` redundant full-table scans while guaranteeing every caller
 * observes at least its own committed state.
 */
class SocialSnapshotCache {
    private val current = AtomicReference(SocialSnapshot())
    private val refreshMutex = Mutex()
    private val dirty = AtomicBoolean(false)
    private val requestedVersion = AtomicLong(0L)
    private val loadedVersion = AtomicLong(0L)
    internal val refreshDbQueryCount = AtomicLong(0L)

    fun snapshot(): SocialSnapshot = current.get()

    fun isDirty(): Boolean = dirty.get()

    fun markDirty() {
        dirty.set(true)
    }

    fun publish(snapshot: SocialSnapshot) {
        current.set(snapshot)
        dirty.set(false)
    }

    fun reset() {
        current.set(SocialSnapshot())
        dirty.set(false)
        requestedVersion.set(0L)
        loadedVersion.set(0L)
    }

    suspend fun refreshFromDatabase(db: DatabaseHandle): SocialSnapshot {
        val targetVersion = requestedVersion.incrementAndGet()
        return refreshMutex.withLock {
            if (loadedVersion.get() >= targetVersion && !dirty.get()) {
                return@withLock current.get()
            }
            val versionAtStart = requestedVersion.get()
            dirty.set(false)
            try {
                refreshDbQueryCount.incrementAndGet()
                val loaded = db.dbQuery {
                    val jdbc = connection.connection as Connection
                    loadSnapshotFromConnection(jdbc)
                }
                current.set(loaded)
                loadedVersion.set(versionAtStart)
                loaded
            } catch (ex: Throwable) {
                dirty.set(true)
                throw ex
            }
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
        dirty.set(true)
        throw ex
    } catch (ex: Exception) {
        dirty.set(true)
        logger.warn("SocialSnapshotCache refresh failed; marked dirty for periodic reconciliation", ex)
        false
    }

    suspend fun reconcileIfDirty(db: DatabaseHandle): Boolean {
        if (!dirty.get()) return false
        return refreshBestEffort(db)
    }

    companion object {
        private val logger = LoggerFactory.getLogger(SocialSnapshotCache::class.java)

        internal fun loadSnapshotFromConnection(jdbc: Connection): SocialSnapshot {
            // Guarantee point-in-time consistency across all 5 social tables in a single snapshot.
            jdbc.createStatement().use { stmt ->
                stmt.execute("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ READ ONLY")
            }

            val friends = HashMap<UUID, MutableSet<UUID>>()
            jdbc.prepareStatement(
                "SELECT user_a, user_b FROM social_friends WHERE status = 'ACCEPTED'"
            ).use { stmt ->
                stmt.executeQuery().use { rs ->
                    while (rs.next()) {
                        val a = rs.getObject("user_a", UUID::class.java)
                        val b = rs.getObject("user_b", UUID::class.java)
                        friends.computeIfAbsent(a) { HashSet() }.add(b)
                        friends.computeIfAbsent(b) { HashSet() }.add(a)
                    }
                }
            }

            val blocks = HashMap<UUID, MutableSet<UUID>>()
            jdbc.prepareStatement(
                "SELECT blocker_uuid, blocked_uuid FROM social_blocks"
            ).use { stmt ->
                stmt.executeQuery().use { rs ->
                    while (rs.next()) {
                        val blocker = rs.getObject("blocker_uuid", UUID::class.java)
                        val blocked = rs.getObject("blocked_uuid", UUID::class.java)
                        blocks.computeIfAbsent(blocker) { HashSet() }.add(blocked)
                    }
                }
            }

            val members = HashMap<UUID, GuildMemberSnapshot>()
            jdbc.prepareStatement(
                """
                SELECT gm.user_uuid, gm.guild_id, gm.role_id, gr.permissions_mask,
                       (g.leader_uuid = gm.user_uuid) AS is_leader
                FROM guild_members gm
                JOIN guild_roles gr ON gr.guild_id = gm.guild_id AND gr.role_id = gm.role_id
                JOIN guilds g ON g.guild_id = gm.guild_id
                """.trimIndent()
            ).use { stmt ->
                stmt.executeQuery().use { rs ->
                    while (rs.next()) {
                        val userUuid = rs.getObject("user_uuid", UUID::class.java)
                        members[userUuid] = GuildMemberSnapshot(
                            userUuid = userUuid,
                            guildId = rs.getObject("guild_id", UUID::class.java),
                            roleId = rs.getObject("role_id", UUID::class.java),
                            permissionsMask = rs.getLong("permissions_mask"),
                            isLeader = rs.getBoolean("is_leader")
                        )
                    }
                }
            }

            val diplomacy = HashMap<CanonicalUuidPair, DiplomacyStatus>()
            val diplomacyAdj = HashMap<UUID, HashMap<UUID, DiplomacyStatus>>()
            jdbc.prepareStatement(
                "SELECT guild_a, guild_b, status FROM guild_diplomacy WHERE status <> 'NEUTRAL'"
            ).use { stmt ->
                stmt.executeQuery().use { rs ->
                    while (rs.next()) {
                        val a = rs.getObject("guild_a", UUID::class.java)
                        val b = rs.getObject("guild_b", UUID::class.java)
                        val status = DiplomacyStatus.valueOf(rs.getString("status"))
                        diplomacy[CanonicalUuidPair.of(a, b)] = status
                        diplomacyAdj.computeIfAbsent(a) { HashMap() }[b] = status
                        diplomacyAdj.computeIfAbsent(b) { HashMap() }[a] = status
                    }
                }
            }

            val mercenaries = HashMap<UUID, MutableList<ActiveMercenaryWindow>>()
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
                        mercenaries.computeIfAbsent(mercUuid) { ArrayList() }
                            .add(ActiveMercenaryWindow(employerGuildId, expiresAt))
                    }
                }
            }

            // O-02: Wrap inner private collections in place without copying elements a second time.
            val immutableFriends = HashMap<UUID, Set<UUID>>(friends.size)
            for ((k, v) in friends) immutableFriends[k] = Collections.unmodifiableSet(v)

            val immutableBlocks = HashMap<UUID, Set<UUID>>(blocks.size)
            for ((k, v) in blocks) immutableBlocks[k] = Collections.unmodifiableSet(v)

            val immutableMercs = HashMap<UUID, List<ActiveMercenaryWindow>>(mercenaries.size)
            for ((k, v) in mercenaries) immutableMercs[k] = Collections.unmodifiableList(v)

            val immutableDiplomacyAdj = HashMap<UUID, Map<UUID, DiplomacyStatus>>(diplomacyAdj.size)
            for ((k, v) in diplomacyAdj) immutableDiplomacyAdj[k] = Collections.unmodifiableMap(v)

            return SocialSnapshot(
                acceptedFriendsByUser = Collections.unmodifiableMap(immutableFriends),
                blocksByBlocker = Collections.unmodifiableMap(immutableBlocks),
                guildMemberByUser = Collections.unmodifiableMap(members),
                diplomacyByPair = Collections.unmodifiableMap(diplomacy),
                mercenaryByUser = Collections.unmodifiableMap(immutableMercs),
                loadedAt = Instant.now(),
                diplomacyByGuild = Collections.unmodifiableMap(immutableDiplomacyAdj)
            )
        }
    }
}
