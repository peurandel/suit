package prd.minecraft.suit.command

import com.mojang.brigadier.arguments.StringArgumentType
import com.mojang.brigadier.builder.LiteralArgumentBuilder
import kotlinx.coroutines.launch
import net.minecraft.ChatFormatting
import net.minecraft.commands.CommandSourceStack
import net.minecraft.commands.Commands
import net.minecraft.network.chat.Component
import net.minecraft.server.permissions.Permissions
import prd.minecraft.suit.Suit
import prd.minecraft.suit.config.DynamicParameterRegistry
import prd.minecraft.suit.database.DatabaseManager

/**
 * `/suit config` command tree for zero-reload dynamic system & governance parameters.
 *
 * Permissions:
 * - `list`, `get`: open to all players (read-only).
 * - `set`, `audit`, `reload`: operator-only (`COMMANDS_GAMEMASTER` / `COMMANDS_ADMIN`).
 */
object SuitConfigSubcommand {

    fun build(): LiteralArgumentBuilder<CommandSourceStack> =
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
                        Commands.argument("paramKey", StringArgumentType.word())
                            .executes { ctx ->
                                getParameter(ctx.source, StringArgumentType.getString(ctx, "paramKey"))
                            }
                    )
            )
            .then(
                Commands.literal("set")
                    .requires(::hasAdminPermission)
                    .then(
                        Commands.argument("paramKey", StringArgumentType.word())
                            .then(
                                Commands.argument("value", StringArgumentType.word())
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
                    .requires(::hasAdminPermission)
                    .executes { ctx -> listAuditLogs(ctx.source, paramKey = null) }
                    .then(
                        Commands.argument("paramKey", StringArgumentType.word())
                            .executes { ctx ->
                                listAuditLogs(ctx.source, StringArgumentType.getString(ctx, "paramKey"))
                            }
                    )
            )
            .then(
                Commands.literal("reload")
                    .requires(::hasAdminPermission)
                    .executes { ctx -> reloadParameters(ctx.source) }
            )

    private fun hasAdminPermission(source: CommandSourceStack): Boolean =
        source.permissions().hasPermission(Permissions.COMMANDS_GAMEMASTER) ||
            source.permissions().hasPermission(Permissions.COMMANDS_ADMIN)

    private fun listParameters(source: CommandSourceStack, categoryFilter: String?): Int {
        val handle = DatabaseManager.handleOrNull()
        if (handle == null) {
            source.sendFailure(Component.literal("[Suit Config] 데이터베이스가 아직 준비되지 않았습니다."))
            return 0
        }
        val server = source.server
        val normalizedCategory = categoryFilter?.trim()?.lowercase()?.takeIf { it.isNotBlank() }

        Suit.ioScope.launch {
            try {
                val all = DynamicParameterRegistry.listParameters(handle)
                val filtered = if (normalizedCategory == null) {
                    all
                } else {
                    all.filter { it.category.equals(normalizedCategory, ignoreCase = true) }
                }

                server.execute {
                    if (filtered.isEmpty()) {
                        val suffix = normalizedCategory?.let { " (카테고리: $it)" } ?: ""
                        source.sendSuccess(
                            { Component.literal("[Suit Config] 조회된 설정 항목이 없습니다$suffix.").withStyle(ChatFormatting.YELLOW) },
                            false
                        )
                        return@execute
                    }
                    val headerSuffix = normalizedCategory?.let { " [$it]" } ?: ""
                    source.sendSuccess(
                        { Component.literal("[Suit Config] 동적 설정 목록$headerSuffix (${filtered.size}건):").withStyle(ChatFormatting.AQUA) },
                        false
                    )
                    for (record in filtered) {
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
                }
            } catch (ex: Exception) {
                Suit.logger.error("Failed to list system parameters", ex)
                server.execute {
                    source.sendFailure(Component.literal("[Suit Config] 설정 목록 조회 중 오류가 발생했습니다."))
                }
            }
        }
        return 1
    }

    private fun getParameter(source: CommandSourceStack, paramKey: String): Int {
        val handle = DatabaseManager.handleOrNull()
        if (handle == null) {
            source.sendFailure(Component.literal("[Suit Config] 데이터베이스가 아직 준비되지 않았습니다."))
            return 0
        }
        val server = source.server
        Suit.ioScope.launch {
            try {
                val record = DynamicParameterRegistry.listParameters(handle)
                    .firstOrNull { it.paramKey == paramKey }
                server.execute {
                    if (record == null) {
                        source.sendFailure(Component.literal("[Suit Config] 존재하지 않는 설정 키입니다: $paramKey"))
                        return@execute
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
                }
            } catch (ex: Exception) {
                Suit.logger.error("Failed to fetch system parameter {}", paramKey, ex)
                server.execute {
                    source.sendFailure(Component.literal("[Suit Config] 설정 조회 중 오류가 발생했습니다."))
                }
            }
        }
        return 1
    }

    private fun setParameter(
        source: CommandSourceStack,
        paramKey: String,
        rawValue: String,
        reason: String
    ): Int {
        val handle = DatabaseManager.handleOrNull()
        if (handle == null) {
            source.sendFailure(Component.literal("[Suit Config] 데이터베이스가 아직 준비되지 않았습니다."))
            return 0
        }
        val actorUuid = source.player?.uuid
        val server = source.server
        Suit.ioScope.launch {
            try {
                val updated = DynamicParameterRegistry.updateParameter(
                    db = handle,
                    paramKey = paramKey,
                    newValue = rawValue,
                    actorUuid = actorUuid,
                    reason = reason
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
            } catch (ex: IllegalArgumentException) {
                server.execute {
                    source.sendFailure(Component.literal("[Suit Config] 설정 변경 거부: ${ex.message}"))
                }
            } catch (ex: Exception) {
                Suit.logger.error("Failed to update system parameter {} to {}", paramKey, rawValue, ex)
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
        val server = source.server
        Suit.ioScope.launch {
            try {
                val logs = DynamicParameterRegistry.listAuditLogs(handle, paramKey).take(10)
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
            } catch (ex: Exception) {
                Suit.logger.error("Failed to list parameter audit logs", ex)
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
        Suit.ioScope.launch {
            try {
                DynamicParameterRegistry.loadFromDatabase(handle)
                server.execute {
                    source.sendSuccess(
                        { Component.literal("[Suit Config] PostgreSQL에서 동적 설정 스냅샷을 다시 불러왔습니다.").withStyle(ChatFormatting.GREEN) },
                        true
                    )
                }
            } catch (ex: Exception) {
                Suit.logger.error("Failed to reload dynamic parameters", ex)
                server.execute {
                    source.sendFailure(Component.literal("[Suit Config] 설정 리로드 중 오류가 발생했습니다."))
                }
            }
        }
        return 1
    }
}

