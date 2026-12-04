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
        val actorMercs = socialSnapshot.mercenaryByUser[actorUuid]
        val targetMercs = socialSnapshot.mercenaryByUser[targetUuid]

        var sameGuildOrMerc = false
        var sawAlly = false
        var sawWar = false
        var sawHostile = false

        // O-01: Zero-allocation fast path for the common case (neither player holds active mercenary contracts).
        if (actorMercs == null && targetMercs == null) {
            if (actorOwnGuild != null && targetOwnGuild != null) {
                if (actorOwnGuild == targetOwnGuild) {
                    sameGuildOrMerc = true
                } else {
                    when (socialSnapshot.diplomacyBetween(actorOwnGuild, targetOwnGuild)) {
                        DiplomacyStatus.ALLY -> sawAlly = true
                        DiplomacyStatus.WAR -> sawWar = true
                        DiplomacyStatus.HOSTILE -> sawHostile = true
                        DiplomacyStatus.NEUTRAL -> Unit
                    }
                }
            }
        } else {
            // Zero-allocation mercenary comparison loop (no intermediate HashSet/SingletonSet allocations).
            fun comparePair(ag: UUID, tg: UUID) {
                if (ag == tg) {
                    sameGuildOrMerc = true
                } else {
                    when (socialSnapshot.diplomacyBetween(ag, tg)) {
                        DiplomacyStatus.ALLY -> sawAlly = true
                        DiplomacyStatus.WAR -> sawWar = true
                        DiplomacyStatus.HOSTILE -> sawHostile = true
                        DiplomacyStatus.NEUTRAL -> Unit
                    }
                }
            }

            fun compareAgainstTarget(ag: UUID) {
                if (sawWar) return
                if (targetOwnGuild != null) {
                    comparePair(ag, targetOwnGuild)
                    if (sawWar) return
                }
                if (targetMercs != null) {
                    for (j in 0 until targetMercs.size) {
                        val tw = targetMercs[j]
                        if (tw.isActiveAt(now)) {
                            comparePair(ag, tw.employerGuildId)
                            if (sawWar) return
                        }
                    }
                }
            }

            if (actorOwnGuild != null) {
                compareAgainstTarget(actorOwnGuild)
            }
            if (!sawWar && actorMercs != null) {
                for (i in 0 until actorMercs.size) {
                    val aw = actorMercs[i]
                    if (aw.isActiveAt(now)) {
                        compareAgainstTarget(aw.employerGuildId)
                        if (sawWar) break
                    }
                }
            }
        }

        // Guild/mercenary/allied zone friendliness is independent of temporary party membership.
        // H-04: If dual affiliation introduces a WAR conflict, withhold BOTH sameGuildOrMerc and ALLY protection
        // so a double-agent serving warring guilds can never gain invincibility.
        val effectiveSameGuildOrMerc = sameGuildOrMerc && !sawWar
        val isAllied = !effectiveSameGuildOrMerc && sawAlly && !sawWar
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

    companion object {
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

    // Convenience O(1) read ports for downstream modules (:zone-protection, :combat-ballistics)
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
