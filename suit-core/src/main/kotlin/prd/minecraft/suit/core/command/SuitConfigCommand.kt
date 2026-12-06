package prd.minecraft.suit.core.command

import com.mojang.brigadier.CommandDispatcher
import com.mojang.brigadier.arguments.StringArgumentType
import com.mojang.brigadier.builder.LiteralArgumentBuilder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import me.lucko.fabric.api.permissions.v0.Permissions as FabricPermissions
import net.minecraft.ChatFormatting
import net.minecraft.commands.CommandSourceStack
import net.minecraft.commands.Commands
import net.minecraft.network.chat.Component
import net.minecraft.server.permissions.Permissions
import prd.minecraft.suit.config.DynamicParameterRegistry
import prd.minecraft.suit.config.ParameterAccessTier
import prd.minecraft.suit.core.SuitCoreRuntime
import prd.minecraft.suit.database.DatabaseManager

/**
 * Dynamic system & governance parameter command tree (`ADR-010`, `ADR-017`).
 *
 * Registered directly by `suit-core` under `/suitcore config` so config administration works even
 * when `suit-exosuit` is absent, and re-exported via [buildSubcommand] so `suit-exosuit` attaches
 * the identical tree under `/suit config` for 100% UX backward compatibility.
 */
object SuitConfigCommand {

    fun register(dispatcher: CommandDispatcher<CommandSourceStack>) {
        dispatcher.register(
            Commands.literal("suitcore")
                .then(buildSubcommand())
                .then(SuitCorePermCommand.buildSubcommand())
        )
    }

    fun buildSubcommand(): LiteralArgumentBuilder<CommandSourceStack> =
        Commands.literal("config")
            .then(
                Commands.literal("list")
                    .executes { ctx -> listParameters(ctx.source, categoryFilter = null) }
                    .then(
                        Commands.argument("category", StringArgumentType.word())
                            .executes { ctx ->
                                listParameters(ctx.source, StringArgumentType.getString(ctx, "category"))
                            }
                    )
            )
            .then(
                Commands.literal("get")
                    .then(
                        Commands.argument("paramKey", StringArgumentType.string())
                            .executes { ctx ->
                                getParameter(ctx.source, StringArgumentType.getString(ctx, "paramKey"))
                            }
                    )
            )
            .then(
                Commands.literal("set")
                    .requires(::hasOperatorPermission)
                    .then(
                        Commands.argument("paramKey", StringArgumentType.string())
                            .then(
                                Commands.argument("value", StringArgumentType.string())
                                    .executes { ctx ->
                                        setParameter(
                                            source = ctx.source,
                                            paramKey = StringArgumentType.getString(ctx, "paramKey"),
                                            rawValue = StringArgumentType.getString(ctx, "value"),
                                            reason = "in-game command"
                                        )
                                    }
                                    .then(
                                        Commands.argument("reason", StringArgumentType.greedyString())
                                            .executes { ctx ->
                                                setParameter(
                                                    source = ctx.source,
                                                    paramKey = StringArgumentType.getString(ctx, "paramKey"),
                                                    rawValue = StringArgumentType.getString(ctx, "value"),
                                                    reason = StringArgumentType.getString(ctx, "reason")
                                                )
                                            }
                                    )
                            )
                    )
            )
            .then(
                Commands.literal("audit")
                    .requires(::hasOperatorPermission)
                    .executes { ctx -> listAuditLogs(ctx.source, paramKey = null) }
                    .then(
                        Commands.argument("paramKey", StringArgumentType.string())
                            .executes { ctx ->
                                listAuditLogs(ctx.source, StringArgumentType.getString(ctx, "paramKey"))
                            }
                    )
            )
            .then(
                Commands.literal("reload")
                    .requires(::hasOperatorPermission)
                    .executes { ctx -> reloadParameters(ctx.source) }
            )

    private fun hasOperatorPermission(source: CommandSourceStack): Boolean =
        FabricPermissions.getPermissionValue(source, "suitcore.config").orElse(false) ||
            source.permissions().hasPermission(Permissions.COMMANDS_GAMEMASTER) ||
            source.permissions().hasPermission(Permissions.COMMANDS_ADMIN)

    private fun hasFullAdminPermission(source: CommandSourceStack): Boolean =
        FabricPermissions.getPermissionValue(source, "suitcore.config.admin").orElse(false) ||
            source.permissions().hasPermission(Permissions.COMMANDS_ADMIN)

    private fun listParameters(source: CommandSourceStack, categoryFilter: String?): Int {
        val showDevDebug = hasFullAdminPermission(source)
        val normalizedCategory = categoryFilter?.trim()?.lowercase()?.takeIf { it.isNotBlank() }
        val all = DynamicParameterRegistry.listCachedParameters()
        val visible = all.filter { rec ->
            (showDevDebug || rec.accessTier != ParameterAccessTier.DEV_DEBUG) &&
                (normalizedCategory == null || rec.category.equals(normalizedCategory, ignoreCase = true))
        }

        if (visible.isEmpty()) {
            val suffix = normalizedCategory?.let { " (카테고리: $it)" } ?: ""
            source.sendSuccess(
                { Component.literal("[Suit Config] 조회된 설정 항목이 없습니다$suffix.").withStyle(ChatFormatting.YELLOW) },
                false
            )
            return 1
        }
        val headerSuffix = normalizedCategory?.let { " [$it]" } ?: ""
        source.sendSuccess(
            { Component.literal("[Suit Config] 동적 설정 목록$headerSuffix (${visible.size}건):").withStyle(ChatFormatting.AQUA) },
            false
        )
        for (record in visible) {
            val bounds = if (record.minValue != null || record.maxValue != null) {
                " (${record.minValue ?: "-∞"}..${record.maxValue ?: "+∞"})"
            } else {
                ""
            }
            source.sendSuccess(
                {
                    Component.literal(
                        "  - ${record.paramKey} = ${record.paramValue} [${record.accessTier}/${record.valueType}]$bounds"
                    ).withStyle(ChatFormatting.GRAY)
                },
                false
            )
        }
        return 1
    }

    private fun getParameter(source: CommandSourceStack, paramKey: String): Int {
        val showDevDebug = hasFullAdminPermission(source)
        val record = DynamicParameterRegistry.listCachedParameters()
            .firstOrNull { it.paramKey == paramKey && (showDevDebug || it.accessTier != ParameterAccessTier.DEV_DEBUG) }
        if (record == null) {
            source.sendFailure(Component.literal("[Suit Config] 존재하지 않거나 열람 권한이 없는 설정 키입니다: $paramKey"))
            return 0
        }
        val bounds = if (record.minValue != null || record.maxValue != null) {
            "${record.minValue ?: "-∞"} .. ${record.maxValue ?: "+∞"}"
        } else {
            "제한 없음"
        }
        source.sendSuccess(
            { Component.literal("[Suit Config] ${record.paramKey} = ${record.paramValue}").withStyle(ChatFormatting.AQUA) },
            false
        )
        source.sendSuccess(
            {
                Component.literal(
                    "  등급: ${record.accessTier} | 카테고리: ${record.category} | 타입: ${record.valueType} | 범위: $bounds"
                ).withStyle(ChatFormatting.GRAY)
            },
            false
        )
        if (record.description.isNotBlank()) {
            source.sendSuccess(
                { Component.literal("  설명: ${record.description}").withStyle(ChatFormatting.DARK_GRAY) },
                false
            )
        }
        return 1
    }

    private fun setParameter(
        source: CommandSourceStack,
        paramKey: String,
        rawValue: String,
        reason: String
    ): Int {
        if (SuitCoreRuntime.isShuttingDown) {
            source.sendFailure(Component.literal("[Suit Config] 서버 종료 중에는 설정을 변경할 수 없습니다."))
            return 0
        }
        val handle = DatabaseManager.handleOrNull()
        if (handle == null) {
            source.sendFailure(Component.literal("[Suit Config] 데이터베이스가 아직 준비되지 않았습니다."))
            return 0
        }
        val allowedTiers = if (hasFullAdminPermission(source)) {
            setOf(ParameterAccessTier.COUNCIL, ParameterAccessTier.DEV_DEBUG)
        } else {
            setOf(ParameterAccessTier.COUNCIL)
        }
        val actorUuid = source.player?.uuid
        val server = source.server
        SuitCoreRuntime.ioScope.launch {
            try {
                val updated = DynamicParameterRegistry.updateParameter(
                    db = handle,
                    paramKey = paramKey,
                    newValue = rawValue,
                    actorUuid = actorUuid,
                    reason = reason,
                    allowedTiers = allowedTiers
                )
                server.execute {
                    source.sendSuccess(
                        {
                            Component.literal(
                                "[Suit Config] ${updated.paramKey} = ${updated.paramValue} 반영 완료 (무중단 스냅샷 즉시 적용)"
                            ).withStyle(ChatFormatting.GREEN)
                        },
                        true
                    )
                }
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: IllegalArgumentException) {
                server.execute {
                    source.sendFailure(Component.literal("[Suit Config] 설정 변경 거부: ${ex.message}"))
                }
            } catch (ex: Exception) {
                SuitCoreRuntime.logger.error("Failed to update system parameter {} to {}", paramKey, rawValue, ex)
                server.execute {
                    source.sendFailure(Component.literal("[Suit Config] 설정 변경 중 오류가 발생했습니다."))
                }
            }
        }
        return 1
    }

    private fun listAuditLogs(source: CommandSourceStack, paramKey: String?): Int {
        val handle = DatabaseManager.handleOrNull()
        if (handle == null) {
            source.sendFailure(Component.literal("[Suit Config] 데이터베이스가 아직 준비되지 않았습니다."))
            return 0
        }
        val includeDevDebug = hasFullAdminPermission(source)
        val server = source.server
        SuitCoreRuntime.ioScope.launch {
            try {
                val logs = DynamicParameterRegistry.listAuditLogs(
                    db = handle,
                    paramKey = paramKey,
                    limit = 10,
                    includeDevDebug = includeDevDebug
                )
                server.execute {
                    if (logs.isEmpty()) {
                        source.sendSuccess(
                            { Component.literal("[Suit Config] 변경 감사 이력이 없습니다.").withStyle(ChatFormatting.YELLOW) },
                            false
                        )
                        return@execute
                    }
                    source.sendSuccess(
                        { Component.literal("[Suit Config] 최근 변경 감사 이력 (${logs.size}건):").withStyle(ChatFormatting.AQUA) },
                        false
                    )
                    for (log in logs) {
                        val actor = log.actorUuid?.toString()?.take(8) ?: "SYSTEM/CONSOLE"
                        source.sendSuccess(
                            {
                                Component.literal(
                                    "  #${log.id} ${log.paramKey}: ${log.oldValue ?: "<new>"} -> ${log.newValue} (by $actor, 사유: ${log.reason})"
                                ).withStyle(ChatFormatting.GRAY)
                            },
                            false
                        )
                    }
                }
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: Exception) {
                SuitCoreRuntime.logger.error("Failed to list parameter audit logs", ex)
                server.execute {
                    source.sendFailure(Component.literal("[Suit Config] 감사 이력 조회 중 오류가 발생했습니다."))
                }
            }
        }
        return 1
    }

    private fun reloadParameters(source: CommandSourceStack): Int {
        val handle = DatabaseManager.handleOrNull()
        if (handle == null) {
            source.sendFailure(Component.literal("[Suit Config] 데이터베이스가 아직 준비되지 않았습니다."))
            return 0
        }
        val server = source.server
        SuitCoreRuntime.ioScope.launch {
            try {
                DynamicParameterRegistry.loadFromDatabase(handle)
                server.execute {
                    source.sendSuccess(
                        { Component.literal("[Suit Config] PostgreSQL에서 동적 설정 스냅샷을 다시 불러왔습니다.").withStyle(ChatFormatting.GREEN) },
                        true
                    )
                }
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: Exception) {
                SuitCoreRuntime.logger.error("Failed to reload dynamic parameters", ex)
                server.execute {
                    source.sendFailure(Component.literal("[Suit Config] 설정 리로드 중 오류가 발생했습니다."))
                }
            }
        }
        return 1
    }
}
