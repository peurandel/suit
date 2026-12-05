package prd.minecraft.suit.exosuit

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents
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
import net.minecraft.world.phys.Vec3
import prd.minecraft.suit.core.SuitCoreRuntime
import prd.minecraft.suit.core.combat.CombatTagTracker
import prd.minecraft.suit.config.DynamicParameterRegistry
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
        var cachedCipherKeyMatched: Boolean = false
    )

    const val COMBAT_UNEQUIP_LOCK_MS: Long = 10_000L
    const val EQUIP_WARMUP_MS: Long = 3_000L
    private const val DUPLICATE_WARN_INTERVAL_MS: Long = 5_000L
    private const val UNREGISTERED_WARN_INTERVAL_MS: Long = 5_000L
    private const val RECONCILE_RETRY_BACKOFF_MS: Long = 5_000L
    private const val RECONCILE_INFLIGHT_TIMEOUT_MS: Long = 15_000L
    private val ARMOR_SCALE_MODIFIER_ID: Identifier = Identifier.parse("${"suit"}:armor_scale_modifier")

    @Volatile
    private var activeServer: MinecraftServer? = null
    private val wornCache = ConcurrentHashMap<UUID, CachedWornCarrier>()
    private val ownershipTracker = ActiveSuitOwnershipTracker()
    private val lastSneakAirTrigger = ConcurrentHashMap<UUID, Long>()
    private val lastDuplicateWarnMs = ConcurrentHashMap<UUID, Long>()
    private val lastUnregisteredWarnMs = ConcurrentHashMap<UUID, Long>()

    /**
     * Pure deterministic DB verification gate (`M-5`, `INV-CORE-ONCE`):
     * When PostgreSQL is online, worn suits MUST be explicitly [SuitReconcileState.VERIFIED_ACTIVE]
     * before granting defense mitigation, armor scale, combat mode, flight, or weapon activation.
     */
    fun isSuitReconciliationVerified(
        reconcileState: SuitReconcileState?,
        dbOnline: Boolean
    ): Boolean = !dbOnline || reconcileState == SuitReconcileState.VERIFIED_ACTIVE

    fun isWearingActiveSuit(playerUuid: UUID): Boolean = wornCache.containsKey(playerUuid)

    /**
     * Returns true if [playerUuid] was observed holding a valid cipher key while wearing [suitUuid]
     * during the current session (`M-4`, blocks drop-key-before-death permadeath dodge).
     */
    fun wasAuthorizedWhileWorn(playerUuid: UUID, suitUuid: UUID): Boolean {
        val cached = wornCache[playerUuid] ?: return false
        return cached.carrier.identity.suitUuid == suitUuid && cached.authorizedWhileWorn
    }

    /**
     * Clears combat unequip tag and PvP combat tag on confirmed pilot death so respawned players are not locked (`L-4`).
     */
    fun clearCombatTagOnDeath(playerUuid: UUID) {
        CombatTagTracker.clearPlayer(playerUuid)
    }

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
     * Newly equipped or swapped suits must complete a 3-second boot warmup before thrusters/weapons/defense activate.
     */
    fun remainingEquipWarmupMs(equippedAtMs: Long?, nowMs: Long): Long {
        if (equippedAtMs == null) return 0L
        val elapsed = nowMs - equippedAtMs
        return if (elapsed in 0L until EQUIP_WARMUP_MS) EQUIP_WARMUP_MS - elapsed else 0L
    }

    fun recordCombatActivity(playerUuid: UUID, nowMs: Long = CombatTagTracker.monotonicMillis()) {
        CombatTagTracker.recordCombatActivity(playerUuid, nowMs)
    }

    fun recordPvpCombatActivity(playerUuid: UUID, nowMs: Long = CombatTagTracker.monotonicMillis()) {
        CombatTagTracker.recordPvpCombatActivity(playerUuid, nowMs)
    }

    fun isCombatTagged(playerUuid: UUID, nowMs: Long = CombatTagTracker.monotonicMillis()): Boolean =
        CombatTagTracker.isCombatTagged(playerUuid, nowMs)

    fun isPvpCombatTagged(playerUuid: UUID, nowMs: Long = CombatTagTracker.monotonicMillis()): Boolean =
        CombatTagTracker.isPvpCombatTagged(playerUuid, nowMs)

    fun checkUnequipAllowed(
        player: ServerPlayer,
        notify: Boolean = true,
        nowMs: Long = CombatTagTracker.monotonicMillis()
    ): Boolean {
        val supportedTerrain = player.onGround() || player.isInWater || player.onClimbable() || player.isPassenger
        val reason = evaluateUnequipBlockReason(
            isCreative = player.isCreative,
            mayFly = player.abilities.mayfly,
            onGround = supportedTerrain,
            lastCombatMs = CombatTagTracker.lastCombatActivityMsOrNull(player.uuid),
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

    fun getRemainingEquipWarmupMs(player: ServerPlayer, nowMs: Long = CombatTagTracker.monotonicMillis()): Long {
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

    /**
     * Ordered shutdown phase 1 (`BUG-09`): invoked by `ExosuitModuleBootstrap.onServerStoppingBeforeDrain`
     * BEFORE `playerList.saveAll()` and IO/DB drain so worn carriers flush cleanly while `wornCache` is intact.
     */
    internal fun onServerStoppingBeforeDrain(server: MinecraftServer) {
        val nowMs = System.currentTimeMillis()
        (activeServer ?: server).playerList.players.forEach { player ->
            SuitCombatModeController.exitCombatMode(player, notify = false)
            flushPlayerCarrierState(player, nowMs)
            clearArmorScale(player)
        }
    }

    /**
     * Ordered shutdown phase 2 (`BUG-09`): invoked by `ExosuitModuleBootstrap.onServerStoppingAfterDrain`
     * AFTER in-flight IO coroutines have drained so reconciliation callbacks never race with cleared maps.
     */
    internal fun onServerStoppingAfterDrain() {
        activeServer = null
        wornCache.clear()
        ownershipTracker.clear()
        lastSneakAirTrigger.clear()
        lastDuplicateWarnMs.clear()
        lastUnregisteredWarnMs.clear()
        CombatTagTracker.clearAll()
        SuitWeaponController.clearAllState()
        SuitCombatModeController.clearAll()
    }

    fun register() {
        SuitCombatModeController.register()

        ServerLifecycleEvents.SERVER_STARTED.register { server ->
            activeServer = server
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
            val dbOnline = DatabaseManager.isReady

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
                val cached = wornCache[player.uuid]

                // M-5: Fail-closed when PostgreSQL is online and suit is PENDING or UNREGISTERED_BLOCKED.
                if (!isSuitReconciliationVerified(cached?.reconcileState, dbOnline)) {
                    if (SuitCombatModeController.isInCombatMode(player.uuid)) {
                        SuitCombatModeController.exitCombatMode(player, notify = false)
                    }
                    clearArmorScale(player)
                    if (cached?.reconcileState == SuitReconcileState.UNREGISTERED_BLOCKED) {
                        warnUnregisteredSuit(player, carrier.identity.displayName, carrier.identity.suitUuid)
                    }
                    continue
                }

                // M-4 & O-07: Verify cipher authorization with inventory.timesChanged-cached early-exit scan
                // (zero HashSet allocations and zero 38-slot scans in steady state).
                val requiredKey = carrier.cipher.encryptionUuid
                val cipherAuthorized = if (requiredKey == null) {
                    true
                } else {
                    val invChanges = player.inventory.timesChanged
                    val offhand = player.getItemBySlot(EquipmentSlot.OFFHAND)
                    val carried = player.containerMenu.carried
                    if (cached != null &&
                        cached.cachedInvTimesChanged == invChanges &&
                        cached.cachedOffhandRef === offhand &&
                        cached.cachedCarriedRef === carried
                    ) {
                        cached.cachedCipherKeyMatched
                    } else {
                        val matched = CipherKeyAuthorization.hasMatchingKey(player, requiredKey)
                        if (cached != null) {
                            cached.cachedInvTimesChanged = invChanges
                            cached.cachedOffhandRef = offhand
                            cached.cachedCarriedRef = carried
                            cached.cachedCipherKeyMatched = matched
                        }
                        matched
                    }
                }
                if (!cipherAuthorized) {
                    if (SuitCombatModeController.isInCombatMode(player.uuid)) {
                        SuitCombatModeController.exitCombatMode(player, notify = false)
                    }
                    clearArmorScale(player)
                    ownershipTracker.releaseWearer(player.uuid)
                    continue
                }
                if (cached != null) {
                    cached.authorizedWhileWorn = true
                }
                if (carrier.cipher.isEncrypted && carrier.authorizedWearerUuid != player.uuid) {
                    if (SuitCarrierCodec.setAuthorizedWearerUuid(chest, player.uuid)) {
                        val updatedCustomData = chest.get(DataComponents.CUSTOM_DATA)
                        if (cached != null && updatedCustomData != null) {
                            wornCache[player.uuid] = CachedWornCarrier(
                                customDataRef = updatedCustomData,
                                carrier = carrier.copy(authorizedWearerUuid = player.uuid),
                                playerEntityId = cached.playerEntityId,
                                dimensionKey = cached.dimensionKey,
                                reconcileState = cached.reconcileState,
                                reconcileInFlight = cached.reconcileInFlight,
                                reconcileInFlightSinceMs = cached.reconcileInFlightSinceMs,
                                lastReconcileAttemptMs = cached.lastReconcileAttemptMs,
                                authorizedWhileWorn = true,
                                equippedAtMs = cached.equippedAtMs,
                                cachedInvTimesChanged = cached.cachedInvTimesChanged,
                                cachedOffhandRef = cached.cachedOffhandRef,
                                cachedCarriedRef = cached.cachedCarriedRef,
                                cachedCipherKeyMatched = cached.cachedCipherKeyMatched
                            )
                        }
                    }
                }

                if (!acquireOwnership(server, player, carrier.identity.suitUuid)) {
                    if (SuitCombatModeController.isInCombatMode(player.uuid)) {
                        SuitCombatModeController.exitCombatMode(player, notify = false)
                    }
                    clearArmorScale(player)
                    warnDuplicateSuit(player, carrier.identity.displayName, carrier.identity.suitUuid)
                    continue
                }

                // Apply armor scale ONLY AFTER DB verification, cipher auth, and duplicate ownership all pass (M-4/M-5).
                syncArmorScale(player, carrier.loadout?.scaleModifier ?: 1.0)

                // Trigger Impulse when sneaking mid-air with upward jump momentum (simple vanilla-friendly gesture)
                val monoMs = CombatTagTracker.monotonicMillis()
                if (player.isShiftKeyDown && !player.onGround() && player.deltaMovement.y > 0.25) {
                    val lastTrigger = lastSneakAirTrigger[player.uuid] ?: Long.MIN_VALUE
                    if (lastTrigger == Long.MIN_VALUE || (monoMs - lastTrigger) >= params.sneakJumpCooldownMs) {
                        tryTriggerImpulse(player, nowMs, bypassCooldown = false)
                    }
                }

                // Refresh lightweight ActionBar HUD using zero-copy cached carrier (no NBT write on tick).
                if (tickCount % params.hudIntervalTicks == 0) {
                    val liveCarrier = resolveWornCarrier(player, player.getItemBySlot(EquipmentSlot.CHEST), nowMs)
                        ?: continue
                    if (!isSuitReconciliationVerified(wornCache[player.uuid]?.reconcileState, dbOnline)) continue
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
        // DB DESTROYED reconciliation instead of bypassing it (C-3 / M-5).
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

        val cached = wornCache[player.uuid]
        if (!isSuitReconciliationVerified(cached?.reconcileState, DatabaseManager.isReady)) {
            clearArmorScale(player)
            if (cached?.reconcileState == SuitReconcileState.UNREGISTERED_BLOCKED) {
                warnUnregisteredSuit(player, rawCarrier.identity.displayName, rawCarrier.identity.suitUuid)
            } else {
                player.sendOverlayMessage(
                    Component.literal("[${rawCarrier.identity.displayName}] 슈트 식별자 DB 검증 중... 잠시 후 다시 시도하세요.")
                        .withStyle(ChatFormatting.YELLOW)
                )
            }
            return false
        }

        // Phase 3P Stage 2 (ADR-016): Enforce SUIT_FLIGHT zone policy (Graceful Disarm blocks new thrust ignition).
        val flightDimId = player.level().dimension().identifier().toString()
        val suitZonePolicy = prd.minecraft.suit.zone.ZoneRuntime.policyEvaluator.evaluateSuitPolicy(
            playerUuid = player.uuid,
            dimensionId = flightDimId,
            x = player.x,
            y = player.y,
            z = player.z,
            isAdminBypass = prd.minecraft.suit.zone.world.ZoneEnforcementController.isZoneAdmin(player)
        )
        if (!suitZonePolicy.flightAllowed) {
            player.sendOverlayMessage(
                Component.literal("[${suitZonePolicy.primaryZone?.displayName ?: "Zone"}] 비행 제한 구역에서는 추진기를 점화할 수 없습니다.")
                    .withStyle(ChatFormatting.YELLOW)
            )
            return false
        }

        // H-5 / BUG-06: enforce equip warmup after suit equip/swap and internal cooldown floor using monotonic clock.
        val monoMs = CombatTagTracker.monotonicMillis()
        val warmupRemaining = getRemainingEquipWarmupMs(player, monoMs)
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
            val lastTrigger = lastSneakAirTrigger[player.uuid] ?: Long.MIN_VALUE
            if (lastTrigger != Long.MIN_VALUE && (monoMs - lastTrigger) in 0L until params.sneakJumpCooldownMs) {
                return false
            }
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
        if (cached != null) {
            cached.authorizedWhileWorn = true
        }

        val server = activeServer ?: player.level().server
        if (!acquireOwnership(server, player, rawCarrier.identity.suitUuid)) {
            clearArmorScale(player)
            warnDuplicateSuit(player, rawCarrier.identity.displayName, rawCarrier.identity.suitUuid, monoMs)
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

        lastSneakAirTrigger[player.uuid] = monoMs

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
        if (!canOperateAsPlayer(player.isSpectator, player.isAlive, player.isDeadOrDying)) return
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
        val inheritedState = inheritReconcileState(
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
            cachedCipherKeyMatched = if (sameSuit) existing.cachedCipherKeyMatched else false
        )
    }

    /**
     * Public O(1) cached worn-carrier accessor (`O-06`) for combat, defense, and weapon hot paths.
     */
    fun getCachedWornCarrier(
        player: ServerPlayer,
        chest: ItemStack = player.getItemBySlot(EquipmentSlot.CHEST),
        nowMs: Long = System.currentTimeMillis()
    ): SuitCarrierData? = resolveWornCarrier(player, chest, nowMs)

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
     * Enforces `INV-CORE-ONCE` duplicate `suit_uuid` exclusivity, `C-3`/`M-5` DB verification,
     * and `C-9` spectator/dead blocking for weapon firing, combat mode, and armor defense mitigation.
     */
    fun isActiveAuthorizedWearer(player: ServerPlayer, suitUuid: UUID): Boolean {
        if (!canOperateAsPlayer(player.isSpectator, player.isAlive, player.isDeadOrDying)) {
            return false
        }
        val chest = player.getItemBySlot(EquipmentSlot.CHEST)
        val resolved = resolveWornCarrier(player, chest, System.currentTimeMillis()) ?: return false
        if (resolved.identity.suitUuid != suitUuid) return false
        val cached = wornCache[player.uuid]
        if (!isSuitReconciliationVerified(cached?.reconcileState, DatabaseManager.isReady)) {
            if (cached?.reconcileState == SuitReconcileState.UNREGISTERED_BLOCKED) {
                warnUnregisteredSuit(player, resolved.identity.displayName, suitUuid)
            }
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

        val dimKey = player.level().dimension()
        val existing = wornCache[player.uuid]
        // M-5/M-6/O-07: Detect End-portal respawn (new ServerPlayer entity ID) or dimension transition via ResourceKey ===.
        if (existing != null && (existing.playerEntityId != player.id || existing.dimensionKey !== dimKey)) {
            if (SuitCombatModeController.isInCombatMode(player.uuid)) {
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
                evictPlayer(player.uuid)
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
                triggerAsyncDestroyReconciliation(player, existing.carrier.identity.suitUuid)
            }
            return existing.carrier
        }

        // Slow path: CustomData component changed, dimension changed, or player entity respawned.
        val parsed = SuitCarrierCodec.readFromCustomData(customData)
        if (parsed == null || parsed.destroyed) {
            clearArmorScale(player)
            evictPlayer(player.uuid)
            return null
        }

        val monoMs = CombatTagTracker.monotonicMillis()
        val sameSuit = existing != null && existing.carrier.identity.suitUuid == parsed.identity.suitUuid
        val inheritedState = inheritReconcileState(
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
                (parsed.authorizedWearerUuid == player.uuid),
            equippedAtMs = if (sameSuit) existing.equippedAtMs else monoMs
        )
        wornCache[player.uuid] = entry
        if (!isSuitReconciliationVerified(inheritedState, DatabaseManager.isReady)) {
            clearArmorScale(player)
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

    private fun warnDuplicateSuit(
        player: ServerPlayer,
        displayName: String,
        suitUuid: UUID,
        nowMs: Long = CombatTagTracker.monotonicMillis()
    ) {
        val lastWarn = lastDuplicateWarnMs[player.uuid]
        if (lastWarn != null && (nowMs - lastWarn) in 0L until DUPLICATE_WARN_INTERVAL_MS) return
        lastDuplicateWarnMs[player.uuid] = nowMs
        player.sendOverlayMessage(
            Component.literal("[$displayName] 중복 식별자(${suitUuid.toString().take(8)}) 감지: 가동 차단")
                .withStyle(ChatFormatting.RED)
        )
        SuitCoreRuntime.logger.warn(
            "Blocked duplicate active suit UUID {} on wearer {} ({})",
            suitUuid, player.name.string, player.uuid
        )
    }

    private fun warnUnregisteredSuit(
        player: ServerPlayer,
        displayName: String,
        suitUuid: UUID,
        nowMs: Long = CombatTagTracker.monotonicMillis()
    ) {
        val lastWarn = lastUnregisteredWarnMs[player.uuid]
        if (lastWarn != null && (nowMs - lastWarn) in 0L until UNREGISTERED_WARN_INTERVAL_MS) return
        lastUnregisteredWarnMs[player.uuid] = nowMs
        player.sendOverlayMessage(
            Component.literal("[$displayName] 미등록 슈트 식별자(${suitUuid.toString().take(8)}): DB 검증 실패로 가동이 차단되었습니다.")
                .withStyle(ChatFormatting.RED)
        )
        SuitCoreRuntime.logger.warn(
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
        SuitCoreRuntime.ioScope.launch {
            try {
                val record = SuitService(handle).getSuit(suitUuid)
                val action = classifyReconcileRecord(record?.status)

                // M-5: Dispatch ALL wornCache mutations strictly onto the server thread (single-writer INV-THR-002),
                // and always clear reconcileInFlight for matching suitUuid even if ServerPlayer instance changed.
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
                // Keep PENDING so reconciliation retries after backoff instead of permanently skipping (C-3 / M-5).
                server.execute {
                    wornCache[playerUuid]?.takeIf { it.carrier.identity.suitUuid == suitUuid }?.reconcileInFlight = false
                }
                SuitCoreRuntime.logger.debug("Failed async DESTROYED reconciliation for suit {}; will retry", suitUuid, ex)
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
