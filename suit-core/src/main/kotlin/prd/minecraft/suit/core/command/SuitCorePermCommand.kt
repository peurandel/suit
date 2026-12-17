package prd.minecraft.suit.core.command

import com.mojang.brigadier.arguments.LongArgumentType
import com.mojang.brigadier.arguments.StringArgumentType
import com.mojang.brigadier.builder.LiteralArgumentBuilder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import net.minecraft.ChatFormatting
import net.minecraft.commands.CommandSourceStack
import net.minecraft.commands.Commands
import net.minecraft.network.chat.Component
import prd.minecraft.suit.core.SuitCoreRuntime
import prd.minecraft.suit.core.authz.AuthzExplainNode
import prd.minecraft.suit.core.authz.AuthzObject
import prd.minecraft.suit.core.authz.AuthzSubject
import prd.minecraft.suit.core.authz.SuitAuthzEngine
import prd.minecraft.suit.core.authz.TupleMutation
import java.time.Instant
import java.util.UUID

/**
 * `/ops perm check|grant|revoke` administration commands backed by Zanzibar (`REQ-AUTHZ-001 ~ 005`, `ADR-023`).
 */
object SuitCorePermCommand {

    private fun hasPermAdmin(src: CommandSourceStack): Boolean =
        SuitCommandAuthz.isAdmin(src) || SuitCommandAuthz.canExecuteNode(src, "suit.ops.perm")

    fun buildSubcommand(): LiteralArgumentBuilder<CommandSourceStack> =
        Commands.literal("perm")
            .requires(::hasPermAdmin)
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
                                            .then(
                                                Commands.argument("ttlSeconds", LongArgumentType.longArg(0L))
                                                    .then(
                                                        Commands.argument("reason", StringArgumentType.greedyString())
                                                            .executes { ctx ->
                                                                val obj = StringArgumentType.getString(ctx, "object")
                                                                val rel = StringArgumentType.getString(ctx, "relation")
                                                                val sub = StringArgumentType.getString(ctx, "subject")
                                                                val ttl = LongArgumentType.getLong(ctx, "ttlSeconds")
                                                                val reason = StringArgumentType.getString(ctx, "reason")
                                                                OpsConfirmRegistry.promptConfirmation(
                                                                    source = ctx.source,
                                                                    summary = "권한 부여: $obj#$rel @ $sub (ttl=${ttl}s)",
                                                                    reason = reason,
                                                                    authorize = ::hasPermAdmin
                                                                ) { liveSrc ->
                                                                    executeGrant(liveSrc, obj, rel, sub, ttl, reason.trim())
                                                                }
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
                                            .then(
                                                Commands.argument("reason", StringArgumentType.greedyString())
                                                    .executes { ctx ->
                                                        val obj = StringArgumentType.getString(ctx, "object")
                                                        val rel = StringArgumentType.getString(ctx, "relation")
                                                        val sub = StringArgumentType.getString(ctx, "subject")
                                                        val reason = StringArgumentType.getString(ctx, "reason")
                                                        OpsConfirmRegistry.promptConfirmation(
                                                            source = ctx.source,
                                                            summary = "권한 회수: $obj#$rel @ $sub",
                                                            reason = reason,
                                                            authorize = ::hasPermAdmin
                                                        ) { liveSrc ->
                                                            executeRevoke(liveSrc, obj, rel, sub, reason.trim())
                                                        }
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

    internal fun canMutateTuple(
        isConsole: Boolean,
        actorRank: Int,
        obj: AuthzObject,
        relation: String,
        targetRank: Int = 0,
        subject: AuthzSubject? = null
    ): Boolean {
        if (isConsole) return true
        if (subject != null &&
            ((obj.namespace == "server" && obj.objectId == "global") ||
                (obj.namespace == "mothership" && obj.objectId == "main") ||
                obj.namespace == "command")
        ) {
            val isSingleUser = subject.namespace == "user" &&
                subject.relation == null &&
                runCatching { UUID.fromString(subject.id) }.isSuccess
            if (!isSingleUser) return false
        }
        if (obj.namespace == "server" && obj.objectId == "global") {
            return when (relation) {
                "staff_owner", "staff_admin" -> actorRank >= 3
                "staff_moderator" -> actorRank >= 2
                "banned", "muted", "trade_frozen" -> actorRank >= 3 && (targetRank == 0 || actorRank > targetRank)
                else -> actorRank >= 2
            }
        }
        if (obj.namespace == "mothership" && obj.objectId == "main") {
            return when (relation) {
                "council_member", "judiciary" -> actorRank >= 2
                "exiled" -> actorRank >= 3 && (targetRank == 0 || actorRank > targetRank)
                else -> actorRank >= 3
            }
        }
        if (obj.namespace == "command") {
            val node = obj.objectId.trim().lowercase()
            if (node == "*" ||
                node == "suit.*" ||
                node == "suit.owner" ||
                node.startsWith("suit.owner.") ||
                node == "suit.dev" ||
                node.startsWith("suit.dev.") ||
                node == "suit.ops" ||
                node == "suit.ops.*" ||
                node == "suit.ops.admin" ||
                node.startsWith("suit.ops.admin.") ||
                node == "suit.ops.perm" ||
                node.startsWith("suit.ops.perm.") ||
                node == "suit.ops.config" ||
                node.startsWith("suit.ops.config.")
            ) {
                return actorRank >= 3
            }
            return actorRank >= 2
        }
        return actorRank >= 3
    }

    private fun resyncOnlineTargetCommands(source: CommandSourceStack, subject: AuthzSubject) {
        if (subject.namespace != "user") return
        val targetUuid = runCatching { UUID.fromString(subject.id) }.getOrNull() ?: return
        val online = source.server.playerList.getPlayer(targetUuid) ?: return
        source.server.commands.sendCommands(online)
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
        val isConsole = SuitCommandAuthz.isConsoleBootstrap(source)
        val actorUuid = source.player?.uuid
        val targetUuid = if (subject.namespace == "user" && subject.relation == null) {
            runCatching { UUID.fromString(subject.id) }.getOrNull()
        } else {
            null
        }
        val expiresAt = if (ttlSeconds > 0L) Instant.now().plusSeconds(ttlSeconds) else null
        SuitCoreRuntime.ioScope.launch {
            try {
                if (!isConsole) {
                    val freshSnap = SuitAuthzEngine.freshSnapshot(prd.minecraft.suit.database.DatabaseManager.handleOrNull())
                    val liveActorRank = actorUuid?.let { SuitAuthzEngine.rawStaffRankInSnapshot(freshSnap, it) } ?: 0
                    val liveTargetRank = targetUuid?.let { SuitAuthzEngine.rawStaffRankInSnapshot(freshSnap, it) } ?: 0
                    if (!canMutateTuple(false, liveActorRank, obj, relation, liveTargetRank, subject)) {
                        source.server.execute {
                            source.sendFailure(Component.literal("[Authz] 해당 상위 권한($obj#$relation) 또는 subject($subject)를 변경할 수 있는 직급이 아닙니다."))
                        }
                        return@launch
                    }
                }
                val zookie = SuitAuthzEngine.writeTuples(
                    listOf(TupleMutation.Upsert(obj, relation, subject, expiresAt)),
                    actorUuid,
                    reason
                )
                source.server.execute {
                    resyncOnlineTargetCommands(source, subject)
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
                SuitCoreRuntime.logger.error("Failed to grant Zanzibar tuple {}#{} @ {}", obj, relation, subject, ex)
                source.server.execute {
                    source.sendFailure(Component.literal("[Authz] 권한 부여 중 오류가 발생했습니다."))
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
        val isConsole = SuitCommandAuthz.isConsoleBootstrap(source)
        val actorUuid = source.player?.uuid
        val targetUuid = if (subject.namespace == "user" && subject.relation == null) {
            runCatching { UUID.fromString(subject.id) }.getOrNull()
        } else {
            null
        }
        SuitCoreRuntime.ioScope.launch {
            try {
                if (!isConsole) {
                    val freshSnap = SuitAuthzEngine.freshSnapshot(prd.minecraft.suit.database.DatabaseManager.handleOrNull())
                    val liveActorRank = actorUuid?.let { SuitAuthzEngine.rawStaffRankInSnapshot(freshSnap, it) } ?: 0
                    val liveTargetRank = targetUuid?.let { SuitAuthzEngine.rawStaffRankInSnapshot(freshSnap, it) } ?: 0
                    if (!canMutateTuple(false, liveActorRank, obj, relation, liveTargetRank, subject)) {
                        source.server.execute {
                            source.sendFailure(Component.literal("[Authz] 해당 상위 권한($obj#$relation) 또는 subject($subject)를 변경할 수 있는 직급이 아닙니다."))
                        }
                        return@launch
                    }
                }
                val zookie = SuitAuthzEngine.writeTuples(
                    listOf(TupleMutation.Delete(obj, relation, subject)),
                    actorUuid,
                    reason
                )
                source.server.execute {
                    resyncOnlineTargetCommands(source, subject)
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
                SuitCoreRuntime.logger.error("Failed to revoke Zanzibar tuple {}#{} @ {}", obj, relation, subject, ex)
                source.server.execute {
                    source.sendFailure(Component.literal("[Authz] 권한 회수 중 오류가 발생했습니다."))
                }
            }
        }
        return 1
    }
}
