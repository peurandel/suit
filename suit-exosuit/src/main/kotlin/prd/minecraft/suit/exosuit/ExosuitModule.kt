package prd.minecraft.suit.exosuit

import com.mojang.brigadier.CommandDispatcher
import net.minecraft.commands.CommandSourceStack
import net.minecraft.server.MinecraftServer
import net.minecraft.server.level.ServerPlayer
import prd.minecraft.suit.combat.CombatBallisticsModule
import prd.minecraft.suit.core.CoreModuleBootstrap
import prd.minecraft.suit.core.event.GuiBeforeOpenEvent
import prd.minecraft.suit.core.module.ModuleMigrationSpec
import prd.minecraft.suit.core.module.ModuleTier
import prd.minecraft.suit.core.module.SuitModuleBootstrap
import prd.minecraft.suit.core.module.SuitModuleContext
import prd.minecraft.suit.core.module.registerCapability
import prd.minecraft.suit.core.persistence.StaleDeliveryAdminPort
import prd.minecraft.suit.core.persistence.StaleDeliveryAuditor
import prd.minecraft.suit.core.persistence.StaleDeliveryEntry
import prd.minecraft.suit.core.persistence.StaleResolutionAction
import prd.minecraft.suit.core.persistence.StaleResolutionOutcome
import prd.minecraft.suit.database.DatabaseHandle
import prd.minecraft.suit.exosuit.command.SuitCommand
import prd.minecraft.suit.exosuit.gui.SuitArmoryGui
import prd.minecraft.suit.social.SocialModule
import prd.minecraft.suit.zone.ZoneProtectionModule
import prd.minecraft.suit.zone.ZoneSuitEnforcementHook
import java.util.UUID

/**
 * Marker metadata for the `:suit-exosuit` Feature JAR module (`ADR-011`, `ADR-017`).
 * Zero compile-time or runtime dependency on `suit-economy`.
 */
object ExosuitModule {
    const val MODULE_ID: String = "suit-exosuit"

    val requiredModules: List<String> = listOf(
        CoreModuleBootstrap.MODULE_ID,
        SocialModule.MODULE_ID,
        ZoneProtectionModule.MODULE_ID,
        CombatBallisticsModule.MODULE_ID
    )

    val MIGRATION_SPEC = ModuleMigrationSpec(
        moduleId = MODULE_ID,
        historyTable = "flyway_history_exosuit",
        location = "classpath:db/migration/exosuit",
        legacyBaselineVersion = "3",
        requiredLegacyTables = listOf(
            "suits",
            "suit_events",
            "suit_blueprints",
            "suit_part_definitions",
            "suit_cores",
            "armory_deliveries"
        )
    )

    fun formatStaleSuitSummary(record: SuitRecord): String =
        "suit=${record.suitUuid} | owner=${record.ownerUuid} | model=${record.modelId} | reservedAt=${record.deliveryReservedAt} | token=${record.deliveryToken}"

    fun formatStaleArmorySummary(record: ArmoryDeliveryRecord): String {
        val itemSummary = record.decodePayload().items.mapIndexed { idx, entry ->
            "$idx:${entry.javaClass.simpleName}(${entry.label()})"
        }.joinToString(", ")
        return "armory=${record.deliveryId} | type=${record.packageType} | owner=${record.ownerUuid} | reservedAt=${record.deliveryReservedAt} | token=${record.deliveryToken} | items=[$itemSummary]"
    }
}

/**
 * Fabric `suit:module` entrypoint for `:suit-exosuit` (`ADR-017`).
 */
class ExosuitModuleBootstrap : SuitModuleBootstrap {
    override val moduleId: String = ExosuitModule.MODULE_ID
    override val tier: ModuleTier = ModuleTier.FEATURE
    override val requiredModules: List<String> = ExosuitModule.requiredModules
    override val migrationSpec: ModuleMigrationSpec = ExosuitModule.MIGRATION_SPEC

    override fun onRegisterContent(context: SuitModuleContext) {
        SuitItems.register()
    }

    override fun onInitialize(context: SuitModuleContext) {
        // Capability hook into suit-zone for graceful disarm on SUIT_COMBAT_MODE=DENY / SUIT_FLIGHT=DENY
        context.capabilities.registerCapability<ZoneSuitEnforcementHook>(object : ZoneSuitEnforcementHook {
            override fun isInCombatMode(playerUuid: UUID): Boolean =
                SuitCombatModeController.isInCombatMode(playerUuid)

            override fun exitCombatMode(player: ServerPlayer, notify: Boolean) {
                SuitCombatModeController.exitCombatMode(player, notify = notify)
            }

            override fun isWearingActiveSuit(playerUuid: UUID): Boolean =
                SuitFlightController.isWearingActiveSuit(playerUuid)
        })

        // Exit virtual combat hotbar cleanly whenever ANY module opens an sgui screen (INV-COMBAT-HUD-SAFE)
        context.events.subscribeSync<GuiBeforeOpenEvent> { ev ->
            if (SuitCombatModeController.isInCombatMode(ev.player.uuid)) {
                SuitCombatModeController.exitCombatMode(ev.player, notify = false)
            }
        }

        // Register read-only stale DELIVERING auditors for suits and armory_deliveries (INV-CNC-005)
        context.capabilities.registerCapability<StaleDeliveryAuditor>(object : StaleDeliveryAuditor {
            override val domainName: String = "exosuit-delivery"

            override suspend fun findStaleDeliveries(
                handle: DatabaseHandle,
                staleThresholdMinutes: Long
            ): List<StaleDeliveryEntry> = SuitService(handle)
                .findStaleSuitDeliveries(staleThresholdMinutes)
                .map { StaleDeliveryEntry(domainName, ExosuitModule.formatStaleSuitSummary(it)) }
        })

        context.capabilities.registerCapability<StaleDeliveryAuditor>(object : StaleDeliveryAuditor {
            override val domainName: String = "armory-delivery"

            override suspend fun findStaleDeliveries(
                handle: DatabaseHandle,
                staleThresholdMinutes: Long
            ): List<StaleDeliveryEntry> = SuitArmoryService(handle)
                .findStaleArmoryDeliveries(staleThresholdMinutes)
                .map { StaleDeliveryEntry(domainName, ExosuitModule.formatStaleArmorySummary(it)) }
        })

        context.capabilities.registerCapability<StaleDeliveryAdminPort>(object : StaleDeliveryAdminPort {
            override val domainName: String = "exosuit-delivery"

            override suspend fun resolveStale(
                handle: DatabaseHandle,
                recordId: String,
                action: StaleResolutionAction,
                actorUuid: UUID?,
                reason: String,
                minAgeMinutes: Long
            ): StaleResolutionOutcome {
                val id = runCatching { UUID.fromString(recordId) }.getOrNull()
                    ?: return StaleResolutionOutcome(false, "잘못된 슈트 UUID입니다: $recordId")
                val ok = SuitService(handle).resolveStaleSuitDelivery(id, action, minAgeMinutes, actorUuid)
                return if (ok) StaleResolutionOutcome(true, "슈트 지급 $id -> ${action.name} 처리 완료")
                else StaleResolutionOutcome(false, "조건(DELIVERING + 최소 경과 ${minAgeMinutes}분)을 만족하는 슈트 $id 가 없습니다.")
            }
        })

        context.capabilities.registerCapability<StaleDeliveryAdminPort>(object : StaleDeliveryAdminPort {
            override val domainName: String = "armory-delivery"

            override suspend fun resolveStale(
                handle: DatabaseHandle,
                recordId: String,
                action: StaleResolutionAction,
                actorUuid: UUID?,
                reason: String,
                minAgeMinutes: Long
            ): StaleResolutionOutcome {
                val id = runCatching { UUID.fromString(recordId) }.getOrNull()
                    ?: return StaleResolutionOutcome(false, "잘못된 아머리 지급 UUID입니다: $recordId")
                val ok = SuitArmoryService(handle).resolveStaleArmoryDelivery(id, action, minAgeMinutes)
                return if (ok) StaleResolutionOutcome(true, "아머리 지급 $id -> ${action.name} 처리 완료")
                else StaleResolutionOutcome(false, "조건(DELIVERING + 최소 경과 ${minAgeMinutes}분)을 만족하는 아머리 지급 $id 가 없습니다.")
            }
        })

        SuitDeathListener.register()
        SuitArmoryGui.register()
        SuitDefenseMitigation.register()
        SuitFlightController.register()
    }

    override fun onRegisterCommands(
        dispatcher: CommandDispatcher<CommandSourceStack>,
        context: SuitModuleContext
    ) {
        SuitCommand.register(dispatcher)
    }

    override suspend fun onPreloadDatabase(handle: DatabaseHandle, prodMode: Boolean) {
        runCatching { SuitBlueprintRegistry.loadFromDatabase(handle) }
            .onFailure { ex ->
                if (ex is kotlinx.coroutines.CancellationException) throw ex
                prd.minecraft.suit.core.SuitCoreRuntime.logger.error("Failed to preload suit_blueprints from PostgreSQL", ex)
            }
        runCatching { SuitPartRegistry.loadFromDatabaseOrFallback(handle) }
            .onFailure { ex ->
                if (ex is kotlinx.coroutines.CancellationException) throw ex
                prd.minecraft.suit.core.SuitCoreRuntime.logger.error("Failed to preload suit_part_definitions from PostgreSQL", ex)
            }
    }

    override fun onServerStoppingBeforeDrain(server: MinecraftServer, context: SuitModuleContext) {
        // C-5 / BUG-09: Flush open Armory GUI escrows and worn Suit carriers BEFORE playerList.saveAll() and DB/ioScope shutdown.
        SuitArmoryGui.flushAllOpenGuisOnShutdown()
        SuitFlightController.onServerStoppingBeforeDrain(server)
    }

    override fun onServerStoppingAfterDrain(server: MinecraftServer, context: SuitModuleContext) {
        SuitFlightController.onServerStoppingAfterDrain()
        SuitCommand.clearInFlightForShutdown()
        SuitArmoryGui.clearCommittingSessionsForShutdown()
    }
}
