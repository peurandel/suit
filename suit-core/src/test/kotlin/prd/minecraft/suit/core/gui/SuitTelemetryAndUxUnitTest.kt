package prd.minecraft.suit.core.gui

import net.minecraft.ChatFormatting
import net.minecraft.SharedConstants
import net.minecraft.network.chat.Component
import net.minecraft.server.Bootstrap
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import prd.minecraft.suit.core.command.PlayerSettingsStore
import java.util.UUID

class SuitTelemetryAndUxUnitTest {
    companion object {
        @JvmStatic
        @BeforeAll
        fun bootstrapMinecraft() {
            SharedConstants.tryDetectVersion()
            Bootstrap.bootStrap()
        }
    }

    @AfterEach
    fun tearDown() {
        SuitTelemetryApi.clearAll()
        PlayerSettingsStore.clear()
    }

    @Test
    fun `SuitTelemetryApi arbitrates ActionBar priority, suppresses lower tiers during TTL, and expires cleanly`() {
        val playerUuid = UUID.randomUUID()

        // Passive message accepted first
        assertTrue(
            SuitTelemetryApi.shouldPublishActionBar(
                playerUuid = playerUuid,
                priority = SuitTelemetryApi.HudChannelPriority.EXOSUIT_TELEMETRY,
                ttlMs = 2_000L,
                nowMs = 1_000L
            )
        )

        // Higher-priority CRITICAL_ALERT preempts active EXOSUIT_TELEMETRY
        assertTrue(
            SuitTelemetryApi.shouldPublishActionBar(
                playerUuid = playerUuid,
                priority = SuitTelemetryApi.HudChannelPriority.CRITICAL_ALERT,
                ttlMs = 2_000L,
                nowMs = 1_500L
            )
        )

        // Lower-priority EXOSUIT_TELEMETRY is suppressed while CRITICAL_ALERT TTL (1500 + 2000 = 3500) is active
        assertFalse(
            SuitTelemetryApi.shouldPublishActionBar(
                playerUuid = playerUuid,
                priority = SuitTelemetryApi.HudChannelPriority.EXOSUIT_TELEMETRY,
                ttlMs = 2_000L,
                nowMs = 3_400L
            )
        )

        // Equal priority CRITICAL_ALERT can refresh before expiry
        assertTrue(
            SuitTelemetryApi.shouldPublishActionBar(
                playerUuid = playerUuid,
                priority = SuitTelemetryApi.HudChannelPriority.CRITICAL_ALERT,
                ttlMs = 1_000L,
                nowMs = 3_450L
            )
        )

        // Once TTL expires (3450 + 1000 = 4450), lower priority resumes cleanly
        assertTrue(
            SuitTelemetryApi.shouldPublishActionBar(
                playerUuid = playerUuid,
                priority = SuitTelemetryApi.HudChannelPriority.EXOSUIT_TELEMETRY,
                ttlMs = 2_000L,
                nowMs = 4_500L
            )
        )

        // clearPlayer resets suppression immediately
        assertTrue(
            SuitTelemetryApi.shouldPublishActionBar(
                playerUuid = playerUuid,
                priority = SuitTelemetryApi.HudChannelPriority.CRITICAL_ALERT,
                ttlMs = 5_000L,
                nowMs = 5_000L
            )
        )
        SuitTelemetryApi.clearPlayer(playerUuid)
        assertTrue(
            SuitTelemetryApi.shouldPublishActionBar(
                playerUuid = playerUuid,
                priority = SuitTelemetryApi.HudChannelPriority.STATUS_PASSIVE,
                ttlMs = 1_000L,
                nowMs = 5_100L
            )
        )
    }

    @Test
    fun `SuitTabListUpdater buildFooter formats online count and filters blank segments while preserving components`() {
        val emptyFooter = SuitTabListUpdater.buildFooter(onlineCount = 3, segments = emptyList())
        assertEquals("접속 3명", emptyFooter.string)

        val footer = SuitTabListUpdater.buildFooter(
            onlineCount = 7,
            segments = listOf(
                Component.literal("[TAG]").withStyle(ChatFormatting.GOLD),
                Component.literal("   "),
                Component.literal("모선 안전구역").withStyle(ChatFormatting.AQUA)
            )
        )
        assertEquals("접속 7명 | [TAG] | 모선 안전구역", footer.string)
    }

    @Test
    fun `PlayerSettingsStore defaults, updates, and clears per player safely`() {
        val uuid = UUID.randomUUID()
        assertTrue(PlayerSettingsStore.isRecoilKickEnabled(uuid))

        PlayerSettingsStore.update(uuid) { it.copy(recoilKick = false) }
        assertFalse(PlayerSettingsStore.isRecoilKickEnabled(uuid))

        PlayerSettingsStore.remove(uuid)
        assertTrue(PlayerSettingsStore.isRecoilKickEnabled(uuid))
    }
}
