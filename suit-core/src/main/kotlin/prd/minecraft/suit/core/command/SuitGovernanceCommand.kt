package prd.minecraft.suit.core.command

import com.mojang.brigadier.arguments.StringArgumentType
import com.mojang.brigadier.builder.LiteralArgumentBuilder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import net.minecraft.ChatFormatting
import net.minecraft.commands.CommandSourceStack
import net.minecraft.commands.Commands
import net.minecraft.network.chat.Component
import prd.minecraft.suit.config.DynamicParameterRegistry
import prd.minecraft.suit.config.GovernanceMasterMode
import prd.minecraft.suit.config.GovernanceMode
import prd.minecraft.suit.config.MothershipGovernanceRegistry
import prd.minecraft.suit.config.MothershipGovernanceService
import prd.minecraft.suit.core.SuitCoreRuntime
import prd.minecraft.suit.database.DatabaseManager

/**
 * `/ops governance` control commands (`ADR-028`, `INV-GOV-001`):
 * lets staff inspect and transition each Mothership service between `OPERATOR`, `SUPERVISED`, and `COUNCIL`,
 * or instantaneously lock all services back into `OPERATOR` via the emergency master override.
 */
object SuitGovernanceCommand {

    fun buildSubcommand(): LiteralArgumentBuilder<CommandSourceStack> =
        Commands.literal("governance")
            .requires { SuitCommandAuthz.isModerator(it) }
            .executes { ctx -> statusCmd(ctx.source) }
            .then(Commands.literal("status").executes { ctx -> statusCmd(ctx.source) })
            .then(
                Commands.literal("master")
                    .requires { SuitCommandAuthz.isAdmin(it) }
                    .then(
                        Commands.argument("mode", StringArgumentType.word())
                            .suggests { _, builder ->
                                SuitCommandAuthz.suggestMatches(builder, listOf("per_service", "operator"))
                            }
                            .then(
                                Commands.argument("reason", StringArgumentType.greedyString())
                                    .executes { ctx ->
                                        val rawMode = StringArgumentType.getString(ctx, "mode").trim().uppercase()
                                        val reason = StringArgumentType.getString(ctx, "reason")
                                        val target = runCatching { GovernanceMasterMode.valueOf(rawMode) }.getOrElse {
                                            ctx.source.sendFailure(Component.literal("[Ops 거버넌스] 마스터 모드는 per_service 또는 operator여야 합니다."))
                                            return@executes 0
                                        }
                                        OpsConfirmRegistry.promptConfirmation(
                                            source = ctx.source,
                                            summary = "모선 거버넌스 마스터 모드 전환: ${target.name}",
                                            reason = reason,
                                            authorize = { SuitCommandAuthz.isAdmin(it) }
                                        ) { liveSrc ->
                                            setMasterModeCmd(liveSrc, target, reason.trim())
                                        }
                                    }
                            )
                    )
            )
            .then(
                Commands.literal("set")
                    .requires { SuitCommandAuthz.isAdmin(it) }
                    .then(
                        Commands.argument("service", StringArgumentType.word())
                            .suggests { _, builder ->
                                SuitCommandAuthz.suggestMatches(
                                    builder,
                                    listOf("all") + MothershipGovernanceService.entries.map { it.key }
                                )
                            }
                            .then(
                                Commands.argument("mode", StringArgumentType.word())
                                    .suggests { _, builder ->
                                        SuitCommandAuthz.suggestMatches(
                                            builder,
                                            listOf("operator", "supervised", "council")
                                        )
                                    }
                                    .then(
                                        Commands.argument("reason", StringArgumentType.greedyString())
                                            .executes { ctx ->
                                                val rawSvc = StringArgumentType.getString(ctx, "service").trim()
                                                val rawMode = StringArgumentType.getString(ctx, "mode").trim().uppercase()
                                                val reason = StringArgumentType.getString(ctx, "reason")
                                                val mode = runCatching { GovernanceMode.valueOf(rawMode) }.getOrElse {
                                                    ctx.source.sendFailure(Component.literal("[Ops 거버넌스] 모드는 operator / supervised / council 중 하나여야 합니다."))
                                                    return@executes 0
                                                }
                                                val allTargets = rawSvc.equals("all", ignoreCase = true)
                                                val service = if (allTargets) null else MothershipGovernanceRegistry.findServiceOrNull(rawSvc)
                                                if (!allTargets && service == null) {
                                                    ctx.source.sendFailure(
                                                        Component.literal(
                                                            "[Ops 거버넌스] 알 수 없는 서비스입니다: $rawSvc (${MothershipGovernanceService.entries.joinToString { it.key }})"
                                                        )
                                                    )
                                                    return@executes 0
                                                }
                                                val targetLabel = service?.displayName ?: "모선 전체 8개 서비스"
                                                OpsConfirmRegistry.promptConfirmation(
                                                    source = ctx.source,
                                                    summary = "모선 거버넌스 전환: $targetLabel -> ${mode.name} (${mode.koreanLabel})",
                                                    reason = reason,
                                                    authorize = { SuitCommandAuthz.isAdmin(it) }
                                                ) { liveSrc ->
                                                    setServiceModeCmd(liveSrc, service, mode, reason.trim())
                                                }
                                            }
                                    )
                            )
                    )
            )

    private fun statusCmd(source: CommandSourceStack): Int {
        val snap = DynamicParameterRegistry.snapshot()
        val master = MothershipGovernanceRegistry.masterMode(snap)
        source.sendSuccess(
            {
                Component.literal(
                    "[Ops 거버넌스] 마스터 제어: ${if (master == GovernanceMasterMode.OPERATOR) "비상 운영자 직할 잠금(OPERATOR)" else "서비스별 개별 제어(PER_SERVICE)"}"
                ).withStyle(if (master == GovernanceMasterMode.OPERATOR) ChatFormatting.RED else ChatFormatting.AQUA)
            },
            false
        )
        for (svc in MothershipGovernanceService.entries) {
            val raw = MothershipGovernanceRegistry.rawMode(svc, snap)
            val effective = MothershipGovernanceRegistry.effectiveMode(svc, snap)
            val color = when (effective) {
                GovernanceMode.OPERATOR -> ChatFormatting.YELLOW
                GovernanceMode.SUPERVISED -> ChatFormatting.GOLD
                GovernanceMode.COUNCIL -> ChatFormatting.GREEN
            }
            val lockNote = if (raw != effective) " (설정: ${raw.name}, 비상 잠금 적용 중)" else ""
            source.sendSuccess(
                {
                    Component.literal("  - ${svc.key} (${svc.displayName}): ${effective.name} [${effective.koreanLabel}]$lockNote")
                        .withStyle(color)
                },
                false
            )
        }
        return 1
    }

    private fun setMasterModeCmd(source: CommandSourceStack, mode: GovernanceMasterMode, reason: String): Int {
        if (SuitCoreRuntime.isShuttingDown) {
            source.sendFailure(Component.literal("[Ops 거버넌스] 서버 종료 중에는 거버넌스 모드를 변경할 수 없습니다."))
            return 0
        }
        val handle = DatabaseManager.handleOrNull() ?: run {
            source.sendFailure(Component.literal("[Ops 거버넌스] 데이터베이스가 준비되지 않았습니다."))
            return 0
        }
        val actorUuid = source.player?.uuid
        val server = source.server
        SuitCoreRuntime.ioScope.launch {
            try {
                DynamicParameterRegistry.updateParameter(
                    db = handle,
                    paramKey = MothershipGovernanceRegistry.MASTER_PARAM_KEY,
                    newValue = mode.name,
                    actorUuid = actorUuid,
                    reason = reason,
                    allowedTiers = null
                )
                server.execute {
                    VanillaCommandManager.syncPlayerCommandTrees(server)
                    source.sendSuccess(
                        { Component.literal("[Ops 거버넌스] 마스터 모드 -> ${mode.name} 반영 완료").withStyle(ChatFormatting.GREEN) },
                        true
                    )
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (ex: Exception) {
                SuitCoreRuntime.logger.error("Failed to update governance master mode to {}", mode, ex)
                server.execute {
                    source.sendFailure(Component.literal("[Ops 거버넌스] 마스터 모드 변경 실패: ${ex.message}"))
                }
            }
        }
        return 1
    }

    private fun setServiceModeCmd(
        source: CommandSourceStack,
        service: MothershipGovernanceService?,
        mode: GovernanceMode,
        reason: String
    ): Int {
        if (SuitCoreRuntime.isShuttingDown) {
            source.sendFailure(Component.literal("[Ops 거버넌스] 서버 종료 중에는 거버넌스 모드를 변경할 수 없습니다."))
            return 0
        }
        val handle = DatabaseManager.handleOrNull() ?: run {
            source.sendFailure(Component.literal("[Ops 거버넌스] 데이터베이스가 준비되지 않았습니다."))
            return 0
        }
        val actorUuid = source.player?.uuid
        val server = source.server
        val updates = if (service == null) {
            MothershipGovernanceService.entries.associate { it.paramKey to mode.name }
        } else {
            mapOf(service.paramKey to mode.name)
        }
        val label = service?.key ?: "all"
        SuitCoreRuntime.ioScope.launch {
            try {
                DynamicParameterRegistry.updateParametersBatch(
                    db = handle,
                    updates = updates,
                    actorUuid = actorUuid,
                    reason = reason,
                    allowedTiers = null
                )
                server.execute {
                    VanillaCommandManager.syncPlayerCommandTrees(server)
                    source.sendSuccess(
                        {
                            Component.literal(
                                "[Ops 거버넌스] $label -> ${mode.name} (${mode.koreanLabel}) 반영 완료"
                            ).withStyle(ChatFormatting.GREEN)
                        },
                        true
                    )
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (ex: Exception) {
                SuitCoreRuntime.logger.error("Failed to update governance mode {} to {}", label, mode, ex)
                server.execute {
                    source.sendFailure(Component.literal("[Ops 거버넌스] 거버넌스 모드 변경 실패: ${ex.message}"))
                }
            }
        }
        return 1
    }
}
