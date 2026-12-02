package prd.minecraft.suit.bazaar

import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import prd.minecraft.suit.Suit
import prd.minecraft.suit.config.DynamicParameterRegistry
import prd.minecraft.suit.database.DatabaseManager
import prd.minecraft.suit.exosuit.ArmoryDeliveryRecord
import prd.minecraft.suit.exosuit.SuitArmoryService
import prd.minecraft.suit.exosuit.SuitRecord
import prd.minecraft.suit.exosuit.SuitService
import java.util.concurrent.atomic.AtomicReference

/**
 * Periodically inspects PostgreSQL for stale DELIVERING settlements (Audit A-01).
 *
 * Strictly read-only: NEVER auto-reissues or modifies stuck DELIVERING rows (INV-CNC-005).
 * Operators inspect via `/bazaar admin stale list` and manually resolve via `/bazaar admin stale resolve`.
 */
object StaleDeliveryMonitor {
    val DEFAULT_STALE_THRESHOLD_MINUTES: Long
        get() = DynamicParameterRegistry.snapshot().staleThresholdMinutes

    val DEFAULT_CHECK_INTERVAL_MS: Long
        get() = DynamicParameterRegistry.snapshot().staleCheckIntervalMs

    private val activeJob = AtomicReference<Job?>(null)

    fun start(
        staleThresholdMinutes: Long? = null,
        checkIntervalMs: Long? = null
    ) {
        val job = Suit.ioScope.launch {
            // Small initial delay so startup DB connection has time to complete.
            delay(5_000L)
            while (isActive) {
                val threshold = staleThresholdMinutes ?: DEFAULT_STALE_THRESHOLD_MINUTES
                val interval = checkIntervalMs ?: DEFAULT_CHECK_INTERVAL_MS
                runCheckOnce(threshold)
                delay(interval)
            }
        }
        activeJob.getAndSet(job)?.cancel()
    }

    fun stop() {
        activeJob.getAndSet(null)?.cancel()
    }

    suspend fun runCheckOnce(staleThresholdMinutes: Long = DEFAULT_STALE_THRESHOLD_MINUTES): List<BazaarSettlementRecord> {
        val handle = DatabaseManager.handleOrNull() ?: return emptyList()
        return try {
            val stale = BazaarService(handle).findStaleDeliveries(staleThresholdMinutes)
            if (stale.isNotEmpty()) {
                Suit.logger.warn(
                    "Detected {} stale DELIVERING settlement(s) older than {} minutes (INV-CNC-005: manual audit required; auto-reissue disabled):",
                    stale.size,
                    staleThresholdMinutes
                )
                for (record in stale) {
                    Suit.logger.warn("  -> {}", formatStaleSummary(record))
                }
            }
            val staleSuits = SuitService(handle).findStaleSuitDeliveries(staleThresholdMinutes)
            if (staleSuits.isNotEmpty()) {
                Suit.logger.warn(
                    "Detected {} stale DELIVERING suit(s) older than {} minutes (INV-CNC-005: manual audit required; auto-reissue disabled):",
                    staleSuits.size,
                    staleThresholdMinutes
                )
                for (suit in staleSuits) {
                    Suit.logger.warn("  -> {}", formatStaleSuitSummary(suit))
                }
            }
            val staleArmory = SuitArmoryService(handle).findStaleArmoryDeliveries(staleThresholdMinutes)
            if (staleArmory.isNotEmpty()) {
                Suit.logger.warn(
                    "Detected {} stale DELIVERING armory package(s) older than {} minutes (INV-CNC-005: manual audit required; auto-reissue disabled):",
                    staleArmory.size,
                    staleThresholdMinutes
                )
                for (pkg in staleArmory) {
                    Suit.logger.warn("  -> {}", formatStaleArmorySummary(pkg))
                }
            }
            stale
        } catch (ex: kotlinx.coroutines.CancellationException) {
            throw ex
        } catch (ex: Exception) {
            Suit.logger.error("Failed to check stale DELIVERING settlements", ex)
            emptyList()
        }
    }

    fun formatStaleSummary(record: BazaarSettlementRecord): String =
        "#${record.id} | owner=${record.ownerUuid} | item=${record.itemId ?: "-"} x${record.itemAmount} | reservedAt=${record.reservedAt} | token=${record.deliveryToken}"

    fun formatStaleSuitSummary(record: SuitRecord): String =
        "suit=${record.suitUuid} | owner=${record.ownerUuid} | model=${record.modelId} | reservedAt=${record.deliveryReservedAt} | token=${record.deliveryToken}"

    fun formatStaleArmorySummary(record: ArmoryDeliveryRecord): String =
        "armory=${record.deliveryId} | type=${record.packageType} | owner=${record.ownerUuid} | reservedAt=${record.deliveryReservedAt} | token=${record.deliveryToken}"
}
