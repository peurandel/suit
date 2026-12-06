package prd.minecraft.suit.guildships

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import prd.minecraft.suit.database.DatabaseHandle
import prd.minecraft.suit.zone.ZoneDuelVerifier
import java.time.Instant
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Lock-free O(1) snapshot-backed implementation of [ZoneDuelVerifier] (`INV-ZONE-004`, `M4-2`, `AUD-21`, `AUD-55`).
 *
 * Replaces `ZoneDuelVerifier.DENY_ALL` when `:suit-guild-ships` is loaded; returns `true` ONLY when
 * an `ACTIVE` mutually-signed [GuildShipDuelContract] exists for `zoneId`, `now` is within `[startsAt, expiresAt)`,
 * and `actorUuid` is one of the authorized signers (`proposedByUuid` or `acceptedByUuid`).
 */
class GuildShipDuelVerifier : ZoneDuelVerifier {

    data class ActiveDuelWindow(
        val duelId: UUID,
        val targetZoneId: UUID,
        val challengerGuildId: UUID,
        val defenderGuildId: UUID,
        val proposedByUuid: UUID,
        val acceptedByUuid: UUID,
        val startsAt: Instant,
        val expiresAt: Instant
    )

    private val activeByZone = AtomicReference<Map<UUID, ActiveDuelWindow>>(emptyMap())
    private val refreshMutex = Mutex()
    private val publishLock = Any()
    private val mutationEpoch = AtomicLong(0L)
    private val requestedVersion = AtomicLong(0L)
    private val loadedVersion = AtomicLong(0L)

    fun putActive(contract: GuildShipDuelContract) {
        if (contract.status != GuildShipDuelStatus.ACTIVE || contract.acceptedByUuid == null || contract.startsAt == null) {
            return
        }
        val window = ActiveDuelWindow(
            duelId = contract.duelId,
            targetZoneId = contract.targetZoneId,
            challengerGuildId = contract.challengerGuildId,
            defenderGuildId = contract.defenderGuildId,
            proposedByUuid = contract.proposedByUuid,
            acceptedByUuid = contract.acceptedByUuid,
            startsAt = contract.startsAt,
            expiresAt = contract.expiresAt
        )
        synchronized(publishLock) {
            mutationEpoch.incrementAndGet()
            activeByZone.set(activeByZone.get() + (window.targetZoneId to window))
        }
    }

    fun removeIfDuel(targetZoneId: UUID, duelId: UUID) {
        synchronized(publishLock) {
            val prev = activeByZone.get()
            if (prev[targetZoneId]?.duelId == duelId) {
                mutationEpoch.incrementAndGet()
                activeByZone.set(prev - targetZoneId)
            }
        }
    }

    fun removeByGuild(guildId: UUID) {
        synchronized(publishLock) {
            val prev = activeByZone.get()
            val filtered = prev.filterValues { it.challengerGuildId != guildId && it.defenderGuildId != guildId }
            if (filtered.size != prev.size) {
                mutationEpoch.incrementAndGet()
                activeByZone.set(filtered)
            }
        }
    }

    fun removeByZone(targetZoneId: UUID) {
        synchronized(publishLock) {
            val prev = activeByZone.get()
            if (prev.containsKey(targetZoneId)) {
                mutationEpoch.incrementAndGet()
                activeByZone.set(prev - targetZoneId)
            }
        }
    }

    fun pruneMissingZones(validZoneIds: Set<UUID>) {
        val currentKeys = activeByZone.get().keys
        for (zoneId in currentKeys) {
            if (zoneId !in validZoneIds) {
                removeByZone(zoneId)
            }
        }
    }

    fun clear() {
        synchronized(publishLock) {
            mutationEpoch.incrementAndGet()
            activeByZone.set(emptyMap())
        }
    }

    suspend fun refreshFromDatabase(db: DatabaseHandle) {
        val minTargetVersion = requestedVersion.incrementAndGet()
        refreshMutex.withLock {
            var attempts = 0
            while (loadedVersion.get() < maxOf(minTargetVersion, requestedVersion.get()) && attempts < 4) {
                attempts++
                val versionAtStart = requestedVersion.get()
                val epochAtStart = mutationEpoch.get()
                val loaded = db.readOnlyJdbc { conn ->
                    conn.prepareStatement(
                        """
                        SELECT duel_id, challenger_guild_id, defender_guild_id, target_zone_id,
                               proposed_by_uuid, accepted_by_uuid, starts_at, expires_at
                        FROM guild_ship_duel_contracts
                        WHERE status = 'ACTIVE' AND expires_at > NOW()
                        """.trimIndent()
                    ).use { stmt ->
                        stmt.executeQuery().use { rs ->
                            val out = mutableListOf<ActiveDuelWindow>()
                            while (rs.next()) {
                                val acceptedBy = rs.getObject("accepted_by_uuid", UUID::class.java) ?: continue
                                val startsAt = rs.getTimestamp("starts_at")?.toInstant() ?: continue
                                out.add(
                                    ActiveDuelWindow(
                                        duelId = rs.getObject("duel_id", UUID::class.java),
                                        targetZoneId = rs.getObject("target_zone_id", UUID::class.java),
                                        challengerGuildId = rs.getObject("challenger_guild_id", UUID::class.java),
                                        defenderGuildId = rs.getObject("defender_guild_id", UUID::class.java),
                                        proposedByUuid = rs.getObject("proposed_by_uuid", UUID::class.java),
                                        acceptedByUuid = acceptedBy,
                                        startsAt = startsAt,
                                        expiresAt = rs.getTimestamp("expires_at").toInstant()
                                    )
                                )
                            }
                            out
                        }
                    }
                }
                synchronized(publishLock) {
                    if (mutationEpoch.get() == epochAtStart) {
                        activeByZone.set(loaded.associateBy { it.targetZoneId })
                        loadedVersion.updateAndGet { maxOf(it, versionAtStart) }
                    }
                }
            }
        }
    }

    override fun isMutualDuelAuthorized(zoneId: UUID, actorUuid: UUID, now: Instant): Boolean {
        val window = activeByZone.get()[zoneId] ?: return false
        if (now.isBefore(window.startsAt) || !now.isBefore(window.expiresAt)) {
            return false
        }
        return actorUuid == window.acceptedByUuid || actorUuid == window.proposedByUuid
    }
}
