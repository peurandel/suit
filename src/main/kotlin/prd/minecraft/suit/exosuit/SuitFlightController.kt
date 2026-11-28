package prd.minecraft.suit.exosuit

import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents
import net.minecraft.ChatFormatting
import net.minecraft.network.chat.Component
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.entity.EquipmentSlot
import net.minecraft.world.phys.Vec3
import prd.minecraft.suit.config.DynamicParameterRegistry
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Server-thread Impulse flight controller & ActionBar HUD (Phase 2.5 Zero Unworn Residency).
 *
 * Guarantees:
 * - Unworn/stored suits NEVER reside in server heap memory: only actively worn suits on online
 *   players are tracked in [activeWornSessions], and entries are evicted immediately on unequip/disconnect.
 * - `CUSTOM_DATA["suit"].runtime_state` is written on discrete state transitions (Impulse firing,
 *   disconnect flush while worn), while 0.5s HUD and `/suit info` evaluate cooling/regen lazily from
 *   timestamps to avoid inventory packet flicker.
 * - Cipher-locked suits (`encryption_uuid != null`) require holding a matching [CipherKeyItem] in the
 *   player's main 36 slots or offhand (`INV-CIPHER-KEY`).
 * - All player physics, NBT updates, and HUD messages run exclusively on the server thread (`INV-THR-002`).
 */
object SuitFlightController {
    private data class WornSuitSession(
        val suitUuid: UUID,
        val identity: SuitCarrierIdentity,
        val bakedSpec: SuitBakedSpec,
        var state: SuitFlightState
    )

    private val activeWornSessions = ConcurrentHashMap<UUID, WornSuitSession>()
    private val destroyedSuits: MutableSet<UUID> = ConcurrentHashMap.newKeySet()
    private val lastSneakAirTrigger = ConcurrentHashMap<UUID, Long>()

    fun register() {
        ServerPlayConnectionEvents.DISCONNECT.register { handler, _ ->
            val player = handler.player
            lastSneakAirTrigger.remove(player.uuid)
            val session = activeWornSessions.remove(player.uuid)
            if (session != null) {
                val nowMs = System.currentTimeMillis()
                val chest = player.getItemBySlot(EquipmentSlot.CHEST)
                if (SuitCarrierCodec.readSuitUuid(chest) == session.suitUuid) {
                    val flushed = ImpulseThrusterPhysics.advanceState(session.state, nowMs, session.bakedSpec)
                    SuitCarrierCodec.updateRuntimeState(chest, flushed)
                }
            }
        }

        ServerTickEvents.END_SERVER_TICK.register { server ->
            val tickCount = server.tickCount
            val nowMs = System.currentTimeMillis()
            val params = DynamicParameterRegistry.snapshot()

            for (player in server.playerList.players) {
                val chest = player.getItemBySlot(EquipmentSlot.CHEST)
                val carrier = SuitCarrierCodec.readFromStack(chest)
                if (carrier == null || destroyedSuits.contains(carrier.identity.suitUuid)) {
                    activeWornSessions.remove(player.uuid)
                    continue
                }

                val session = getOrSyncWornSession(player.uuid, carrier)

                // Trigger Impulse when sneaking mid-air with upward jump momentum (simple vanilla-friendly gesture)
                if (player.isShiftKeyDown && !player.onGround() && player.deltaMovement.y > 0.25) {
                    val lastTrigger = lastSneakAirTrigger[player.uuid] ?: 0L
                    if (nowMs - lastTrigger >= params.sneakJumpCooldownMs) {
                        lastSneakAirTrigger[player.uuid] = nowMs
                        tryTriggerImpulse(player, nowMs)
                    }
                }

                // Refresh lightweight ActionBar HUD using lazy timestamp evaluation (no NBT write on tick).
                if (tickCount % params.hudIntervalTicks == 0) {
                    val advanced = ImpulseThrusterPhysics.advanceState(session.state, nowMs, session.bakedSpec)
                    session.state = advanced
                    sendHud(player, session.identity, advanced, session.bakedSpec)
                }
            }
        }
    }

    fun tryTriggerImpulse(
        player: ServerPlayer,
        nowMs: Long = System.currentTimeMillis()
    ): Boolean {
        val chest = player.getItemBySlot(EquipmentSlot.CHEST)
        val carrier = SuitCarrierCodec.readFromStack(chest)
        if (carrier == null || !StandardSuitMk1Item.isSuitStack(chest)) {
            player.sendSystemMessage(Component.literal("[Suit] 외골격 슈트를 흉갑 슬롯에 착용해야 합니다."))
            return false
        }

        val suitUuid = carrier.identity.suitUuid
        if (destroyedSuits.contains(suitUuid)) {
            activeWornSessions.remove(player.uuid)
            player.sendOverlayMessage(
                Component.literal("[${carrier.identity.displayName}] 유효하지 않거나 파괴된 슈트입니다.").withStyle(ChatFormatting.RED)
            )
            return false
        }

        // INV-CIPHER-KEY: enforce physical CipherKeyItem authorization for encrypted suits.
        val heldKeys = if (carrier.cipher.isEncrypted) CipherKeyAuthorization.collectHeldKeyUuids(player) else emptySet()
        if (!CipherKeyAuthorization.canOperateSuit(carrier.cipher, heldKeys)) {
            val shortKey = carrier.cipher.encryptionUuid.toString().take(8)
            player.sendOverlayMessage(
                Component.literal("[${carrier.identity.displayName}] 암호 잠금: 키 [$shortKey]가 필요합니다.")
                    .withStyle(ChatFormatting.LIGHT_PURPLE)
            )
            return false
        }

        val session = getOrSyncWornSession(player.uuid, carrier)
        val params = DynamicParameterRegistry.snapshot()
        val dimId = player.level().dimension().identifier().toString()
        val atmosphere = params.atmosphereForDimension(dimId)

        val evaluation = ImpulseThrusterPhysics.tryImpulse(
            current = session.state,
            altitudeY = player.y,
            nowMs = nowMs,
            bakedSpec = carrier.bakedSpec,
            atmosphere = atmosphere,
            maxThrustDensityCap = params.maxThrustDensityCap
        )
        session.state = evaluation.state

        if (!evaluation.succeeded) {
            val reasonText = when (evaluation.failureReason) {
                ImpulseFailureReason.OVERHEATED -> "과열 상태! 냉각 대기 중"
                ImpulseFailureReason.NO_CHARGES -> "Impulse 충전 대기 중"
                ImpulseFailureReason.INSUFFICIENT_FUEL -> "연료 부족"
                ImpulseFailureReason.CIPHER_LOCKED -> "암호 키 필요"
                null -> "추진 불가"
            }
            player.sendOverlayMessage(
                Component.literal("[${carrier.identity.displayName}] $reasonText").withStyle(ChatFormatting.RED)
            )
            return false
        }

        // Persist updated runtime_state on discrete Impulse firing transition.
        SuitCarrierCodec.updateRuntimeState(chest, evaluation.state)

        val look = player.lookAngle
        val speed = carrier.bakedSpec.baseThrustSpeed * evaluation.effectiveThrustMultiplier
        val boost = Vec3(
            look.x * speed,
            maxOf(
                carrier.bakedSpec.verticalLift * evaluation.effectiveThrustMultiplier,
                look.y * speed + params.minVerticalBoostOffset
            ),
            look.z * speed
        )
        player.deltaMovement = boost
        player.needsSync = true
        player.syncVelocity = true
        player.resetFallDistance()
        sendHud(player, carrier.identity, evaluation.state, carrier.bakedSpec)
        return true
    }

    /**
     * Returns lazy-evaluated telemetry only if [suitUuid] is currently worn by an active player.
     * Unworn suits are never cached in memory and always return null here.
     */
    fun getStateSnapshot(suitUuid: UUID, nowMs: Long = System.currentTimeMillis()): SuitFlightState? {
        val session = activeWornSessions.values.firstOrNull { it.suitUuid == suitUuid } ?: return null
        val advanced = ImpulseThrusterPhysics.advanceState(session.state, nowMs, session.bakedSpec)
        session.state = advanced
        return advanced
    }

    fun activeWornSessionCount(): Int = activeWornSessions.size

    fun markSuitDestroyed(suitUuid: UUID, playerUuid: UUID) {
        destroyedSuits.add(suitUuid)
        activeWornSessions.remove(playerUuid)
        lastSneakAirTrigger.remove(playerUuid)
    }

    private fun getOrSyncWornSession(playerUuid: UUID, carrier: SuitCarrierData): WornSuitSession {
        val existing = activeWornSessions[playerUuid]
        if (existing != null && existing.suitUuid == carrier.identity.suitUuid) {
            return existing
        }
        val created = WornSuitSession(
            suitUuid = carrier.identity.suitUuid,
            identity = carrier.identity,
            bakedSpec = carrier.bakedSpec,
            state = carrier.runtimeState
        )
        activeWornSessions[playerUuid] = created
        return created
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
