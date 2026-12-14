package prd.minecraft.suit.storage

import prd.minecraft.suit.core.CoreModuleBootstrap
import prd.minecraft.suit.core.module.ModuleMigrationSpec
import prd.minecraft.suit.core.module.ModuleTier
import prd.minecraft.suit.core.module.SuitModuleBootstrap
import prd.minecraft.suit.core.module.SuitModuleContext
import prd.minecraft.suit.core.module.registerCapability
import prd.minecraft.suit.core.persistence.StaleDeliveryAuditor
import prd.minecraft.suit.core.persistence.StaleDeliveryEntry
import prd.minecraft.suit.core.persistence.StaleResolutionAction
import prd.minecraft.suit.core.persistence.StaleResolutionOutcome
import prd.minecraft.suit.database.DatabaseHandle
import java.util.UUID

/**
 * Marker metadata for the `:suit-storage` Service JAR module (`ADR-017`, `ADR-018`, `ADR-020` M3).
 * Zero compile-time dependency on `suit-social`, `suit-zone`, `suit-economy`, or `suit-exosuit`.
 */
object StorageModule {
    const val MODULE_ID: String = "suit-storage"

    val requiredModules: List<String> = listOf(CoreModuleBootstrap.MODULE_ID)
    val optionalModules: List<String> = listOf("suit-social", "suit-zone")

    val MIGRATION_SPEC = ModuleMigrationSpec(
        moduleId = MODULE_ID,
        historyTable = "flyway_history_storage",
        location = "classpath:db/migration/storage",
        legacyBaselineVersion = null
    )

    fun formatStaleSummary(record: StorageDeliveryRecord): String =
        "delivery=${record.deliveryId} | container=${record.containerUuid} | actor=${record.actorUuid} | " +
            "key=${record.resourceKey} x${record.quantity} | reservedAt=${record.reservedAt} | token=${record.deliveryToken}"
}

/**
 * Fabric `suit:module` entrypoint for `:suit-storage` (`ADR-017`, `ADR-018`).
 */
class StorageModuleBootstrap : SuitModuleBootstrap {
    override val moduleId: String = StorageModule.MODULE_ID
    override val tier: ModuleTier = ModuleTier.SERVICE
    override val requiredModules: List<String> = StorageModule.requiredModules
    override val optionalModules: List<String> = StorageModule.optionalModules
    override val migrationSpec: ModuleMigrationSpec = StorageModule.MIGRATION_SPEC

    override fun onRegisterContent(context: SuitModuleContext) {
        NbtStorageItems.register()
    }

    override fun onInitialize(context: SuitModuleContext) {
        registerStorageCrossModuleBridges(context.capabilities)
        NbtStorageGui.register()
        context.capabilities.registerCapability<prd.minecraft.suit.core.persistence.StarterSupplyProviderPort>(
            object : prd.minecraft.suit.core.persistence.StarterSupplyProviderPort {
                override fun listOffers(): List<prd.minecraft.suit.core.persistence.StarterSupplyOffer> = listOf(
                    prd.minecraft.suit.core.persistence.StarterSupplyOffer(
                        id = "storage_nbt_crate",
                        category = "설비·보관",
                        displayName = "보급용 디지털 보관함 블록",
                        description = "개인 거점·기지에 설치하는 27칸 보관 설비",
                        priceCoins = 400L,
                        icon = { NbtStorageItems.itemOrTestFallback() },
                        createStack = { net.minecraft.world.item.ItemStack(NbtStorageItems.itemOrTestFallback(), 1) }
                    )
                )
            }
        )
        context.capabilities.registerCapability<StaleDeliveryAuditor>(object : StaleDeliveryAuditor {
            override val domainName: String = "storage-delivery"

            override suspend fun findStaleDeliveries(
                handle: DatabaseHandle,
                staleThresholdMinutes: Long
            ): List<StaleDeliveryEntry> = StorageService(handle)
                .findStaleDeliveries(staleThresholdMinutes)
                .map {
                    StaleDeliveryEntry(
                        domain = domainName,
                        summary = StorageModule.formatStaleSummary(it),
                        recordKey = it.deliveryId.toString(),
                        reservedAt = it.reservedAt
                    )
                }

            override suspend fun resolveStale(
                handle: DatabaseHandle,
                recordId: String,
                action: StaleResolutionAction,
                actorUuid: UUID?,
                reason: String,
                minAgeMinutes: Long
            ): StaleResolutionOutcome {
                val id = runCatching { UUID.fromString(recordId) }.getOrNull()
                    ?: return StaleResolutionOutcome(false, "잘못된 스토리지 지급 UUID입니다: $recordId")
                val ok = StorageService(handle).resolveStaleDelivery(id, action, minAgeMinutes)
                return if (ok) StaleResolutionOutcome(true, "스토리지 지급 $id -> ${action.name} 처리 완료")
                else StaleResolutionOutcome(false, "조건(DELIVERING + 최소 경과 ${minAgeMinutes}분)을 만족하는 스토리지 지급 $id 가 없습니다.")
            }
        })
    }

    override fun onRegisterCommands(
        dispatcher: com.mojang.brigadier.CommandDispatcher<net.minecraft.commands.CommandSourceStack>,
        context: SuitModuleContext
    ) {
        StorageCommand.register(dispatcher)
    }

    override fun onServerStoppingBeforeDrain(server: net.minecraft.server.MinecraftServer, context: SuitModuleContext) {
        NbtStorageGui.closeAllOnShutdown()
        StorageDeliveryClaimer.clearForShutdown()
    }
}
