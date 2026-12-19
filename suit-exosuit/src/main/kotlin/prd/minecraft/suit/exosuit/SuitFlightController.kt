package prd.minecraft.suit.exosuit

import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents
import net.minecraft.ChatFormatting
import net.minecraft.core.component.DataComponents
import net.minecraft.network.chat.Component
import net.minecraft.server.MinecraftServer
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.entity.EquipmentSlot
import net.minecraft.world.item.ItemStack
import net.minecraft.world.phys.Vec3
import prd.minecraft.suit.config.DynamicParameterRegistry
import prd.minecraft.suit.core.combat.CombatTagTracker
import prd.minecraft.suit.core.gui.SuitTelemetryApi
import prd.minecraft.suit.core.gui.SuitTelemetryApi.HudChannelPriority
import prd.minecraft.suit.database.DatabaseManager
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Server-thread Impulse flight controller & ActionBar HUD (Phase 2.5 Hardened Carrier SSOT).
 *
 * Worn-carrier caching, duplicate ownership enforcement, armor scale sync, and async PostgreSQL
 * `DESTROYED`/`UNREGISTERED` reconciliation are delegated to [SuitWornStateRegistry] (`AUD-63`, `AUD-68`).
 */
object SuitFlightController {
    const val COMBAT_UNEQUIP_LOCK_MS: Long = 10_000L
    const val EQUIP_WARMUP_MS: Long = 3_000L

    @Volatile
    private var activeServer: MinecraftServer? = null
    private val lastSneakAirTrigger = ConcurrentHashMap<UUID, Long>()
    private val prevJumpInput = ConcurrentHashMap<UUID, Boolean>()

    private val onPlayerEvicted: (UUID) -> Unit = { playerUuid ->
        lastSneakAirTrigger.remove(playerUuid)
        prevJumpInput.remove(playerUuid)
    }

    /**
     * Pure deterministic DB verification gate (`M-5`, `INV-CORE-ONCE`):
     * When PostgreSQL is online, worn suits MUST be explicitly [SuitReconcileState.VERIFIED_ACTIVE]
     * before granting defense mitigation, armor scale, combat mode, flight, or weapon activation.
     */
    fun isSuitReconciliationVerified(
        reconcileState: SuitReconcileState?,
        dbOnline: Boolean
    ): Boolean = !dbOnline || reconcileState == SuitReconcileState.VERIFIED_ACTIVE

    fun isWearingActiveSuit(playerUuid: UUID): Boolean = SuitWornStateRegistry.isTracked(playerUuid)

    /**
     * Returns true if [playerUuid] was observed holding a valid cipher key while wearing [suitUuid]
     * during the current session (`M-4`, blocks drop-key-before-death permadeath dodge).
     */
    fun wasAuthorizedWhileWorn(playerUuid: UUID, suitUuid: UUID): Boolean {
        val cached = SuitWornStateRegistry.wornCache[playerUuid] ?: return false
        return cached.carrier.identity.suitUuid == suitUuid && cached.authorizedWhileWorn
    }

    /**
     * Clears combat unequip tag and PvP combat tag on confirmed pilot death so respawned players are not locked (`L-4`).
     */
    fun clearCombatTagOnDeath(playerUuid: UUID) {
        CombatTagTracker.clearPlayer(playerUuid)
    }

    /**
     * Pure deterministic unequip/swap policy (`H-2`, `H-5`).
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
     * Pure deterministic suit equip warmup calculation (`H-5`).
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
            SuitTelemetryApi.publishActionBar(
                player,
                HudChannelPriority.CRITICAL_ALERT,
                2_000L,
                Component.literal(msg).withStyle(ChatFormatting.RED)
            )
        }
        return false
    }

    fun getRemainingEquipWarmupMs(player: ServerPlayer, nowMs: Long = CombatTagTracker.monotonicMillis()): Long {
        if (player.isCreative) return 0L
        val cached = SuitWornStateRegistry.wornCache[player.uuid] ?: return 0L
        return remainingEquipWarmupMs(cached.equippedAtMs, nowMs)
    }

    fun classifyReconcileRecord(statusOrNull: SuitStatus?): SuitReconcileAction = when (statusOrNull) {
        null -> SuitReconcileAction.BLOCK_UNREGISTERED
        SuitStatus.ACTIVE -> SuitReconcileAction.MARK_VERIFIED_ACTIVE
        SuitStatus.DESTROYED -> SuitReconcileAction.PURGE_DESTROYED
    }

    fun canOperateAsPlayer(isSpectator: Boolean, isAlive: Boolean, isDeadOrDying: Boolean): Boolean =
        !isSpectator && isAlive && !isDeadOrDying

    fun inheritReconcileState(
        previousSuitUuid: UUID?,
        previousState: SuitReconcileState?,
        currentSuitUuid: UUID
    ): SuitReconcileState =
        if (previousSuitUuid == currentSuitUuid && previousState != null) previousState
        else SuitReconcileState.PENDING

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

    internal fun onServerStoppingBeforeDrain(server: MinecraftServer) {
        val nowMs = System.currentTimeMillis()
        (activeServer ?: server).playerList.players.forEach { player ->
            SuitCombatModeController.exitCombatMode(player, notify = false)
            SuitWornStateRegistry.flushPlayerCarrierState(player, nowMs)
            SuitWornStateRegistry.clearArmorScale(player)
        }
    }

    internal fun onServerStoppingAfterDrain() {
        activeServer = null
        SuitWornStateRegistry.clearAll()
        lastSneakAirTrigger.clear()
        prevJumpInput.clear()
        lastHudPayload.clear()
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
            SuitWornStateRegistry.flushPlayerCarrierState(player, System.currentTimeMillis())
            SuitWornStateRegistry.clearArmorScale(player)
            evictPlayer(player.uuid)
            SuitWeaponController.clearPlayerState(player.uuid)
        }

        ServerTickEvents.END_SERVER_TICK.register { server ->
            activeServer = server
            val tickCount = server.tickCount
            val nowMs = System.currentTimeMillis()
            val params = DynamicParameterRegistry.snapshot()
            val sneakCooldownMs = params.sneakJumpCooldownMs
            val hudIntervalTicks = params.hudIntervalTicks
            val dbOnline = DatabaseManager.isReady

            for (player in server.playerList.players) {
                if (!canOperateAsPlayer(player.isSpectator, player.isAlive, player.isDeadOrDying)) {
                    if (SuitWornStateRegistry.isTracked(player.uuid) || SuitCombatModeController.isInCombatMode(player.uuid)) {
                        if (SuitCombatModeController.isInCombatMode(player.uuid)) {
                            SuitCombatModeController.exitCombatMode(player, notify = false)
                        }
                        SuitWornStateRegistry.clearArmorScale(player)
                        evictPlayer(player.uuid)
                    }
                    continue
                }

                val chest = player.getItemBySlot(EquipmentSlot.CHEST)
                val carrier = resolveWornCarrier(player, chest) ?: continue
                val cached = SuitWornStateRegistry.wornCache[player.uuid]

                if (!isSuitReconciliationVerified(cached?.reconcileState, dbOnline)) {
                    if (SuitCombatModeController.isInCombatMode(player.uuid)) {
                        SuitCombatModeController.exitCombatMode(player, notify = false)
                    }
                    SuitWornStateRegistry.clearArmorScale(player)
                    if (cached?.reconcileState == SuitReconcileState.UNREGISTERED_BLOCKED) {
                        SuitWornStateRegistry.warnUnregisteredSuit(player, carrier.identity.displayName, carrier.identity.suitUuid)
                    }
                    continue
                }

                // M-4 & O-07: Verify cipher authorization with inventory.timesChanged-cached early-exit scan.
                val requiredKey = carrier.cipher.encryptionUuid
                val cipherAuthorized = if (requiredKey == null) {
                    true
                } else {
                    hasCachedMatchingKey(player, requiredKey)
                }
                if (!cipherAuthorized) {
                    if (SuitCombatModeController.isInCombatMode(player.uuid)) {
                        SuitCombatModeController.exitCombatMode(player, notify = false)
                    }
                    SuitWornStateRegistry.clearArmorScale(player)
                    SuitWornStateRegistry.ownershipTracker.releaseWearer(player.uuid)
                    continue
                }
                if (cached != null) {
                    cached.authorizedWhileWorn = true
                }
                if (carrier.cipher.isEncrypted && carrier.authorizedWearerUuid != player.uuid) {
                    if (SuitCarrierCodec.setAuthorizedWearerUuid(chest, player.uuid)) {
                        val updatedCustomData = chest.get(DataComponents.CUSTOM_DATA)
                        if (cached != null && updatedCustomData != null) {
                            SuitWornStateRegistry.wornCache[player.uuid] = SuitWornStateRegistry.CachedWornCarrier(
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
                                cachedCarriedEmpty = cached.cachedCarriedEmpty,
                                cachedCipherRequiredKey = cached.cachedCipherRequiredKey,
                                cachedCipherKeyMatched = cached.cachedCipherKeyMatched
                            )
                        }
                    }
                }

                if (!SuitWornStateRegistry.acquireOwnership(server, player, carrier.identity.suitUuid)) {
                    if (SuitCombatModeController.isInCombatMode(player.uuid)) {
                        SuitCombatModeController.exitCombatMode(player, notify = false)
                    }
                    SuitWornStateRegistry.clearArmorScale(player)
                    SuitWornStateRegistry.warnDuplicateSuit(player, carrier.identity.displayName, carrier.identity.suitUuid)
                    continue
                }

                SuitWornStateRegistry.syncArmorScale(player, carrier.loadout?.scaleModifier ?: 1.0)

                val monoMs = CombatTagTracker.monotonicMillis()
                val jumpNow = player.lastClientInput.jump()
                val jumpPrev = prevJumpInput.put(player.uuid, jumpNow) ?: false
                val jumpRisingEdge = jumpNow && !jumpPrev
                if (player.isShiftKeyDown && !player.onGround() && jumpRisingEdge) {
                    val lastTrigger = lastSneakAirTrigger[player.uuid] ?: Long.MIN_VALUE
                    if (lastTrigger == Long.MIN_VALUE || (monoMs - lastTrigger) >= sneakCooldownMs) {
                        tryTriggerImpulse(player, nowMs, bypassCooldown = false)
                    }
                }

                if ((tickCount + (player.id and 0x7FFFFFFF)) % hudIntervalTicks == 0) {
                    val liveCarrier = resolveWornCarrier(player, player.getItemBySlot(EquipmentSlot.CHEST))
                        ?: continue
                    if (!isSuitReconciliationVerified(SuitWornStateRegistry.wornCache[player.uuid]?.reconcileState, dbOnline)) continue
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
            SuitWornStateRegistry.clearArmorScale(player)
            evictPlayer(player.uuid)
            player.sendSystemMessage(Component.literal("[Suit] 외골격 슈트를 흉갑 슬롯에 착용해야 합니다."))
            return false
        }

        val rawCarrier = resolveWornCarrier(player, chest)
        if (rawCarrier == null || rawCarrier.destroyed) {
            SuitWornStateRegistry.clearArmorScale(player)
            evictPlayer(player.uuid)
            val name = SuitCarrierCodec.readFromStack(chest)?.identity?.displayName ?: "슈트"
            SuitTelemetryApi.publishActionBar(
                player,
                HudChannelPriority.CRITICAL_ALERT,
                2_000L,
                Component.literal("[$name] 유효하지 않거나 파괴된 슈트입니다.").withStyle(ChatFormatting.RED)
            )
            return false
        }

        val cached = SuitWornStateRegistry.wornCache[player.uuid]
        if (!isSuitReconciliationVerified(cached?.reconcileState, DatabaseManager.isReady)) {
            SuitWornStateRegistry.clearArmorScale(player)
            if (cached?.reconcileState == SuitReconcileState.UNREGISTERED_BLOCKED) {
                SuitWornStateRegistry.warnUnregisteredSuit(player, rawCarrier.identity.displayName, rawCarrier.identity.suitUuid)
            } else {
                SuitTelemetryApi.publishActionBar(
                    player,
                    HudChannelPriority.CRITICAL_ALERT,
                    1_500L,
                    Component.literal("[${rawCarrier.identity.displayName}] 슈트 정보 검증 중... 잠시 후 다시 시도하세요.")
                        .withStyle(ChatFormatting.YELLOW)
                )
            }
            return false
        }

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
            SuitTelemetryApi.publishActionBar(
                player,
                HudChannelPriority.CRITICAL_ALERT,
                2_000L,
                Component.literal("[${suitZonePolicy.primaryZone?.displayName ?: "보안 구역"}] 비행 제한 구역에서는 추진기를 점화할 수 없습니다.")
                    .withStyle(ChatFormatting.YELLOW)
            )
            return false
        }

        val monoMs = CombatTagTracker.monotonicMillis()
        val warmupRemaining = getRemainingEquipWarmupMs(player, monoMs)
        if (warmupRemaining > 0L) {
            val sec = String.format("%.1f", warmupRemaining / 1000.0)
            SuitTelemetryApi.publishActionBar(
                player,
                HudChannelPriority.CRITICAL_ALERT,
                1_500L,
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

        val heldKeys = if (rawCarrier.cipher.isEncrypted) CipherKeyAuthorization.collectHeldKeyUuids(player) else emptySet()
        if (!CipherKeyAuthorization.canOperateSuit(rawCarrier.cipher, heldKeys)) {
            val shortKey = rawCarrier.cipher.encryptionUuid.toString().take(8)
            SuitTelemetryApi.publishActionBar(
                player,
                HudChannelPriority.CRITICAL_ALERT,
                2_000L,
                Component.literal("[${rawCarrier.identity.displayName}] 암호 잠금: 키 [$shortKey]가 필요합니다.")
                    .withStyle(ChatFormatting.LIGHT_PURPLE)
            )
            return false
        }
        if (cached != null) {
            cached.authorizedWhileWorn = true
        }

        val server = activeServer ?: player.level().server
        if (!SuitWornStateRegistry.acquireOwnership(server, player, rawCarrier.identity.suitUuid)) {
            SuitWornStateRegistry.clearArmorScale(player)
            SuitWornStateRegistry.warnDuplicateSuit(player, rawCarrier.identity.displayName, rawCarrier.identity.suitUuid, monoMs)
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
                ImpulseFailureReason.NO_CHARGES -> "추진 충전 대기 중"
                ImpulseFailureReason.INSUFFICIENT_FUEL -> "연료 부족"
                ImpulseFailureReason.CIPHER_LOCKED -> "암호 키 필요"
                null -> "추진 불가"
            }
            SuitTelemetryApi.publishActionBar(
                player,
                HudChannelPriority.CRITICAL_ALERT,
                1_500L,
                Component.literal("[${rawCarrier.identity.displayName}] $reasonText").withStyle(ChatFormatting.RED)
            )
            return false
        }

        lastSneakAirTrigger[player.uuid] = monoMs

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

    fun notifyCarrierRuntimeUpdated(
        player: ServerPlayer,
        chest: ItemStack,
        updatedState: SuitFlightState
    ) = SuitWornStateRegistry.notifyCarrierRuntimeUpdated(player, chest, updatedState)

    fun getCachedWornCarrier(
        player: ServerPlayer,
        chest: ItemStack = player.getItemBySlot(EquipmentSlot.CHEST),
        nowMs: Long = System.currentTimeMillis()
    ): SuitCarrierData? = resolveWornCarrier(player, chest)

    fun getStateSnapshot(suitUuid: UUID, nowMs: Long = System.currentTimeMillis()): SuitFlightState? {
        val server = activeServer ?: return null
        val ownerUuid = SuitWornStateRegistry.ownershipTracker.ownerOf(suitUuid)
        if (ownerUuid != null) {
            val owner = server.playerList.getPlayer(ownerUuid)
            if (owner != null) {
                val carrier = resolveWornCarrier(owner, owner.getItemBySlot(EquipmentSlot.CHEST))
                if (carrier != null && carrier.identity.suitUuid == suitUuid) {
                    return ImpulseThrusterPhysics.advanceState(carrier.runtimeState, nowMs, carrier.bakedSpec)
                }
            }
        }
        for (player in server.playerList.players) {
            val carrier = resolveWornCarrier(player, player.getItemBySlot(EquipmentSlot.CHEST)) ?: continue
            if (carrier.identity.suitUuid == suitUuid) {
                return ImpulseThrusterPhysics.advanceState(carrier.runtimeState, nowMs, carrier.bakedSpec)
            }
        }
        return null
    }

    fun clearPlayerTriggerState(playerUuid: UUID) {
        evictPlayer(playerUuid)
    }

    fun onSuitUnequipped(player: ServerPlayer) {
        SuitWornStateRegistry.clearArmorScale(player)
        evictPlayer(player.uuid)
    }

    fun isSuitBlockedUnregistered(playerUuid: UUID, suitUuid: UUID): Boolean {
        val cached = SuitWornStateRegistry.wornCache[playerUuid] ?: return false
        return cached.carrier.identity.suitUuid == suitUuid &&
            cached.reconcileState == SuitReconcileState.UNREGISTERED_BLOCKED
    }

    fun isActiveAuthorizedWearer(player: ServerPlayer, suitUuid: UUID): Boolean {
        if (!canOperateAsPlayer(player.isSpectator, player.isAlive, player.isDeadOrDying)) {
            return false
        }
        val chest = player.getItemBySlot(EquipmentSlot.CHEST)
        val resolved = resolveWornCarrier(player, chest) ?: return false
        if (resolved.identity.suitUuid != suitUuid) return false
        val cached = SuitWornStateRegistry.wornCache[player.uuid]
        if (!isSuitReconciliationVerified(cached?.reconcileState, DatabaseManager.isReady)) {
            if (cached?.reconcileState == SuitReconcileState.UNREGISTERED_BLOCKED) {
                SuitWornStateRegistry.warnUnregisteredSuit(player, resolved.identity.displayName, suitUuid)
            }
            return false
        }
        val server = activeServer ?: player.level().server
        return SuitWornStateRegistry.acquireOwnership(server, player, suitUuid)
    }

    /**
     * Shared `inventory.timesChanged`-cached cipher key lookup (`ADR-029`, `H-3b`) used by
     * [SuitDefenseMitigation] to avoid uncached 36-slot scans on every tick and damage event.
     */
    fun hasCachedMatchingKey(player: ServerPlayer, requiredKey: UUID): Boolean {
        val cached = SuitWornStateRegistry.wornCache[player.uuid]
            ?: return CipherKeyAuthorization.hasMatchingKey(player, requiredKey)
        val invChanges = player.inventory.timesChanged
        val offhand = player.getItemBySlot(EquipmentSlot.OFFHAND)
        val carried = player.containerMenu.carried
        val carriedEmpty = carried.isEmpty
        if (cached.cachedInvTimesChanged == invChanges &&
            cached.cachedOffhandRef === offhand &&
            cached.cachedCarriedRef === carried &&
            cached.cachedCarriedEmpty == carriedEmpty &&
            cached.cachedCipherRequiredKey == requiredKey
        ) {
            return cached.cachedCipherKeyMatched
        }
        val matched = CipherKeyAuthorization.hasMatchingKey(player, requiredKey)
        cached.cachedInvTimesChanged = invChanges
        cached.cachedOffhandRef = offhand
        cached.cachedCarriedRef = carried
        cached.cachedCarriedEmpty = carriedEmpty
        cached.cachedCipherRequiredKey = requiredKey
        cached.cachedCipherKeyMatched = matched
        return matched
    }

    private fun evictPlayer(playerUuid: UUID) {
        SuitWornStateRegistry.evictPlayer(playerUuid)
        lastSneakAirTrigger.remove(playerUuid)
        prevJumpInput.remove(playerUuid)
        lastHudPayload.remove(playerUuid)
    }

    private data class CachedHudPayload(val text: String, val sentAtMs: Long)
    private val lastHudPayload = java.util.concurrent.ConcurrentHashMap<UUID, CachedHudPayload>()

    private fun resolveWornCarrier(
        player: ServerPlayer,
        chest: ItemStack
    ): SuitCarrierData? = SuitWornStateRegistry.resolveWornCarrier(activeServer, player, chest, onPlayerEvicted)

    private fun sendHud(
        player: ServerPlayer,
        identity: SuitCarrierIdentity,
        state: SuitFlightState,
        bakedSpec: SuitBakedSpec
    ) {
        val overheatTag = if (state.overheated) " [과열 잠금]" else ""
        val text = "[${identity.displayName}] 연료 ${state.fuel}/${bakedSpec.maxFuel} | 발열 ${state.heat.toInt()}°C/${bakedSpec.maxHeat.toInt()}°C$overheatTag | 추진 ${state.charges}/${bakedSpec.maxImpulseCharges}"
        val nowMs = System.currentTimeMillis()
        val prev = lastHudPayload[player.uuid]
        if (prev != null && prev.text == text && (nowMs - prev.sentAtMs) < 1_000L) {
            return
        }
        val heatColor = when {
            state.overheated || state.heat >= bakedSpec.maxHeat * 0.85 -> ChatFormatting.RED
            state.heat >= bakedSpec.maxHeat * 0.5 -> ChatFormatting.GOLD
            else -> ChatFormatting.AQUA
        }
        val hud = Component.literal(text).withStyle(heatColor)
        if (SuitTelemetryApi.publishActionBar(
                player,
                HudChannelPriority.EXOSUIT_TELEMETRY,
                1_500L,
                hud
            )
        ) {
            lastHudPayload[player.uuid] = CachedHudPayload(text, nowMs)
        }
    }
}
