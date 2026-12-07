package prd.minecraft.suit.core.gui

import net.minecraft.core.BlockPos
import net.minecraft.network.chat.Component
import net.minecraft.network.chat.Style
import net.minecraft.network.chat.TextColor
import net.minecraft.server.MinecraftServer
import net.minecraft.server.level.ServerLevel
import net.minecraft.server.level.ServerPlayer
import prd.minecraft.suit.core.SuitCoreRuntime
import prd.minecraft.suit.core.event.GuiBeforeOpenEvent
import prd.minecraft.suit.thread.ServerSessionGuard
import java.util.UUID

enum class ContainerAccessLevel {
    ALLOW_FULL,
    WITHDRAW_ONLY,
    DENY
}

/**
 * Core GUI / Interaction API (`ADR-017` Core API #7).
 * Decouples GUI providers (`suit-economy`, `suit-storage`, `suit-exosuit`) from combat-mode
 * interceptors via [GuiBeforeOpenEvent] (`INV-MOD-001`, `INV-COMBAT-HUD-SAFE`).
 */
object SuitGuiApi {
    /**
     * Marker interface for block entities that open an `sgui` screen instead of a vanilla `MenuProvider`.
     * Allows `:suit-zone` to enforce live `CONTAINER_ACCESS` revocation & `WITHDRAW_ONLY` without coupling (`INV-MOD-001`).
     */
    interface SuitSguiBlockContainer

    interface ZoneContainerAccessPort {
        fun isWithdrawOnly(playerUuid: UUID): Boolean

        fun evaluateBlockContainerAccess(
            player: ServerPlayer,
            level: ServerLevel,
            pos: BlockPos?
        ): ContainerAccessLevel =
            if (pos == null) ContainerAccessLevel.ALLOW_FULL
            else if (isWithdrawOnly(player.uuid)) ContainerAccessLevel.WITHDRAW_ONLY
            else ContainerAccessLevel.ALLOW_FULL
    }

    @Volatile
    var zoneContainerAccessPort: ZoneContainerAccessPort? = null

    fun isWithdrawOnlySession(playerUuid: UUID): Boolean =
        zoneContainerAccessPort?.isWithdrawOnly(playerUuid) == true

    fun evaluateBlockContainerAccess(
        player: ServerPlayer,
        level: ServerLevel,
        pos: BlockPos?
    ): ContainerAccessLevel =
        zoneContainerAccessPort?.evaluateBlockContainerAccess(player, level, pos)
            ?: ContainerAccessLevel.ALLOW_FULL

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
 * Token-bound single-editor lock shared by placed world blocks (`NbtStorageBlock`, `ArmoryStationBlock`).
 * Binding every acquisition to a monotonic opaque token prevents stale GUI `onRemoved()` callbacks
 * from releasing a newer session's lock on same-player re-open (`INV-PART-CONSERVATION`, `INV-STR-003`).
 */
class SingleBlockEditorLock {
    @Volatile
    var holderUuid: UUID? = null
        private set

    val activeEditorUuid: UUID?
        get() = holderUuid

    private var currentToken: Long = 0L
    private var nextToken: Long = 1L

    @Synchronized
    fun tryAcquireToken(playerUuid: UUID, isHolderActive: (UUID) -> Boolean = { true }): Long? {
        val current = holderUuid
        if (current != null && current != playerUuid && isHolderActive(current)) {
            return null
        }
        val token = nextToken++
        holderUuid = playerUuid
        currentToken = token
        return token
    }

    @Synchronized
    fun tryAcquire(playerUuid: UUID, isHolderActive: (UUID) -> Boolean = { true }): Boolean =
        tryAcquireToken(playerUuid, isHolderActive) != null

    @Synchronized
    fun isHeldBy(playerUuid: UUID, token: Long): Boolean =
        holderUuid == playerUuid && currentToken == token && token > 0L

    @Synchronized
    fun release(playerUuid: UUID, token: Long? = null) {
        if (holderUuid != playerUuid) return
        if (token != null && currentToken != token) return
        holderUuid = null
        currentToken = 0L
    }

    @Synchronized
    fun forceClear() {
        holderUuid = null
        currentToken = 0L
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
