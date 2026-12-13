package prd.minecraft.suit.social

import java.time.Instant
import java.util.UUID

/**
 * Deterministic O(1) IFF (Identification Friend or Foe) resolver (`ADR-014` §3.2, `INV-SOC-002`).
 *
 * Reads ONLY from in-memory lock-free snapshots ([PartySnapshot] + [SocialSnapshot]) so it is safe
 * to invoke hundreds of times per tick on the Minecraft server thread without any DB I/O.
 *
 * Priority order:
 * 1. `SELF`
 * 2. `SAME_PARTY` (cross-guild allowed; blocks friendly fire unless party leader enables it)
 * 3. `SAME_GUILD_OR_MERC` (same guild or active mercenary contract)
 * 4. `ALLIED_GUILD` (`ALLY` diplomacy between affiliated guilds)
 * 5. `FRIEND` (social convenience ONLY — NEVER blocks friendly fire or bypasses zone protection!)
 * 6. `WAR` / `HOSTILE` / `NEUTRAL`
 */
class SocialIffResolver(
    private val partyManager: PartyManager,
    private val snapshotCache: SocialSnapshotCache
) {
    fun resolve(
        actorUuid: UUID,
        targetUuid: UUID,
        context: IffContext = IffContext.COMBAT_DAMAGE,
        now: Instant = Instant.now()
    ): IffResolution {
        if (actorUuid == targetUuid) return SELF_RESOLUTION

        val partySnapshot = partyManager.snapshot()
        val socialSnapshot = snapshotCache.snapshot()

        val actorOwnGuild = socialSnapshot.guildIdOf(actorUuid)
        val targetOwnGuild = socialSnapshot.guildIdOf(targetUuid)
        val actorMercs = socialSnapshot.mercenaryExpiresByUser[actorUuid]
        val targetMercs = socialSnapshot.mercenaryExpiresByUser[targetUuid]

        // OPT-03: Use Int bitmask instead of local-function captured vars (eliminates 4x Ref$BooleanRef allocations).
        val flags = if (actorMercs == null && targetMercs == null) {
            if (actorOwnGuild != null && targetOwnGuild != null) {
                compareGuildPair(socialSnapshot, actorOwnGuild, targetOwnGuild)
            } else {
                0
            }
        } else {
            evaluateAffiliations(socialSnapshot, actorOwnGuild, actorMercs, targetOwnGuild, targetMercs, now)
        }

        val sawWar = (flags and FLAG_WAR) != 0
        val sameGuildOrMerc = (flags and FLAG_SAME) != 0
        val sawAlly = (flags and FLAG_ALLY) != 0
        val sawHostile = (flags and FLAG_HOSTILE) != 0

        // Guild/mercenary/allied zone friendliness is independent of temporary party membership.
        // H-04 / BK-005: If dual affiliation introduces a WAR or HOSTILE conflict, withhold BOTH sameGuildOrMerc
        // and ALLY protection so a double-agent serving conflicting guilds can never gain invincibility.
        val hasHostileConflict = sawWar || sawHostile
        val effectiveSameGuildOrMerc = sameGuildOrMerc && !hasHostileConflict
        val isAllied = !effectiveSameGuildOrMerc && sawAlly && !hasHostileConflict
        val guildZoneFriendly = effectiveSameGuildOrMerc || isAllied

        // Priority 1: Same party / squad (even across different or hostile guilds)
        val sharedParty = partySnapshot.sameParty(actorUuid, targetUuid)
        if (sharedParty != null) {
            return if (sharedParty.friendlyFireAllowed) {
                if (guildZoneFriendly) SAME_PARTY_FF_ALLOWED_ZONE_FRIENDLY else SAME_PARTY_FF_ALLOWED_ZONE_NEUTRAL
            } else {
                if (guildZoneFriendly) SAME_PARTY_FF_BLOCKED_ZONE_FRIENDLY else SAME_PARTY_FF_BLOCKED_ZONE_NEUTRAL
            }
        }

        // Priority 2: Same guild or active mercenary contract linking actor and target (without WAR conflict)
        if (effectiveSameGuildOrMerc) return SAME_GUILD_OR_MERC_RESOLUTION

        // Priority 3: Allied guild (ALLY diplomacy without WAR conflict)
        if (isAllied) return ALLIED_GUILD_RESOLUTION

        val areFriends = socialSnapshot.areFriends(actorUuid, targetUuid)

        // In SOCIAL_INTERACTION, report FRIEND before WAR/HOSTILE (still zero combat/zone bypass).
        if (context == IffContext.SOCIAL_INTERACTION && areFriends) return FRIEND_RESOLUTION

        // In COMBAT_DAMAGE and ZONE_ACCESS, WAR / HOSTILE are NEVER masked by FRIEND.
        if (sawWar) return WAR_RESOLUTION
        if (sawHostile) return HOSTILE_RESOLUTION

        // FRIEND — social convenience ONLY, NEVER bypasses combat IFF or zone ACL!
        if (areFriends) return FRIEND_RESOLUTION

        return when (context) {
            IffContext.COMBAT_DAMAGE -> NEUTRAL_COMBAT_DAMAGE
            IffContext.ZONE_ACCESS -> NEUTRAL_ZONE_ACCESS
            IffContext.SOCIAL_INTERACTION -> NEUTRAL_SOCIAL_INTERACTION
        }
    }

    /**
     * Returns true if [playerUuid] (via own guild OR any active mercenary employer guild) is the same guild
     * or `ALLY` with [guildId], without any `WAR` or `HOSTILE` conflict across affiliated guilds (`BUG-08`, `BK-005`).
     */
    fun isFriendlyToGuild(playerUuid: UUID, guildId: UUID, now: Instant = Instant.now()): Boolean {
        val socialSnapshot = snapshotCache.snapshot()
        var flags = 0
        val ownGuild = socialSnapshot.guildIdOf(playerUuid)
        if (ownGuild != null) {
            flags = flags or compareGuildPair(socialSnapshot, ownGuild, guildId)
            if ((flags and (FLAG_WAR or FLAG_HOSTILE)) != 0) return false
        }
        val mercs = socialSnapshot.mercenaryExpiresByUser[playerUuid]
        if (mercs != null) {
            for ((employerGuildId, expiresAt) in mercs) {
                if (now.isBefore(expiresAt)) {
                    flags = flags or compareGuildPair(socialSnapshot, employerGuildId, guildId)
                    if ((flags and (FLAG_WAR or FLAG_HOSTILE)) != 0) return false
                }
            }
        }
        return (flags and (FLAG_SAME or FLAG_ALLY)) != 0
    }

    private fun compareGuildPair(socialSnapshot: SocialSnapshot, ag: UUID, tg: UUID): Int {
        if (ag == tg) return FLAG_SAME
        return when (socialSnapshot.diplomacyBetween(ag, tg)) {
            DiplomacyStatus.ALLY -> FLAG_ALLY
            DiplomacyStatus.WAR -> FLAG_WAR
            DiplomacyStatus.HOSTILE -> FLAG_HOSTILE
            DiplomacyStatus.NEUTRAL -> 0
        }
    }

    private fun compareGuildAgainstTarget(
        socialSnapshot: SocialSnapshot,
        ag: UUID,
        targetOwnGuild: UUID?,
        targetMercs: Map<UUID, Instant>?,
        now: Instant
    ): Int {
        var flags = 0
        if (targetOwnGuild != null) {
            flags = flags or compareGuildPair(socialSnapshot, ag, targetOwnGuild)
            if ((flags and FLAG_WAR) != 0) return flags
        }
        if (targetMercs != null) {
            for ((employerGuildId, expiresAt) in targetMercs) {
                if (now.isBefore(expiresAt)) {
                    flags = flags or compareGuildPair(socialSnapshot, ag, employerGuildId)
                    if ((flags and FLAG_WAR) != 0) return flags
                }
            }
        }
        return flags
    }

    private fun evaluateAffiliations(
        socialSnapshot: SocialSnapshot,
        actorOwnGuild: UUID?,
        actorMercs: Map<UUID, Instant>?,
        targetOwnGuild: UUID?,
        targetMercs: Map<UUID, Instant>?,
        now: Instant
    ): Int {
        var flags = 0
        if (actorOwnGuild != null) {
            flags = flags or compareGuildAgainstTarget(socialSnapshot, actorOwnGuild, targetOwnGuild, targetMercs, now)
            if ((flags and FLAG_WAR) != 0) return flags
        }
        if (actorMercs != null) {
            for ((employerGuildId, expiresAt) in actorMercs) {
                if (now.isBefore(expiresAt)) {
                    flags = flags or compareGuildAgainstTarget(socialSnapshot, employerGuildId, targetOwnGuild, targetMercs, now)
                    if ((flags and FLAG_WAR) != 0) return flags
                }
            }
        }
        return flags
    }

    companion object {
        private const val FLAG_SAME: Int = 1
        private const val FLAG_ALLY: Int = 2
        private const val FLAG_HOSTILE: Int = 4
        private const val FLAG_WAR: Int = 8

        private val SELF_RESOLUTION = IffResolution(
            relation = IffRelation.SELF,
            friendlyFireBlocked = false,
            guildZoneFriendly = true,
            detail = "self"
        )
        private val SAME_GUILD_OR_MERC_RESOLUTION = IffResolution(
            relation = IffRelation.SAME_GUILD_OR_MERC,
            friendlyFireBlocked = true,
            guildZoneFriendly = true,
            detail = "same_guild_or_mercenary"
        )
        private val ALLIED_GUILD_RESOLUTION = IffResolution(
            relation = IffRelation.ALLIED_GUILD,
            friendlyFireBlocked = true,
            guildZoneFriendly = true,
            detail = "allied_guild"
        )
        private val FRIEND_RESOLUTION = IffResolution(
            relation = IffRelation.FRIEND,
            friendlyFireBlocked = false,
            guildZoneFriendly = false,
            detail = "friend_social_only"
        )
        private val WAR_RESOLUTION = IffResolution(
            relation = IffRelation.WAR,
            friendlyFireBlocked = false,
            guildZoneFriendly = false,
            detail = "guild_war"
        )
        private val HOSTILE_RESOLUTION = IffResolution(
            relation = IffRelation.HOSTILE,
            friendlyFireBlocked = false,
            guildZoneFriendly = false,
            detail = "guild_hostile"
        )
        private val SAME_PARTY_FF_BLOCKED_ZONE_FRIENDLY = IffResolution(
            relation = IffRelation.SAME_PARTY,
            friendlyFireBlocked = true,
            guildZoneFriendly = true,
            detail = "same_party_ff_blocked"
        )
        private val SAME_PARTY_FF_BLOCKED_ZONE_NEUTRAL = IffResolution(
            relation = IffRelation.SAME_PARTY,
            friendlyFireBlocked = true,
            guildZoneFriendly = false,
            detail = "same_party_ff_blocked"
        )
        private val SAME_PARTY_FF_ALLOWED_ZONE_FRIENDLY = IffResolution(
            relation = IffRelation.SAME_PARTY,
            friendlyFireBlocked = false,
            guildZoneFriendly = true,
            detail = "same_party_ff_allowed"
        )
        private val SAME_PARTY_FF_ALLOWED_ZONE_NEUTRAL = IffResolution(
            relation = IffRelation.SAME_PARTY,
            friendlyFireBlocked = false,
            guildZoneFriendly = false,
            detail = "same_party_ff_allowed"
        )
        private val NEUTRAL_COMBAT_DAMAGE = IffResolution(
            relation = IffRelation.NEUTRAL,
            friendlyFireBlocked = false,
            guildZoneFriendly = false,
            detail = "neutral:combat_damage"
        )
        private val NEUTRAL_ZONE_ACCESS = IffResolution(
            relation = IffRelation.NEUTRAL,
            friendlyFireBlocked = false,
            guildZoneFriendly = false,
            detail = "neutral:zone_access"
        )
        private val NEUTRAL_SOCIAL_INTERACTION = IffResolution(
            relation = IffRelation.NEUTRAL,
            friendlyFireBlocked = false,
            guildZoneFriendly = false,
            detail = "neutral:social_interaction"
        )
    }

    // Convenience O(1) read ports for downstream modules (:suit-zone, :suit-combat)
    fun guildIdOf(playerUuid: UUID): UUID? = snapshotCache.snapshot().guildIdOf(playerUuid)

    fun hasGuildPermission(playerUuid: UUID, guildId: UUID, permission: GuildPermission): Boolean =
        snapshotCache.snapshot().hasGuildPermission(playerUuid, guildId, permission)

    fun hasGuildRole(playerUuid: UUID, guildId: UUID, roleId: UUID): Boolean {
        val member = snapshotCache.snapshot().memberOf(playerUuid) ?: return false
        return member.guildId == guildId && (member.isLeader || member.roleId == roleId)
    }

    fun isInGuildOrActiveMercenary(playerUuid: UUID, guildId: UUID, now: Instant = Instant.now()): Boolean =
        snapshotCache.snapshot().isInGuildOrActiveMercenary(playerUuid, guildId, now)

    fun isAlliedGuild(guildA: UUID, guildB: UUID): Boolean =
        snapshotCache.snapshot().diplomacyBetween(guildA, guildB) == DiplomacyStatus.ALLY

    fun diplomacyBetween(guildA: UUID, guildB: UUID): DiplomacyStatus =
        snapshotCache.snapshot().diplomacyBetween(guildA, guildB)

    fun isBlocked(blockerUuid: UUID, blockedUuid: UUID): Boolean =
        snapshotCache.snapshot().isBlocked(blockerUuid, blockedUuid)

    fun partyOf(playerUuid: UUID): PartyState? = partyManager.partyOf(playerUuid)
}
