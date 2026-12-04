package prd.minecraft.suit.zone

import net.minecraft.server.level.ServerPlayer
import java.util.UUID

/**
 * Optional capability implemented by `suit-exosuit` (when loaded) so `suit-zone` can enforce
 * `SUIT_COMBAT_MODE=DENY` and `SUIT_FLIGHT=DENY` graceful disarm without compile-time or runtime
 * dependency on `suit-exosuit` (`ADR-017`, `INV-MOD-001`).
 */
interface ZoneSuitEnforcementHook {
    fun isInCombatMode(playerUuid: UUID): Boolean
    fun exitCombatMode(player: ServerPlayer, notify: Boolean)
    fun isWearingActiveSuit(playerUuid: UUID): Boolean
}
