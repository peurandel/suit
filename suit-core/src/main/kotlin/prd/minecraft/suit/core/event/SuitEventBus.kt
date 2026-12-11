package prd.minecraft.suit.core.event

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import net.minecraft.server.MinecraftServer
import net.minecraft.server.level.ServerPlayer
import org.slf4j.LoggerFactory
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Marker interface for synchronous gameplay events dispatched on the Minecraft server thread (`INV-THR-002`).
 */
interface ServerSyncEvent

/**
 * Synchronous server-thread event that listeners may cancel.
 */
interface CancellableServerEvent : ServerSyncEvent {
    var isCancelled: Boolean
}

/**
 * Marker interface for post-commit asynchronous domain events dispatched on IO (`INV-THR-001`).
 */
interface DomainAsyncEvent

data class PlayerJoinedEvent(
    val server: MinecraftServer,
    val player: ServerPlayer,
    val playerUuid: UUID
) : ServerSyncEvent

data class PlayerDisconnectedEvent(
    val server: MinecraftServer,
    val player: ServerPlayer,
    val playerUuid: UUID
) : ServerSyncEvent

data class GuiBeforeOpenEvent(
    val player: ServerPlayer,
    val guiId: String
) : ServerSyncEvent

data class CouncilProposalAwaitingOpsReviewEvent(
    val proposalId: UUID,
    val proposalType: String,
    val title: String,
    val proposerUuid: UUID,
    val payloadJson: String,
    val passedAt: java.time.Instant
) : DomainAsyncEvent

data class MothershipOrbitedPlanetChangedEvent(
    val vesselUuid: UUID,
    val previousPlanetKey: String?,
    val previousDimensionId: String?,
    val newPlanetKey: String,
    val newDimensionId: String,
    val movedByProposalId: UUID?,
    val occurredAt: java.time.Instant
) : DomainAsyncEvent

data class CataclysmEligibilityReachedEvent(
    val campaignId: UUID,
    val seasonKey: String,
    val satisfiedCriteriaSummary: String,
    val occurredAt: java.time.Instant
) : DomainAsyncEvent

/**
 * Core Event Bus (`ADR-017` Core API #2) separating server-thread synchronous gameplay hooks
 * from non-blocking IO asynchronous domain broadcasts (`INV-THR-001 ~ 002`).
 */
class SuitEventBus(
    private val asyncScopeProvider: () -> CoroutineScope
) {
    private val logger = LoggerFactory.getLogger(SuitEventBus::class.java)

    private data class SyncSubscription(
        val priority: Int,
        val ignoreCancelled: Boolean,
        val handler: (ServerSyncEvent) -> Unit
    )

    private val syncListeners = ConcurrentHashMap<Class<*>, CopyOnWriteArrayList<SyncSubscription>>()
    private val asyncListeners = ConcurrentHashMap<Class<*>, CopyOnWriteArrayList<suspend (DomainAsyncEvent) -> Unit>>()

    @Suppress("UNCHECKED_CAST")
    fun <T : ServerSyncEvent> subscribeSync(
        eventType: Class<T>,
        priority: Int = 0,
        ignoreCancelled: Boolean = false,
        handler: (T) -> Unit
    ) {
        val list = syncListeners.computeIfAbsent(eventType) { CopyOnWriteArrayList() }
        synchronized(list) {
            list.add(SyncSubscription(priority, ignoreCancelled) { event -> handler(event as T) })
            list.sortWith(compareBy { it.priority })
        }
    }

    inline fun <reified T : ServerSyncEvent> subscribeSync(
        priority: Int = 0,
        ignoreCancelled: Boolean = false,
        noinline handler: (T) -> Unit
    ) = subscribeSync(T::class.java, priority, ignoreCancelled, handler)

    /**
     * Dispatches [event] in ascending priority order; listeners subscribed with `ignoreCancelled = true`
     * are skipped once a [CancellableServerEvent] is cancelled (default `false` preserves audit/monitoring observers).
     */
    fun <T : ServerSyncEvent> postSync(event: T): T {
        val listeners = syncListeners[event.javaClass] ?: return event
        val cancellable = event as? CancellableServerEvent
        for (sub in listeners) {
            if (sub.ignoreCancelled && cancellable?.isCancelled == true) continue
            try {
                sub.handler(event)
            } catch (ex: Error) {
                throw ex
            } catch (ex: Throwable) {
                logger.error("Uncaught exception in SuitEventBus sync listener for {}", event.javaClass.simpleName, ex)
            }
        }
        return event
    }

    @Suppress("UNCHECKED_CAST")
    fun <T : DomainAsyncEvent> subscribeAsync(
        eventType: Class<T>,
        handler: suspend (T) -> Unit
    ) {
        val list = asyncListeners.computeIfAbsent(eventType) { CopyOnWriteArrayList() }
        list.add { event -> handler(event as T) }
    }

    inline fun <reified T : DomainAsyncEvent> subscribeAsync(
        noinline handler: suspend (T) -> Unit
    ) = subscribeAsync(T::class.java, handler)

    fun <T : DomainAsyncEvent> postAsync(event: T) {
        val listeners = asyncListeners[event.javaClass] ?: return
        if (listeners.isEmpty()) return
        val scope = asyncScopeProvider()
        for (handler in listeners) {
            scope.launch {
                try {
                    handler(event)
                } catch (ex: CancellationException) {
                    throw ex
                } catch (ex: Error) {
                    throw ex
                } catch (ex: Throwable) {
                    logger.error("Uncaught exception in SuitEventBus async listener for {}", event.javaClass.simpleName, ex)
                }
            }
        }
    }

    fun clear() {
        syncListeners.clear()
        asyncListeners.clear()
    }
}
