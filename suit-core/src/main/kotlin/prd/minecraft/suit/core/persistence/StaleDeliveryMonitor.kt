package prd.minecraft.suit.core.persistence

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import net.minecraft.core.component.DataComponents
import net.minecraft.nbt.CompoundTag
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.component.CustomData
import org.slf4j.LoggerFactory
import prd.minecraft.suit.config.DynamicParameterRegistry
import prd.minecraft.suit.core.SuitCoreRuntime
import prd.minecraft.suit.core.module.getCapabilities
import prd.minecraft.suit.database.DatabaseHandle
import prd.minecraft.suit.database.DatabaseManager
import java.sql.Timestamp
import java.time.Clock
import java.time.Instant
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference

/**
 * Manual operator resolution action for stale `DELIVERING` rows (`INV-CNC-005`).
 */
enum class StaleResolutionAction {
    CONFIRM_DELIVERED,
    REOPEN_AVAILABLE
}

data class StaleResolutionOutcome(
    val success: Boolean,
    val message: String
)

const val MAX_STALE_AUDIT_MINUTES: Long = 525_600L

/**
 * Computes the UTC cutoff [Timestamp] for stale `DELIVERING` row audits (`AUD-43`, `INV-CNC-005`).
 */
fun staleCutoffTimestamp(
    clock: Clock,
    olderThanMinutes: Long,
    maxMinutes: Long = MAX_STALE_AUDIT_MINUTES
): Timestamp {
    require(olderThanMinutes in 0L..maxMinutes) {
        "olderThanMinutes must be in 0..$maxMinutes"
    }
    return Timestamp.from(clock.instant().minusSeconds(Math.multiplyExact(olderThanMinutes, 60L)))
}

/**
 * Read-only audit summary emitted by domain modules for stuck `DELIVERING` rows (`INV-CNC-005`).
 */
data class StaleDeliveryEntry(
    val domain: String,
    val summary: String,
    val recordKey: String? = null,
    val reservedAt: Instant? = null
)

/**
 * Unified stale-delivery inspection and manual resolution SPI implemented by 7 domain records
 * (`bazaar-settlement`, `auction-delivery`, `storage-delivery`, `mothership-starter-supply`,
 * `quest-delivery-refund`, `exosuit-delivery`, `armory-delivery`) without cross-module coupling (`ADR-017`).
 */
interface StaleDeliveryAuditor {
    val domainName: String
    suspend fun findStaleDeliveries(handle: DatabaseHandle, staleThresholdMinutes: Long): List<StaleDeliveryEntry>
    suspend fun resolveStale(
        handle: DatabaseHandle,
        recordId: String,
        action: StaleResolutionAction,
        actorUuid: UUID?,
        reason: String,
        minAgeMinutes: Long
    ): StaleResolutionOutcome = StaleResolutionOutcome(
        success = false,
        message = "도메인 '$domainName'의 수동 복구 어댑터가 등록되어 있지 않습니다."
    )
}

/**
 * External alert webhook SPI implemented by SRE/operations integrations (`ADR-020` M2 minimal SRE hook #2).
 * Invoked only when [StaleDeliveryMonitor.runCheckOnce] observes stuck `DELIVERING` rows (`INV-CNC-005`).
 */
interface StaleDeliveryAlertSink {
    suspend fun onStaleDeliveriesDetected(
        domain: String,
        thresholdMinutes: Long,
        entries: List<StaleDeliveryEntry>
    )
}

/**
 * Periodically inspects PostgreSQL for stale `DELIVERING` records across all loaded modules (`Audit A-01`).
 *
 * Strictly read-only: NEVER auto-reissues or modifies stuck `DELIVERING` rows (`INV-CNC-005`).
 */
object StaleDeliveryMonitor {
    private val logger = LoggerFactory.getLogger(StaleDeliveryMonitor::class.java)

    val DEFAULT_STALE_THRESHOLD_MINUTES: Long
        get() = DynamicParameterRegistry.snapshot().staleThresholdMinutes

    val DEFAULT_CHECK_INTERVAL_MS: Long
        get() = DynamicParameterRegistry.snapshot().staleCheckIntervalMs

    const val MIN_CHECK_INTERVAL_MS: Long = 10_000L

    private val lifecycleLock = Any()
    private val activeJob = AtomicReference<Job?>(null)

    fun start(
        staleThresholdMinutes: Long? = null,
        checkIntervalMs: Long? = null
    ) {
        synchronized(lifecycleLock) {
            val job = SuitCoreRuntime.ioScope.launch {
                delay(5_000L)
                while (isActive) {
                    val threshold = staleThresholdMinutes ?: DEFAULT_STALE_THRESHOLD_MINUTES
                    val interval = (checkIntervalMs ?: DEFAULT_CHECK_INTERVAL_MS).coerceAtLeast(MIN_CHECK_INTERVAL_MS)
                    runCheckOnce(threshold)
                    delay(interval)
                }
            }
            activeJob.getAndSet(job)?.cancel()
        }
    }

    fun stop() {
        synchronized(lifecycleLock) {
            activeJob.getAndSet(null)?.cancel()
        }
    }

    suspend fun runCheckOnce(staleThresholdMinutes: Long = DEFAULT_STALE_THRESHOLD_MINUTES): List<StaleDeliveryEntry> {
        val handle = DatabaseManager.handleOrNull() ?: return emptyList()
        val auditors = SuitCoreRuntime.capabilities.getCapabilities<StaleDeliveryAuditor>()
        val alertSinks = SuitCoreRuntime.capabilities.getCapabilities<StaleDeliveryAlertSink>()
        val results = mutableListOf<StaleDeliveryEntry>()
        for (auditor in auditors) {
            try {
                val stale = auditor.findStaleDeliveries(handle, staleThresholdMinutes)
                SuitMetricsRegistry.recordStaleAudit(auditor.domainName, stale.size)
                if (stale.isNotEmpty()) {
                    logger.warn(
                        "Detected {} stale DELIVERING {} record(s) older than {} minutes (INV-CNC-005: manual audit required; auto-reissue disabled):",
                        stale.size,
                        auditor.domainName,
                        staleThresholdMinutes
                    )
                    for (entry in stale) {
                        logger.warn("  -> {}", entry.summary)
                    }
                    results.addAll(stale)
                    for (sink in alertSinks) {
                        try {
                            sink.onStaleDeliveriesDetected(auditor.domainName, staleThresholdMinutes, stale)
                        } catch (ex: CancellationException) {
                            throw ex
                        } catch (ex: Exception) {
                            logger.error(
                                "StaleDeliveryAlertSink {} failed for domain '{}'",
                                sink.javaClass.name,
                                auditor.domainName,
                                ex
                            )
                        }
                    }
                }
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: Exception) {
                logger.error("Failed to check stale DELIVERING records for domain '{}'", auditor.domainName, ex)
            }
        }
        return results
    }
}

/**
 * Shared `CUSTOM_DATA` versioned compound codec helper (`ADR-017` Core API #4).
 */
object SuitDataCodec {
    fun readSubCompound(stack: ItemStack, rootKey: String): CompoundTag? {
        if (stack.isEmpty) return null
        val customData = stack.get(DataComponents.CUSTOM_DATA) ?: return null
        val root = customData.copyTag()
        return root.getCompound(rootKey).orElse(null)
    }

    fun writeSubCompound(stack: ItemStack, rootKey: String, payload: CompoundTag) {
        if (stack.isEmpty) return
        CustomData.update(DataComponents.CUSTOM_DATA, stack) { root ->
            root.put(rootKey, payload.copy())
        }
    }

    fun removeSubCompound(stack: ItemStack, rootKey: String) {
        if (stack.isEmpty) return
        val existing = stack.get(DataComponents.CUSTOM_DATA) ?: return
        val copy = existing.copyTag()
        if (!copy.contains(rootKey)) return
        copy.remove(rootKey)
        if (copy.isEmpty) {
            stack.remove(DataComponents.CUSTOM_DATA)
        } else {
            stack.set(DataComponents.CUSTOM_DATA, CustomData.of(copy))
        }
    }
}
