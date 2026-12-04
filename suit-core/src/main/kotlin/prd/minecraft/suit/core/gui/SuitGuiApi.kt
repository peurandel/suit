package prd.minecraft.suit.core.gui

import net.minecraft.network.chat.Component
import net.minecraft.network.chat.Style
import net.minecraft.network.chat.TextColor
import net.minecraft.server.MinecraftServer
import net.minecraft.server.level.ServerPlayer
import prd.minecraft.suit.core.SuitCoreRuntime
import prd.minecraft.suit.core.event.GuiBeforeOpenEvent
import prd.minecraft.suit.thread.ServerSessionGuard
import java.util.UUID

/**
 * Core GUI / Interaction API (`ADR-017` Core API #7).
 * Decouples GUI providers (`suit-economy`, `suit-storage`, `suit-exosuit`) from combat-mode
 * interceptors via [GuiBeforeOpenEvent] (`INV-MOD-001`, `INV-COMBAT-HUD-SAFE`).
 */
object SuitGuiApi {
    /**
     * Dispatches [GuiBeforeOpenEvent] synchronously on the server thread before opening any sgui screen
     * so modules like `suit-exosuit` can safely exit virtual combat hotbar overlays without coupling.
     */
    fun prepareGuiOpen(player: ServerPlayer, guiId: String) {
        SuitCoreRuntime.events.postSync(GuiBeforeOpenEvent(player = player, guiId = guiId))
    }

    /**
     * Re-enters the server thread, validates the exact player session (`INV-THR-003`), invokes [prepareGuiOpen],
     * and executes [openBlock].
     */
    fun openValidatedGui(
        server: MinecraftServer,
        playerUuid: UUID,
        expectedPlayer: ServerPlayer,
        guiId: String,
        openBlock: (ServerPlayer) -> Unit
    ) {
        ServerSessionGuard.runOnValidatedPlayer(server, playerUuid, expectedPlayer) { activePlayer ->
            prepareGuiOpen(activePlayer, guiId)
            openBlock(activePlayer)
        }
    }
}

/**
 * Semantic 24-bit RGB design tokens & HUD channel priorities (`ADR-017` Core API #7 — consolidating Stage 4 core-design).
 */
object SuitTelemetryApi {
    const val COLOR_PRIMARY: Int = 0x38BDF8
    const val COLOR_SUCCESS: Int = 0x4ADE80
    const val COLOR_WARNING: Int = 0xFACC15
    const val COLOR_DANGER: Int = 0xF87171
    const val COLOR_SHIELD: Int = 0x60A5FA
    const val COLOR_MUTED: Int = 0x94A3B8

    enum class HudChannelPriority(val rank: Int) {
        CRITICAL_ALERT(100),
        SHIELD_COMBAT(80),
        EXOSUIT_TELEMETRY(50),
        STATUS_PASSIVE(10)
    }

    fun styled(text: String, rgb: Int): Component =
        Component.literal(text).withStyle(Style.EMPTY.withColor(TextColor.fromRgb(rgb)))
}
