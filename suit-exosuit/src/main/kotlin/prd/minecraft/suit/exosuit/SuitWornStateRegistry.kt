package prd.minecraft.suit.exosuit

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import net.minecraft.ChatFormatting
import net.minecraft.core.component.DataComponents
import net.minecraft.network.chat.Component
import net.minecraft.resources.Identifier
import net.minecraft.resources.ResourceKey
import net.minecraft.server.MinecraftServer
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.entity.EquipmentSlot
import net.minecraft.world.entity.ai.attributes.AttributeModifier
import net.minecraft.world.entity.ai.attributes.Attributes
import net.minecraft.world.entity.player.Inventory
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.component.CustomData
import net.minecraft.world.level.Level
import prd.minecraft.suit.core.SuitCoreRuntime
import prd.minecraft.suit.core.combat.CombatTagTracker
import prd.minecraft.suit.core.gui.SuitTelemetryApi
import prd.minecraft.suit.core.gui.SuitTelemetryApi.HudChannelPriority
import prd.minecraft.suit.database.DatabaseManager
import prd.minecraft.suit.thread.ServerSessionGuard
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

/**
 * Enforces single-active-suit exclusivity per `suit_uuid` across currently wearing entities.
 * Never re-issues UUIDs on duplicate detection to prevent dupe laundering against PostgreSQL `suits`.
 */
class ActiveSuitOwnershipTracker {
    private val suitToWearer = ConcurrentHashMap<UUID, UUID>()
    private val wearerToSuit = ConcurrentHashMap<UUID, UUID>()

    fun tryAcquire(
        suitUuid: UUID,
        wearerUuid: UUID,
        isWearerStillActive: (existingWearerUuid: UUID, suitUuid: UUID) -> Boolean = { _, _ -> true }
    ): Boolean {
        // O-07: Lock-free fast-path for steady-state 20 TPS ticks where ownership is unchanged.
        if (wearerToSuit[wearerUuid] == suitUuid && suitToWearer[suitUuid] == wearerUuid) {
            return true
        }
        return tryAcquireSlow(suitUuid, wearerUuid, isWearerStillActive)
    }

    @Synchronized
    private fun tryAcquireSlow(
        suitUuid: UUID,
        wearerUuid: UUID,
        isWearerStillActive: (existingWearerUuid: UUID, suitUuid: UUID) -> Boolean
    ): Boolean {
        val prevSuit = wearerToSuit[wearerUuid]
        if (prevSuit != null && prevSuit != suitUuid) {
            suitToWearer.remove(prevSuit, wearerUuid)
            wearerToSuit.remove(wearerUuid, prevSuit)
        }

        val currentOwner = suitToWearer[suitUuid]
        if (currentOwner != null && currentOwner != wearerUuid) {
            if (isWearerStillActive(currentOwner, suitUuid)) {
                return false
            }
            suitToWearer.remove(suitUuid, currentOwner)
            wearerToSuit.remove(currentOwner, suitUuid)
        }

        suitToWearer[suitUuid] = wearerUuid
        wearerToSuit[wearerUuid] = suitUuid
        return true
    }

    @Synchronized
    fun releaseWearer(wearerUuid: UUID): UUID? {
        val prevSuit = wearerToSuit.remove(wearerUuid) ?: return null
        suitToWearer.remove(prevSuit, wearerUuid)
        return prevSuit
    }

    @Synchronized
    fun ownerOf(suitUuid: UUID): UUID? = suitToWearer[suitUuid]

    @Synchronized
    fun activeSuitCount(): Int = suitToWearer.size

    @Synchronized
    fun clear() {
        suitToWearer.clear()
        wearerToSuit.clear()
    }
}

/**
 * Explicit DB reconciliation state for a worn suit carrier (`C-3`, `INV-CORE-ONCE`).
 */
enum class SuitReconcileState {
    PENDING,
    VERIFIED_ACTIVE,
    UNREGISTERED_BLOCKED
}

enum class SuitReconcileAction {
    MARK_VERIFIED_ACTIVE,
    PURGE_DESTROYED,
    BLOCK_UNREGISTERED
}

sealed class SuitUnequipBlockReason {
    data class CombatTagged(val remainingMs: Long) : SuitUnequipBlockReason()
    data object MidAir : SuitUnequipBlockReason()
}

/**
 * Worn exosuit carrier cache, duplicate ownership enforcement, armor scale sync,
 * and async PostgreSQL `DESTROYED`/`UNREGISTERED` reconciliation extracted from [SuitFlightController] (`AUD-63`, `AUD-68`).
 */
internal object SuitWornStateRegistry {
    internal class CachedWornCarrier(
        val customDataRef: CustomData,
        val carrier: SuitCarrierData,
        val playerEntityId: Int,
        val dimensionKey: ResourceKey<Level>,
        var reconcileState: SuitReconcileState = SuitReconcileState.PENDING,
        var reconcileInFlight: Boolean = false,
        var reconcileInFlightSinceMs: Long = 0L,
        var lastReconcileAttemptMs: Long = 0L,
        var authorizedWhileWorn: Boolean = false,
        val equippedAtMs: Long = CombatTagTracker.monotonicMillis(),
        var cachedInvTimesChanged: Int = Int.MIN_VALUE,
        var cachedOffhandRef: ItemStack? = null,
        var cachedCarriedRef: ItemStack? = null,
        var cachedCarriedEmpty: Boolean = true,
        var cachedCipherRequiredKey: UUID? = null,
        var cachedCipherKeyMatched: Boolean = false
    )

    private const val DUPLICATE_WARN_INTERVAL_MS: Long = 5_000L
    private const val UNREGISTERED_WARN_INTERVAL_MS: Long = 5_000L
    private const val RECONCILE_RETRY_BACKOFF_MS: Long = 5_000L
    private const val RECONCILE_INFLIGHT_TIMEOUT_MS: Long = 15_000L
    private val ARMOR_SCALE_MODIFIER_ID: Identifier = Identifier.parse("${"suit"}:armor_scale_modifier")

    val wornCache = ConcurrentHashMap<UUID, CachedWornCarrier>()
    val ownershipTracker = ActiveSuitOwnershipTracker()
    private val lastDuplicateWarnMs = ConcurrentHashMap<UUID, Long>()
    private val lastUnregisteredWarnMs = ConcurrentHashMap<UUID, Long>()

    fun isTracked(playerUuid: UUID): Boolean = wornCache.containsKey(playerUuid)

    fun evictPlayer(playerUuid: UUID) {
        wornCache.remove(playerUuid)
        ownershipTracker.releaseWearer(playerUuid)
        lastDuplicateWarnMs.remove(playerUuid)
        lastUnregisteredWarnMs.remove(playerUuid)
    }

    fun clearAll() {
        wornCache.clear()
        ownershipTracker.clear()
        lastDuplicateWarnMs.clear()
        lastUnregisteredWarnMs.clear()
    }

    fun resolveWornCarrier(
        server: MinecraftServer?,
        player: ServerPlayer,
        chest: ItemStack,
        onEvicted: (UUID) -> Unit
    ): SuitCarrierData? {
        val playerUuid = player.uuid
        if (!SuitFlightController.canOperateAsPlayer(player.isSpectator, player.isAlive, player.isDeadOrDying)) {
            if (wornCache.containsKey(playerUuid) || SuitCombatModeController.isInCombatMode(playerUuid)) {
                if (SuitCombatModeController.isInCombatMode(playerUuid)) {
                    SuitCombatModeController.exitCombatMode(player, notify = false)
                }
                clearArmorScale(player)
                evictPlayer(playerUuid)
                onEvicted(playerUuid)
            }
            return null
        }

        // AUD-68: Fast-path for non-wearing players — skip clearArmorScale & @Synchronized releaseWearer when untracked!
        if (chest.isEmpty || chest.item !is ExosuitCarrierItem) {
            if (wornCache.containsKey(playerUuid) || SuitCombatModeController.isInCombatMode(playerUuid)) {
                if (SuitCombatModeController.isInCombatMode(playerUuid)) {
                    SuitCombatModeController.exitCombatMode(player, notify = false)
                }
                clearArmorScale(player)
                evictPlayer(playerUuid)
                onEvicted(playerUuid)
            }
            return null
        }

        val customData = chest.get(DataComponents.CUSTOM_DATA)
        if (customData == null) {
            if (wornCache.containsKey(playerUuid)) {
                clearArmorScale(player)
                evictPlayer(playerUuid)
                onEvicted(playerUuid)
            }
            return null
        }

        val dimKey = player.level().dimension()
        val existing = wornCache[playerUuid]
        // M-5/M-6/O-07: Detect End-portal respawn (new ServerPlayer entity ID) or dimension transition via ResourceKey ===.
        if (existing != null && (existing.playerEntityId != player.id || existing.dimensionKey !== dimKey)) {
            if (SuitCombatModeController.isInCombatMode(playerUuid)) {
                SuitCombatModeController.exitCombatMode(player, notify = false)
            }
        }

        if (existing != null &&
            existing.customDataRef === customData &&
            existing.playerEntityId == player.id &&
            existing.dimensionKey === dimKey
        ) {
            if (existing.carrier.destroyed) {
                clearArmorScale(player)
                evictPlayer(playerUuid)
                onEvicted(playerUuid)
                return null
            }
            // M-5 / BUG-06: Recover from stale in-flight reconciliation wedge using monotonic clock.
            val monoMs = CombatTagTracker.monotonicMillis()
            if (existing.reconcileInFlight &&
                (monoMs - existing.reconcileInFlightSinceMs) >= RECONCILE_INFLIGHT_TIMEOUT_MS
            ) {
                existing.reconcileInFlight = false
            }
            if (existing.reconcileState == SuitReconcileState.PENDING &&
                !existing.reconcileInFlight &&
                (monoMs - existing.lastReconcileAttemptMs) >= RECONCILE_RETRY_BACKOFF_MS
            ) {
                existing.reconcileInFlight = true
                existing.reconcileInFlightSinceMs = monoMs
                existing.lastReconcileAttemptMs = monoMs
                triggerAsyncDestroyReconciliation(server, player, existing.carrier.identity.suitUuid, onEvicted)
            }
            return existing.carrier
        }

        // Slow path: CustomData component changed, dimension changed, or player entity respawned.
        val parsed = SuitCarrierCodec.readFromCustomData(customData)
        if (parsed == null || parsed.destroyed) {
            clearArmorScale(player)
            evictPlayer(playerUuid)
            onEvicted(playerUuid)
            return null
        }

        val monoMs = CombatTagTracker.monotonicMillis()
        val sameSuit = existing != null && existing.carrier.identity.suitUuid == parsed.identity.suitUuid
        val inheritedState = SuitFlightController.inheritReconcileState(
            previousSuitUuid = existing?.carrier?.identity?.suitUuid,
            previousState = existing?.reconcileState,
            currentSuitUuid = parsed.identity.suitUuid
        )
        val inFlightStillValid = sameSuit &&
            existing.reconcileInFlight &&
            (monoMs - existing.reconcileInFlightSinceMs) < RECONCILE_INFLIGHT_TIMEOUT_MS
        val shouldStartReconcile = inheritedState == SuitReconcileState.PENDING && !inFlightStillValid
        val entry = CachedWornCarrier(
            customDataRef = customData,
            carrier = parsed,
            playerEntityId = player.id,
            dimensionKey = dimKey,
            reconcileState = inheritedState,
            reconcileInFlight = if (shouldStartReconcile) true else inFlightStillValid,
            reconcileInFlightSinceMs = if (shouldStartReconcile) monoMs else (if (sameSuit) existing.reconcileInFlightSinceMs else 0L),
            lastReconcileAttemptMs = if (shouldStartReconcile) monoMs else (if (sameSuit) existing.lastReconcileAttemptMs else 0L),
            authorizedWhileWorn = (if (sameSuit) existing.authorizedWhileWorn else false) ||
                (parsed.authorizedWearerUuid == playerUuid),
            equippedAtMs = if (sameSuit) existing.equippedAtMs else monoMs
        )
        wornCache[playerUuid] = entry
        if (!SuitFlightController.isSuitReconciliationVerified(inheritedState, DatabaseManager.isReady)) {
            clearArmorScale(player)
        }
        if (shouldStartReconcile) {
            triggerAsyncDestroyReconciliation(server, player, parsed.identity.suitUuid, onEvicted)
        }
        return parsed
    }

    fun notifyCarrierRuntimeUpdated(
        player: ServerPlayer,
        chest: ItemStack,
        updatedState: SuitFlightState
    ) {
        if (!SuitFlightController.canOperateAsPlayer(player.isSpectator, player.isAlive, player.isDeadOrDying)) return
        val updatedCustomData = chest.get(DataComponents.CUSTOM_DATA) ?: return
        val existing = wornCache[player.uuid]
        val dimKey = player.level().dimension()
        // O-06: Reuse existing parsed carrier (and its baked SuitPartLoadout) directly when updating only runtime_state!
        val nextCarrier = if (existing != null && !existing.carrier.destroyed && existing.playerEntityId == player.id) {
            existing.carrier.copy(runtimeState = updatedState)
        } else {
            val liveCarrier = SuitCarrierCodec.readFromCustomData(updatedCustomData) ?: return
            if (liveCarrier.destroyed) return
            liveCarrier.copy(runtimeState = updatedState)
        }
        val inheritedState = SuitFlightController.inheritReconcileState(
            previousSuitUuid = existing?.carrier?.identity?.suitUuid,
            previousState = existing?.reconcileState,
            currentSuitUuid = nextCarrier.identity.suitUuid
        )
        val sameSuit = existing != null && existing.carrier.identity.suitUuid == nextCarrier.identity.suitUuid
        wornCache[player.uuid] = CachedWornCarrier(
            customDataRef = updatedCustomData,
            carrier = nextCarrier,
            playerEntityId = player.id,
            dimensionKey = dimKey,
            reconcileState = inheritedState,
            reconcileInFlight = if (sameSuit) existing.reconcileInFlight else false,
            reconcileInFlightSinceMs = if (sameSuit) existing.reconcileInFlightSinceMs else 0L,
            lastReconcileAttemptMs = if (sameSuit) existing.lastReconcileAttemptMs else 0L,
            authorizedWhileWorn = (if (sameSuit) existing.authorizedWhileWorn else false) ||
                (nextCarrier.authorizedWearerUuid == player.uuid),
            equippedAtMs = if (sameSuit) existing.equippedAtMs else CombatTagTracker.monotonicMillis(),
            cachedInvTimesChanged = if (sameSuit) existing.cachedInvTimesChanged else Int.MIN_VALUE,
            cachedOffhandRef = if (sameSuit) existing.cachedOffhandRef else null,
            cachedCarriedRef = if (sameSuit) existing.cachedCarriedRef else null,
            cachedCarriedEmpty = if (sameSuit) existing.cachedCarriedEmpty else true,
            cachedCipherRequiredKey = if (sameSuit) existing.cachedCipherRequiredKey else null,
            cachedCipherKeyMatched = if (sameSuit) existing.cachedCipherKeyMatched else false
        )
    }

    fun syncArmorScale(player: ServerPlayer, scaleModifier: Double) {
        val attr = player.getAttribute(Attributes.SCALE) ?: return
        val delta = scaleModifier - 1.0
        if (abs(delta) < 0.001) {
            if (attr.hasModifier(ARMOR_SCALE_MODIFIER_ID)) {
                attr.removeModifier(ARMOR_SCALE_MODIFIER_ID)
            }
            return
        }
        val existing = attr.getModifier(ARMOR_SCALE_MODIFIER_ID)
        if (existing != null && abs(existing.amount - delta) < 0.001) {
            return
        }
        if (existing != null) {
            attr.removeModifier(ARMOR_SCALE_MODIFIER_ID)
        }
        attr.addTransientModifier(
            AttributeModifier(
                ARMOR_SCALE_MODIFIER_ID,
                delta,
                AttributeModifier.Operation.ADD_MULTIPLIED_BASE
            )
        )
    }

    fun clearArmorScale(player: ServerPlayer) {
        val attr = player.getAttribute(Attributes.SCALE) ?: return
        if (attr.hasModifier(ARMOR_SCALE_MODIFIER_ID)) {
            attr.removeModifier(ARMOR_SCALE_MODIFIER_ID)
        }
    }

    fun acquireOwnership(server: MinecraftServer, player: ServerPlayer, suitUuid: UUID): Boolean =
        ownershipTracker.tryAcquire(suitUuid, player.uuid) { otherUuid, targetSuitUuid ->
            val otherPlayer = server.playerList.getPlayer(otherUuid)
            if (otherPlayer == null || !SuitFlightController.canOperateAsPlayer(otherPlayer.isSpectator, otherPlayer.isAlive, otherPlayer.isDeadOrDying)) {
                false
            } else {
                val otherChest = otherPlayer.getItemBySlot(EquipmentSlot.CHEST)
                SuitCarrierCodec.readActiveFromStack(otherChest)?.identity?.suitUuid == targetSuitUuid
            }
        }

    fun warnDuplicateSuit(
        player: ServerPlayer,
        displayName: String,
        suitUuid: UUID,
        nowMs: Long = CombatTagTracker.monotonicMillis()
    ) {
        val lastWarn = lastDuplicateWarnMs[player.uuid]
        if (lastWarn != null && (nowMs - lastWarn) in 0L until DUPLICATE_WARN_INTERVAL_MS) return
        lastDuplicateWarnMs[player.uuid] = nowMs
        SuitTelemetryApi.publishActionBar(
            player,
            HudChannelPriority.CRITICAL_ALERT,
            2_500L,
            Component.literal("[$displayName] 중복 식별자(${suitUuid.toString().take(8)}) 감지: 가동 차단")
                .withStyle(ChatFormatting.RED)
        )
        SuitCoreRuntime.logger.warn(
            "Blocked duplicate active suit UUID {} on wearer {} ({})",
            suitUuid, player.name.string, player.uuid
        )
    }

    fun warnUnregisteredSuit(
        player: ServerPlayer,
        displayName: String,
        suitUuid: UUID,
        nowMs: Long = CombatTagTracker.monotonicMillis()
    ) {
        val lastWarn = lastUnregisteredWarnMs[player.uuid]
        if (lastWarn != null && (nowMs - lastWarn) in 0L until UNREGISTERED_WARN_INTERVAL_MS) return
        lastUnregisteredWarnMs[player.uuid] = nowMs
        SuitTelemetryApi.publishActionBar(
            player,
            HudChannelPriority.CRITICAL_ALERT,
            2_500L,
            Component.literal("[$displayName] 미등록 슈트(${suitUuid.toString().take(8)}): 검증 실패로 가동이 차단되었습니다.")
                .withStyle(ChatFormatting.RED)
        )
        SuitCoreRuntime.logger.warn(
            "Blocked unregistered suit UUID {} on wearer {} ({}) (no row in PostgreSQL suits)",
            suitUuid, player.name.string, player.uuid
        )
    }

    fun flushPlayerCarrierState(player: ServerPlayer, nowMs: Long) {
        val chest = player.getItemBySlot(EquipmentSlot.CHEST)
        if (chest.isEmpty || chest.item !is ExosuitCarrierItem) return
        val liveCustomData = chest.get(DataComponents.CUSTOM_DATA) ?: return
        val liveCarrier = SuitCarrierCodec.readFromCustomData(liveCustomData) ?: return
        if (liveCarrier.destroyed) return

        val cached = wornCache[player.uuid]?.takeIf {
            !it.carrier.destroyed && it.carrier.identity.suitUuid == liveCarrier.identity.suitUuid
        }
        val baseState = SuitFlightController.selectAuthoritativeFlushState(
            cachedCustomDataRef = cached?.customDataRef,
            liveCustomDataRef = liveCustomData,
            cachedState = cached?.carrier?.runtimeState,
            liveCarrierState = liveCarrier.runtimeState
        ) ?: return

        val flushed = ImpulseThrusterPhysics.advanceState(baseState, nowMs, liveCarrier.bakedSpec)
        SuitCarrierCodec.updateRuntimeState(chest, flushed)
    }

    private fun triggerAsyncDestroyReconciliation(
        activeServer: MinecraftServer?,
        player: ServerPlayer,
        suitUuid: UUID,
        onEvicted: (UUID) -> Unit
    ) {
        val handle = DatabaseManager.handleOrNull()
        if (handle == null) {
            wornCache[player.uuid]?.takeIf { it.carrier.identity.suitUuid == suitUuid }?.reconcileInFlight = false
            return
        }
        val server = activeServer ?: player.level().server
        val playerUuid = player.uuid
        SuitCoreRuntime.ioScope.launch {
            try {
                val record = SuitService(handle).getSuit(suitUuid)
                val action = SuitFlightController.classifyReconcileRecord(record?.status)

                server.execute {
                    val livePlayer = server.playerList.getPlayer(playerUuid)
                    val cached = wornCache[playerUuid]?.takeIf { it.carrier.identity.suitUuid == suitUuid }

                    when (action) {
                        SuitReconcileAction.MARK_VERIFIED_ACTIVE -> {
                            if (cached != null) {
                                cached.reconcileState = SuitReconcileState.VERIFIED_ACTIVE
                                cached.reconcileInFlight = false
                            }
                        }

                        SuitReconcileAction.BLOCK_UNREGISTERED -> {
                            if (cached != null) {
                                cached.reconcileState = SuitReconcileState.UNREGISTERED_BLOCKED
                                cached.reconcileInFlight = false
                            }
                            if (livePlayer != null && livePlayer === player) {
                                if (SuitCombatModeController.isInCombatMode(playerUuid)) {
                                    SuitCombatModeController.exitCombatMode(livePlayer, notify = false)
                                }
                                clearArmorScale(livePlayer)
                                val displayName = cached?.carrier?.identity?.displayName ?: "Suit"
                                warnUnregisteredSuit(livePlayer, displayName, suitUuid)
                            }
                        }

                        SuitReconcileAction.PURGE_DESTROYED -> {
                            if (livePlayer != null && ServerSessionGuard.isLivePlayer(livePlayer)) {
                                var purged = false
                                val chest = livePlayer.getItemBySlot(EquipmentSlot.CHEST)
                                if (SuitCarrierCodec.readFromStack(chest)?.identity?.suitUuid == suitUuid) {
                                    SuitCarrierCodec.markDestroyed(chest)
                                    livePlayer.setItemSlot(EquipmentSlot.CHEST, ItemStack.EMPTY)
                                    purged = true
                                }
                                val inv = livePlayer.inventory
                                for (slot in 0 until Inventory.INVENTORY_SIZE) {
                                    val stack = inv.getItem(slot)
                                    if (SuitCarrierCodec.readFromStack(stack)?.identity?.suitUuid == suitUuid) {
                                        SuitCarrierCodec.markDestroyed(stack)
                                        inv.setItem(slot, ItemStack.EMPTY)
                                        purged = true
                                    }
                                }
                                val offhand = livePlayer.getItemBySlot(EquipmentSlot.OFFHAND)
                                if (SuitCarrierCodec.readFromStack(offhand)?.identity?.suitUuid == suitUuid) {
                                    SuitCarrierCodec.markDestroyed(offhand)
                                    livePlayer.setItemSlot(EquipmentSlot.OFFHAND, ItemStack.EMPTY)
                                    purged = true
                                }
                                val carried = livePlayer.containerMenu.carried
                                if (!carried.isEmpty && SuitCarrierCodec.readFromStack(carried)?.identity?.suitUuid == suitUuid) {
                                    SuitCarrierCodec.markDestroyed(carried)
                                    livePlayer.containerMenu.carried = ItemStack.EMPTY
                                    purged = true
                                }
                                if (purged) {
                                    livePlayer.inventory.setChanged()
                                    if (SuitCombatModeController.isInCombatMode(playerUuid)) {
                                        SuitCombatModeController.exitCombatMode(livePlayer, notify = false)
                                    }
                                    clearArmorScale(livePlayer)
                                    evictPlayer(playerUuid)
                                    onEvicted(playerUuid)
                                    livePlayer.sendSystemMessage(
                                        Component.literal(
                                            "[Suit] 크래시 롤백 복구: 이미 영구 파괴된 슈트(${suitUuid.toString().take(8)})가 소거되었습니다."
                                        ).withStyle(ChatFormatting.RED)
                                    )
                                    SuitCoreRuntime.logger.warn(
                                        "Reconciled crash-rolled-back DESTROYED suit {} on player {}",
                                        suitUuid, playerUuid
                                    )
                                } else if (cached != null) {
                                    cached.reconcileInFlight = false
                                }
                            } else if (cached != null) {
                                cached.reconcileInFlight = false
                            }
                        }
                    }
                }
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: Exception) {
                server.execute {
                    wornCache[playerUuid]?.takeIf { it.carrier.identity.suitUuid == suitUuid }?.reconcileInFlight = false
                }
                SuitCoreRuntime.logger.debug("Failed async DESTROYED reconciliation for suit {}; will retry", suitUuid, ex)
            }
        }
    }
}
