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
 * Server-thread Impulse flight controller & ActionBar HUD (Phase 2.5 Hardened Carrier SSOT).
 *
 * Guarantees:
 * - Zero unworn suit heap residency and zero destroyed-suit UUID retention: only online players
 *   actively wearing an exosuit hold a reference-keyed [CachedWornCarrier] entry, evicted on
 *   unequip, death, disconnect, and shutdown.
 * - Per-tick overhead stays O(1) without NBT deep copies via `CustomData` reference identity (`===`).
 *   Slow-path NBT parsing triggers only when `CustomData` actually changes (equip, reconnect,
 *   Impulse, refuel, cipher edit), and schedules a one-time async DB `DESTROYED` reconciliation
 *   to catch crash-rolled-back zombie suits.
 * - Duplicate `suit_uuid` collisions allow at most one active wearer and block duplicate instances.
 * - Disconnect and shutdown flush lazy runtime telemetry back to `CUSTOM_DATA["suit"]` so
 *   reconnect and server restart preserve exact fuel, heat, and charge state.
 */
object SuitFlightController {
    private class CachedWornCarrier(
        val customDataRef: CustomData,
        val carrier: SuitCarrierData,
        @Volatile var dbReconciled: Boolean = false
    )

    private const val DUPLICATE_WARN_INTERVAL_MS: Long = 5_000L
    private val ARMOR_SCALE_MODIFIER_ID: Identifier = Identifier.parse("${Suit.MOD_ID}:armor_scale_modifier")

    @Volatile
    private var activeServer: MinecraftServer? = null
    private val wornCache = ConcurrentHashMap<UUID, CachedWornCarrier>()
    private val ownershipTracker = ActiveSuitOwnershipTracker()
    private val lastSneakAirTrigger = ConcurrentHashMap<UUID, Long>()
    private val lastDuplicateWarnMs = ConcurrentHashMap<UUID, Long>()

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
                val chest = player.getItemBySlot(EquipmentSlot.CHEST)
                val carrier = resolveWornCarrier(player, chest) ?: continue

                if (!acquireOwnership(server, player, carrier.identity.suitUuid)) {
                    warnDuplicateSuit(player, carrier.identity.displayName, carrier.identity.suitUuid, nowMs)
                    continue
                }

                // Trigger Impulse when sneaking mid-air with upward jump momentum (simple vanilla-friendly gesture)
                if (player.isShiftKeyDown && !player.onGround() && player.deltaMovement.y > 0.25) {
                    val lastTrigger = lastSneakAirTrigger[player.uuid] ?: 0L
                    if (nowMs - lastTrigger >= params.sneakJumpCooldownMs) {
                        lastSneakAirTrigger[player.uuid] = nowMs
                        tryTriggerImpulse(player, nowMs)
                    }
                }

                // Refresh lightweight ActionBar HUD using zero-copy cached carrier (no NBT write on tick).
                if (tickCount % params.hudIntervalTicks == 0) {
                    val liveCarrier = resolveWornCarrier(player, player.getItemBySlot(EquipmentSlot.CHEST))
                        ?: continue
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
        nowMs: Long = System.currentTimeMillis()
    ): Boolean {
        val chest = player.getItemBySlot(EquipmentSlot.CHEST)
        if (chest.isEmpty || chest.item !is ExosuitCarrierItem) {
            clearArmorScale(player)
            evictPlayer(player.uuid)
            player.sendSystemMessage(Component.literal("[Suit] 외골격 슈트를 흉갑 슬롯에 착용해야 합니다."))
            return false
        }

        val customData = chest.get(DataComponents.CUSTOM_DATA)
        val rawCarrier = customData?.let {
            val cached = wornCache[player.uuid]
            if (cached != null && cached.customDataRef === it) cached.carrier
            else SuitCarrierCodec.readFromCustomData(it)
        }
        if (rawCarrier == null || rawCarrier.destroyed) {
            clearArmorScale(player)
            evictPlayer(player.uuid)
            val name = rawCarrier?.identity?.displayName ?: "Suit"
            player.sendOverlayMessage(
                Component.literal("[$name] 유효하지 않거나 파괴된 슈트입니다.").withStyle(ChatFormatting.RED)
            )
            return false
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

        val params = DynamicParameterRegistry.snapshot()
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
                ImpulseFailureReason.OVERHEATED -> "과열 상태! 냉각 대기 중"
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

        // Persist updated runtime_state directly into the carrier ItemStack on discrete Impulse firing.
        SuitCarrierCodec.updateRuntimeState(chest, evaluation.state)
        chest.get(DataComponents.CUSTOM_DATA)?.let { updatedCustomData ->
            val wasReconciled = wornCache[player.uuid]?.dbReconciled ?: true
            wornCache[player.uuid] = CachedWornCarrier(
                customDataRef = updatedCustomData,
                carrier = rawCarrier.copy(runtimeState = evaluation.state),
                dbReconciled = wasReconciled
            )
        }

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
     * Evaluates lazy-advanced telemetry from the currently worn `ItemStack` of an online player.
     * Returns null when the suit is unworn or destroyed (zero unworn heap state retention).
     */
    fun getStateSnapshot(suitUuid: UUID, nowMs: Long = System.currentTimeMillis()): SuitFlightState? {
        val server = activeServer ?: return null
        val ownerUuid = ownershipTracker.ownerOf(suitUuid)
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

    /**
     * Immediately clears transient armor scale and worn runtime state upon explicit unequip.
     */
    fun onSuitUnequipped(player: ServerPlayer) {
        clearArmorScale(player)
        evictPlayer(player.uuid)
    }

    /**
     * Enforces `INV-CORE-ONCE` duplicate `suit_uuid` exclusivity for weapon firing, combat mode,
     * and armor defense mitigation (not only flight).
     */
    fun isActiveAuthorizedWearer(player: ServerPlayer, suitUuid: UUID): Boolean {
        val server = activeServer ?: player.level().server
        return acquireOwnership(server, player, suitUuid)
    }

    private fun evictPlayer(playerUuid: UUID) {
        wornCache.remove(playerUuid)
        ownershipTracker.releaseWearer(playerUuid)
        lastSneakAirTrigger.remove(playerUuid)
        lastDuplicateWarnMs.remove(playerUuid)
    }

    private fun resolveWornCarrier(player: ServerPlayer, chest: ItemStack): SuitCarrierData? {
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
            return existing.carrier
        }

        // Slow path: CustomData component changed (equip, reconnect, Impulse, refuel, cipher edit).
        val parsed = SuitCarrierCodec.readFromCustomData(customData)
        if (parsed == null || parsed.destroyed) {
            clearArmorScale(player)
            evictPlayer(player.uuid)
            return null
        }

        val sameSuitAlreadyReconciled =
            existing != null && existing.carrier.identity.suitUuid == parsed.identity.suitUuid && existing.dbReconciled
        val entry = CachedWornCarrier(
            customDataRef = customData,
            carrier = parsed,
            dbReconciled = sameSuitAlreadyReconciled
        )
        wornCache[player.uuid] = entry
        syncArmorScale(player, parsed.loadout?.scaleModifier ?: 1.0)
        if (!sameSuitAlreadyReconciled) {
            entry.dbReconciled = true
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
            if (otherPlayer == null) {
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

    private fun flushPlayerCarrierState(player: ServerPlayer, nowMs: Long) {
        val cached = wornCache[player.uuid] ?: return
        if (cached.carrier.destroyed) return
        val chest = player.getItemBySlot(EquipmentSlot.CHEST)
        if (chest.isEmpty || chest.item !is ExosuitCarrierItem) return
        if (SuitCarrierCodec.readSuitUuid(chest) != cached.carrier.identity.suitUuid) return

        val flushed = ImpulseThrusterPhysics.advanceState(cached.carrier.runtimeState, nowMs, cached.carrier.bakedSpec)
        SuitCarrierCodec.updateRuntimeState(chest, flushed)
    }

    private fun triggerAsyncDestroyReconciliation(player: ServerPlayer, suitUuid: UUID) {
        val handle = DatabaseManager.handleOrNull() ?: return
        val server = activeServer ?: player.level().server
        val playerUuid = player.uuid
        Suit.ioScope.launch {
            try {
                val record = SuitService(handle).getSuit(suitUuid) ?: return@launch
                if (record.status != SuitStatus.DESTROYED) return@launch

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
                    if (purged) {
                        player.inventory.setChanged()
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
                    }
                }
            } catch (ex: Exception) {
                Suit.logger.debug("Failed async DESTROYED reconciliation for suit {}", suitUuid, ex)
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
            state.heat >= bakedSpec.maxHeat * 0.85 -> ChatFormatting.RED
            state.heat >= bakedSpec.maxHeat * 0.5 -> ChatFormatting.GOLD
            else -> ChatFormatting.AQUA
        }
        val hud = Component.literal(
            "[${identity.displayName}] 연료 ${state.fuel}/${bakedSpec.maxFuel} | 발열 ${state.heat.toInt()}°C/${bakedSpec.maxHeat.toInt()}°C | Impulse ${state.charges}/${bakedSpec.maxImpulseCharges}"
        ).withStyle(heatColor)
        player.sendOverlayMessage(hud)
    }
}
