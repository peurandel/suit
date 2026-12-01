package prd.minecraft.suit.exosuit

import kotlinx.coroutines.launch
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents
import net.minecraft.ChatFormatting
import net.minecraft.core.component.DataComponents
import net.minecraft.network.chat.Component
import net.minecraft.resources.Identifier
import net.minecraft.server.MinecraftServer
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.entity.EquipmentSlot
import net.minecraft.world.entity.ai.attributes.AttributeModifier
import net.minecraft.world.entity.ai.attributes.Attributes
import net.minecraft.world.entity.player.Inventory
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.component.CustomData
import net.minecraft.world.phys.Vec3
import prd.minecraft.suit.Suit
import prd.minecraft.suit.bazaar.BazaarCoordinator
import prd.minecraft.suit.config.DynamicParameterRegistry
import prd.minecraft.suit.database.DatabaseManager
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

    @Synchronized
    fun tryAcquire(
        suitUuid: UUID,
        wearerUuid: UUID,
        isWearerStillActive: (existingWearerUuid: UUID, suitUuid: UUID) -> Boolean = { _, _ -> true }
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
 * - [PENDING]: DB check not yet confirmed (or failed transiently and eligible for retry).
 * - [VERIFIED_ACTIVE]: PostgreSQL confirmed `status = 'ACTIVE'`.
 * - [UNREGISTERED_BLOCKED]: PostgreSQL is online but has no row for this `suit_uuid`; operation
 *   is blocked without deleting the item so manual/legacy items are protected from accidental purge.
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
 * Server-thread Impulse flight controller & ActionBar HUD (Phase 2.5 Hardened Carrier SSOT).
 *
 * Guarantees:
 * - Zero unworn suit heap residency and zero destroyed-suit UUID retention: only online players
 *   actively wearing an exosuit hold a reference-keyed [CachedWornCarrier] entry, evicted on
 *   unequip, death, disconnect, and shutdown.
 * - Per-tick overhead stays O(1) without NBT deep copies via `CustomData` reference identity (`===`).
 *   Slow-path NBT parsing triggers only when `CustomData` actually changes (equip, reconnect,
 *   Impulse, weapon fire, refuel, cipher edit), and schedules async DB `DESTROYED` reconciliation
 *   until PostgreSQL confirms `ACTIVE` (`C-3`).
 * - Duplicate `suit_uuid` collisions allow at most one active wearer and block duplicate instances.
 * - Disconnect and shutdown flush lazy runtime telemetry back to `CUSTOM_DATA["suit"]` using the
 *   freshest NBT state so weapon fuel/heat mutations are never rolled back (`C-8`).
 */
object SuitFlightController {
    private class CachedWornCarrier(
        val customDataRef: CustomData,
        val carrier: SuitCarrierData,
        @Volatile var reconcileState: SuitReconcileState = SuitReconcileState.PENDING,
        @Volatile var reconcileInFlight: Boolean = false,
        @Volatile var lastReconcileAttemptMs: Long = 0L,
        val equippedAtMs: Long = System.currentTimeMillis()
    )

    const val COMBAT_UNEQUIP_LOCK_MS: Long = 10_000L
    const val EQUIP_WARMUP_MS: Long = 3_000L
    private const val DUPLICATE_WARN_INTERVAL_MS: Long = 5_000L
    private const val UNREGISTERED_WARN_INTERVAL_MS: Long = 5_000L
    private const val RECONCILE_RETRY_BACKOFF_MS: Long = 5_000L
    private val ARMOR_SCALE_MODIFIER_ID: Identifier = Identifier.parse("${Suit.MOD_ID}:armor_scale_modifier")

    @Volatile
    private var activeServer: MinecraftServer? = null
    private val wornCache = ConcurrentHashMap<UUID, CachedWornCarrier>()
    private val ownershipTracker = ActiveSuitOwnershipTracker()
    private val lastSneakAirTrigger = ConcurrentHashMap<UUID, Long>()
    private val lastDuplicateWarnMs = ConcurrentHashMap<UUID, Long>()
    private val lastUnregisteredWarnMs = ConcurrentHashMap<UUID, Long>()
    private val lastCombatActivityMs = ConcurrentHashMap<UUID, Long>()

    /**
     * Pure deterministic unequip/swap policy (`H-2`, `H-5`):
     * - Creative players bypass unequip restrictions.
     * - Players within [COMBAT_UNEQUIP_LOCK_MS] (10s) of taking/dealing damage or offensive weapon use cannot unequip/swap.
     * - Non-flying players in mid-air cannot unequip/swap suits (blocks hotbar multi-suit air swapping and fall-death dodge).
     */
    fun evaluateUnequipBlockReason(
        isCreative: Boolean,
        mayFly: Boolean,
        onGround: Boolean,
        lastCombatMs: Long?,
        nowMs: Long
    ): SuitUnequipBlockReason? {
        if (isCreative) return null
        if (lastCombatMs != null) {
            val elapsed = nowMs - lastCombatMs
            if (elapsed in 0L until COMBAT_UNEQUIP_LOCK_MS) {
                return SuitUnequipBlockReason.CombatTagged(COMBAT_UNEQUIP_LOCK_MS - elapsed)
            }
        }
        if (!onGround && !mayFly) {
            return SuitUnequipBlockReason.MidAir
        }
        return null
    }

    /**
     * Pure deterministic suit equip warmup calculation (`H-5`):
     * Newly equipped or swapped suits must complete a 3-second boot warmup before thrusters/weapons fire.
     */
    fun remainingEquipWarmupMs(equippedAtMs: Long?, nowMs: Long): Long {
        if (equippedAtMs == null) return 0L
        val elapsed = nowMs - equippedAtMs
        return if (elapsed in 0L until EQUIP_WARMUP_MS) EQUIP_WARMUP_MS - elapsed else 0L
    }

    fun recordCombatActivity(playerUuid: UUID, nowMs: Long = System.currentTimeMillis()) {
        lastCombatActivityMs[playerUuid] = nowMs
        // Lazily prune expired combat tags when map grows large.
        if (lastCombatActivityMs.size > 512) {
            lastCombatActivityMs.entries.removeIf { (_, ts) -> (nowMs - ts) >= COMBAT_UNEQUIP_LOCK_MS }
        }
    }

    fun checkUnequipAllowed(
        player: ServerPlayer,
        notify: Boolean = true,
        nowMs: Long = System.currentTimeMillis()
    ): Boolean {
        val reason = evaluateUnequipBlockReason(
            isCreative = player.isCreative,
            mayFly = player.abilities.mayfly,
            onGround = player.onGround(),
            lastCombatMs = lastCombatActivityMs[player.uuid],
            nowMs = nowMs
        ) ?: return true

        if (notify) {
            val msg = when (reason) {
                is SuitUnequipBlockReason.CombatTagged -> {
                    val sec = String.format("%.1f", reason.remainingMs / 1000.0)
                    "[Suit] 전투/피격 태그 중에는 슈트를 탈착·교체할 수 없습니다. (${sec}초 남음)"
                }
                SuitUnequipBlockReason.MidAir ->
                    "[Suit] 공중에서는 슈트를 탈착·교체할 수 없습니다. 착지 후 시도하세요."
            }
            player.sendOverlayMessage(Component.literal(msg).withStyle(ChatFormatting.RED))
        }
        return false
    }

    fun getRemainingEquipWarmupMs(player: ServerPlayer, nowMs: Long = System.currentTimeMillis()): Long {
        if (player.isCreative) return 0L
        val cached = wornCache[player.uuid] ?: return 0L
        return remainingEquipWarmupMs(cached.equippedAtMs, nowMs)
    }

    /**
     * Pure deterministic DB reconciliation outcome classifier (`C-3`).
     */
    fun classifyReconcileRecord(statusOrNull: SuitStatus?): SuitReconcileAction = when (statusOrNull) {
        null -> SuitReconcileAction.BLOCK_UNREGISTERED
        SuitStatus.ACTIVE -> SuitReconcileAction.MARK_VERIFIED_ACTIVE
        SuitStatus.DESTROYED -> SuitReconcileAction.PURGE_DESTROYED
    }

    /**
     * Pure deterministic check for whether a player can operate a suit (`C-9`).
     */
    fun canOperateAsPlayer(isSpectator: Boolean, isAlive: Boolean, isDeadOrDying: Boolean): Boolean =
        !isSpectator && isAlive && !isDeadOrDying

    /**
     * Pure deterministic check for whether a cached carrier's `reconcileState` should be inherited
     * when its `CustomData` changes (`C-3`). Defaults to [SuitReconcileState.PENDING] (never `true`).
     */
    fun inheritReconcileState(
        previousSuitUuid: UUID?,
        previousState: SuitReconcileState?,
        currentSuitUuid: UUID
    ): SuitReconcileState =
        if (previousSuitUuid == currentSuitUuid && previousState != null) previousState
        else SuitReconcileState.PENDING

    /**
     * Pure deterministic selector choosing the authoritative runtime state on disconnect flush (`C-8`).
     * If `cachedCustomDataRef !== liveCustomDataRef`, always prefers [liveCarrierState] so weapon/tactical
     * fuel and heat mutations written to NBT are never rolled back by a stale cache entry.
     */
    fun selectAuthoritativeFlushState(
        cachedCustomDataRef: Any?,
        liveCustomDataRef: Any?,
        cachedState: SuitFlightState?,
        liveCarrierState: SuitFlightState?
    ): SuitFlightState? = when {
        cachedCustomDataRef != null && cachedCustomDataRef === liveCustomDataRef && cachedState != null -> cachedState
        liveCarrierState != null -> liveCarrierState
        else -> cachedState
    }

    fun register() {
        ServerLifecycleEvents.SERVER_STARTED.register { server ->
            activeServer = server
        }

        ServerLifecycleEvents.SERVER_STOPPING.register {
            val nowMs = System.currentTimeMillis()
            activeServer?.playerList?.players?.forEach { player ->
                SuitCombatModeController.exitCombatMode(player, notify = false)
                flushPlayerCarrierState(player, nowMs)
                clearArmorScale(player)
            }
            activeServer = null
            wornCache.clear()
            ownershipTracker.clear()
            lastSneakAirTrigger.clear()
            lastDuplicateWarnMs.clear()
            lastUnregisteredWarnMs.clear()
            lastCombatActivityMs.clear()
            SuitWeaponController.clearAllState()
            SuitCombatModeController.clearAll()
        }

        ServerPlayConnectionEvents.DISCONNECT.register { handler, _ ->
            val player = handler.player
            SuitCombatModeController.clearPlayer(player.uuid)
            flushPlayerCarrierState(player, System.currentTimeMillis())
            clearArmorScale(player)
            evictPlayer(player.uuid)
            SuitWeaponController.clearPlayerState(player.uuid)
        }

        ServerTickEvents.END_SERVER_TICK.register { server ->
            activeServer = server
            val tickCount = server.tickCount
            val nowMs = System.currentTimeMillis()
            val params = DynamicParameterRegistry.snapshot()

            for (player in server.playerList.players) {
                if (!canOperateAsPlayer(player.isSpectator, player.isAlive, player.isDeadOrDying)) {
                    if (SuitCombatModeController.isInCombatMode(player.uuid)) {
                        SuitCombatModeController.exitCombatMode(player, notify = false)
                    }
                    clearArmorScale(player)
                    evictPlayer(player.uuid)
                    continue
                }

                val chest = player.getItemBySlot(EquipmentSlot.CHEST)
                val carrier = resolveWornCarrier(player, chest, nowMs) ?: continue

                if (isSuitBlockedUnregistered(player.uuid, carrier.identity.suitUuid)) {
                    clearArmorScale(player)
                    warnUnregisteredSuit(player, carrier.identity.displayName, carrier.identity.suitUuid, nowMs)
                    continue
                }

                if (!acquireOwnership(server, player, carrier.identity.suitUuid)) {
                    warnDuplicateSuit(player, carrier.identity.displayName, carrier.identity.suitUuid, nowMs)
                    continue
                }

                // Trigger Impulse when sneaking mid-air with upward jump momentum (simple vanilla-friendly gesture)
                if (player.isShiftKeyDown && !player.onGround() && player.deltaMovement.y > 0.25) {
                    val lastTrigger = lastSneakAirTrigger[player.uuid] ?: 0L
                    if (nowMs - lastTrigger >= params.sneakJumpCooldownMs) {
                        tryTriggerImpulse(player, nowMs, bypassCooldown = false)
                    }
                }

                // Refresh lightweight ActionBar HUD using zero-copy cached carrier (no NBT write on tick).
                if (tickCount % params.hudIntervalTicks == 0) {
                    val liveCarrier = resolveWornCarrier(player, player.getItemBySlot(EquipmentSlot.CHEST), nowMs)
                        ?: continue
                    if (isSuitBlockedUnregistered(player.uuid, liveCarrier.identity.suitUuid)) continue
                    val advanced = ImpulseThrusterPhysics.advanceState(
                        liveCarrier.runtimeState,
                        nowMs,
                        liveCarrier.bakedSpec
                    )
                    sendHud(player, liveCarrier.identity, advanced, liveCarrier.bakedSpec)
                }
            }
        }
    }

    fun tryTriggerImpulse(
        player: ServerPlayer,
        nowMs: Long = System.currentTimeMillis(),
        bypassCooldown: Boolean = false
    ): Boolean {
        if (!canOperateAsPlayer(player.isSpectator, player.isAlive, player.isDeadOrDying)) {
            return false
        }

        val chest = player.getItemBySlot(EquipmentSlot.CHEST)
        if (chest.isEmpty || chest.item !is ExosuitCarrierItem) {
            clearArmorScale(player)
            evictPlayer(player.uuid)
            player.sendSystemMessage(Component.literal("[Suit] 외골격 슈트를 흉갑 슬롯에 착용해야 합니다."))
            return false
        }

        // Always route through resolveWornCarrier so first-tick /suit impulse triggers
        // syncArmorScale and DB DESTROYED reconciliation instead of bypassing them (C-3).
        val rawCarrier = resolveWornCarrier(player, chest, nowMs)
        if (rawCarrier == null || rawCarrier.destroyed) {
            clearArmorScale(player)
            evictPlayer(player.uuid)
            val name = SuitCarrierCodec.readFromStack(chest)?.identity?.displayName ?: "Suit"
            player.sendOverlayMessage(
                Component.literal("[$name] 유효하지 않거나 파괴된 슈트입니다.").withStyle(ChatFormatting.RED)
            )
            return false
        }

        if (isSuitBlockedUnregistered(player.uuid, rawCarrier.identity.suitUuid)) {
            clearArmorScale(player)
            warnUnregisteredSuit(player, rawCarrier.identity.displayName, rawCarrier.identity.suitUuid, nowMs)
            return false
        }

        // H-5: enforce equip warmup after suit equip/swap and internal cooldown floor.
        val warmupRemaining = getRemainingEquipWarmupMs(player, nowMs)
        if (warmupRemaining > 0L) {
            val sec = String.format("%.1f", warmupRemaining / 1000.0)
            player.sendOverlayMessage(
                Component.literal("[${rawCarrier.identity.displayName}] 기동 워밍업 중... (${sec}초)")
                    .withStyle(ChatFormatting.YELLOW)
            )
            return false
        }

        val params = DynamicParameterRegistry.snapshot()
        if (!bypassCooldown) {
            val lastTrigger = lastSneakAirTrigger[player.uuid] ?: 0L
            if (nowMs - lastTrigger < params.sneakJumpCooldownMs) {
                return false
            }
        }

        val server = activeServer ?: player.level().server
        if (!acquireOwnership(server, player, rawCarrier.identity.suitUuid)) {
            warnDuplicateSuit(player, rawCarrier.identity.displayName, rawCarrier.identity.suitUuid, nowMs)
            return false
        }

        // INV-CIPHER-KEY: enforce physical CipherKeyItem authorization for encrypted suits.
        val heldKeys = if (rawCarrier.cipher.isEncrypted) CipherKeyAuthorization.collectHeldKeyUuids(player) else emptySet()
        if (!CipherKeyAuthorization.canOperateSuit(rawCarrier.cipher, heldKeys)) {
            val shortKey = rawCarrier.cipher.encryptionUuid.toString().take(8)
            player.sendOverlayMessage(
                Component.literal("[${rawCarrier.identity.displayName}] 암호 잠금: 키 [$shortKey]가 필요합니다.")
                    .withStyle(ChatFormatting.LIGHT_PURPLE)
            )
            return false
        }

        val dimId = player.level().dimension().identifier().toString()
        val atmosphere = params.atmosphereForDimension(dimId)

        val evaluation = ImpulseThrusterPhysics.tryImpulse(
            current = rawCarrier.runtimeState,
            altitudeY = player.y,
            nowMs = nowMs,
            bakedSpec = rawCarrier.bakedSpec,
            atmosphere = atmosphere,
            maxThrustDensityCap = params.maxThrustDensityCap
        )

        if (!evaluation.succeeded) {
            val reasonText = when (evaluation.failureReason) {
                ImpulseFailureReason.OVERHEATED -> {
                    val recoveryTarget = (rawCarrier.bakedSpec.maxHeat * ImpulseThrusterPhysics.OVERHEAT_RECOVERY_RATIO).toInt()
                    if (evaluation.state.overheated) "과열 잠금! ${recoveryTarget}°C 이하로 냉각 필요" else "과열 임계 초과! 냉각 대기 중"
                }
                ImpulseFailureReason.NO_CHARGES -> "Impulse 충전 대기 중"
                ImpulseFailureReason.INSUFFICIENT_FUEL -> "연료 부족"
                ImpulseFailureReason.CIPHER_LOCKED -> "암호 키 필요"
                null -> "추진 불가"
            }
            player.sendOverlayMessage(
                Component.literal("[${rawCarrier.identity.displayName}] $reasonText").withStyle(ChatFormatting.RED)
            )
            return false
        }

        lastSneakAirTrigger[player.uuid] = nowMs

        // Persist updated runtime_state directly into the carrier ItemStack on discrete Impulse firing.
        SuitCarrierCodec.updateRuntimeState(chest, evaluation.state)
        notifyCarrierRuntimeUpdated(player, chest, evaluation.state)

        val look = player.lookAngle
        val speed = rawCarrier.bakedSpec.baseThrustSpeed * evaluation.effectiveThrustMultiplier
        val boost = Vec3(
            look.x * speed,
            maxOf(
                rawCarrier.bakedSpec.verticalLift * evaluation.effectiveThrustMultiplier,
                look.y * speed + params.minVerticalBoostOffset
            ),
            look.z * speed
        )
        player.deltaMovement = boost
        player.needsSync = true
        player.syncVelocity = true
        player.resetFallDistance()
        sendHud(player, rawCarrier.identity, evaluation.state, rawCarrier.bakedSpec)
        return true
    }

    /**
     * Synchronizes [wornCache] immediately after an out-of-band NBT runtime update (such as
     * weapon firing, tactical activation, or thermal feedback heat drain) so disconnect flush
     * can never overwrite fresh fuel/heat values with a stale cached snapshot (`C-8`).
     */
    fun notifyCarrierRuntimeUpdated(
        player: ServerPlayer,
        chest: ItemStack,
        updatedState: SuitFlightState
    ) {
        val updatedCustomData = chest.get(DataComponents.CUSTOM_DATA) ?: return
        val existing = wornCache[player.uuid]
        val liveCarrier = SuitCarrierCodec.readFromCustomData(updatedCustomData) ?: return
        val nextCarrier = liveCarrier.copy(runtimeState = updatedState)
        val inheritedState = inheritReconcileState(
            previousSuitUuid = existing?.carrier?.identity?.suitUuid,
            previousState = existing?.reconcileState,
            currentSuitUuid = nextCarrier.identity.suitUuid
        )
        val sameSuit = existing != null && existing.carrier.identity.suitUuid == nextCarrier.identity.suitUuid
        wornCache[player.uuid] = CachedWornCarrier(
            customDataRef = updatedCustomData,
            carrier = nextCarrier,
            reconcileState = inheritedState,
            reconcileInFlight = if (sameSuit) existing.reconcileInFlight else false,
            lastReconcileAttemptMs = if (sameSuit) existing.lastReconcileAttemptMs else 0L,
            equippedAtMs = if (sameSuit) existing.equippedAtMs else System.currentTimeMillis()
        )
    }

    /**
     * Evaluates lazy-advanced telemetry from the currently worn `ItemStack` of an online player.
     * Returns null when the suit is unworn or destroyed (zero unworn heap state retention).
     */
    fun getStateSnapshot(suitUuid: UUID, nowMs: Long = System.currentTimeMillis()): SuitFlightState? {
        val server = activeServer ?: return null
        val ownerUuid = ownershipTracker.ownerOf(suitUuid)
        if (ownerUuid != null) {
            val owner = server.playerList.getPlayer(ownerUuid)
            if (owner != null) {
                val carrier = resolveWornCarrier(owner, owner.getItemBySlot(EquipmentSlot.CHEST), nowMs)
                if (carrier != null && carrier.identity.suitUuid == suitUuid) {
                    return ImpulseThrusterPhysics.advanceState(carrier.runtimeState, nowMs, carrier.bakedSpec)
                }
            }
        }
        for (player in server.playerList.players) {
            val carrier = resolveWornCarrier(player, player.getItemBySlot(EquipmentSlot.CHEST), nowMs) ?: continue
            if (carrier.identity.suitUuid == suitUuid) {
                return ImpulseThrusterPhysics.advanceState(carrier.runtimeState, nowMs, carrier.bakedSpec)
            }
        }
        return null
    }

    fun clearPlayerTriggerState(playerUuid: UUID) {
        evictPlayer(playerUuid)
    }

    /**
     * Immediately clears transient armor scale and worn runtime state upon explicit unequip.
     */
    fun onSuitUnequipped(player: ServerPlayer) {
        clearArmorScale(player)
        evictPlayer(player.uuid)
    }

    /**
     * Returns true when PostgreSQL confirmed that [suitUuid] has no registered `suits` row (`C-3`).
     */
    fun isSuitBlockedUnregistered(playerUuid: UUID, suitUuid: UUID): Boolean {
        val cached = wornCache[playerUuid] ?: return false
        return cached.carrier.identity.suitUuid == suitUuid &&
            cached.reconcileState == SuitReconcileState.UNREGISTERED_BLOCKED
    }

    /**
     * Enforces `INV-CORE-ONCE` duplicate `suit_uuid` exclusivity, `C-3` unregistered suit blocking,
     * and `C-9` spectator/dead blocking for weapon firing, combat mode, and armor defense mitigation.
     */
    fun isActiveAuthorizedWearer(player: ServerPlayer, suitUuid: UUID): Boolean {
        if (!canOperateAsPlayer(player.isSpectator, player.isAlive, player.isDeadOrDying)) {
            return false
        }
        val chest = player.getItemBySlot(EquipmentSlot.CHEST)
        val resolved = resolveWornCarrier(player, chest, System.currentTimeMillis()) ?: return false
        if (resolved.identity.suitUuid != suitUuid) return false
        if (isSuitBlockedUnregistered(player.uuid, suitUuid)) {
            warnUnregisteredSuit(player, resolved.identity.displayName, suitUuid, System.currentTimeMillis())
            return false
        }
        val server = activeServer ?: player.level().server
        return acquireOwnership(server, player, suitUuid)
    }

    private fun evictPlayer(playerUuid: UUID) {
        wornCache.remove(playerUuid)
        ownershipTracker.releaseWearer(playerUuid)
        lastSneakAirTrigger.remove(playerUuid)
        lastDuplicateWarnMs.remove(playerUuid)
        lastUnregisteredWarnMs.remove(playerUuid)
    }

    private fun resolveWornCarrier(
        player: ServerPlayer,
        chest: ItemStack,
        nowMs: Long = System.currentTimeMillis()
    ): SuitCarrierData? {
        if (!canOperateAsPlayer(player.isSpectator, player.isAlive, player.isDeadOrDying)) {
            if (SuitCombatModeController.isInCombatMode(player.uuid)) {
                SuitCombatModeController.exitCombatMode(player, notify = false)
            }
            clearArmorScale(player)
            evictPlayer(player.uuid)
            return null
        }

        if (chest.isEmpty || chest.item !is ExosuitCarrierItem) {
            if (SuitCombatModeController.isInCombatMode(player.uuid)) {
                SuitCombatModeController.exitCombatMode(player, notify = false)
            }
            clearArmorScale(player)
            evictPlayer(player.uuid)
            return null
        }

        val customData = chest.get(DataComponents.CUSTOM_DATA)
        if (customData == null) {
            clearArmorScale(player)
            evictPlayer(player.uuid)
            return null
        }

        val existing = wornCache[player.uuid]
        if (existing != null && existing.customDataRef === customData) {
            if (existing.carrier.destroyed) {
                clearArmorScale(player)
                evictPlayer(player.uuid)
                return null
            }
            if (existing.reconcileState == SuitReconcileState.PENDING &&
                !existing.reconcileInFlight &&
                (nowMs - existing.lastReconcileAttemptMs) >= RECONCILE_RETRY_BACKOFF_MS
            ) {
                existing.reconcileInFlight = true
                existing.lastReconcileAttemptMs = nowMs
                triggerAsyncDestroyReconciliation(player, existing.carrier.identity.suitUuid)
            }
            return existing.carrier
        }

        // Slow path: CustomData component changed (equip, reconnect, Impulse, weapon fire, refuel, cipher edit).
        val parsed = SuitCarrierCodec.readFromCustomData(customData)
        if (parsed == null || parsed.destroyed) {
            clearArmorScale(player)
            evictPlayer(player.uuid)
            return null
        }

        val sameSuit = existing != null && existing.carrier.identity.suitUuid == parsed.identity.suitUuid
        val inheritedState = inheritReconcileState(
            previousSuitUuid = existing?.carrier?.identity?.suitUuid,
            previousState = existing?.reconcileState,
            currentSuitUuid = parsed.identity.suitUuid
        )
        val shouldStartReconcile = inheritedState == SuitReconcileState.PENDING &&
            !(sameSuit && existing.reconcileInFlight)
        val entry = CachedWornCarrier(
            customDataRef = customData,
            carrier = parsed,
            reconcileState = inheritedState,
            reconcileInFlight = if (shouldStartReconcile) true else (sameSuit && existing.reconcileInFlight),
            lastReconcileAttemptMs = if (shouldStartReconcile) nowMs else (if (sameSuit) existing.lastReconcileAttemptMs else 0L),
            equippedAtMs = if (sameSuit) existing.equippedAtMs else nowMs
        )
        wornCache[player.uuid] = entry
        if (inheritedState == SuitReconcileState.UNREGISTERED_BLOCKED) {
            clearArmorScale(player)
        } else {
            syncArmorScale(player, parsed.loadout?.scaleModifier ?: 1.0)
        }
        if (shouldStartReconcile) {
            triggerAsyncDestroyReconciliation(player, parsed.identity.suitUuid)
        }
        return parsed
    }

    private fun syncArmorScale(player: ServerPlayer, scaleModifier: Double) {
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

    private fun clearArmorScale(player: ServerPlayer) {
        val attr = player.getAttribute(Attributes.SCALE) ?: return
        if (attr.hasModifier(ARMOR_SCALE_MODIFIER_ID)) {
            attr.removeModifier(ARMOR_SCALE_MODIFIER_ID)
        }
    }

    private fun acquireOwnership(server: MinecraftServer, player: ServerPlayer, suitUuid: UUID): Boolean =
        ownershipTracker.tryAcquire(suitUuid, player.uuid) { otherUuid, targetSuitUuid ->
            val otherPlayer = server.playerList.getPlayer(otherUuid)
            if (otherPlayer == null || !canOperateAsPlayer(otherPlayer.isSpectator, otherPlayer.isAlive, otherPlayer.isDeadOrDying)) {
                false
            } else {
                val otherChest = otherPlayer.getItemBySlot(EquipmentSlot.CHEST)
                SuitCarrierCodec.readActiveFromStack(otherChest)?.identity?.suitUuid == targetSuitUuid
            }
        }

    private fun warnDuplicateSuit(player: ServerPlayer, displayName: String, suitUuid: UUID, nowMs: Long) {
        val lastWarn = lastDuplicateWarnMs[player.uuid] ?: 0L
        if (nowMs - lastWarn < DUPLICATE_WARN_INTERVAL_MS) return
        lastDuplicateWarnMs[player.uuid] = nowMs
        player.sendOverlayMessage(
            Component.literal("[$displayName] 중복 식별자(${suitUuid.toString().take(8)}) 감지: 가동 차단")
                .withStyle(ChatFormatting.RED)
        )
        Suit.logger.warn(
            "Blocked duplicate active suit UUID {} on wearer {} ({})",
            suitUuid, player.name.string, player.uuid
        )
    }

    private fun warnUnregisteredSuit(player: ServerPlayer, displayName: String, suitUuid: UUID, nowMs: Long) {
        val lastWarn = lastUnregisteredWarnMs[player.uuid] ?: 0L
        if (nowMs - lastWarn < UNREGISTERED_WARN_INTERVAL_MS) return
        lastUnregisteredWarnMs[player.uuid] = nowMs
        player.sendOverlayMessage(
            Component.literal("[$displayName] 미등록 슈트 식별자(${suitUuid.toString().take(8)}): DB 검증 실패로 가동이 차단되었습니다.")
                .withStyle(ChatFormatting.RED)
        )
        Suit.logger.warn(
            "Blocked unregistered suit UUID {} on wearer {} ({}) (no row in PostgreSQL suits)",
            suitUuid, player.name.string, player.uuid
        )
    }

    private fun flushPlayerCarrierState(player: ServerPlayer, nowMs: Long) {
        val chest = player.getItemBySlot(EquipmentSlot.CHEST)
        if (chest.isEmpty || chest.item !is ExosuitCarrierItem) return
        val liveCustomData = chest.get(DataComponents.CUSTOM_DATA) ?: return
        val liveCarrier = SuitCarrierCodec.readFromCustomData(liveCustomData) ?: return
        if (liveCarrier.destroyed) return

        val cached = wornCache[player.uuid]?.takeIf {
            !it.carrier.destroyed && it.carrier.identity.suitUuid == liveCarrier.identity.suitUuid
        }
        val baseState = selectAuthoritativeFlushState(
            cachedCustomDataRef = cached?.customDataRef,
            liveCustomDataRef = liveCustomData,
            cachedState = cached?.carrier?.runtimeState,
            liveCarrierState = liveCarrier.runtimeState
        ) ?: return

        val flushed = ImpulseThrusterPhysics.advanceState(baseState, nowMs, liveCarrier.bakedSpec)
        SuitCarrierCodec.updateRuntimeState(chest, flushed)
    }

    private fun triggerAsyncDestroyReconciliation(player: ServerPlayer, suitUuid: UUID) {
        val handle = DatabaseManager.handleOrNull()
        if (handle == null) {
            wornCache[player.uuid]?.takeIf { it.carrier.identity.suitUuid == suitUuid }?.reconcileInFlight = false
            return
        }
        val server = activeServer ?: player.level().server
        val playerUuid = player.uuid
        Suit.ioScope.launch {
            try {
                val record = SuitService(handle).getSuit(suitUuid)
                val action = classifyReconcileRecord(record?.status)

                when (action) {
                    SuitReconcileAction.MARK_VERIFIED_ACTIVE -> {
                        wornCache[playerUuid]?.takeIf { it.carrier.identity.suitUuid == suitUuid }?.let { cached ->
                            cached.reconcileState = SuitReconcileState.VERIFIED_ACTIVE
                            cached.reconcileInFlight = false
                        }
                    }

                    SuitReconcileAction.BLOCK_UNREGISTERED -> {
                        BazaarCoordinator.runOnValidatedPlayer(server, playerUuid, player) {
                            wornCache[playerUuid]?.takeIf { it.carrier.identity.suitUuid == suitUuid }?.let { cached ->
                                cached.reconcileState = SuitReconcileState.UNREGISTERED_BLOCKED
                                cached.reconcileInFlight = false
                            }
                            if (SuitCombatModeController.isInCombatMode(playerUuid)) {
                                SuitCombatModeController.exitCombatMode(player, notify = false)
                            }
                            clearArmorScale(player)
                            val displayName = wornCache[playerUuid]?.carrier?.identity?.displayName ?: "Suit"
                            warnUnregisteredSuit(player, displayName, suitUuid, System.currentTimeMillis())
                        }
                    }

                    SuitReconcileAction.PURGE_DESTROYED -> {
                        BazaarCoordinator.runOnValidatedPlayer(server, playerUuid, player) {
                            var purged = false
                            val chest = player.getItemBySlot(EquipmentSlot.CHEST)
                            if (SuitCarrierCodec.readFromStack(chest)?.identity?.suitUuid == suitUuid) {
                                SuitCarrierCodec.markDestroyed(chest)
                                player.setItemSlot(EquipmentSlot.CHEST, ItemStack.EMPTY)
                                purged = true
                            }
                            val inv = player.inventory
                            for (slot in 0 until Inventory.INVENTORY_SIZE) {
                                val stack = inv.getItem(slot)
                                if (SuitCarrierCodec.readFromStack(stack)?.identity?.suitUuid == suitUuid) {
                                    SuitCarrierCodec.markDestroyed(stack)
                                    inv.setItem(slot, ItemStack.EMPTY)
                                    purged = true
                                }
                            }
                            val offhand = player.getItemBySlot(EquipmentSlot.OFFHAND)
                            if (SuitCarrierCodec.readFromStack(offhand)?.identity?.suitUuid == suitUuid) {
                                SuitCarrierCodec.markDestroyed(offhand)
                                player.setItemSlot(EquipmentSlot.OFFHAND, ItemStack.EMPTY)
                                purged = true
                            }
                            // Also purge cursor/carried slot to block inventory-hold bypass (C-3).
                            val carried = player.containerMenu.carried
                            if (!carried.isEmpty && SuitCarrierCodec.readFromStack(carried)?.identity?.suitUuid == suitUuid) {
                                SuitCarrierCodec.markDestroyed(carried)
                                player.containerMenu.carried = ItemStack.EMPTY
                                purged = true
                            }
                            if (purged) {
                                player.inventory.setChanged()
                                if (SuitCombatModeController.isInCombatMode(playerUuid)) {
                                    SuitCombatModeController.exitCombatMode(player, notify = false)
                                }
                                clearArmorScale(player)
                                evictPlayer(playerUuid)
                                player.sendSystemMessage(
                                    Component.literal(
                                        "[Suit] 크래시 롤백 복구: 이미 영구 파괴된 슈트(${suitUuid.toString().take(8)})가 소거되었습니다."
                                    ).withStyle(ChatFormatting.RED)
                                )
                                Suit.logger.warn(
                                    "Reconciled crash-rolled-back DESTROYED suit {} on player {}",
                                    suitUuid, playerUuid
                                )
                            } else {
                                wornCache[playerUuid]?.takeIf { it.carrier.identity.suitUuid == suitUuid }?.reconcileInFlight = false
                            }
                        }
                    }
                }
            } catch (ex: Exception) {
                // Keep PENDING so reconciliation retries after backoff instead of permanently skipping (C-3).
                wornCache[playerUuid]?.takeIf { it.carrier.identity.suitUuid == suitUuid }?.reconcileInFlight = false
                Suit.logger.debug("Failed async DESTROYED reconciliation for suit {}; will retry", suitUuid, ex)
            }
        }
    }

    private fun sendHud(
        player: ServerPlayer,
        identity: SuitCarrierIdentity,
        state: SuitFlightState,
        bakedSpec: SuitBakedSpec
    ) {
        val heatColor = when {
            state.overheated || state.heat >= bakedSpec.maxHeat * 0.85 -> ChatFormatting.RED
            state.heat >= bakedSpec.maxHeat * 0.5 -> ChatFormatting.GOLD
            else -> ChatFormatting.AQUA
        }
        val overheatTag = if (state.overheated) " [과열 잠금]" else ""
        val hud = Component.literal(
            "[${identity.displayName}] 연료 ${state.fuel}/${bakedSpec.maxFuel} | 발열 ${state.heat.toInt()}°C/${bakedSpec.maxHeat.toInt()}°C$overheatTag | Impulse ${state.charges}/${bakedSpec.maxImpulseCharges}"
        ).withStyle(heatColor)
        player.sendOverlayMessage(hud)
    }
}
