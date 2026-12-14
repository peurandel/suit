package prd.minecraft.suit.zone

import com.mojang.brigadier.CommandDispatcher
import net.minecraft.commands.CommandSourceStack
import net.minecraft.server.MinecraftServer
import prd.minecraft.suit.config.DynamicParameterRegistry
import prd.minecraft.suit.core.CoreModuleBootstrap
import prd.minecraft.suit.core.authz.SuitAuthzEngine
import prd.minecraft.suit.core.module.ModuleMigrationSpec
import prd.minecraft.suit.core.module.ModuleTier
import prd.minecraft.suit.core.module.SuitModuleBootstrap
import prd.minecraft.suit.core.module.SuitModuleContext
import prd.minecraft.suit.core.module.registerCapability
import prd.minecraft.suit.database.DatabaseHandle
import prd.minecraft.suit.social.GuildPermission
import prd.minecraft.suit.social.SocialModule
import prd.minecraft.suit.zone.command.ZoneCommand
import prd.minecraft.suit.zone.world.ZoneEnforcementController
import java.util.UUID

/**
 * Marker metadata for the `:suit-zone` Service JAR module (`ADR-014 ~ ADR-017`).
 */
object ZoneProtectionModule {
    const val MODULE_ID: String = "suit-zone"

    val requiredModules: List<String> = listOf(
        CoreModuleBootstrap.MODULE_ID,
        SocialModule.MODULE_ID
    )

    val MIGRATION_SPEC = ModuleMigrationSpec(
        moduleId = MODULE_ID,
        historyTable = "flyway_history_zone",
        location = "classpath:db/migration/zone",
        legacyBaselineVersion = "2",
        requiredLegacyTables = listOf(
            "zones",
            "zone_flags",
            "zone_acls",
            "zone_leases",
            "zone_bans",
            "zone_shield_schedules",
            "zone_audit_events"
        )
    )

    fun registerZanzibarNamespaces(
        snapshotProvider: () -> ZoneSnapshot = { ZoneRuntime.snapshotCache.snapshot() },
        evaluatorProvider: () -> ZonePolicyEvaluator = { ZoneRuntime.policyEvaluator }
    ) {
        SuitAuthzEngine.registerSchema {
            namespace("zone") {
                relation("banned") { set(thisUserset()) }
                relation("owner") { set(thisUserset()) }
                for (perm in ZonePermission.entries) {
                    val key = perm.name.lowercase()
                    relation(key) {
                        set(exclusion(thisUserset(), union(computed("banned"), fixed("server", "global", "banned"))))
                    }
                }
            }
        }
        SuitAuthzEngine.registerExternalResolver("zone") { subject, objectId, relation, now ->
            if (subject.namespace != "user" || subject.relation != null) return@registerExternalResolver false
            val userUuid = runCatching { UUID.fromString(subject.id) }.getOrNull() ?: return@registerExternalResolver false
            val zoneId = runCatching { UUID.fromString(objectId) }.getOrNull() ?: return@registerExternalResolver false
            val snap = snapshotProvider()
            val zone = snap.zonesById[zoneId] ?: return@registerExternalResolver false
            val evaluator = evaluatorProvider()
            when (relation) {
                "banned" -> evaluator.isBannedInHierarchy(userUuid, zone, snap, now) != null
                "owner" -> evaluator.isZoneOwner(userUuid, zone)
                else -> {
                    val perm = ZonePermission.entries.firstOrNull { it.name.equals(relation, ignoreCase = true) }
                        ?: return@registerExternalResolver false
                    val requiredGuildPerm = when (perm) {
                        ZonePermission.ENTRY, ZonePermission.COMBAT_BYPASS -> null
                        ZonePermission.BUILD, ZonePermission.ARMORY -> GuildPermission.ZONE_BUILD
                        ZonePermission.CONTAINER, ZonePermission.INTERACT -> GuildPermission.ZONE_CONTAINER
                        ZonePermission.MANAGE -> GuildPermission.ZONE_MANAGE
                    }
                    evaluator.hasZonePermission(userUuid, zone, perm, requiredGuildPerm, snap, now)
                }
            }
        }
    }
}

/**
 * Fabric `suit:module` entrypoint for `:suit-zone` (`ADR-017`).
 */
class ZoneModuleBootstrap : SuitModuleBootstrap {
    override val moduleId: String = ZoneProtectionModule.MODULE_ID
    override val tier: ModuleTier = ModuleTier.SERVICE
    override val requiredModules: List<String> = ZoneProtectionModule.requiredModules
    override val migrationSpec: ModuleMigrationSpec = ZoneProtectionModule.MIGRATION_SPEC
    override val failClosedInProdOnPreloadFailure: Boolean = true

    override fun onInitialize(context: SuitModuleContext) {
        ZoneProtectionModule.registerZanzibarNamespaces()
        ZoneRuntime.registerDisbandHooks()
        ZoneRuntime.shieldBatteryCostProvider = ShieldBatteryCostProvider { _, hp ->
            val perHp = DynamicParameterRegistry.snapshot().longOr("zone.shield.coin_per_hp", 10L).coerceAtLeast(0L)
            Math.multiplyExact(hp, perHp)
        }

        ZoneEnforcementController.register()
        context.capabilities.registerCapability<prd.minecraft.suit.core.gui.TabSummaryContributorPort>(
            object : prd.minecraft.suit.core.gui.TabSummaryContributorPort {
                override val order: Int = 20

                override fun contributeSegment(player: net.minecraft.server.level.ServerPlayer): net.minecraft.network.chat.Component? {
                    val snap = ZoneRuntime.snapshotCache.snapshot()
                    val dimId = player.level().dimension().identifier().toString()
                    val zone = snap.primaryZoneAt(
                        dimId,
                        player.x,
                        player.y,
                        player.z,
                        ZoneRuntime.snapshotCache.currentVirtualMothership()
                    ) ?: return@contributeSegment null
                    val state = ZoneRuntime.policyEvaluator.effectiveOperationalState(zone, snap, java.time.Instant.now())
                    val color = when (state) {
                        ZoneOperationalState.SAFE_HARBOR -> net.minecraft.ChatFormatting.AQUA
                        ZoneOperationalState.RESTRICTED -> net.minecraft.ChatFormatting.YELLOW
                        ZoneOperationalState.SHIELD_ENGAGED -> net.minecraft.ChatFormatting.BLUE
                        ZoneOperationalState.DUEL_COMBAT -> net.minecraft.ChatFormatting.GOLD
                        ZoneOperationalState.BREACHED -> net.minecraft.ChatFormatting.RED
                    }
                    return net.minecraft.network.chat.Component.literal(zone.displayName).withStyle(color)
                }
            }
        )
    }

    override fun onRegisterCommands(
        dispatcher: CommandDispatcher<CommandSourceStack>,
        context: SuitModuleContext
    ) {
        ZoneCommand.register(dispatcher)
    }

    override suspend fun onPreloadDatabase(handle: DatabaseHandle, prodMode: Boolean) {
        ZoneRuntime.preloadFromDatabase(handle)
    }

    override fun onServerStoppingAfterDrain(server: MinecraftServer, context: SuitModuleContext) {
        ZoneEnforcementController.clearAllState()
        ZoneRuntime.resetForShutdown()
    }
}
