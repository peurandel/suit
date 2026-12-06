package prd.minecraft.suit.ops

import com.mojang.brigadier.CommandDispatcher
import com.mojang.brigadier.arguments.LongArgumentType
import com.mojang.brigadier.arguments.StringArgumentType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import me.lucko.fabric.api.permissions.v0.Permissions as FabricPermissions
import net.minecraft.ChatFormatting
import net.minecraft.commands.CommandSourceStack
import net.minecraft.commands.Commands
import net.minecraft.network.chat.Component
import net.minecraft.server.permissions.Permissions as McPermissions
import prd.minecraft.suit.core.SuitCoreRuntime
import prd.minecraft.suit.core.persistence.StaleDeliveryMonitor
import prd.minecraft.suit.core.persistence.StaleResolutionAction
import prd.minecraft.suit.database.DatabaseManager
import prd.minecraft.suit.database.UserRepository
import prd.minecraft.suit.thread.ServerSessionGuard
import java.time.Duration
import java.util.UUID

/**
 * `/ops` live operations command tree (`REQ-OPS-001 ~ 004`).
 */
object OpsCommand {

    fun register(dispatcher: CommandDispatcher<CommandSourceStack>) {
        dispatcher.register(
            Commands.literal("ops")
                .requires(::hasAnyOpsPermission)
                .then(
                    Commands.literal("circuit")
                        .then(
                            Commands.literal("list")
                                .executes { ctx -> listCircuitBreakers(ctx.source) }
                        )
                        .then(
                            Commands.literal("trip")
                                .requires(::hasAdminOpsPermission)
                                .then(
                                    Commands.argument("gateKey", StringArgumentType.word())
                                        .then(
                                            Commands.argument("reason", StringArgumentType.greedyString())
                                                .executes { ctx ->
                                                    setCircuit(
                                                        ctx.source,
                                                        StringArgumentType.getString(ctx, "gateKey"),
                                                        tripped = true,
                                                        reason = StringArgumentType.getString(ctx, "reason")
                                                    )
                                                }
                                        )
                                )
                        )
                        .then(
                            Commands.literal("reset")
                                .requires(::hasAdminOpsPermission)
                                .then(
                                    Commands.argument("gateKey", StringArgumentType.word())
                                        .executes { ctx ->
                                            setCircuit(
                                                ctx.source,
                                                StringArgumentType.getString(ctx, "gateKey"),
                                                tripped = false,
                                                reason = "manual reset"
                                            )
                                        }
                                )
                        )
                )
                .then(
                    Commands.literal("sanction")
                        .then(
                            Commands.argument("type", StringArgumentType.word())
                                .then(
                                    Commands.argument("targetUuid", StringArgumentType.string())
                                        .then(
                                            Commands.argument("durationMinutes", LongArgumentType.longArg(0L))
                                                .then(
                                                    Commands.argument("reason", StringArgumentType.greedyString())
                                                        .executes { ctx ->
                                                            issueSanction(
                                                                ctx.source,
                                                                StringArgumentType.getString(ctx, "type"),
                                                                StringArgumentType.getString(ctx, "targetUuid"),
                                                                LongArgumentType.getLong(ctx, "durationMinutes"),
                                                                StringArgumentType.getString(ctx, "reason")
                                                            )
                                                        }
                                                )
                                        )
                                )
                        )
                )
                .then(
                    Commands.literal("stale")
                        .requires(::hasAdminOpsPermission)
                        .executes { ctx -> listStale(ctx.source) }
                        .then(
                            Commands.literal("resolve")
                                .then(
                                    Commands.argument("domain", StringArgumentType.word())
                                        .then(
                                            Commands.argument("recordId", StringArgumentType.string())
                                                .then(
                                                    Commands.argument("action", StringArgumentType.word())
                                                        .then(
                                                            Commands.argument("reason", StringArgumentType.greedyString())
                                                                .executes { ctx ->
                                                                    resolveStale(
                                                                        ctx.source,
                                                                        StringArgumentType.getString(ctx, "domain"),
                                                                        StringArgumentType.getString(ctx, "recordId"),
                                                                        StringArgumentType.getString(ctx, "action"),
                                                                        StringArgumentType.getString(ctx, "reason")
                                                                    )
                                                                }
                                                        )
                                                )
                                        )
                                )
                        )
                )
                .then(
                    Commands.literal("vanish")
                        .executes { ctx -> toggleVanish(ctx.source) }
                )
                .then(
                    Commands.literal("inspect")
                        .then(
                            Commands.argument("playerName", StringArgumentType.word())
                                .executes { ctx ->
                                    inspectPlayer(ctx.source, StringArgumentType.getString(ctx, "playerName"))
                                }
                        )
                )
        )
    }

    private fun hasAnyOpsPermission(source: CommandSourceStack): Boolean =
        FabricPermissions.getPermissionValue(source, "suit.ops").orElse(false) ||
            source.permissions().hasPermission(McPermissions.COMMANDS_GAMEMASTER) ||
            source.permissions().hasPermission(McPermissions.COMMANDS_ADMIN)

    private fun hasAdminOpsPermission(source: CommandSourceStack): Boolean =
        FabricPermissions.getPermissionValue(source, "suit.ops.admin").orElse(false) ||
            source.permissions().hasPermission(McPermissions.COMMANDS_ADMIN)

    private fun listCircuitBreakers(source: CommandSourceStack): Int {
        source.sendSuccess({ Component.literal("[Ops] 서킷 브레이커 현황:").withStyle(ChatFormatting.AQUA) }, false)
        for ((gate, state) in OpsRuntime.circuitBreakers.snapshot().toSortedMap()) {
            val status = if (state.isTripped) "TRIPPED (${state.reason})" else "CLOSED"
            val color = if (state.isTripped) ChatFormatting.RED else ChatFormatting.GREEN
            source.sendSuccess({ Component.literal("  - $gate: $status").withStyle(color) }, false)
        }
        return 1
    }

    private fun setCircuit(source: CommandSourceStack, gateKey: String, tripped: Boolean, reason: String): Int {
        val handle = DatabaseManager.handleOrNull() ?: run {
            source.sendFailure(Component.literal("[Ops] DB가 초기화되지 않았습니다."))
            return 0
        }
        val isConsole = source.player == null
        val actorUuid: UUID? = source.player?.uuid
        SuitCoreRuntime.ioScope.launch {
            try {
                val res = OpsRuntime.circuitBreakers.setGate(handle, actorUuid, gateKey, tripped, reason, isConsole)
                source.server.execute {
                    if (res.success) {
                        source.sendSuccess({ Component.literal("[Ops] ${res.message}").withStyle(ChatFormatting.YELLOW) }, true)
                    } else {
                        source.sendFailure(Component.literal("[Ops] ${res.message}"))
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (ex: Exception) {
                source.server.execute { source.sendFailure(Component.literal("[Ops] 오류: ${ex.message}")) }
            }
        }
        return 1
    }

    private fun issueSanction(
        source: CommandSourceStack,
        rawType: String,
        rawTargetUuid: String,
        durationMinutes: Long,
        reason: String
    ): Int {
        val type = SanctionType.fromNameOrNull(rawType) ?: run {
            source.sendFailure(Component.literal("[Ops] 알 수 없는 제재 유형: $rawType"))
            return 0
        }
        val targetUuid = runCatching { UUID.fromString(rawTargetUuid.trim()) }.getOrElse {
            source.sendFailure(Component.literal("[Ops] 잘못된 UUID: $rawTargetUuid"))
            return 0
        }
        val svc = OpsRuntime.sanctionServiceOrNull() ?: run {
            source.sendFailure(Component.literal("[Ops] DB가 초기화되지 않았습니다."))
            return 0
        }
        val isConsole = source.player == null
        val actorUuid: UUID? = source.player?.uuid
        val duration = if (durationMinutes > 0L) Duration.ofMinutes(durationMinutes) else null
        SuitCoreRuntime.ioScope.launch {
            try {
                val res = svc.issueSanction(actorUuid, targetUuid, type, duration, reason, null, isConsole)
                source.server.execute {
                    if (res.success) {
                        source.sendSuccess({ Component.literal("[Ops] ${res.message}").withStyle(ChatFormatting.GOLD) }, true)
                    } else {
                        source.sendFailure(Component.literal("[Ops] ${res.message}"))
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (ex: Exception) {
                source.server.execute { source.sendFailure(Component.literal("[Ops] 오류: ${ex.message}")) }
            }
        }
        return 1
    }

    private fun listStale(source: CommandSourceStack): Int {
        val handle = DatabaseManager.handleOrNull() ?: run {
            source.sendFailure(Component.literal("[Ops] DB가 초기화되지 않았습니다."))
            return 0
        }
        val threshold = StaleDeliveryMonitor.DEFAULT_STALE_THRESHOLD_MINUTES
        SuitCoreRuntime.ioScope.launch {
            try {
                val entries = OpsRuntime.staleRecovery.listAllStaleDeliveries(handle, threshold)
                source.server.execute {
                    if (entries.isEmpty()) {
                        source.sendSuccess({ Component.literal("[Ops] 지연된 DELIVERING 건이 없습니다.").withStyle(ChatFormatting.GREEN) }, false)
                    } else {
                        source.sendSuccess({ Component.literal("[Ops] Stale DELIVERING ${entries.size}건:").withStyle(ChatFormatting.YELLOW) }, false)
                        for (e in entries.take(20)) {
                            source.sendSuccess({ Component.literal("  [${e.domain}] ${e.summary}").withStyle(ChatFormatting.GRAY) }, false)
                        }
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (ex: Exception) {
                source.server.execute { source.sendFailure(Component.literal("[Ops] 조회 오류: ${ex.message}")) }
            }
        }
        return 1
    }

    private fun resolveStale(
        source: CommandSourceStack,
        domain: String,
        recordId: String,
        rawAction: String,
        reason: String
    ): Int {
        val action = runCatching { StaleResolutionAction.valueOf(rawAction.trim().uppercase()) }.getOrElse {
            source.sendFailure(Component.literal("[Ops] action은 CONFIRM_DELIVERED 또는 REOPEN_AVAILABLE 여야 합니다."))
            return 0
        }
        val handle = DatabaseManager.handleOrNull() ?: run {
            source.sendFailure(Component.literal("[Ops] DB가 초기화되지 않았습니다."))
            return 0
        }
        val isConsole = source.player == null
        val actorUuid: UUID? = source.player?.uuid
        val minAge = StaleDeliveryMonitor.DEFAULT_STALE_THRESHOLD_MINUTES
        SuitCoreRuntime.ioScope.launch {
            try {
                val out = OpsRuntime.staleRecovery.resolveStaleDelivery(
                    handle, actorUuid, domain, recordId, action, reason, minAge, isConsole
                )
                source.server.execute {
                    if (out.success) {
                        source.sendSuccess({ Component.literal("[Ops] ${out.message}").withStyle(ChatFormatting.GREEN) }, true)
                    } else {
                        source.sendFailure(Component.literal("[Ops] ${out.message}"))
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (ex: Exception) {
                source.server.execute { source.sendFailure(Component.literal("[Ops] 오류: ${ex.message}")) }
            }
        }
        return 1
    }

    private fun toggleVanish(source: CommandSourceStack): Int {
        val player = source.player ?: run {
            source.sendFailure(Component.literal("[Ops] 플레이어만 Vanish를 토글할 수 있습니다."))
            return 0
        }
        val res = OpsStaffTools.toggleVanish(player.uuid, bypassAuthForConsole = hasAdminOpsPermission(source))
        if (res.success) {
            source.sendSuccess({ Component.literal("[Ops] ${res.message}").withStyle(ChatFormatting.AQUA) }, false)
            return 1
        }
        source.sendFailure(Component.literal("[Ops] ${res.message}"))
        return 0
    }

    private fun inspectPlayer(source: CommandSourceStack, playerName: String): Int {
        val target = source.server.playerList.getPlayerByName(playerName) ?: run {
            source.sendFailure(Component.literal("[Ops] 접속 중인 플레이어 '$playerName'을(를) 찾을 수 없습니다."))
            return 0
        }
        val handle = DatabaseManager.handleOrNull()
        val invSnap = OpsStaffTools.captureReadOnlyInventory(target, null, 0)
        if (handle == null) {
            source.sendSuccess(
                { Component.literal("[Ops Inspect] ${invSnap.playerName} | 인벤 ${invSnap.mainInventorySummary.size}칸 | ${invSnap.armorSummary.joinToString(", ")}").withStyle(ChatFormatting.AQUA) },
                false
            )
            return 1
        }
        val callerPlayer = source.player
        val targetUuid = target.uuid
        SuitCoreRuntime.ioScope.launch {
            try {
                val balance = UserRepository(handle).findByUuid(targetUuid)?.balance
                val activeSanctions = OpsSanctionService(handle).listActiveSanctions(targetUuid).size
                val report = Component.literal(
                    "[Ops Inspect] ${invSnap.playerName} | 잔고=${balance ?: 0} | 활성제재=$activeSanctions | 인벤=${invSnap.mainInventorySummary.size}칸"
                ).withStyle(ChatFormatting.AQUA)
                if (callerPlayer != null) {
                    ServerSessionGuard.runOnValidatedPlayer(source.server, callerPlayer.uuid, callerPlayer) {
                        callerPlayer.sendSystemMessage(report)
                    }
                } else {
                    source.server.execute { source.sendSuccess({ report }, false) }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (ex: Exception) {
                val err = Component.literal("[Ops] 조회 오류: ${ex.message}")
                if (callerPlayer != null) {
                    ServerSessionGuard.runOnValidatedPlayer(source.server, callerPlayer.uuid, callerPlayer) {
                        callerPlayer.sendSystemMessage(err)
                    }
                } else {
                    source.server.execute { source.sendFailure(err) }
                }
            }
        }
        return 1
    }
}
