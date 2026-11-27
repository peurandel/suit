package prd.minecraft.suit.exosuit

import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents
import net.minecraft.ChatFormatting
import net.minecraft.network.chat.Component
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.entity.EquipmentSlot
import net.minecraft.world.phys.Vec3
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Server-thread Impulse flight controller & ActionBar HUD for Standard Suit Mk.1.
 * Runtime fuel/heat/charge states are keyed by each suit's unique [suitUuid] so swapping suits
 * never mixes telemetry or bypasses destroyed-suit checks, and all player physics & HUD mutations
 * run exclusively on the Minecraft server thread (INV-THR-002).
 */
object SuitFlightController {
    private val suitStates = ConcurrentHashMap<UUID, SuitFlightState>()
    private val destroyedSuits: MutableSet<UUID> = ConcurrentHashMap.newKeySet()
    private val lastSneakAirTrigger = ConcurrentHashMap<UUID, Long>()
    private const val SNEAK_JUMP_COOLDOWN_MS: Long = 600L

    fun register() {
        ServerPlayConnectionEvents.DISCONNECT.register { handler, _ ->
            lastSneakAirTrigger.remove(handler.player.uuid)
        }

        ServerTickEvents.END_SERVER_TICK.register { server ->
            val tickCount = server.tickCount
            val nowMs = System.currentTimeMillis()
            for (player in server.playerList.players) {
                val chest = player.getItemBySlot(EquipmentSlot.CHEST)
                val suitUuid = StandardSuitMk1Item.readSuitUuid(chest) ?: continue
                if (destroyedSuits.contains(suitUuid)) continue

                // Trigger Impulse when sneaking mid-air with upward jump momentum (simple vanilla-friendly gesture)
                if (player.isShiftKeyDown && !player.onGround() && player.deltaMovement.y > 0.25) {
                    val lastTrigger = lastSneakAirTrigger[player.uuid] ?: 0L
                    if (nowMs - lastTrigger >= SNEAK_JUMP_COOLDOWN_MS) {
                        lastSneakAirTrigger[player.uuid] = nowMs
                        tryTriggerImpulse(player, nowMs)
                    }
                }

                // Refresh lightweight ActionBar HUD every 10 ticks (0.5s) while wearing Suit Mk.1.
                if (tickCount % 10 == 0) {
                    val state = getOrInitState(suitUuid, nowMs)
                    val advanced = ImpulseThrusterPhysics.advanceState(state, nowMs)
                    suitStates[suitUuid] = advanced
                    sendHud(player, advanced)
                }
            }
        }
    }

    fun tryTriggerImpulse(
        player: ServerPlayer,
        nowMs: Long = System.currentTimeMillis(),
        spec: SuitMk1Spec = SuitMk1Spec.DEFAULT
    ): Boolean {
        val chest = player.getItemBySlot(EquipmentSlot.CHEST)
        if (!StandardSuitMk1Item.isSuitStack(chest)) {
            player.sendSystemMessage(Component.literal("[Suit] 표준 슈트 Mk.1을 흉갑 슬롯에 착용해야 합니다."))
            return false
        }

        val suitUuid = StandardSuitMk1Item.readSuitUuid(chest)
        if (suitUuid == null || destroyedSuits.contains(suitUuid)) {
            player.sendOverlayMessage(
                Component.literal("[Suit Mk.1] 유효하지 않거나 파괴된 슈트입니다.").withStyle(ChatFormatting.RED)
            )
            return false
        }

        val current = getOrInitState(suitUuid, nowMs, spec)
        val evaluation = ImpulseThrusterPhysics.tryImpulse(current, player.y, nowMs, spec)
        suitStates[suitUuid] = evaluation.state

        if (!evaluation.succeeded) {
            val reasonText = when (evaluation.failureReason) {
                ImpulseFailureReason.OVERHEATED -> "과열 상태! 냉각 대기 중"
                ImpulseFailureReason.NO_CHARGES -> "Impulse 충전 대기 중"
                ImpulseFailureReason.INSUFFICIENT_FUEL -> "연료 부족"
                null -> "추진 불가"
            }
            player.sendOverlayMessage(
                Component.literal("[Suit Mk.1] $reasonText").withStyle(ChatFormatting.RED)
            )
            return false
        }

        val look = player.lookAngle
        val speed = spec.baseThrustSpeed * evaluation.effectiveThrustMultiplier
        val boost = Vec3(
            look.x * speed,
            maxOf(spec.verticalLift * evaluation.effectiveThrustMultiplier, look.y * speed + 0.35),
            look.z * speed
        )
        player.deltaMovement = boost
        player.needsSync = true
        player.syncVelocity = true
        player.resetFallDistance()
        sendHud(player, evaluation.state, spec)
        return true
    }

    fun getStateSnapshot(suitUuid: UUID, nowMs: Long = System.currentTimeMillis()): SuitFlightState? {
        val existing = suitStates[suitUuid] ?: return null
        val advanced = ImpulseThrusterPhysics.advanceState(existing, nowMs)
        suitStates[suitUuid] = advanced
        return advanced
    }

    fun markSuitDestroyed(suitUuid: UUID, playerUuid: UUID) {
        destroyedSuits.add(suitUuid)
        suitStates.remove(suitUuid)
        lastSneakAirTrigger.remove(playerUuid)
    }

    private fun getOrInitState(
        suitUuid: UUID,
        nowMs: Long,
        spec: SuitMk1Spec = SuitMk1Spec.DEFAULT
    ): SuitFlightState =
        suitStates.computeIfAbsent(suitUuid) { SuitFlightState.initial(spec, nowMs) }

    private fun sendHud(player: ServerPlayer, state: SuitFlightState, spec: SuitMk1Spec = SuitMk1Spec.DEFAULT) {
        val heatColor = when {
            state.heat >= spec.maxHeat * 0.85 -> ChatFormatting.RED
            state.heat >= spec.maxHeat * 0.5 -> ChatFormatting.GOLD
            else -> ChatFormatting.AQUA
        }
        val hud = Component.literal(
            "[Mk.1] 연료 ${state.fuel}/${spec.maxFuel} | 발열 ${state.heat.toInt()}°C/${spec.maxHeat.toInt()}°C | Impulse ${state.charges}/${spec.maxImpulseCharges}"
        ).withStyle(heatColor)
        player.sendOverlayMessage(hud)
    }
}
