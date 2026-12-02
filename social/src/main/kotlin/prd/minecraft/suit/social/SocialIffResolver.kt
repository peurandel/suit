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
        if (actorUuid == targetUuid) {
            return IffResolution(
                relation = IffRelation.SELF,
                friendlyFireBlocked = false,
                guildZoneFriendly = true,
                detail = "self"
            )
        }

        val partySnapshot = partyManager.snapshot()
        val socialSnapshot = snapshotCache.snapshot()

        // Priority 1: Same party / squad (even across different or hostile guilds)
        val sharedParty = partySnapshot.sameParty(actorUuid, targetUuid)
        if (sharedParty != null) {
            return IffResolution(
                relation = IffRelation.SAME_PARTY,
                friendlyFireBlocked = !sharedParty.friendlyFireAllowed,
                guildZoneFriendly = false,
                detail = if (sharedParty.friendlyFireAllowed) "same_party_ff_allowed" else "same_party_ff_blocked"
            )
        }

        val actorGuilds = socialSnapshot.affiliatedGuildIds(actorUuid, now)
        val targetGuilds = socialSnapshot.affiliatedGuildIds(targetUuid, now)

        // Priority 2: Same guild or active mercenary contract linking actor and target
        if (actorGuilds.isNotEmpty() && targetGuilds.isNotEmpty()) {
            for (g in actorGuilds) {
                if (g in targetGuilds) {
                    return IffResolution(
                        relation = IffRelation.SAME_GUILD_OR_MERC,
                        friendlyFireBlocked = true,
                        guildZoneFriendly = true,
                        detail = "same_guild_or_mercenary"
                    )
                }
            }

            // Priority 3: Allied guild (ALLY diplomacy)
            var sawWar = false
            var sawHostile = false
            for (ag in actorGuilds) {
                for (tg in targetGuilds) {
                    when (socialSnapshot.diplomacyBetween(ag, tg)) {
                        DiplomacyStatus.ALLY -> {
                            return IffResolution(
                                relation = IffRelation.ALLIED_GUILD,
                                friendlyFireBlocked = true,
                                guildZoneFriendly = true,
                                detail = "allied_guild"
                            )
                        }
                        DiplomacyStatus.WAR -> sawWar = true
                        DiplomacyStatus.HOSTILE -> sawHostile = true
                        DiplomacyStatus.NEUTRAL -> Unit
                    }
                }
            }

            // Priority 4: Friend (social convenience ONLY — never bypasses combat IFF or zone ACL!)
            if (socialSnapshot.areFriends(actorUuid, targetUuid)) {
                return IffResolution(
                    relation = IffRelation.FRIEND,
                    friendlyFireBlocked = false,
                    guildZoneFriendly = false,
                    detail = "friend_social_only"
                )
            }

            // Priority 5: WAR / HOSTILE / NEUTRAL
            if (sawWar) {
                return IffResolution(
                    relation = IffRelation.WAR,
                    friendlyFireBlocked = false,
                    guildZoneFriendly = false,
                    detail = "guild_war"
                )
            }
            if (sawHostile) {
                return IffResolution(
                    relation = IffRelation.HOSTILE,
                    friendlyFireBlocked = false,
                    guildZoneFriendly = false,
                    detail = "guild_hostile"
                )
            }
        } else if (socialSnapshot.areFriends(actorUuid, targetUuid)) {
            // Priority 4: Friend when either side has no guild (still NEVER bypasses combat/zone!)
            return IffResolution(
                relation = IffRelation.FRIEND,
                friendlyFireBlocked = false,
                guildZoneFriendly = false,
                detail = "friend_social_only"
            )
        }

        return IffResolution(
            relation = IffRelation.NEUTRAL,
            friendlyFireBlocked = false,
            guildZoneFriendly = false,
            detail = "neutral:${context.name.lowercase()}"
        )
    }

    // Convenience O(1) read ports for downstream modules (:zone-protection, :combat-ballistics)
    fun guildIdOf(playerUuid: UUID): UUID? = snapshotCache.snapshot().guildIdOf(playerUuid)

    fun hasGuildPermission(playerUuid: UUID, guildId: UUID, permission: GuildPermission): Boolean =
        snapshotCache.snapshot().hasGuildPermission(playerUuid, guildId, permission)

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
