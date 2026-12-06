package prd.minecraft.suit.core.gui

import eu.pb4.sgui.api.gui.SignGui
import net.minecraft.ChatFormatting
import net.minecraft.network.chat.Component
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.item.DyeColor
import net.minecraft.world.level.block.Blocks
import prd.minecraft.suit.core.SuitCoreRuntime
import prd.minecraft.suit.thread.ServerSessionGuard

sealed class SuitInputParseResult<out T> {
    data class Value<T>(val value: T) : SuitInputParseResult<T>()
    data object Cancelled : SuitInputParseResult<Nothing>()
    data class Invalid(val reason: String) : SuitInputParseResult<Nothing>()
}

/**
 * Shared server-side `SignGui` input entry point across all modules (`ADR-022`, `INV-THR-002`, `INV-THR-003`).
 *
 * - Line 0 is the editable input field; lines 1..3 show fixed hint/range text.
 * - Blank line 0 cancels safely and invokes `onCancel()` on the server thread after session revalidation.
 * - Parse failure or out-of-range input sends a red error message and invokes `onCancel()`.
 * - Long strings exceeding Minecraft's sign line limit (~15 chars, e.g. `SLB1:` share codes) MUST NOT
 *   use SignGui; use physical items or chat click commands instead.
 */
object SuitInputGui {
    private const val POINTER_LINE: String = "^^^^^^^^^^^^^^^"
    private const val CANCEL_HINT: String = "빈칸 완료 시 취소"

    fun parseTextInput(raw: String, maxLength: Int): SuitInputParseResult<String> {
        require(maxLength >= 1) { "maxLength must be >= 1" }
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return SuitInputParseResult.Cancelled
        if (trimmed.any { it.code < 0x20 || it.code == 0x7F || it == '§' }) {
            return SuitInputParseResult.Invalid("제어 문자나 색상 코드(§)는 입력할 수 없습니다.")
        }
        if (trimmed.length > maxLength) {
            return SuitInputParseResult.Invalid("최대 ${maxLength}자까지 입력할 수 있습니다.")
        }
        return SuitInputParseResult.Value(trimmed)
    }

    fun parsePositiveInt(
        raw: String,
        label: String,
        min: Int = 1,
        max: Int = Int.MAX_VALUE
    ): SuitInputParseResult<Int> {
        require(min >= 1 && min <= max) { "Invalid int bounds: $min..$max" }
        val trimmed = raw.trim().replace(",", "").replace("_", "")
        if (trimmed.isEmpty()) return SuitInputParseResult.Cancelled
        val parsed = trimmed.toLongOrNull()
            ?: return SuitInputParseResult.Invalid("$label 값은 숫자로 입력하세요.")
        if (parsed < min.toLong() || parsed > max.toLong()) {
            return SuitInputParseResult.Invalid("$label 범위는 ${min}..${max}입니다.")
        }
        return SuitInputParseResult.Value(parsed.toInt())
    }

    fun parsePositiveLong(
        raw: String,
        label: String,
        min: Long = 1L,
        max: Long = Long.MAX_VALUE
    ): SuitInputParseResult<Long> {
        require(min >= 1L && min <= max) { "Invalid long bounds: $min..$max" }
        val trimmed = raw.trim().replace(",", "").replace("_", "")
        if (trimmed.isEmpty()) return SuitInputParseResult.Cancelled
        val parsed = trimmed.toLongOrNull()
            ?: return SuitInputParseResult.Invalid("$label 값은 숫자로 입력하세요.")
        if (parsed < min || parsed > max) {
            return SuitInputParseResult.Invalid("$label 범위는 ${min}..${max}입니다.")
        }
        return SuitInputParseResult.Value(parsed)
    }

    fun promptText(
        player: ServerPlayer,
        promptLines: List<String>,
        maxLength: Int = 32,
        onSubmit: (String) -> Unit,
        onCancel: () -> Unit = {}
    ): Boolean = openPrompt(
        player = player,
        hintLines = promptLines,
        parser = { raw -> parseTextInput(raw, maxLength) },
        onSubmit = onSubmit,
        onCancel = onCancel
    )

    fun promptPositiveInt(
        player: ServerPlayer,
        label: String,
        min: Int = 1,
        max: Int = Int.MAX_VALUE,
        extraHint: String? = null,
        onSubmit: (Int) -> Unit,
        onCancel: () -> Unit = {}
    ): Boolean {
        val hints = listOf(
            POINTER_LINE,
            extraHint ?: "$label ($min..$max)",
            CANCEL_HINT
        )
        return openPrompt(
            player = player,
            hintLines = hints,
            parser = { raw -> parsePositiveInt(raw, label, min, max) },
            onSubmit = onSubmit,
            onCancel = onCancel
        )
    }

    fun promptPositiveLong(
        player: ServerPlayer,
        label: String,
        min: Long = 1L,
        max: Long = Long.MAX_VALUE,
        extraHint: String? = null,
        onSubmit: (Long) -> Unit,
        onCancel: () -> Unit = {}
    ): Boolean {
        val hints = listOf(
            POINTER_LINE,
            extraHint ?: "$label ($min..$max)",
            CANCEL_HINT
        )
        return openPrompt(
            player = player,
            hintLines = hints,
            parser = { raw -> parsePositiveLong(raw, label, min, max) },
            onSubmit = onSubmit,
            onCancel = onCancel
        )
    }

    internal fun dispatchValidatedCallback(
        isLive: Boolean,
        isShuttingDown: Boolean,
        action: () -> Unit
    ): Boolean {
        if (isShuttingDown || !isLive) return false
        action()
        return true
    }

    private fun <T> openPrompt(
        player: ServerPlayer,
        hintLines: List<String>,
        parser: (String) -> SuitInputParseResult<T>,
        onSubmit: (T) -> Unit,
        onCancel: () -> Unit
    ): Boolean {
        if (SuitCoreRuntime.isShuttingDown || !ServerSessionGuard.isLivePlayer(player)) {
            return false
        }
        val playerUuid = player.uuid
        val server = player.level().server
        SuitGuiApi.prepareGuiOpen(player, "suit_input_sign")

        val gui = object : SignGui(player) {
            private var settled = false

            init {
                setSignType(Blocks.OAK_SIGN)
                setColor(DyeColor.BLACK)
                setLine(0, Component.empty())
                for (i in 0 until 3) {
                    val text = hintLines.getOrNull(i).orEmpty()
                    setLine(i + 1, Component.literal(text))
                }
            }

            override fun onManualClose() {
                if (!settled) {
                    settled = true
                    val rawLine = getLine(0).string
                    val parsed = parser(rawLine)
                    ServerSessionGuard.runOnValidatedPlayer(server, playerUuid, player) { livePlayer ->
                        if (SuitCoreRuntime.isShuttingDown) return@runOnValidatedPlayer
                        when (parsed) {
                            is SuitInputParseResult.Value -> onSubmit(parsed.value)
                            SuitInputParseResult.Cancelled -> onCancel()
                            is SuitInputParseResult.Invalid -> {
                                livePlayer.sendSystemMessage(
                                    Component.literal("[입력 오류] ${parsed.reason}").withStyle(ChatFormatting.RED)
                                )
                                onCancel()
                            }
                        }
                    }
                }
                super.onManualClose()
            }

            override fun onRemoved() {
                if (!settled) {
                    settled = true
                    ServerSessionGuard.runOnValidatedPlayer(server, playerUuid, player) {
                        if (!SuitCoreRuntime.isShuttingDown) {
                            onCancel()
                        }
                    }
                }
                super.onRemoved()
            }
        }
        return gui.open()
    }
}
