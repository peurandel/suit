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
import prd.minecraft.suit.core.command.SuitCommandRegistry
import prd.minecraft.suit.database.DatabaseManager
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
                    "/ship info " to "함선 UUID 상태/연료/좌표 조회",
                    "/ship waves" to "활성 워프 파동 목록"
                )
            )
        )
    }

    private fun showVessel(source: CommandSourceStack, rawId: String): Int {
        source.player?.let { p ->
            if (cooldown.tryAcquire(p.uuid) > 0L) {
                source.sendFailure(Component.literal("[Ship] 잠시 후 다시 시도하세요."))
                return 0
            }
        }
        val vid = runCatching { UUID.fromString(rawId.trim()) }.getOrNull() ?: run {
            source.sendFailure(Component.literal("[Ship] 잘못된 함선 UUID입니다: $rawId"))
            return 0
        }
        val handle = DatabaseManager.handleOrNull() ?: run {
            source.sendFailure(Component.literal("[Ship] DB가 준비되지 않았습니다."))
            return 0
        }
        SuitCoreRuntime.ioScope.launch {
            try {
                val v = VesselService(handle).getVessel(vid)
                source.server.execute {
                    if (v == null) {
                        source.sendFailure(Component.literal("[Ship] 함선을 찾을 수 없습니다: $vid"))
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
            } catch (ce: CancellationException) {
                throw ce
            } catch (ex: Exception) {
                source.server.execute { source.sendFailure(Component.literal("[Ship] 조회 오류: ${ex.message}")) }
            }
        }
        return 1
    }

    private fun listWaves(source: CommandSourceStack): Int {
        val handle = DatabaseManager.handleOrNull() ?: run {
            source.sendFailure(Component.literal("[Ship] DB가 준비되지 않았습니다."))
            return 0
        }
        SuitCoreRuntime.ioScope.launch {
            try {
                val waves = VesselService(handle).listActiveWarpWaves()
                source.server.execute {
                    if (waves.isEmpty()) {
                        source.sendSuccess({ Component.literal("[Ship] 현재 감지된 활성 워프 파동이 없습니다.").withStyle(ChatFormatting.GRAY) }, false)
                    } else {
                        source.sendSuccess({ Component.literal("[Ship] 활성 워프 파동 (${waves.size}건):").withStyle(ChatFormatting.AQUA) }, false)
                        for (w in waves.take(15)) {
                            source.sendSuccess(
                                { Component.literal("  - 함선 ${w.vesselUuid.toString().take(8)} | ${w.origin.dimensionId} → ${w.destination.dimensionId} | 연료 ${w.fuelSpent}").withStyle(ChatFormatting.GRAY) },
                                false
                            )
                        }
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (ex: Exception) {
                source.server.execute { source.sendFailure(Component.literal("[Ship] 파동 조회 오류: ${ex.message}")) }
            }
        }
        return 1
    }
}
