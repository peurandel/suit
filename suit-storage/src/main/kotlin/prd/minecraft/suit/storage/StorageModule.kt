package prd.minecraft.suit.storage

import prd.minecraft.suit.core.CoreModuleBootstrap
import prd.minecraft.suit.core.module.ModuleMigrationSpec
import prd.minecraft.suit.core.module.ModuleTier
import prd.minecraft.suit.core.module.SuitModuleBootstrap
import prd.minecraft.suit.core.module.SuitModuleContext
import prd.minecraft.suit.core.module.registerCapability
import prd.minecraft.suit.core.persistence.StaleDeliveryAuditor
import prd.minecraft.suit.core.persistence.StaleDeliveryEntry
import prd.minecraft.suit.database.DatabaseHandle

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

    override fun onInitialize(context: SuitModuleContext) {
        context.capabilities.registerCapability<StaleDeliveryAuditor>(object : StaleDeliveryAuditor {
            override val domainName: String = "storage-delivery"

            override suspend fun findStaleDeliveries(
                handle: DatabaseHandle,
                staleThresholdMinutes: Long
            ): List<StaleDeliveryEntry> = StorageService(handle)
                .findStaleDeliveries(staleThresholdMinutes)
                .map { StaleDeliveryEntry(domainName, StorageModule.formatStaleSummary(it)) }
        })
    }
}
