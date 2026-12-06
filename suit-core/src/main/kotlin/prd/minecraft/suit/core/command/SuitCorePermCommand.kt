package prd.minecraft.suit.core.command

import com.mojang.brigadier.arguments.LongArgumentType
import com.mojang.brigadier.arguments.StringArgumentType
import com.mojang.brigadier.builder.LiteralArgumentBuilder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import me.lucko.fabric.api.permissions.v0.Permissions
import net.minecraft.ChatFormatting
import net.minecraft.commands.CommandSourceStack
import net.minecraft.commands.Commands
import net.minecraft.network.chat.Component
import net.minecraft.server.permissions.Permissions as McPermissions
import prd.minecraft.suit.core.SuitCoreRuntime
import prd.minecraft.suit.core.authz.AuthzExplainNode
import prd.minecraft.suit.core.authz.AuthzObject
import prd.minecraft.suit.core.authz.AuthzSubject
import prd.minecraft.suit.core.authz.SuitAuthzEngine
import prd.minecraft.suit.core.authz.TupleMutation
import java.time.Instant

/**
 * `/suitcore perm check|grant|revoke` administration commands backed by Zanzibar (`REQ-AUTHZ-001 ~ 005`).
 */
object SuitCorePermCommand {

    fun buildSubcommand(): LiteralArgumentBuilder<CommandSourceStack> =
        Commands.literal("perm")
            .requires { src ->
                Permissions.getPermissionValue(src, "suitcore.perm").orElse(false) ||
                    src.permissions().hasPermission(McPermissions.COMMANDS_ADMIN)
            }
            .then(
                Commands.literal("check")
                    .then(
                        Commands.argument("subject", StringArgumentType.string())
                            .then(
                                Commands.argument("relation", StringArgumentType.word())
                                    .then(
                                        Commands.argument("object", StringArgumentType.string())
                                            .executes { ctx ->
                                                executeCheck(
                                                    ctx.source,
                                                    StringArgumentType.getString(ctx, "subject"),
                                                    StringArgumentType.getString(ctx, "relation"),
                                                    StringArgumentType.getString(ctx, "object")
                                                )
                                            }
                                    )
                            )
                    )
            )
            .then(
                Commands.literal("grant")
                    .then(
                        Commands.argument("object", StringArgumentType.string())
                            .then(
                                Commands.argument("relation", StringArgumentType.word())
                                    .then(
                                        Commands.argument("subject", StringArgumentType.string())
                                            .executes { ctx ->
                                                executeGrant(
                                                    ctx.source,
                                                    StringArgumentType.getString(ctx, "object"),
                                                    StringArgumentType.getString(ctx, "relation"),
                                                    StringArgumentType.getString(ctx, "subject"),
                                                    ttlSeconds = 0L,
                                                    reason = "in-game /suitcore perm grant"
                                                )
                                            }
                                            .then(
                                                Commands.argument("ttlSeconds", LongArgumentType.longArg(0L))
                                                    .executes { ctx ->
                                                        executeGrant(
                                                            ctx.source,
                                                            StringArgumentType.getString(ctx, "object"),
                                                            StringArgumentType.getString(ctx, "relation"),
                                                            StringArgumentType.getString(ctx, "subject"),
                                                            ttlSeconds = LongArgumentType.getLong(ctx, "ttlSeconds"),
                                                            reason = "in-game /suitcore perm grant"
                                                        )
                                                    }
                                                    .then(
                                                        Commands.argument("reason", StringArgumentType.greedyString())
                                                            .executes { ctx ->
                                                                executeGrant(
                                                                    ctx.source,
                                                                    StringArgumentType.getString(ctx, "object"),
                                                                    StringArgumentType.getString(ctx, "relation"),
                                                                    StringArgumentType.getString(ctx, "subject"),
                                                                    ttlSeconds = LongArgumentType.getLong(ctx, "ttlSeconds"),
                                                                    reason = StringArgumentType.getString(ctx, "reason")
                                                                )
                                                            }
                                                    )
                                            )
                                    )
                            )
                    )
            )
            .then(
                Commands.literal("revoke")
                    .then(
                        Commands.argument("object", StringArgumentType.string())
                            .then(
                                Commands.argument("relation", StringArgumentType.word())
                                    .then(
                                        Commands.argument("subject", StringArgumentType.string())
                                            .executes { ctx ->
                                                executeRevoke(
                                                    ctx.source,
                                                    StringArgumentType.getString(ctx, "object"),
                                                    StringArgumentType.getString(ctx, "relation"),
                                                    StringArgumentType.getString(ctx, "subject"),
                                                    reason = "in-game /suitcore perm revoke"
                                                )
                                            }
                                            .then(
                                                Commands.argument("reason", StringArgumentType.greedyString())
                                                    .executes { ctx ->
                                                        executeRevoke(
                                                            ctx.source,
                                                            StringArgumentType.getString(ctx, "object"),
                                                            StringArgumentType.getString(ctx, "relation"),
                                                            StringArgumentType.getString(ctx, "subject"),
                                                            reason = StringArgumentType.getString(ctx, "reason")
                                                        )
                                                    }
                                            )
                                    )
                            )
                    )
            )

    private fun executeCheck(
        source: CommandSourceStack,
        rawSubject: String,
        relation: String,
        rawObject: String
    ): Int {
        val subject = runCatching { AuthzSubject.parse(rawSubject) }.getOrElse {
            source.sendFailure(Component.literal("[Authz] 잘못된 subject 형식: ${it.message}"))
            return 0
        }
        val obj = runCatching { AuthzObject.parse(rawObject) }.getOrElse {
            source.sendFailure(Component.literal("[Authz] 잘못된 object 형식: ${it.message}"))
            return 0
        }
        val explain = SuitAuthzEngine.explain(subject, obj.namespace, obj.objectId, relation)
        val zookie = SuitAuthzEngine.currentZookie()
        val statusColor = if (explain.matched) ChatFormatting.GREEN else ChatFormatting.RED
        source.sendSuccess(
            {
                Component.literal("[Authz] $subject -> $obj#$relation = ${explain.matched} (zookie=${zookie.seq})")
                    .withStyle(statusColor)
            },
            false
        )
        source.sendSuccess(
            { Component.literal("  경로: ${formatExplain(explain)}").withStyle(ChatFormatting.GRAY) },
            false
        )
        return if (explain.matched) 1 else 0
    }

    private fun formatExplain(node: AuthzExplainNode): String {
        val mark = if (node.matched) "✓" else "✗"
        return if (node.children.isEmpty()) {
            "${node.rule}:$mark"
        } else {
            "${node.rule}:$mark[${node.children.joinToString(", ", transform = ::formatExplain)}]"
        }
    }

    private fun executeGrant(
        source: CommandSourceStack,
        rawObject: String,
        relation: String,
        rawSubject: String,
        ttlSeconds: Long,
        reason: String
    ): Int {
        val obj = runCatching { AuthzObject.parse(rawObject) }.getOrElse {
            source.sendFailure(Component.literal("[Authz] 잘못된 object 형식: ${it.message}"))
            return 0
        }
        val subject = runCatching { AuthzSubject.parse(rawSubject) }.getOrElse {
            source.sendFailure(Component.literal("[Authz] 잘못된 subject 형식: ${it.message}"))
            return 0
        }
        val actorUuid = source.player?.uuid
        val expiresAt = if (ttlSeconds > 0L) Instant.now().plusSeconds(ttlSeconds) else null
        SuitCoreRuntime.ioScope.launch {
            try {
                val zookie = SuitAuthzEngine.writeTuples(
                    listOf(TupleMutation.Upsert(obj, relation, subject, expiresAt)),
                    actorUuid,
                    reason
                )
                source.server.execute {
                    source.sendSuccess(
                        {
                            Component.literal("[Authz] 부여 완료: $obj#$relation @ $subject (zookie=${zookie.seq})")
                                .withStyle(ChatFormatting.GREEN)
                        },
                        true
                    )
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (ex: Exception) {
                source.server.execute {
                    source.sendFailure(Component.literal("[Authz] 부여 실패: ${ex.message}"))
                }
            }
        }
        return 1
    }

    private fun executeRevoke(
        source: CommandSourceStack,
        rawObject: String,
        relation: String,
        rawSubject: String,
        reason: String
    ): Int {
        val obj = runCatching { AuthzObject.parse(rawObject) }.getOrElse {
            source.sendFailure(Component.literal("[Authz] 잘못된 object 형식: ${it.message}"))
            return 0
        }
        val subject = runCatching { AuthzSubject.parse(rawSubject) }.getOrElse {
            source.sendFailure(Component.literal("[Authz] 잘못된 subject 형식: ${it.message}"))
            return 0
        }
        val actorUuid = source.player?.uuid
        SuitCoreRuntime.ioScope.launch {
            try {
                val zookie = SuitAuthzEngine.writeTuples(
                    listOf(TupleMutation.Delete(obj, relation, subject)),
                    actorUuid,
                    reason
                )
                source.server.execute {
                    source.sendSuccess(
                        {
                            Component.literal("[Authz] 회수 완료: $obj#$relation @ $subject (zookie=${zookie.seq})")
                                .withStyle(ChatFormatting.YELLOW)
                        },
                        true
                    )
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (ex: Exception) {
                source.server.execute {
                    source.sendFailure(Component.literal("[Authz] 회수 실패: ${ex.message}"))
                }
            }
        }
        return 1
    }
}
