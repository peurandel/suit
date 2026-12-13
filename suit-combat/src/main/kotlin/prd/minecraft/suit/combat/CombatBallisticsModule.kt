package prd.minecraft.suit.combat

import net.minecraft.server.MinecraftServer
import prd.minecraft.suit.core.CoreModuleBootstrap
import prd.minecraft.suit.core.module.ModuleMigrationSpec
import prd.minecraft.suit.core.module.ModuleTier
import prd.minecraft.suit.core.module.SuitModuleBootstrap
import prd.minecraft.suit.core.module.SuitModuleContext
import prd.minecraft.suit.core.module.registerCapability
import prd.minecraft.suit.core.persistence.AuctionItemInspectorPort
import prd.minecraft.suit.database.DatabaseHandle
import prd.minecraft.suit.social.SocialModule
import prd.minecraft.suit.zone.ZoneProtectionModule

/**
 * Runtime holder for `:suit-combat` lock-free SF weapon/ammo registry and lag compensation buffer.
 */
object CombatRuntime {
    val definitionRegistry: CombatDefinitionRegistry = CombatDefinitionRegistry()
    val lagCompensationBuffer: LagCompensationBuffer = LagCompensationBuffer()
    val sharedCooldowns: SharedWeaponCooldownTracker = SharedWeaponCooldownTracker()
    val recoilAggregator: ThrottledRecoilAggregator = ThrottledRecoilAggregator()

    @Volatile
    var exosuitArmorProvider: ExosuitArmorProvider? = null

    @Volatile
    var playerPreferencePort: CombatPlayerPreferencePort = CombatPlayerPreferencePort { true }
}

/**
 * Marker metadata for the `:suit-combat` Service JAR module (`ADR-014`, `ADR-017`, `ADR-020` M3).
 */
object CombatBallisticsModule {
    const val MODULE_ID: String = "suit-combat"

    val requiredModules: List<String> = listOf(
        CoreModuleBootstrap.MODULE_ID,
        SocialModule.MODULE_ID,
        ZoneProtectionModule.MODULE_ID
    )

    val MIGRATION_SPEC = ModuleMigrationSpec(
        moduleId = MODULE_ID,
        historyTable = "flyway_history_combat",
        location = "classpath:db/migration/combat",
        legacyBaselineVersion = null
    )
}

/**
 * Fabric `suit:module` entrypoint for `:suit-combat` (`ADR-014`, `ADR-017`, `ADR-020` M3, `ADR-023`).
 */
class CombatModuleBootstrap : SuitModuleBootstrap {
    override val moduleId: String = CombatBallisticsModule.MODULE_ID
    override val tier: ModuleTier = ModuleTier.SERVICE
    override val requiredModules: List<String> = CombatBallisticsModule.requiredModules
    override val migrationSpec: ModuleMigrationSpec = CombatBallisticsModule.MIGRATION_SPEC
    override val failClosedInProdOnPreloadFailure: Boolean = true

    override fun onRegisterContent(context: SuitModuleContext) {
        SfCombatItems.register()
    }

    override fun onInitialize(context: SuitModuleContext) {
        CombatRuntime.playerPreferencePort = CombatPlayerPreferencePort { uuid ->
            prd.minecraft.suit.core.command.PlayerSettingsStore.isRecoilKickEnabled(uuid)
        }
        context.capabilities.registerCapability<AuctionItemInspectorPort>(CombatWeaponAuctionInspector())
        CombatWorldRuntime.register()
    }

    override fun onRegisterCommands(
        dispatcher: com.mojang.brigadier.CommandDispatcher<net.minecraft.commands.CommandSourceStack>,
        context: SuitModuleContext
    ) {
        CombatCommand.register()
    }

    override suspend fun onPreloadDatabase(handle: DatabaseHandle, prodMode: Boolean) {
        CombatRuntime.definitionRegistry.refresh(handle)
    }

    override fun onServerStoppingAfterDrain(server: MinecraftServer, context: SuitModuleContext) {
        CombatWorldRuntime.clearAll()
        CombatRuntime.definitionRegistry.resetToDefaults()
    }
}
