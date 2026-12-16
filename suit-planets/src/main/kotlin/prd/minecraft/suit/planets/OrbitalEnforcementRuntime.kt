package prd.minecraft.suit.planets

import net.minecraft.ChatFormatting
import net.minecraft.network.chat.Component
import net.minecraft.server.MinecraftServer
import net.minecraft.server.level.ServerPlayer
import prd.minecraft.suit.config.DynamicParameterRegistry
import prd.minecraft.suit.core.persistence.OrbitalEnforcementPort
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

enum class InterceptionStage {
    PENDING_DELAY,
    STAGE1_AI_SUIT,
    STAGE2_ORBITAL_WEAPON,
    COMPLETED
}

data class ActiveInterceptionSession(
    val targetUuid: UUID,
    val dimensionId: String,
    val effectiveSecurityMilli: Int,
    val reason: String,
    val stage: InterceptionStage,
    val createdAtMs: Long,
    val stage1StartsAtMs: Long,
    val stage2StartsAtMs: Long,
    val expiresAtMs: Long
)

data class PendingExecutionWarrant(
    val targetUuid: UUID,
    val lastDimensionId: String,
    val reason: String,
    val issuedAtMs: Long,
    val expiresAtMs: Long
)

/**
 * Default 20 TPS-safe implementation of [OrbitalEnforcementPort] (`ADR-024`, `INV-SEC-004`):
 * - Enforces `law.maxConcurrentInterceptions` cap so mass-ganking never degrades server tick rate.
 * - Executes tier-scaled response delay (`1.0` ~1s -> `0.5` ~18s) -> Stage 1 AI Suit interception ->
 *   Stage 2 Mothership Orbital Weapon direct strike if the offender survives Stage 1.
 * - Preserves escalated stage/deadlines across High-Sec dimension hops and issues a temporary
 *   execution warrant + evasion notification if Stage 2 expires unexecuted (`INV-SEC-004`).
 * - Cleanly swappable when `:suit-robotics` AI Suit entity module joins in Phase 4B.
 */
class OrbitalEnforcementRuntime(
    private val lawProvider: () -> SecurityLawConfig = { SecurityLawConfig.from(DynamicParameterRegistry.snapshot()) },
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val onEvasionDetected: ((targetUuid: UUID, lastDimensionId: String, reason: String, warrantExpiresAtMs: Long) -> Unit)? = null
) : OrbitalEnforcementPort {

    companion object {
        const val STAGE1_DURATION_MS: Long = 12_000L
        const val STAGE2_DURATION_MS: Long = 6_000L
        const val STAGE1_PULSE_DAMAGE: Float = 14.0f
        const val STAGE2_ORBITAL_STRIKE_DAMAGE: Float = 10_000.0f
    }

    private val sessions = ConcurrentHashMap<UUID, ActiveInterceptionSession>()
    private val pendingExecutionWarrants = ConcurrentHashMap<UUID, PendingExecutionWarrant>()

    override fun dispatchHighSecInterception(
        targetUuid: UUID,
        dimensionId: String,
        x: Double,
        y: Double,
        z: Double,
        effectiveSecurityMilli: Int,
        reason: String
    ): Boolean {
        val law = lawProvider()
        val now = clockMs()
        val delayMs = PlanetarySecurityEvaluator.computeHighSecResponseDelayMs(effectiveSecurityMilli, law)
        val stage1At = now + delayMs
        val stage2At = stage1At + STAGE1_DURATION_MS
        val expiresAt = stage2At + STAGE2_DURATION_MS
        val newSession = ActiveInterceptionSession(
            targetUuid = targetUuid,
            dimensionId = dimensionId,
            effectiveSecurityMilli = effectiveSecurityMilli,
            reason = reason,
            stage = if (delayMs <= 0L) InterceptionStage.STAGE1_AI_SUIT else InterceptionStage.PENDING_DELAY,
            createdAtMs = now,
            stage1StartsAtMs = stage1At,
            stage2StartsAtMs = stage2At,
            expiresAtMs = expiresAt
        )
        while (true) {
            val existing = sessions[targetUuid]
            if (existing == null) {
                if (sessions.size >= law.maxConcurrentInterceptions) return false
                if (sessions.putIfAbsent(targetUuid, newSession) == null) return true
            } else {
                val mergedStage1At = minOf(existing.stage1StartsAtMs, stage1At)
                val mergedStage2At = minOf(existing.stage2StartsAtMs, mergedStage1At + STAGE1_DURATION_MS)
                val mergedExpiresAt = mergedStage2At + STAGE2_DURATION_MS
                val mergedStage = when {
                    existing.stage == InterceptionStage.STAGE2_ORBITAL_WEAPON || now >= mergedStage2At ->
                        InterceptionStage.STAGE2_ORBITAL_WEAPON
                    existing.stage == InterceptionStage.STAGE1_AI_SUIT || mergedStage1At <= now ->
                        InterceptionStage.STAGE1_AI_SUIT
                    else -> InterceptionStage.PENDING_DELAY
                }
                val mergedSec = maxOf(existing.effectiveSecurityMilli, effectiveSecurityMilli)
                val mergedReason = if (existing.dimensionId != dimensionId) reason else existing.reason
                if (existing.dimensionId == dimensionId &&
                    mergedStage1At == existing.stage1StartsAtMs &&
                    mergedStage2At == existing.stage2StartsAtMs &&
                    mergedStage == existing.stage
                ) {
                    return true
                }
                val updated = existing.copy(
                    dimensionId = dimensionId,
                    effectiveSecurityMilli = mergedSec,
                    reason = mergedReason,
                    stage = mergedStage,
                    stage1StartsAtMs = mergedStage1At,
                    stage2StartsAtMs = mergedStage2At,
                    expiresAtMs = mergedExpiresAt
                )
                if (sessions.replace(targetUuid, existing, updated)) {
                    return true
                }
            }
        }
    }

    override fun activeInterceptionCount(): Int = sessions.size

    fun activeWarrantCount(): Int = pendingExecutionWarrants.size

    fun sessionOf(targetUuid: UUID): ActiveInterceptionSession? = sessions[targetUuid]

    fun pendingWarrantOf(targetUuid: UUID): PendingExecutionWarrant? = pendingExecutionWarrants[targetUuid]

    fun clearTarget(targetUuid: UUID) {
        sessions.remove(targetUuid)
        pendingExecutionWarrants.remove(targetUuid)
    }

    fun clearAll() {
        sessions.clear()
        pendingExecutionWarrants.clear()
    }

    /**
     * Pure deterministic stage advancement usable both by unit tests and 20 TPS server tick (`INV-SEC-004`).
     * Returns newly transitioned sessions so callers can emit effects/damage on the server thread.
     */
    fun advanceSessions(nowMs: Long = clockMs()): List<ActiveInterceptionSession> {
        val warrantIt = pendingExecutionWarrants.entries.iterator()
        while (warrantIt.hasNext()) {
            if (nowMs >= warrantIt.next().value.expiresAtMs) {
                warrantIt.remove()
            }
        }
        val law = lawProvider()
        val transitions = ArrayList<ActiveInterceptionSession>()
        val it = sessions.entries.iterator()
        while (it.hasNext()) {
            val entry = it.next()
            val cur = entry.value
            val nextStage = when {
                nowMs >= cur.expiresAtMs -> InterceptionStage.COMPLETED
                nowMs >= cur.stage2StartsAtMs -> InterceptionStage.STAGE2_ORBITAL_WEAPON
                nowMs >= cur.stage1StartsAtMs -> InterceptionStage.STAGE1_AI_SUIT
                else -> InterceptionStage.PENDING_DELAY
            }
            if (nextStage == InterceptionStage.COMPLETED) {
                it.remove()
                if (cur.stage == InterceptionStage.STAGE2_ORBITAL_WEAPON || nowMs >= cur.stage2StartsAtMs) {
                    val warrantExpiresAt = nowMs + law.orbitalExecutionWarrantTtlMs
                    val warrant = PendingExecutionWarrant(
                        targetUuid = cur.targetUuid,
                        lastDimensionId = cur.dimensionId,
                        reason = cur.reason,
                        issuedAtMs = nowMs,
                        expiresAtMs = warrantExpiresAt
                    )
                    val prev = pendingExecutionWarrants.put(cur.targetUuid, warrant)
                    if (prev == null || nowMs >= prev.expiresAtMs) {
                        onEvasionDetected?.invoke(cur.targetUuid, cur.dimensionId, cur.reason, warrantExpiresAt)
                    }
                }
            } else if (nextStage != cur.stage) {
                val updated = cur.copy(stage = nextStage)
                entry.setValue(updated)
                transitions.add(updated)
            }
        }
        return transitions
    }

    internal fun isPlayerInTargetDimension(sessionDim: String, playerDim: String): Boolean =
        sessionDim == playerDim

    /**
     * Server-thread 1Hz pulse executing active interception stages against online targets (`INV-THR-002`).
     */
    fun tickServerPulse(server: MinecraftServer) {
        val nowMs = clockMs()
        val transitioned = advanceSessions(nowMs)
        val transitionedUuids = HashSet<UUID>(transitioned.size)
        for (s in transitioned) {
            transitionedUuids.add(s.targetUuid)
            val player = server.playerList.getPlayer(s.targetUuid) ?: continue
            if (!player.isAlive || player.isSpectator) {
                clearTarget(s.targetUuid)
                continue
            }
            if (!isPlayerInTargetDimension(s.dimensionId, player.level().dimension().identifier().toString())) {
                continue
            }
            when (s.stage) {
                InterceptionStage.STAGE1_AI_SUIT -> {
                    player.sendSystemMessage(
                        Component.literal("[모선 방위군] 1단계 AI 슈트 요격 개시! (${s.reason})")
                            .withStyle(ChatFormatting.RED, ChatFormatting.BOLD)
                    )
                    applyInterceptionDamage(player, STAGE1_PULSE_DAMAGE)
                    if (!player.isAlive) {
                        clearTarget(s.targetUuid)
                    }
                }
                InterceptionStage.STAGE2_ORBITAL_WEAPON -> {
                    clearTarget(s.targetUuid)
                    player.sendSystemMessage(
                        Component.literal("[모선 궤도 병기] 1단계 생존 확인 — 모선 궤도 무기 직격 처형!")
                            .withStyle(ChatFormatting.DARK_RED, ChatFormatting.BOLD)
                    )
                    applyInterceptionDamage(player, STAGE2_ORBITAL_STRIKE_DAMAGE)
                }
                else -> Unit
            }
        }

        // Sustained Stage 1 AI Suit fire pressure AND delayed Stage 2 orbital strike execution after relog/dim-hop
        for ((uuid, s) in sessions) {
            if (uuid in transitionedUuids) continue
            if (s.stage != InterceptionStage.STAGE1_AI_SUIT && s.stage != InterceptionStage.STAGE2_ORBITAL_WEAPON) continue
            val player = server.playerList.getPlayer(uuid) ?: continue
            if (!player.isAlive || player.isSpectator) {
                clearTarget(uuid)
                continue
            }
            if (!isPlayerInTargetDimension(s.dimensionId, player.level().dimension().identifier().toString())) {
                continue
            }
            if (s.stage == InterceptionStage.STAGE2_ORBITAL_WEAPON) {
                clearTarget(uuid)
                player.sendSystemMessage(
                    Component.literal("[모선 궤도 병기] 1단계 생존 확인 — 모선 궤도 무기 직격 처형!")
                        .withStyle(ChatFormatting.DARK_RED, ChatFormatting.BOLD)
                )
                applyInterceptionDamage(player, STAGE2_ORBITAL_STRIKE_DAMAGE)
            } else {
                applyInterceptionDamage(player, STAGE1_PULSE_DAMAGE)
                if (!player.isAlive) {
                    clearTarget(uuid)
                }
            }
        }

        // Execute pending evasion warrants as soon as the offender rejoins / becomes vulnerable
        val warrantIt = pendingExecutionWarrants.entries.iterator()
        while (warrantIt.hasNext()) {
            val (uuid, warrant) = warrantIt.next()
            if (nowMs >= warrant.expiresAtMs) {
                warrantIt.remove()
                continue
            }
            val player = server.playerList.getPlayer(uuid) ?: continue
            if (!player.isAlive || player.isSpectator) {
                continue
            }
            warrantIt.remove()
            sessions.remove(uuid)
            player.sendSystemMessage(
                Component.literal("[모선 궤도 병기] 미집행 궤도 처형 영장 집행 — 회피 대상 강제 처형!")
                    .withStyle(ChatFormatting.DARK_RED, ChatFormatting.BOLD)
            )
            applyInterceptionDamage(player, STAGE2_ORBITAL_STRIKE_DAMAGE)
        }
    }

    private fun applyInterceptionDamage(player: ServerPlayer, amount: Float) {
        val level = player.level()
        player.hurtServer(level, level.damageSources().genericKill(), amount)
    }
}
