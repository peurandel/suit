package prd.minecraft.suit.core.command

import net.minecraft.ChatFormatting
import net.minecraft.commands.CommandSourceStack
import net.minecraft.network.chat.ClickEvent
import net.minecraft.network.chat.Component
import net.minecraft.network.chat.HoverEvent
import prd.minecraft.suit.core.combat.CombatTagTracker
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * 15-second actor-UUID-bound 2-step confirmation registry for destructive `/ops` commands (`ADR-023`).
 * Re-authorizes against the LIVE `CommandSourceStack` at confirm time, enforces per-actor/global caps,
 * uses 64-bit random tokens with `putIfAbsent`, and clears tokens on player disconnect.
 */
object OpsConfirmRegistry {
    const val CONFIRM_TTL_MS: Long = 15_000L
    const val MAX_PENDING_PER_ACTOR: Int = 5
    const val MAX_PENDING_GLOBAL: Int = 256
    const val MAX_REASON_LENGTH: Int = 255
    val CONSOLE_ACTOR_UUID: UUID = UUID(0L, 0L)
    private val rng = SecureRandom()

    data class PendingConfirm(
        val token: String,
        val actorUuid: UUID,
        val summary: String,
        val reason: String,
        val expiresAtMs: Long,
        val authorize: (CommandSourceStack) -> Boolean,
        val liveAction: (CommandSourceStack?) -> Int
    )

    sealed class RequestResult {
        data class Created(val token: String, val expiresAtMs: Long) : RequestResult()
        data class Rejected(val message: String) : RequestResult()
    }

    sealed class ConfirmResult {
        data class Executed(val summary: String, val reason: String, val commandResult: Int) : ConfirmResult()
        data class Rejected(val message: String) : ConfirmResult()
    }

    private val pending = ConcurrentHashMap<String, PendingConfirm>()

    /** Pure deterministic request API for unit tests (no live `CommandSourceStack` needed). */
    fun request(
        actorUuid: UUID,
        summary: String,
        reason: String,
        nowMs: Long = CombatTagTracker.monotonicMillis(),
        action: () -> Unit
    ): RequestResult = requestInternal(
        actorUuid = actorUuid,
        summary = summary,
        reason = reason,
        nowMs = nowMs,
        authorize = { true },
        action = {
            action()
            1
        }
    )

    fun requestLive(
        actorUuid: UUID,
        summary: String,
        reason: String,
        nowMs: Long = CombatTagTracker.monotonicMillis(),
        authorize: (CommandSourceStack) -> Boolean,
        action: (CommandSourceStack) -> Int
    ): RequestResult = requestInternal(
        actorUuid = actorUuid,
        summary = summary,
        reason = reason,
        nowMs = nowMs,
        authorize = authorize,
        action = { src -> action(requireNotNull(src) { "Live CommandSourceStack required" }) }
    )

    private fun requestInternal(
        actorUuid: UUID,
        summary: String,
        reason: String,
        nowMs: Long,
        authorize: (CommandSourceStack) -> Boolean,
        action: (CommandSourceStack?) -> Int
    ): RequestResult {
        val cleanReason = reason.trim()
        if (cleanReason.isEmpty()) {
            return RequestResult.Rejected("감사 사유(reason)는 필수이며 비워둘 수 없습니다.")
        }
        if (cleanReason.length > MAX_REASON_LENGTH) {
            return RequestResult.Rejected("감사 사유는 ${MAX_REASON_LENGTH}자를 초과할 수 없습니다.")
        }
        pruneExpired(nowMs)
        if (pending.size >= MAX_PENDING_GLOBAL) {
            return RequestResult.Rejected("대기 중인 운영 확인 요청이 너무 많습니다. 잠시 후 다시 시도하세요.")
        }
        val actorCount = pending.values.count { it.actorUuid == actorUuid }
        if (actorCount >= MAX_PENDING_PER_ACTOR) {
            return RequestResult.Rejected("동시에 대기할 수 있는 확인 토큰은 최대 ${MAX_PENDING_PER_ACTOR}개입니다. 기존 요청을 확인 또는 취소하세요.")
        }
        val expiresAt = nowMs + CONFIRM_TTL_MS
        repeat(8) {
            val token = generateToken()
            val entry = PendingConfirm(token, actorUuid, summary, cleanReason, expiresAt, authorize, action)
            if (pending.putIfAbsent(token, entry) == null) {
                return RequestResult.Created(token, expiresAt)
            }
        }
        return RequestResult.Rejected("확인 토큰 생성에 실패했습니다. 다시 시도하세요.")
    }

    /**
     * Convenience wrapper that sends a clickable `[실행 확인]` + `[취소]` prompt to [source].
     * Re-authorizes [authorize] and passes the LIVE `CommandSourceStack` to [action] on `/ops confirm`.
     */
    fun promptConfirmation(
        source: CommandSourceStack,
        summary: String,
        reason: String,
        authorize: (CommandSourceStack) -> Boolean = SuitCommandAuthz::isAdmin,
        action: (CommandSourceStack) -> Int
    ): Int {
        val actorUuid = SuitCommandAuthz.actorUuidOrNull(source) ?: run {
            source.sendFailure(Component.literal("[Ops] 플레이어 또는 서버 콘솔에서만 확인 토큰을 요청할 수 있습니다."))
            return 0
        }
        return when (val res = requestLive(actorUuid, summary, reason, authorize = authorize, action = action)) {
            is RequestResult.Rejected -> {
                source.sendFailure(Component.literal("[Ops] ${res.message}"))
                0
            }
            is RequestResult.Created -> {
                val confirmBtn = Component.literal("[실행 확인]")
                    .withStyle { style ->
                        style.withColor(ChatFormatting.RED)
                            .withBold(true)
                            .withClickEvent(ClickEvent.RunCommand("/ops confirm ${res.token}"))
                            .withHoverEvent(HoverEvent.ShowText(Component.literal("/ops confirm ${res.token} 실행 (15초 제한)")))
                    }
                val cancelBtn = Component.literal("[취소]")
                    .withStyle { style ->
                        style.withColor(ChatFormatting.GRAY)
                            .withClickEvent(ClickEvent.RunCommand("/ops cancel ${res.token}"))
                            .withHoverEvent(HoverEvent.ShowText(Component.literal("대기 중인 확인 토큰을 취소합니다.")))
                    }
                source.sendSuccess(
                    {
                        Component.literal("[Ops 확인 필요] $summary | 사유: ${reason.trim()} (15초 내 확인)\n  ")
                            .withStyle(ChatFormatting.GOLD)
                            .append(confirmBtn)
                            .append(Component.literal("  "))
                            .append(cancelBtn)
                            .append(Component.literal("  (/ops confirm ${res.token})").withStyle(ChatFormatting.DARK_GRAY))
                    },
                    false
                )
                1
            }
        }
    }

    /** Unit-test confirm overload (invokes pure action without a live `CommandSourceStack`). */
    fun confirm(
        actorUuid: UUID,
        rawToken: String,
        nowMs: Long = CombatTagTracker.monotonicMillis()
    ): ConfirmResult {
        val token = rawToken.trim().lowercase()
        val entry = pending[token]
            ?: return ConfirmResult.Rejected("유효하지 않거나 이미 만료된 확인 토큰입니다: $rawToken")
        if (nowMs > entry.expiresAtMs) {
            pending.remove(token, entry)
            return ConfirmResult.Rejected("확인 토큰이 만료되었습니다 (15초 제한 초과). 명령을 다시 요청하세요.")
        }
        if (entry.actorUuid != actorUuid) {
            return ConfirmResult.Rejected("본인이 요청한 확인 토큰만 승인할 수 있습니다.")
        }
        if (!pending.remove(token, entry)) {
            return ConfirmResult.Rejected("이미 처리된 확인 토큰입니다.")
        }
        val rc = entry.liveAction.invoke(null)
        return ConfirmResult.Executed(entry.summary, entry.reason, rc)
    }

    /** Live-server confirm that re-verifies [PendingConfirm.authorize] and passes the live [source]. */
    fun confirmLive(
        source: CommandSourceStack,
        rawToken: String,
        nowMs: Long = CombatTagTracker.monotonicMillis()
    ): ConfirmResult {
        val actorUuid = SuitCommandAuthz.actorUuidOrNull(source)
            ?: return ConfirmResult.Rejected("플레이어 또는 서버 콘솔에서만 확인 토큰을 승인할 수 있습니다.")
        val token = rawToken.trim().lowercase()
        val entry = pending[token]
            ?: return ConfirmResult.Rejected("유효하지 않거나 이미 만료된 확인 토큰입니다: $rawToken")
        if (nowMs > entry.expiresAtMs) {
            pending.remove(token, entry)
            return ConfirmResult.Rejected("확인 토큰이 만료되었습니다 (15초 제한 초과). 명령을 다시 요청하세요.")
        }
        if (entry.actorUuid != actorUuid) {
            return ConfirmResult.Rejected("본인이 요청한 확인 토큰만 승인할 수 있습니다.")
        }
        if (!entry.authorize(source)) {
            pending.remove(token, entry)
            return ConfirmResult.Rejected("권한이 변경되어 이 작업을 승인할 수 없습니다.")
        }
        if (!pending.remove(token, entry)) {
            return ConfirmResult.Rejected("이미 처리된 확인 토큰입니다.")
        }
        val rc = entry.liveAction.invoke(source)
        return ConfirmResult.Executed(entry.summary, entry.reason, rc)
    }

    fun cancel(actorUuid: UUID, rawToken: String): Boolean {
        val token = rawToken.trim().lowercase()
        val entry = pending[token] ?: return false
        if (entry.actorUuid != actorUuid) return false
        return pending.remove(token, entry)
    }

    fun clearActor(actorUuid: UUID) {
        pending.entries.removeIf { (_, v) -> v.actorUuid == actorUuid }
    }

    fun pruneExpired(nowMs: Long = CombatTagTracker.monotonicMillis()) {
        pending.entries.removeIf { (_, v) -> nowMs > v.expiresAtMs }
    }

    fun clear() {
        pending.clear()
    }

    private fun generateToken(): String {
        val bytes = ByteArray(8)
        rng.nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }
}
