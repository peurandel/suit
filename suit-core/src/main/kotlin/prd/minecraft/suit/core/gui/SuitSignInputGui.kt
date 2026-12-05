package prd.minecraft.suit.core.gui

import eu.pb4.sgui.api.gui.SignGui
import net.minecraft.ChatFormatting
import net.minecraft.network.chat.Component
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.level.block.Blocks
import prd.minecraft.suit.core.SuitCoreRuntime
import prd.minecraft.suit.thread.ServerSessionGuard
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Shared server-side virtual Sign input prompt (`:suit-core`, `GUI-SIGN-001`, `INV-MOD-001`).
 *
 * Reusable across all modules (Bazaar quantities/search, Armory blueprint naming, etc.) without
 * duplicating `SignGui` lifecycle guards. Line 0 is the editable input; lines 1..3 show guidance.
 *
 * Note: Minecraft sign lines are client-width limited (~15 ASCII / ~8 CJK chars per line), so this
 * prompt is intended for numbers, short names, and search terms — not long Base64 strings.
 */
object SuitSignInputGui {

    private val DEFAULT_PROMPT_LINES = listOf("▲▲▲▲▲▲▲▲▲▲", "값을 입력하세요", "(비우면 취소)")

    fun sanitizeTextInput(raw: String, maxLength: Int = 32): String? {
        require(maxLength > 0) { "maxLength must be positive" }
        val cleaned = buildString(raw.length) {
            for (ch in raw) {
                if (!ch.isISOControl()) append(ch)
            }
        }.trim()
        if (cleaned.isEmpty()) return null
        return if (cleaned.length > maxLength) cleaned.substring(0, maxLength).trim().takeIf { it.isNotEmpty() } else cleaned
    }

    fun parseIntInput(raw: String, min: Int = 1, max: Int = Int.MAX_VALUE): Result<Int> {
        require(min <= max) { "min ($min) must be <= max ($max)" }
        val normalized = normalizeNumeric(raw)
            ?: return Result.failure(IllegalArgumentException("숫자를 입력하세요."))
        val parsed = normalized.toIntOrNull()
            ?: return Result.failure(IllegalArgumentException("허용 범위($min~$max)를 벗어났거나 올바른 정수가 아닙니다."))
        if (parsed !in min..max) {
            return Result.failure(IllegalArgumentException("입력값은 $min 이상 $max 이하여야 합니다."))
        }
        return Result.success(parsed)
    }

    fun parseLongInput(raw: String, min: Long = 1L, max: Long = Long.MAX_VALUE): Result<Long> {
        require(min <= max) { "min ($min) must be <= max ($max)" }
        val normalized = normalizeNumeric(raw)
            ?: return Result.failure(IllegalArgumentException("숫자를 입력하세요."))
        val parsed = normalized.toLongOrNull()
            ?: return Result.failure(IllegalArgumentException("허용 범위($min~$max)를 벗어났거나 올바른 정수가 아닙니다."))
        if (parsed !in min..max) {
            return Result.failure(IllegalArgumentException("입력값은 $min 이상 $max 이하여야 합니다."))
        }
        return Result.success(parsed)
    }

    private fun normalizeNumeric(raw: String): String? {
        val compact = raw.trim().replace(",", "").replace("_", "").replace(" ", "")
        return compact.takeIf { it.isNotEmpty() }
    }

    fun promptText(
        player: ServerPlayer,
        promptLines: List<String> = DEFAULT_PROMPT_LINES,
        initialValue: String = "",
        maxLength: Int = 32,
        onSubmit: (ServerPlayer, String) -> Unit,
        onCancel: (ServerPlayer) -> Unit = {}
    ): Boolean {
        return openRawPrompt(player, promptLines, initialValue) { activePlayer, submittedRaw ->
            val sanitized = submittedRaw?.let { sanitizeTextInput(it, maxLength) }
            if (sanitized == null) {
                onCancel(activePlayer)
            } else {
                onSubmit(activePlayer, sanitized)
            }
        }
    }

    fun promptInt(
        player: ServerPlayer,
        promptLines: List<String> = listOf("▲▲▲▲▲▲▲▲▲▲", "수량을 입력하세요", "(비우면 취소)"),
        min: Int = 1,
        max: Int = Int.MAX_VALUE,
        initialValue: String = "",
        onSubmit: (ServerPlayer, Int) -> Unit,
        onCancel: (ServerPlayer) -> Unit = {}
    ): Boolean {
        return openRawPrompt(player, promptLines, initialValue) { activePlayer, submittedRaw ->
            val trimmed = submittedRaw?.trim().orEmpty()
            if (trimmed.isEmpty()) {
                onCancel(activePlayer)
                return@openRawPrompt
            }
            parseIntInput(trimmed, min = min, max = max).fold(
                onSuccess = { value -> onSubmit(activePlayer, value) },
                onFailure = { err ->
                    activePlayer.sendSystemMessage(
                        Component.literal("[입력 오류] ${err.message ?: "올바른 숫자를 입력하세요."}").withStyle(ChatFormatting.RED)
                    )
                    onCancel(activePlayer)
                }
            )
        }
    }

    fun promptLong(
        player: ServerPlayer,
        promptLines: List<String> = listOf("▲▲▲▲▲▲▲▲▲▲", "숫자를 입력하세요", "(비우면 취소)"),
        min: Long = 1L,
        max: Long = Long.MAX_VALUE,
        initialValue: String = "",
        onSubmit: (ServerPlayer, Long) -> Unit,
        onCancel: (ServerPlayer) -> Unit = {}
    ): Boolean {
        return openRawPrompt(player, promptLines, initialValue) { activePlayer, submittedRaw ->
            val trimmed = submittedRaw?.trim().orEmpty()
            if (trimmed.isEmpty()) {
                onCancel(activePlayer)
                return@openRawPrompt
            }
            parseLongInput(trimmed, min = min, max = max).fold(
                onSuccess = { value -> onSubmit(activePlayer, value) },
                onFailure = { err ->
                    activePlayer.sendSystemMessage(
                        Component.literal("[입력 오류] ${err.message ?: "올바른 숫자를 입력하세요."}").withStyle(ChatFormatting.RED)
                    )
                    onCancel(activePlayer)
                }
            )
        }
    }

    private fun openRawPrompt(
        player: ServerPlayer,
        promptLines: List<String>,
        initialValue: String,
        onFinished: (ServerPlayer, String?) -> Unit
    ): Boolean {
        if (SuitCoreRuntime.isShuttingDown) return false
        if (!ServerSessionGuard.isLivePlayer(player) || player.isSpectator) return false
        SuitGuiApi.prepareGuiOpen(player, "suit_sign_input")

        val server = player.level().server
        val playerUuid = player.uuid
        val gui = object : SignGui(player) {
            private val completed = AtomicBoolean(false)
            @Volatile
            private var receivedClientUpdate: Boolean = false

            init {
                setSignType(Blocks.OAK_SIGN)
                setLine(0, Component.literal(initialValue))
                for (i in 0 until 3) {
                    val hint = promptLines.getOrNull(i) ?: ""
                    setLine(i + 1, Component.literal(hint))
                }
            }

            override fun setLineInternal(index: Int, line: Component) {
                receivedClientUpdate = true
                super.setLineInternal(index, line)
            }

            override fun onManualClose() {
                super.onManualClose()
                dispatchOnce()
            }

            override fun onRemoved() {
                super.onRemoved()
                dispatchOnce()
            }

            private fun dispatchOnce() {
                if (!completed.compareAndSet(false, true)) return
                val raw = if (receivedClientUpdate) getLine(0).string else null
                // Defer 1 task onto the server thread so FakeMenu finishes tearing down before any parent GUI opens.
                ServerSessionGuard.runOnValidatedPlayer(server, playerUuid, player) { activePlayer ->
                    onFinished(activePlayer, raw)
                }
            }
        }
        return gui.open()
    }
}
