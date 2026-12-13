package prd.minecraft.suit.social

import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.Collections
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

data class PartyState(
    val partyId: UUID,
    val leaderUuid: UUID,
    val members: Set<UUID>,
    val friendlyFireAllowed: Boolean,
    val createdAt: Instant
)

data class PartySnapshot(
    val partiesById: Map<UUID, PartyState> = emptyMap(),
    val partyIdByMember: Map<UUID, UUID> = emptyMap()
) {
    fun partyOf(playerUuid: UUID): PartyState? = partyIdByMember[playerUuid]?.let { partiesById[it] }

    fun sameParty(a: UUID, b: UUID): PartyState? {
        val partyId = partyIdByMember[a] ?: return null
        if (partyIdByMember[b] != partyId) return null
        return partiesById[partyId]
    }
}

/**
 * In-memory temporary party/squad manager (4~8 players, cross-guild allowed, reconnect grace window).
 * Publishes an immutable [PartySnapshot] to an [AtomicReference] on every mutation so server-thread
 * IFF checks stay O(1) lock-free (`INV-SOC-002`).
 */
class PartyManager(
    val maxPartySize: Int = DEFAULT_MAX_PARTY_SIZE,
    val reconnectGrace: Duration = DEFAULT_RECONNECT_GRACE,
    private val clock: Clock = Clock.systemUTC(),
    private val isBlockedPredicate: (UUID, UUID) -> Boolean = { _, _ -> false }
) {
    init {
        require(maxPartySize in 2..8) { "maxPartySize must be between 2 and 8 (ADR-014 §3.1)" }
        require(!reconnectGrace.isNegative) { "reconnectGrace must be non-negative" }
    }

    private class MutableParty(
        val partyId: UUID,
        var leaderUuid: UUID,
        val members: LinkedHashSet<UUID>,
        var friendlyFireAllowed: Boolean,
        val createdAt: Instant
    ) {
        private var cachedState: PartyState? = null

        fun invalidateCache() {
            cachedState = null
        }

        fun toImmutable(): PartyState = cachedState ?: PartyState(
            partyId = partyId,
            leaderUuid = leaderUuid,
            members = Collections.unmodifiableSet(LinkedHashSet(members)),
            friendlyFireAllowed = friendlyFireAllowed,
            createdAt = createdAt
        ).also { cachedState = it }
    }

    private val lock = ReentrantLock()
    private val partiesById = HashMap<UUID, MutableParty>()
    private val partyIdByMember = HashMap<UUID, UUID>()
    private val pendingInvites = HashMap<UUID, MutableMap<UUID, Instant>>() // targetUuid -> (partyId -> expiresAt)
    private val disconnectedDeadlines = HashMap<UUID, Instant>() // memberUuid -> grace deadline
    private val publishedSnapshot = AtomicReference(PartySnapshot())

    fun snapshot(): PartySnapshot = publishedSnapshot.get()

    fun partyOf(playerUuid: UUID): PartyState? = publishedSnapshot.get().partyOf(playerUuid)

    internal fun pendingInviteCountForTest(): Int = lock.withLock {
        pendingInvites.values.sumOf { it.size }
    }

    fun createParty(leaderUuid: UUID): SocialActionResult<PartyState> = lock.withLock {
        if (partyIdByMember.containsKey(leaderUuid)) {
            return SocialActionResult.fail("이미 파티에 소속되어 있습니다.")
        }
        val now = clock.instant()
        val party = MutableParty(
            partyId = UUID.randomUUID(),
            leaderUuid = leaderUuid,
            members = linkedSetOf(leaderUuid),
            friendlyFireAllowed = false,
            createdAt = now
        )
        partiesById[party.partyId] = party
        partyIdByMember[leaderUuid] = party.partyId
        publishLocked()
        SocialActionResult.ok("파티를 생성했습니다.", party.toImmutable())
    }

    fun invite(
        leaderUuid: UUID,
        targetUuid: UUID,
        inviteTtl: Duration = DEFAULT_INVITE_TTL
    ): SocialActionResult<UUID> = lock.withLock {
        if (leaderUuid == targetUuid) {
            return SocialActionResult.fail("자기 자신을 초대할 수 없습니다.")
        }
        if (inviteTtl.isZero || inviteTtl.isNegative || inviteTtl > MAX_INVITE_TTL) {
            return SocialActionResult.fail("파티 초대 유효시간이 올바르지 않습니다.")
        }
        val party = partyForLeaderLocked(leaderUuid)
            ?: return SocialActionResult.fail("파티장만 멤버를 초대할 수 있습니다.")
        if (isBlockedPredicate(leaderUuid, targetUuid)) {
            return SocialActionResult.fail("차단 상태에서는 파티 초대를 보낼 수 없습니다.")
        }
        if (party.members.size >= maxPartySize) {
            return SocialActionResult.fail("파티 정원(${maxPartySize}명)이 가득 찼습니다.")
        }
        if (partyIdByMember.containsKey(targetUuid)) {
            return SocialActionResult.fail("대상 플레이어가 이미 다른 파티에 소속되어 있습니다.")
        }
        val now = clock.instant()
        pruneExpiredInvitesForTargetLocked(targetUuid, now)
        val expiresAt = now.plus(inviteTtl)
        pendingInvites.computeIfAbsent(targetUuid) { HashMap() }[party.partyId] = expiresAt
        SocialActionResult.ok("파티 초대를 보냈습니다.", party.partyId)
    }

    fun acceptInvite(playerUuid: UUID, partyId: UUID): SocialActionResult<PartyState> = lock.withLock {
        if (partyIdByMember.containsKey(playerUuid)) {
            return SocialActionResult.fail("이미 파티에 소속되어 있습니다.")
        }
        val now = clock.instant()
        val invites = pendingInvites[playerUuid]
        val expiresAt = invites?.remove(partyId)
            ?: return SocialActionResult.fail("유효한 파티 초대가 없습니다.")
        if (invites.isEmpty()) pendingInvites.remove(playerUuid)
        if (!now.isBefore(expiresAt)) {
            return SocialActionResult.fail("파티 초대가 만료되었습니다.")
        }
        val party = partiesById[partyId]
            ?: return SocialActionResult.fail("파티가 이미 해산되었습니다.")
        if (isBlockedPredicate(party.leaderUuid, playerUuid)) {
            return SocialActionResult.fail("차단 상태에서는 파티에 합류할 수 없습니다.")
        }
        if (party.members.size >= maxPartySize) {
            return SocialActionResult.fail("파티 정원(${maxPartySize}명)이 가득 찼습니다.")
        }
        party.members.add(playerUuid)
        party.invalidateCache()
        partyIdByMember[playerUuid] = partyId
        disconnectedDeadlines.remove(playerUuid)
        publishLocked()
        SocialActionResult.ok("파티에 합류했습니다.", party.toImmutable())
    }

    fun leaveParty(playerUuid: UUID): SocialActionResult<Unit> = lock.withLock {
        val removed = removeMemberLocked(playerUuid)
        if (!removed) {
            return SocialActionResult.fail("소속된 파티가 없습니다.")
        }
        publishLocked()
        SocialActionResult.ok("파티에서 탈퇴했습니다.")
    }

    fun kickMember(leaderUuid: UUID, targetUuid: UUID): SocialActionResult<Unit> = lock.withLock {
        val party = partyForLeaderLocked(leaderUuid)
            ?: return SocialActionResult.fail("파티장만 멤버를 추방할 수 있습니다.")
        if (leaderUuid == targetUuid) {
            return SocialActionResult.fail("파티장 자신은 추방할 수 없습니다.")
        }
        if (!party.members.contains(targetUuid)) {
            return SocialActionResult.fail("대상 플레이어가 같은 파티에 없습니다.")
        }
        removeMemberLocked(targetUuid)
        publishLocked()
        SocialActionResult.ok("파티원을 추방했습니다.")
    }

    fun transferLeader(leaderUuid: UUID, newLeaderUuid: UUID): SocialActionResult<PartyState> = lock.withLock {
        val party = partyForLeaderLocked(leaderUuid)
            ?: return SocialActionResult.fail("파티장만 권한을 위임할 수 있습니다.")
        if (!party.members.contains(newLeaderUuid)) {
            return SocialActionResult.fail("대상 플레이어가 같은 파티에 없습니다.")
        }
        party.leaderUuid = newLeaderUuid
        party.invalidateCache()
        publishLocked()
        SocialActionResult.ok("파티장을 위임했습니다.", party.toImmutable())
    }

    fun setFriendlyFireAllowed(leaderUuid: UUID, allowed: Boolean): SocialActionResult<PartyState> = lock.withLock {
        val party = partyForLeaderLocked(leaderUuid)
            ?: return SocialActionResult.fail("파티장만 친선 사격 설정을 변경할 수 있습니다.")
        party.friendlyFireAllowed = allowed
        party.invalidateCache()
        publishLocked()
        SocialActionResult.ok(
            if (allowed) "파티 내 친선 사격을 허용했습니다." else "파티 내 친선 사격을 차단했습니다.",
            party.toImmutable()
        )
    }

    fun disbandParty(leaderUuid: UUID): SocialActionResult<Unit> = lock.withLock {
        val party = partyForLeaderLocked(leaderUuid)
            ?: return SocialActionResult.fail("파티장만 파티를 해산할 수 있습니다.")
        partiesById.remove(party.partyId)
        for (member in party.members) {
            partyIdByMember.remove(member)
            disconnectedDeadlines.remove(member)
        }
        removeInvitesForPartyLocked(party.partyId)
        publishLocked()
        SocialActionResult.ok("파티를 해산했습니다.")
    }

    fun onPlayerDisconnect(playerUuid: UUID) = lock.withLock {
        if (partyIdByMember.containsKey(playerUuid)) {
            disconnectedDeadlines[playerUuid] = clock.instant().plus(reconnectGrace)
        }
    }

    fun onPlayerReconnect(playerUuid: UUID) = lock.withLock {
        val deadline = disconnectedDeadlines.remove(playerUuid) ?: return@withLock
        if (!clock.instant().isBefore(deadline) && removeMemberLocked(playerUuid)) {
            publishLocked()
        }
    }

    /**
     * Removes members whose reconnect grace window has expired AND purges expired pending invites.
     * Returns the set of evicted member UUIDs.
     */
    fun pruneExpiredDisconnects(now: Instant = clock.instant()): Set<UUID> = lock.withLock {
        if (pendingInvites.isNotEmpty()) {
            pruneAllExpiredInvitesLocked(now)
        }
        if (disconnectedDeadlines.isEmpty()) return emptySet()

        var expired: HashSet<UUID>? = null
        val iter = disconnectedDeadlines.entries.iterator()
        while (iter.hasNext()) {
            val (uuid, deadline) = iter.next()
            if (!now.isBefore(deadline)) {
                iter.remove()
                (expired ?: HashSet<UUID>().also { expired = it }).add(uuid)
            }
        }
        val evicted = expired ?: return emptySet()

        var mutated = false
        for (uuid in evicted) {
            if (removeMemberLocked(uuid)) {
                mutated = true
            }
        }
        if (mutated) {
            publishLocked()
        }
        evicted
    }

    fun clearAll() = lock.withLock {
        partiesById.clear()
        partyIdByMember.clear()
        pendingInvites.clear()
        disconnectedDeadlines.clear()
        publishLocked()
    }

    private fun partyForLeaderLocked(leaderUuid: UUID): MutableParty? {
        val partyId = partyIdByMember[leaderUuid] ?: return null
        val party = partiesById[partyId] ?: return null
        return party.takeIf { it.leaderUuid == leaderUuid }
    }

    private fun removeMemberLocked(playerUuid: UUID): Boolean {
        val partyId = partyIdByMember.remove(playerUuid) ?: return false
        disconnectedDeadlines.remove(playerUuid)
        val party = partiesById[partyId] ?: return true
        party.members.remove(playerUuid)
        party.invalidateCache()
        if (party.members.isEmpty()) {
            partiesById.remove(partyId)
            removeInvitesForPartyLocked(partyId)
        } else if (party.leaderUuid == playerUuid) {
            party.leaderUuid = party.members.first()
        }
        return true
    }

    private fun removeInvitesForPartyLocked(partyId: UUID) {
        val iter = pendingInvites.entries.iterator()
        while (iter.hasNext()) {
            val entry = iter.next()
            entry.value.remove(partyId)
            if (entry.value.isEmpty()) {
                iter.remove()
            }
        }
    }

    private fun pruneExpiredInvitesForTargetLocked(targetUuid: UUID, now: Instant) {
        val invites = pendingInvites[targetUuid] ?: return
        invites.entries.removeIf { (partyId, expiresAt) ->
            !now.isBefore(expiresAt) || !partiesById.containsKey(partyId)
        }
        if (invites.isEmpty()) {
            pendingInvites.remove(targetUuid)
        }
    }

    private fun pruneAllExpiredInvitesLocked(now: Instant) {
        val iter = pendingInvites.entries.iterator()
        while (iter.hasNext()) {
            val entry = iter.next()
            entry.value.entries.removeIf { (partyId, expiresAt) ->
                !now.isBefore(expiresAt) || !partiesById.containsKey(partyId)
            }
            if (entry.value.isEmpty()) {
                iter.remove()
            }
        }
    }

    private fun publishLocked() {
        val immutableParties = HashMap<UUID, PartyState>(partiesById.size)
        for ((id, party) in partiesById) {
            immutableParties[id] = party.toImmutable()
        }
        publishedSnapshot.set(
            PartySnapshot(
                partiesById = Collections.unmodifiableMap(immutableParties),
                partyIdByMember = Collections.unmodifiableMap(HashMap(partyIdByMember))
            )
        )
    }

    companion object {
        const val DEFAULT_MAX_PARTY_SIZE: Int = 8
        val DEFAULT_RECONNECT_GRACE: Duration = Duration.ofSeconds(120)
        val DEFAULT_INVITE_TTL: Duration = Duration.ofSeconds(60)
        val MAX_INVITE_TTL: Duration = Duration.ofMinutes(15)
    }
}
