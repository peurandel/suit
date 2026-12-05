package prd.minecraft.suit.guildships

import net.minecraft.server.MinecraftServer
import prd.minecraft.suit.core.CoreModuleBootstrap
import prd.minecraft.suit.core.module.ModuleMigrationSpec
import prd.minecraft.suit.core.module.ModuleTier
import prd.minecraft.suit.core.module.SuitModuleBootstrap
import prd.minecraft.suit.core.module.SuitModuleContext
import prd.minecraft.suit.database.DatabaseHandle
import prd.minecraft.suit.social.SocialModule
import prd.minecraft.suit.vessel.VesselCoreModule
import prd.minecraft.suit.zone.ZoneDuelVerifier
import prd.minecraft.suit.zone.ZoneProtectionModule
import prd.minecraft.suit.zone.ZoneRuntime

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

    override fun onInitialize(context: SuitModuleContext) {
        ZoneRuntime.duelVerifier = GuildShipsModule.duelVerifier
    }

    override suspend fun onPreloadDatabase(handle: DatabaseHandle, prodMode: Boolean) {
        GuildShipsModule.duelVerifier.refreshFromDatabase(handle)
    }

    override fun onServerStoppingAfterDrain(server: MinecraftServer, context: SuitModuleContext) {
        GuildShipsModule.duelVerifier.clear()
        ZoneRuntime.duelVerifier = ZoneDuelVerifier.DENY_ALL
    }
}
