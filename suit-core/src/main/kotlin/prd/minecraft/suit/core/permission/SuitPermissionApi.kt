package prd.minecraft.suit.core.permission

import net.minecraft.commands.CommandSourceStack
import net.minecraft.server.level.ServerPlayer
import java.util.UUID

/**
 * Server-authenticated player identity derived strictly from `CommandSourceStack.getPlayerOrException()` (`INV-IDN-001`).
 */
data class ActorIdentity(
    val uuid: UUID,
    val name: String
) {
    companion object {
        fun from(source: CommandSourceStack): ActorIdentity {
            val player = source.playerOrException
            return ActorIdentity(player.uuid, player.name.string)
        }

        fun from(player: ServerPlayer): ActorIdentity =
            ActorIdentity(player.uuid, player.name.string)
    }
}

/**
 * Core Permission / IFF SPI port (`ADR-017` Core API #5).
 * Implemented and registered via `CapabilityRegistry` by `suit-social`.
 */
interface SuitPermissionApi {
    fun areCombatAllies(actorUuid: UUID, targetUuid: UUID): Boolean
    fun guildIdOf(playerUuid: UUID): UUID?
    fun hasGuildPermission(playerUuid: UUID, guildId: UUID, permissionBit: Long): Boolean
}

/**
 * Core Ownership / Zone SPI port (`ADR-017` Core API #5).
 * Implemented and registered via `CapabilityRegistry` by `suit-zone`.
 */
interface SuitOwnershipApi {
    fun isInsideProtectedZone(dimensionId: String, x: Double, y: Double, z: Double): Boolean
    fun ownerGuildAt(dimensionId: String, x: Double, y: Double, z: Double): UUID?
}
