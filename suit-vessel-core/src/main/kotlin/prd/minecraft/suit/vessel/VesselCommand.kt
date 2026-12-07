package prd.minecraft.suit.vessel

import com.mojang.brigadier.arguments.StringArgumentType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import net.minecraft.ChatFormatting
import net.minecraft.commands.CommandSourceStack
import net.minecraft.commands.Commands
import net.minecraft.network.chat.Component
import prd.minecraft.suit.core.SuitCoreRuntime
import prd.minecraft.suit.core.command.CommandCooldownThrottle
import prd.minecraft.suit.core.command.HelpTopic
import prd.minecraft.suit.core.command.MenuEntry
import prd.minecraft.suit.core.command.SuitCommandAuthz
import prd.minecraft.suit.core.command.SuitCommandRegistry
import prd.minecraft.suit.database.DatabaseManager
import prd.minecraft.suit.social.SocialRuntime
import prd.minecraft.suit.thread.ServerSessionGuard
import net.minecraft.world.item.Items
import java.util.UUID

/**
 * Mounts `/ship info <vesselUuid>` and `/ship waves` via [SuitCommandRegistry.registerShipBranch] (`ADR-023`).
 */
object VesselCommand {
    private val cooldown = CommandCooldownThrottle(1_000L)

    fun register() {
        SuitCommandRegistry.setShipRootExecutor { src -> listWaves(src) }
        SuitCommandRegistry.registerShipBranch {
            Commands.literal("info")
                .then(
                    Commands.argument("vesselUuid", StringArgumentType.string())
                        .executes { ctx -> showVessel(ctx.source, StringArgumentType.getString(ctx, "vesselUuid")) }
                )
        }
        SuitCommandRegistry.registerShipBranch {
            Commands.literal("waves")
                .executes { ctx -> listWaves(ctx.source) }
        }
        SuitCommandRegistry.registerMenuEntry(
            MenuEntry(
                id = "ship",
                label = "함선 & 워프 (/ship)",
                description = "함선 상태 · 활성 워프 파동 · 길드 결투",
                icon = { Items.ELYTRA },
                order = 65,
                onClick = { p -> listWaves(p.createCommandSourceStack()) }
            )
        )
        SuitCommandRegistry.registerHelpTopic(
            HelpTopic(
                topic = "ship",
                title = "함선 & 워프 (/ship)",
                summary = "함선 정보, 활성 워프 파동, 길드 함선 결투를 조회/관리합니다.",
                examples = listOf(
                    "/ship" to "활성 워프 파동 조회",
                    "/ship info " to "소유/소속 함선 UUID 상태·연료·좌표 조회",
                    "/ship waves" to "활성 워프 파동 목록"
                )
            )
        )
    }

    private fun canViewVessel(source: CommandSourceStack, v: VesselRecord): Boolean {
        if (v.ownerType == VesselOwnerType.PUBLIC || SuitCommandAuthz.isAdmin(source)) return true
        val callerUuid = source.player?.uuid ?: return false
        return when (v.ownerType) {
            VesselOwnerType.PLAYER -> v.ownerId == callerUuid
            VesselOwnerType.GUILD -> SocialRuntime.snapshotCache.snapshot().guildMemberByUser[callerUuid]?.guildId == v.ownerId
            VesselOwnerType.PUBLIC -> true
        }
    }

    private fun showVessel(source: CommandSourceStack, rawId: String): Int {
        val player = source.player
        if (player != null && cooldown.tryAcquire(player.uuid) > 0L) {
            source.sendFailure(Component.literal("[Ship] 잠시 후 다시 시도하세요."))
            return 0
        }
        val vid = runCatching { UUID.fromString(rawId.trim()) }.getOrNull() ?: run {
            source.sendFailure(Component.literal("[Ship] 잘못된 함선 UUID입니다: $rawId"))
            return 0
        }
        val handle = DatabaseManager.handleOrNull() ?: run {
            source.sendFailure(Component.literal("[Ship] DB가 준비되지 않았습니다."))
            return 0
        }
        val server = source.server
        val callerUuid = player?.uuid
        SuitCoreRuntime.ioScope.launch {
            try {
                val v = VesselService(handle).getVessel(vid)
                if (player != null && callerUuid != null) {
                    ServerSessionGuard.runOnValidatedPlayer(server, callerUuid, player) { live ->
                        val liveSrc = live.createCommandSourceStack()
                        if (v == null || !canViewVessel(liveSrc, v)) {
                            live.sendSystemMessage(Component.literal("[Ship] 조회할 수 있는 함선을 찾을 수 없습니다: $vid").withStyle(ChatFormatting.RED))
                        } else {
                            live.sendSystemMessage(
                                Component.literal(
                                    "[Ship] ${v.displayName} [${v.vesselClass}/T${v.hullTier}] 상태=${v.status} | 연료=${v.fuel}/${v.maxFuel} | ${v.coordinates.dimensionId} (${v.coordinates.x.toInt()}, ${v.coordinates.y.toInt()}, ${v.coordinates.z.toInt()})"
                                ).withStyle(ChatFormatting.AQUA)
                            )
                        }
                    }
                } else {
                    server.execute {
                        if (v == null || !canViewVessel(source, v)) {
                            source.sendFailure(Component.literal("[Ship] 조회할 수 있는 함선을 찾을 수 없습니다: $vid"))
                        } else {
                            source.sendSuccess(
                                {
                                    Component.literal(
                                        "[Ship] ${v.displayName} [${v.vesselClass}/T${v.hullTier}] 상태=${v.status} | 연료=${v.fuel}/${v.maxFuel} | ${v.coordinates.dimensionId} (${v.coordinates.x.toInt()}, ${v.coordinates.y.toInt()}, ${v.coordinates.z.toInt()})"
                                    ).withStyle(ChatFormatting.AQUA)
                                },
                                false
                            )
                        }
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (ex: Exception) {
                SuitCoreRuntime.logger.error("Failed to fetch vessel {}", vid, ex)
                if (player != null && callerUuid != null) {
                    ServerSessionGuard.runOnValidatedPlayer(server, callerUuid, player) { live ->
                        live.sendSystemMessage(Component.literal("[Ship] 함선 조회 중 오류가 발생했습니다.").withStyle(ChatFormatting.RED))
                    }
                } else {
                    server.execute { source.sendFailure(Component.literal("[Ship] 함선 조회 중 오류가 발생했습니다.")) }
                }
            }
        }
        return 1
    }

    private fun listWaves(source: CommandSourceStack): Int {
        val player = source.player
        if (player != null && cooldown.tryAcquire(player.uuid) > 0L) {
            source.sendFailure(Component.literal("[Ship] 잠시 후 다시 시도하세요."))
            return 0
        }
        val handle = DatabaseManager.handleOrNull() ?: run {
            source.sendFailure(Component.literal("[Ship] DB가 준비되지 않았습니다."))
            return 0
        }
        val server = source.server
        val callerUuid = player?.uuid
        SuitCoreRuntime.ioScope.launch {
            try {
                val waves = VesselService(handle).listActiveWarpWaves()
                val reply: (CommandSourceStack) -> Unit = { targetSrc ->
                    if (waves.isEmpty()) {
                        targetSrc.sendSuccess({ Component.literal("[Ship] 현재 감지된 활성 워프 파동이 없습니다.").withStyle(ChatFormatting.GRAY) }, false)
                    } else {
                        targetSrc.sendSuccess({ Component.literal("[Ship] 활성 워프 파동 (${waves.size}건):").withStyle(ChatFormatting.AQUA) }, false)
                        for (w in waves.take(15)) {
                            targetSrc.sendSuccess(
                                { Component.literal("  - 함선 ${w.vesselUuid.toString().take(8)} | ${w.origin.dimensionId} → ${w.destination.dimensionId} | 연료 ${w.fuelSpent}").withStyle(ChatFormatting.GRAY) },
                                false
                            )
                        }
                    }
                }
                if (player != null && callerUuid != null) {
                    ServerSessionGuard.runOnValidatedPlayer(server, callerUuid, player) { live -> reply(live.createCommandSourceStack()) }
                } else {
                    server.execute { reply(source) }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (ex: Exception) {
                SuitCoreRuntime.logger.error("Failed to list active warp waves", ex)
                if (player != null && callerUuid != null) {
                    ServerSessionGuard.runOnValidatedPlayer(server, callerUuid, player) { live ->
                        live.sendSystemMessage(Component.literal("[Ship] 워프 파동 조회 중 오류가 발생했습니다.").withStyle(ChatFormatting.RED))
                    }
                } else {
                    server.execute { source.sendFailure(Component.literal("[Ship] 워프 파동 조회 중 오류가 발생했습니다.")) }
                }
            }
        }
        return 1
    }
}
