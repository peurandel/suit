package prd.minecraft.suit.guildships

import net.minecraft.server.MinecraftServer
import prd.minecraft.suit.core.CoreModuleBootstrap
import prd.minecraft.suit.core.module.ModuleMigrationSpec
import prd.minecraft.suit.core.module.ModuleTier
import prd.minecraft.suit.core.module.SuitModuleBootstrap
import prd.minecraft.suit.core.module.SuitModuleContext
import prd.minecraft.suit.database.DatabaseHandle
import prd.minecraft.suit.social.GuildDisbandGuard
import prd.minecraft.suit.social.GuildDisbandListener
import prd.minecraft.suit.social.SocialModule
import prd.minecraft.suit.social.SocialRuntime
import prd.minecraft.suit.vessel.VesselCoreModule
import prd.minecraft.suit.zone.ZoneDuelVerifier
import prd.minecraft.suit.zone.ZoneProtectionModule
import prd.minecraft.suit.zone.ZoneRuntime
import java.sql.Connection
import java.util.UUID

/**
 * Marker metadata & runtime holder for `:suit-guild-ships` Feature JAR module (`ADR-017`, `ADR-018`, `M4-2`).
 */
object GuildShipsModule {
    const val MODULE_ID: String = "suit-guild-ships"

    val requiredModules: List<String> = listOf(
        CoreModuleBootstrap.MODULE_ID,
        SocialModule.MODULE_ID,
        ZoneProtectionModule.MODULE_ID,
        VesselCoreModule.MODULE_ID
    )

    val MIGRATION_SPEC = ModuleMigrationSpec(
        moduleId = MODULE_ID,
        historyTable = "flyway_history_guild_ships",
        location = "classpath:db/migration/guild_ships"
    )

    val duelVerifier: GuildShipDuelVerifier = GuildShipDuelVerifier()

    /**
     * `:suit-guild-ships` implementation of [GuildDisbandGuard] (`AUD-19`, `INV-SOC-001`):
     * blocks guild disbandment if any active guild ship or live active duel exists, and cleans up
     * disabled ship registry rows so `DELETE FROM guilds` succeeds cleanly without `23503`.
     */
    fun validateAndPrepareGuildDisband(jdbc: Connection, guildId: UUID): String? {
        val hasActiveShip = jdbc.prepareStatement(
            """
            SELECT 1 FROM guild_ship_registry
            WHERE guild_id = ? AND status IN ('ACTIVE', 'IN_DUEL')
            LIMIT 1
            FOR UPDATE
            """.trimIndent()
        ).use { stmt ->
            stmt.setObject(1, guildId)
            stmt.executeQuery().use { it.next() }
        }
        if (hasActiveShip) {
            return "활성 길드 함선이 존재하여 길드를 해산할 수 없습니다 (먼저 함선을 비활성화/해체하세요)."
        }

        val hasLiveDuel = jdbc.prepareStatement(
            """
            SELECT 1 FROM guild_ship_duel_contracts
            WHERE (challenger_guild_id = ? OR defender_guild_id = ?)
              AND status = 'ACTIVE'
              AND expires_at > NOW()
            LIMIT 1
            FOR UPDATE
            """.trimIndent()
        ).use { stmt ->
            stmt.setObject(1, guildId)
            stmt.setObject(2, guildId)
            stmt.executeQuery().use { it.next() }
        }
        if (hasLiveDuel) {
            return "진행 중인 길드 함선 결투가 있어 길드를 해산할 수 없습니다 (INV-ZONE-004)."
        }

        jdbc.prepareStatement(
            "DELETE FROM guild_ship_registry WHERE guild_id = ? AND status = 'DISABLED'"
        ).use { stmt ->
            stmt.setObject(1, guildId)
            stmt.executeUpdate()
        }
        return null
    }
}

/**
 * Fabric `suit:module` entrypoint for `:suit-guild-ships`.
 * Replaces fail-closed [ZoneDuelVerifier.DENY_ALL] with [GuildShipsModule.duelVerifier] on initialization.
 */
class GuildShipsModuleBootstrap : SuitModuleBootstrap {
    override val moduleId: String = GuildShipsModule.MODULE_ID
    override val tier: ModuleTier = ModuleTier.FEATURE
    override val requiredModules: List<String> = GuildShipsModule.requiredModules
    override val migrationSpec: ModuleMigrationSpec = GuildShipsModule.MIGRATION_SPEC
    override val failClosedInProdOnPreloadFailure: Boolean = true

    override fun onInitialize(context: SuitModuleContext) {
        ZoneRuntime.duelVerifier = GuildShipsModule.duelVerifier
        ZoneRuntime.snapshotCache.addPublishListener { snap ->
            GuildShipsModule.duelVerifier.pruneMissingZones(snap.zonesById.keys)
        }
        // Registers at default priority 0 so guild-ship/duel validation and DISABLED cleanup
        // always run before zone-protection's priority 100 `DELETE FROM zones` (`INV-SOC-001`, `INV-ZONE-004`).
        SocialRuntime.registerGuildDisbandHooks(
            key = GuildShipsModule.MODULE_ID,
            guard = GuildDisbandGuard { jdbc, guildId ->
                GuildShipsModule.validateAndPrepareGuildDisband(jdbc, guildId)
            },
            listener = GuildDisbandListener { guildId ->
                GuildShipsModule.duelVerifier.removeByGuild(guildId)
            }
        )
    }

    override fun onRegisterCommands(
        dispatcher: com.mojang.brigadier.CommandDispatcher<net.minecraft.commands.CommandSourceStack>,
        context: SuitModuleContext
    ) {
        GuildShipCommand.register()
    }

    override suspend fun onPreloadDatabase(handle: DatabaseHandle, prodMode: Boolean) {
        GuildShipsModule.duelVerifier.refreshFromDatabase(handle)
    }

    override fun onServerStoppingAfterDrain(server: MinecraftServer, context: SuitModuleContext) {
        SocialRuntime.unregisterGuildDisbandHooks(GuildShipsModule.MODULE_ID)
        GuildShipsModule.duelVerifier.clear()
        ZoneRuntime.duelVerifier = ZoneDuelVerifier.DENY_ALL
    }
}
