package prd.minecraft.suit.exosuit

import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents
import net.minecraft.ChatFormatting
import net.minecraft.network.chat.Component
import net.minecraft.server.MinecraftServer
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.entity.EquipmentSlot
import net.minecraft.world.phys.Vec3
import prd.minecraft.suit.config.DynamicParameterRegistry
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Server-thread Impulse flight controller & ActionBar HUD (Phase 2.5 Strict Carrier SSOT).
 *
 * Guarantees:
 * - Zero heap suit-state replication and zero retained destroyed-suit UUIDs: `CUSTOM_DATA["suit"]`
 *   on the equipped `ItemStack` is the sole runtime truth. Unworn/stored/destroyed suits consume
 *   zero server heap memory.
 * - `CUSTOM_DATA["suit"].runtime_state` is written only on discrete state transitions (Impulse firing,
 *   carrier refuel), while 0.5s HUD and `/suit info` evaluate cooling/regen lazily from timestamps
 *   to avoid inventory packet flicker.
 * - Cipher-locked suits (`encryption_uuid != null`) require holding a matching [CipherKeyItem] in the
 *   player's main 36 slots or offhand (`INV-CIPHER-KEY`).
 * - All player physics, NBT reads/writes, and HUD messages run exclusively on the server thread (`INV-THR-002`).
 */
object SuitFlightController {
    @Volatile
    private var activeServer: MinecraftServer? = null
    private val lastSneakAirTrigger = ConcurrentHashMap<UUID, Long>()

    fun register() {
        ServerLifecycleEvents.SERVER_STARTED.register { server ->
            activeServer = server
        }

        ServerLifecycleEvents.SERVER_STOPPING.register {
            activeServer = null
            lastSneakAirTrigger.clear()
        }

        ServerPlayConnectionEvents.DISCONNECT.register { handler, _ ->
            lastSneakAirTrigger.remove(handler.player.uuid)
        }

        ServerTickEvents.END_SERVER_TICK.register { server ->
            activeServer = server
            val tickCount = server.tickCount
            val nowMs = System.currentTimeMillis()
            val params = DynamicParameterRegistry.snapshot()

            for (player in server.playerList.players) {
                val chest = player.getItemBySlot(EquipmentSlot.CHEST)
                if (!ExosuitCarrierItem.isActiveSuitStack(chest)) continue

                // Trigger Impulse when sneaking mid-air with upward jump momentum (simple vanilla-friendly gesture)
                if (player.isShiftKeyDown && !player.onGround() && player.deltaMovement.y > 0.25) {
                    val lastTrigger = lastSneakAirTrigger[player.uuid] ?: 0L
                    if (nowMs - lastTrigger >= params.sneakJumpCooldownMs) {
                        lastSneakAirTrigger[player.uuid] = nowMs
                        tryTriggerImpulse(player, nowMs)
                    }
                }

                // Refresh lightweight ActionBar HUD directly from the equipped ItemStack (no NBT write on tick).
                if (tickCount % params.hudIntervalTicks == 0) {
                    val liveCarrier = SuitCarrierCodec.readActiveFromStack(player.getItemBySlot(EquipmentSlot.CHEST))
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
            player.sendSystemMessage(Component.literal("[Suit] 외골격 슈트를 흉갑 슬롯에 착용해야 합니다."))
            return false
        }

        val rawCarrier = SuitCarrierCodec.readFromStack(chest)
        if (rawCarrier == null || rawCarrier.destroyed) {
            val name = rawCarrier?.identity?.displayName ?: "Suit"
            player.sendOverlayMessage(
                Component.literal("[$name] 유효하지 않거나 파괴된 슈트입니다.").withStyle(ChatFormatting.RED)
            )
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
     * Evaluates lazy-advanced telemetry directly from the currently worn `ItemStack` of an online player.
     * Returns null when the suit is unworn or destroyed (zero heap state retention).
     */
    fun getStateSnapshot(suitUuid: UUID, nowMs: Long = System.currentTimeMillis()): SuitFlightState? {
        val server = activeServer ?: return null
        for (player in server.playerList.players) {
            val chest = player.getItemBySlot(EquipmentSlot.CHEST)
            if (!ExosuitCarrierItem.isActiveSuitStack(chest)) continue
            val carrier = SuitCarrierCodec.readActiveFromStack(chest) ?: continue
            if (carrier.identity.suitUuid == suitUuid) {
                return ImpulseThrusterPhysics.advanceState(carrier.runtimeState, nowMs, carrier.bakedSpec)
            }
        }
        return null
    }

    fun clearPlayerTriggerState(playerUuid: UUID) {
        lastSneakAirTrigger.remove(playerUuid)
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
