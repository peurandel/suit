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
import prd.minecraft.suit.core.authz.FabricPermissionsBridge
import prd.minecraft.suit.core.authz.SuitAuthzEngine
import prd.minecraft.suit.core.authz.TupleMutation
import java.time.Instant
import java.util.UUID

/**
 * `/ops perm check|grant|revoke` administration commands backed by Zanzibar (`REQ-AUTHZ-001 ~ 005`, `ADR-023`).
 */
object SuitCorePermCommand {

    private val LOWERCASE_ID_NAMESPACES = setOf("user", "server", "mothership", "command")

    private val OWNER_ONLY_COMMAND_ROOTS = setOf(
        "suit.owner",
        "suit.dev",
        "suit.ops.perm",
        "suit.ops.config.admin",
        "styledchat",
        "styledplayerlist",
        "voicechat.admin",
        "chunkyborder"
    )

    private fun hasPermAdmin(src: CommandSourceStack): Boolean =
        SuitCommandAuthz.isAdmin(src) || SuitCommandAuthz.canExecuteNode(src, "suit.ops.perm")

    private fun normalizeObject(obj: AuthzObject): AuthzObject {
        val ns = obj.namespace.trim().lowercase()
        val id = if (ns in LOWERCASE_ID_NAMESPACES) obj.objectId.trim().lowercase() else obj.objectId.trim()
        return AuthzObject(ns, id)
    }

    private fun normalizeSubject(subject: AuthzSubject): AuthzSubject {
        val ns = subject.namespace.trim().lowercase()
        val id = if (ns in LOWERCASE_ID_NAMESPACES) subject.id.trim().lowercase() else subject.id.trim()
        return AuthzSubject(ns, id, subject.relation?.trim()?.lowercase())
    }

    private fun isOwnerTargetSubject(subject: AuthzSubject): Boolean {
        val norm = normalizeSubject(subject)
        if (norm.relation != null) {
            return true
        }
        if (norm.namespace == "user" && norm.id == "*") {
            return true
        }
        return SuitAuthzEngine.check(norm, "server", "global", "staff_owner")
    }

    internal fun requiresOwnerForMutation(
        obj: AuthzObject,
        relation: String,
        subject: AuthzSubject? = null
    ): Boolean {
        val ns = obj.namespace.trim().lowercase()
        val id = obj.objectId.trim().lowercase()
        val rel = relation.trim().lowercase()
        if (ns == "server") {
            return true
        }
        if (subject != null && isOwnerTargetSubject(subject)) {
            return true
        }
        if (ns == "command") {
            if (rel != "execute" && rel != "deny") {
                return true
            }
            if (id.contains('*')) {
                return true
            }
            if (OWNER_ONLY_COMMAND_ROOTS.any { r -> id == r || id.startsWith("$r.") }) {
                return true
            }
            if ((id == "grim" || id.startsWith("grim.")) && id != "grim.alerts") {
                return true
            }
        }
        return false
    }

    internal fun canModifyTuple(
        source: CommandSourceStack,
        obj: AuthzObject,
        relation: String,
        subject: AuthzSubject? = null
    ): Boolean {
        if (requiresOwnerForMutation(obj, relation, subject)) {
            return SuitCommandAuthz.isOwner(source)
        }
        if (!hasPermAdmin(source)) {
            return false
        }
        if (SuitCommandAuthz.isOwner(source)) {
            return true
        }
        val ns = obj.namespace.trim().lowercase()
        if (ns != "command" && !SuitCommandAuthz.isAdmin(source)) {
            return false
        }
        if (ns == "command") {
            val id = obj.objectId.trim().lowercase()
            if (FabricPermissionsBridge.isPrivilegedPermission(id) &&
                !SuitCommandAuthz.canExecuteNode(source, id)
            ) {
                return false
            }
        }
        return true
    }

    private fun denialMessage(
        source: CommandSourceStack,
        obj: AuthzObject,
        relation: String,
        subject: AuthzSubject? = null
    ): String {
        val ns = obj.namespace.trim().lowercase()
        val id = obj.objectId.trim().lowercase()
        return when {
            requiresOwnerForMutation(obj, relation, subject) ->
                "[Authz] $obj#$relation" + (if (subject != null) " @ $subject" else "") +
                    " 변경은 staff_owner만 수행할 수 있습니다."
            !hasPermAdmin(source) ->
                "[Authz] 권한 관리 명령을 수행할 권한이 없습니다."
            ns != "command" && !SuitCommandAuthz.isAdmin(source) ->
                "[Authz] $ns 네임스페이스 변경은 staff_admin 이상만 수행할 수 있습니다."
            ns == "command" && FabricPermissionsBridge.isPrivilegedPermission(id) &&
                !SuitCommandAuthz.canExecuteNode(source, id) ->
                "[Authz] 본인이 보유하지 않은 권한 노드($id)는 변경할 수 없습니다."
            else ->
                "[Authz] $obj#$relation 변경 권한이 없습니다."
        }
    }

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
                                                                val objRaw = StringArgumentType.getString(ctx, "object")
                                                                val relRaw = StringArgumentType.getString(ctx, "relation")
                                                                val subRaw = StringArgumentType.getString(ctx, "subject")
                                                                val ttl = LongArgumentType.getLong(ctx, "ttlSeconds")
                                                                val reason = StringArgumentType.getString(ctx, "reason")
                                                                val parsedObj = runCatching { normalizeObject(AuthzObject.parse(objRaw)) }.getOrElse {
                                                                    ctx.source.sendFailure(Component.literal("[Authz] 잘못된 object 형식: ${it.message}"))
                                                                    return@executes 0
                                                                }
                                                                val parsedSub = runCatching { normalizeSubject(AuthzSubject.parse(subRaw)) }.getOrElse {
                                                                    ctx.source.sendFailure(Component.literal("[Authz] 잘못된 subject 형식: ${it.message}"))
                                                                    return@executes 0
                                                                }
                                                                val rel = relRaw.trim().lowercase()
                                                                if (!canModifyTuple(ctx.source, parsedObj, rel, parsedSub)) {
                                                                    ctx.source.sendFailure(Component.literal(denialMessage(ctx.source, parsedObj, rel, parsedSub)))
                                                                    return@executes 0
                                                                }
                                                                OpsConfirmRegistry.promptConfirmation(
                                                                    source = ctx.source,
                                                                    summary = "권한 부여: $parsedObj#$rel @ $parsedSub (ttl=${ttl}s)",
                                                                    reason = reason,
                                                                    authorize = { liveSrc -> canModifyTuple(liveSrc, parsedObj, rel, parsedSub) }
                                                                ) { liveSrc ->
                                                                    executeGrant(liveSrc, parsedObj.toString(), rel, parsedSub.toString(), ttl, reason.trim())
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
                                                        val objRaw = StringArgumentType.getString(ctx, "object")
                                                        val relRaw = StringArgumentType.getString(ctx, "relation")
                                                        val subRaw = StringArgumentType.getString(ctx, "subject")
                                                        val reason = StringArgumentType.getString(ctx, "reason")
                                                        val parsedObj = runCatching { normalizeObject(AuthzObject.parse(objRaw)) }.getOrElse {
                                                            ctx.source.sendFailure(Component.literal("[Authz] 잘못된 object 형식: ${it.message}"))
                                                            return@executes 0
                                                        }
                                                        val parsedSub = runCatching { normalizeSubject(AuthzSubject.parse(subRaw)) }.getOrElse {
                                                            ctx.source.sendFailure(Component.literal("[Authz] 잘못된 subject 형식: ${it.message}"))
                                                            return@executes 0
                                                        }
                                                        val rel = relRaw.trim().lowercase()
                                                        if (!canModifyTuple(ctx.source, parsedObj, rel, parsedSub)) {
                                                            ctx.source.sendFailure(Component.literal(denialMessage(ctx.source, parsedObj, rel, parsedSub)))
                                                            return@executes 0
                                                        }
                                                        OpsConfirmRegistry.promptConfirmation(
                                                            source = ctx.source,
                                                            summary = "권한 회수: $parsedObj#$rel @ $parsedSub",
                                                            reason = reason,
                                                            authorize = { liveSrc -> canModifyTuple(liveSrc, parsedObj, rel, parsedSub) }
                                                        ) { liveSrc ->
                                                            executeRevoke(liveSrc, parsedObj.toString(), rel, parsedSub.toString(), reason.trim())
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
        val subject = runCatching { normalizeSubject(AuthzSubject.parse(rawSubject)) }.getOrElse {
            source.sendFailure(Component.literal("[Authz] 잘못된 subject 형식: ${it.message}"))
            return 0
        }
        val obj = runCatching { normalizeObject(AuthzObject.parse(rawObject)) }.getOrElse {
            source.sendFailure(Component.literal("[Authz] 잘못된 object 형식: ${it.message}"))
            return 0
        }
        val rel = relation.trim().lowercase()
        val explain = SuitAuthzEngine.explain(subject, obj.namespace, obj.objectId, rel)
        val zookie = SuitAuthzEngine.currentZookie()
        val statusColor = if (explain.matched) ChatFormatting.GREEN else ChatFormatting.RED
        source.sendSuccess(
            {
                Component.literal("[Authz] $subject -> $obj#$rel = ${explain.matched} (zookie=${zookie.seq})")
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

    private fun resyncOnlineTargetCommands(source: CommandSourceStack, subject: AuthzSubject) {
        if (subject.namespace != "user") return
        val targetUuid = runCatching { UUID.fromString(subject.id) }.getOrNull() ?: return
        val online = source.server.playerList.getPlayer(targetUuid) ?: return
        source.server.commands.sendCommands(online)
    }

    internal suspend fun persistGrant(
        rawObject: String,
        relation: String,
        rawSubject: String,
        ttlSeconds: Long,
        actorUuid: UUID?,
        reason: String
    ): prd.minecraft.suit.core.authz.Zookie {
        val obj = normalizeObject(AuthzObject.parse(rawObject))
        val rel = relation.trim().lowercase()
        val subject = normalizeSubject(AuthzSubject.parse(rawSubject))
        val expiresAt = if (ttlSeconds > 0L) Instant.now().plusSeconds(ttlSeconds) else null
        return SuitAuthzEngine.writeTuples(
            listOf(TupleMutation.Upsert(obj, rel, subject, expiresAt)),
            actorUuid,
            reason
        )
    }

    internal fun executeGrant(
        source: CommandSourceStack,
        rawObject: String,
        relation: String,
        rawSubject: String,
        ttlSeconds: Long,
        reason: String
    ): Int {
        val obj = runCatching { normalizeObject(AuthzObject.parse(rawObject)) }.getOrElse {
            source.sendFailure(Component.literal("[Authz] 잘못된 object 형식: ${it.message}"))
            return 0
        }
        val subject = runCatching { normalizeSubject(AuthzSubject.parse(rawSubject)) }.getOrElse {
            source.sendFailure(Component.literal("[Authz] 잘못된 subject 형식: ${it.message}"))
            return 0
        }
        val rel = relation.trim().lowercase()
        if (!canModifyTuple(source, obj, rel, subject)) {
            source.sendFailure(Component.literal(denialMessage(source, obj, rel, subject)))
            return 0
        }
        val actorUuid = source.player?.uuid
        val expiresAt = if (ttlSeconds > 0L) Instant.now().plusSeconds(ttlSeconds) else null
        SuitCoreRuntime.ioScope.launch {
            try {
                val zookie = SuitAuthzEngine.writeTuples(
                    listOf(TupleMutation.Upsert(obj, rel, subject, expiresAt)),
                    actorUuid,
                    reason
                )
                source.server.execute {
                    resyncOnlineTargetCommands(source, subject)
                    source.sendSuccess(
                        {
                            Component.literal("[Authz] 부여 완료: $obj#$rel @ $subject (zookie=${zookie.seq})")
                                .withStyle(ChatFormatting.GREEN)
                        },
                        true
                    )
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (ex: Exception) {
                SuitCoreRuntime.logger.error("Failed to grant Zanzibar tuple {}#{} @ {}", obj, rel, subject, ex)
                source.server.execute {
                    source.sendFailure(Component.literal("[Authz] 권한 부여 중 오류가 발생했습니다."))
                }
            }
        }
        return 1
    }

    internal fun executeRevoke(
        source: CommandSourceStack,
        rawObject: String,
        relation: String,
        rawSubject: String,
        reason: String
    ): Int {
        val obj = runCatching { normalizeObject(AuthzObject.parse(rawObject)) }.getOrElse {
            source.sendFailure(Component.literal("[Authz] 잘못된 object 형식: ${it.message}"))
            return 0
        }
        val subject = runCatching { normalizeSubject(AuthzSubject.parse(rawSubject)) }.getOrElse {
            source.sendFailure(Component.literal("[Authz] 잘못된 subject 형식: ${it.message}"))
            return 0
        }
        val rel = relation.trim().lowercase()
        if (!canModifyTuple(source, obj, rel, subject)) {
            source.sendFailure(Component.literal(denialMessage(source, obj, rel, subject)))
            return 0
        }
        val actorUuid = source.player?.uuid
        SuitCoreRuntime.ioScope.launch {
            try {
                val zookie = SuitAuthzEngine.writeTuples(
                    listOf(TupleMutation.Delete(obj, rel, subject)),
                    actorUuid,
                    reason
                )
                source.server.execute {
                    resyncOnlineTargetCommands(source, subject)
                    source.sendSuccess(
                        {
                            Component.literal("[Authz] 회수 완료: $obj#$rel @ $subject (zookie=${zookie.seq})")
                                .withStyle(ChatFormatting.YELLOW)
                        },
                        true
                    )
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (ex: Exception) {
                SuitCoreRuntime.logger.error("Failed to revoke Zanzibar tuple {}#{} @ {}", obj, rel, subject, ex)
                source.server.execute {
                    source.sendFailure(Component.literal("[Authz] 권한 회수 중 오류가 발생했습니다."))
                }
            }
        }
        return 1
    }
}
