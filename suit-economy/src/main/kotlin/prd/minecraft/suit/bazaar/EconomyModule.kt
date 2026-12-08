package prd.minecraft.suit.bazaar

import com.mojang.brigadier.CommandDispatcher
import net.minecraft.commands.CommandSourceStack
import net.minecraft.server.MinecraftServer
import prd.minecraft.suit.bazaar.command.BazaarCommand
import prd.minecraft.suit.core.CoreModuleBootstrap
import prd.minecraft.suit.core.event.PlayerDisconnectedEvent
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
import java.util.UUID

/**
 * Marker metadata for the `:suit-economy` Service JAR module (`ADR-017`).
 * Zero compile-time or runtime dependency on `suit-exosuit`, `suit-social`, or `suit-zone`.
 */
object EconomyModule {
    const val MODULE_ID: String = "suit-economy"

    val requiredModules: List<String> = listOf(CoreModuleBootstrap.MODULE_ID)

    val MIGRATION_SPEC = ModuleMigrationSpec(
        moduleId = MODULE_ID,
        historyTable = "flyway_history_economy",
        location = "classpath:db/migration/economy",
        legacyBaselineVersion = "2",
        requiredLegacyTables = listOf(
            "bazaar_items",
            "bazaar_orders",
            "bazaar_escrow_ledger",
            "bazaar_trades",
            "bazaar_settlements",
            "bazaar_idempotency_keys"
        )
    )

    fun formatStaleSummary(record: BazaarSettlementRecord): String =
        "#${record.id} | owner=${record.ownerUuid} | item=${record.itemId ?: "-"} x${record.itemAmount} | reservedAt=${record.reservedAt} | token=${record.deliveryToken}"
}

/**
 * Fabric `suit:module` entrypoint for `:suit-economy` (`ADR-017`).
 */
class EconomyModuleBootstrap : SuitModuleBootstrap {
    override val moduleId: String = EconomyModule.MODULE_ID
    override val tier: ModuleTier = ModuleTier.SERVICE
    override val requiredModules: List<String> = EconomyModule.requiredModules
    override val migrationSpec: ModuleMigrationSpec = EconomyModule.MIGRATION_SPEC

    override fun onInitialize(context: SuitModuleContext) {
        context.capabilities.registerCapability<StaleDeliveryAuditor>(object : StaleDeliveryAuditor {
            override val domainName: String = "bazaar-settlement"

            override suspend fun findStaleDeliveries(
                handle: DatabaseHandle,
                staleThresholdMinutes: Long
            ): List<StaleDeliveryEntry> = BazaarService(handle)
                .findStaleDeliveries(staleThresholdMinutes)
                .map {
                    StaleDeliveryEntry(
                        domain = domainName,
                        summary = EconomyModule.formatStaleSummary(it),
                        recordKey = it.id.toString(),
                        reservedAt = it.reservedAt
                    )
                }
        })

        context.capabilities.registerCapability<StaleDeliveryAdminPort>(object : StaleDeliveryAdminPort {
            override val domainName: String = "bazaar-settlement"

            override suspend fun resolveStale(
                handle: DatabaseHandle,
                recordId: String,
                action: StaleResolutionAction,
                actorUuid: UUID?,
                reason: String,
                minAgeMinutes: Long
            ): StaleResolutionOutcome {
                val id = recordId.toLongOrNull()
                    ?: return StaleResolutionOutcome(false, "잘못된 바자 정산 ID입니다: $recordId")
                val ok = BazaarService(handle).resolveStaleDelivery(id, action, minAgeMinutes)
                return if (ok) StaleResolutionOutcome(true, "바자 정산 #$id -> ${action.name} 처리 완료")
                else StaleResolutionOutcome(false, "조건(DELIVERING + 최소 경과 ${minAgeMinutes}분)을 만족하는 바자 정산 #$id 가 없습니다.")
            }
        })

        context.events.subscribeSync<PlayerDisconnectedEvent> { ev ->
            BazaarReadGuard.clearPlayer(ev.playerUuid)
        }
    }

    override fun onRegisterCommands(
        dispatcher: CommandDispatcher<CommandSourceStack>,
        context: SuitModuleContext
    ) {
        BazaarCommand.register(dispatcher)
    }

    override fun onServerStoppingAfterDrain(server: MinecraftServer, context: SuitModuleContext) {
        BazaarCoordinator.clearInFlightForShutdown()
    }
}
