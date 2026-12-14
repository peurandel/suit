package prd.minecraft.suit.core.chat

import net.minecraft.ChatFormatting
import net.minecraft.commands.CommandSourceStack
import net.minecraft.network.chat.Component
import net.minecraft.network.chat.PlayerChatMessage
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.scores.PlayerTeam
import prd.minecraft.suit.core.SuitCoreRuntime
import prd.minecraft.suit.core.authz.AuthzSubject
import prd.minecraft.suit.core.authz.SuitAuthzEngine
import prd.minecraft.suit.core.module.getCapability
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Single structured chat audit entry compatible with external log tailers (`ops-agents` `jsonlTailer.ts`).
 */
data class ChatAuditRecord(
    val ts: Long,
    val channelType: String,
    val channelId: String,
    val senderId: String?,
    val senderName: String,
    val recipientId: String?,
    val content: String
) {
    fun toJsonLine(): String = buildString(128 + content.length) {
        append("{\"ts\":")
        append(ts)
        append(",\"channel_type\":")
        appendJsonString(channelType)
        append(",\"channel_id\":")
        appendJsonString(channelId)
        append(",\"sender_id\":")
        appendNullableJsonString(senderId)
        append(",\"sender_name\":")
        appendJsonString(senderName)
        append(",\"recipient_id\":")
        appendNullableJsonString(recipientId)
        append(",\"content\":")
        appendJsonString(content)
        append('}')
    }

    private fun StringBuilder.appendNullableJsonString(value: String?) {
        if (value == null) {
            append("null")
        } else {
            appendJsonString(value)
        }
    }

    private fun StringBuilder.appendJsonString(value: String) {
        append('"')
        for (i in value.indices) {
            val ch = value[i]
            when {
                ch == '"' -> append("\\\"")
                ch == '\\' -> append("\\\\")
                ch == '\b' -> append("\\b")
                ch == '\u000C' -> append("\\f")
                ch == '\n' -> append("\\n")
                ch == '\r' -> append("\\r")
                ch == '\t' -> append("\\t")
                ch.code < 0x20 -> append("\\u%04x".format(ch.code))
                else -> append(ch)
            }
        }
        append('"')
    }
}

/**
 * Non-blocking, bounded-queue asynchronous JSONL writer (`INV-THR-001`).
 *
 * Server-thread callers use [enqueue] (`ArrayBlockingQueue.offer`), never touching disk I/O directly.
 * The background writer reopens the target file per batch so external logrotate/truncation works seamlessly.
 */
class ChatAuditLogService(
    val outputPath: Path,
    maxQueueCapacity: Int = DEFAULT_QUEUE_CAPACITY
) {
    private val queue = ArrayBlockingQueue<String>(maxQueueCapacity.coerceAtLeast(16))
    private val running = AtomicBoolean(false)
    private val stopped = AtomicBoolean(false)
    private val writtenCounter = AtomicLong(0L)
    private val droppedCounter = AtomicLong(0L)
    private val enqueueLock = Any()
    private val lifecycleLock = Any()
    private val writeLock = Any()
    private var writerThread: Thread? = null

    fun writtenCount(): Long = writtenCounter.get()

    fun droppedCount(): Long = droppedCounter.get()

    fun start() {
        synchronized(lifecycleLock) {
            if (running.get() || stopped.get()) return
            running.set(true)
            val t = Thread({ drainLoop() }, "suit-chat-audit-writer").apply {
                isDaemon = true
            }
            writerThread = t
            t.start()
        }
    }

    fun enqueue(record: ChatAuditRecord): Boolean {
        val line = record.toJsonLine()
        synchronized(enqueueLock) {
            if (stopped.get()) return false
            val accepted = queue.offer(line)
            if (!accepted) {
                droppedCounter.incrementAndGet()
            }
            return accepted
        }
    }

    fun stop(timeoutMs: Long = DEFAULT_STOP_TIMEOUT_MS) {
        val threadToJoin: Thread?
        synchronized(lifecycleLock) {
            synchronized(enqueueLock) {
                if (stopped.getAndSet(true)) return
                running.set(false)
            }
            threadToJoin = writerThread
            writerThread = null
        }
        if (threadToJoin != null) {
            runCatching { threadToJoin.join(timeoutMs.coerceAtLeast(100L)) }
            if (threadToJoin.isAlive) {
                SuitCoreRuntime.logger.warn(
                    "ChatAuditLogService writer thread did not finish within {}ms; skipping caller-thread flush to preserve order",
                    timeoutMs
                )
                return
            }
        }
        flushBatch()
    }

    private fun drainLoop() {
        while (running.get() || queue.isNotEmpty()) {
            try {
                val first = queue.poll(100L, TimeUnit.MILLISECONDS) ?: continue
                val batch = ArrayList<String>(64)
                batch.add(first)
                queue.drainTo(batch, 255)
                writeLines(batch)
            } catch (_: InterruptedException) {
                if (!running.get()) break
            } catch (ex: Exception) {
                SuitCoreRuntime.logger.warn("ChatAuditLogService writer loop error for {}", outputPath, ex)
            }
        }
        flushBatch()
    }

    private fun flushBatch() {
        val remaining = ArrayList<String>()
        queue.drainTo(remaining)
        if (remaining.isNotEmpty()) {
            writeLines(remaining)
        }
    }

    private fun writeLines(lines: List<String>) {
        if (lines.isEmpty()) return
        synchronized(writeLock) {
            try {
                outputPath.parent?.let { Files.createDirectories(it) }
                Files.newBufferedWriter(
                    outputPath,
                    StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE,
                    StandardOpenOption.APPEND
                ).use { writer ->
                    for (line in lines) {
                        writer.write(line)
                        writer.newLine()
                    }
                }
                writtenCounter.addAndGet(lines.size.toLong())
            } catch (ex: IOException) {
                droppedCounter.addAndGet(lines.size.toLong())
                SuitCoreRuntime.logger.warn("Failed appending {} chat audit record(s) to {}", lines.size, outputPath, ex)
            }
        }
    }

    companion object {
        const val DEFAULT_QUEUE_CAPACITY: Int = 4096
        const val DEFAULT_STOP_TIMEOUT_MS: Long = 2_000L
    }
}

/**
 * Global runtime coordinator for [ChatAuditLogService], `CHAT_MUTE` predicates, and whisper audits.
 */
object ChatAuditRuntime {
    const val ENV_LOG_PATH: String = "SUIT_CHAT_AUDIT_LOG_PATH"
    private val serviceRef = AtomicReference<ChatAuditLogService?>(null)
    private val lifecycleLock = Any()

    fun resolveLogPath(serverDirectory: Path, envValue: String? = System.getenv(ENV_LOG_PATH)): Path? {
        val trimmed = envValue?.trim().orEmpty()
        if (trimmed.equals("off", ignoreCase = true) ||
            trimmed.equals("false", ignoreCase = true) ||
            trimmed.equals("disabled", ignoreCase = true)
        ) {
            return null
        }
        if (trimmed.isNotEmpty()) {
            val custom = runCatching { Path.of(trimmed) }
                .onFailure { ex ->
                    SuitCoreRuntime.logger.warn("Invalid {}='{}'; falling back to default logs/suit-chat-events.jsonl", ENV_LOG_PATH, trimmed, ex)
                }
                .getOrNull()
            if (custom != null) return custom
        }
        return serverDirectory.resolve("logs").resolve("suit-chat-events.jsonl")
    }

    fun start(path: Path?) {
        synchronized(lifecycleLock) {
            serviceRef.getAndSet(null)?.stop()
            if (path == null) {
                SuitCoreRuntime.logger.info("Structured chat audit logging disabled ({}=off).", ENV_LOG_PATH)
                return
            }
            val svc = ChatAuditLogService(path)
            svc.start()
            serviceRef.set(svc)
            SuitCoreRuntime.logger.info("Structured chat audit logging enabled at {}", path.toAbsolutePath())
        }
    }

    fun stop() {
        synchronized(lifecycleLock) {
            serviceRef.getAndSet(null)?.stop()
        }
    }

    fun activeServiceOrNull(): ChatAuditLogService? = serviceRef.get()

    fun record(
        channelType: String,
        channelId: String,
        senderUuid: UUID?,
        senderName: String,
        recipientUuid: UUID?,
        content: String,
        timestampMs: Long = System.currentTimeMillis()
    ): Boolean {
        val svc = serviceRef.get() ?: return false
        val cleanContent = content.replace("\u0000", "").trim()
        if (cleanContent.isEmpty()) return false
        return svc.enqueue(
            ChatAuditRecord(
                ts = timestampMs,
                channelType = channelType,
                channelId = channelId,
                senderId = senderUuid?.toString(),
                senderName = senderName,
                recipientId = recipientUuid?.toString(),
                content = cleanContent
            )
        )
    }

    fun isMuted(playerUuid: UUID): Boolean =
        SuitAuthzEngine.check(AuthzSubject.user(playerUuid), "server", "global", "muted")

    fun canonicalWhisperChannelId(a: UUID, b: UUID): String {
        val sa = a.toString()
        val sb = b.toString()
        return if (sa <= sb) "whisper:$sa->$sb" else "whisper:$sb->$sa"
    }

    fun filterWhisperTargetIds(
        senderUuid: UUID?,
        recipientUuids: Collection<UUID>,
        filterPort: SocialWhisperFilterPort? = SuitCoreRuntime.capabilities.getCapability()
    ): Set<UUID> {
        if (senderUuid == null || filterPort == null) return recipientUuids.toCollection(LinkedHashSet())
        return recipientUuids.filterTo(LinkedHashSet()) { targetUuid ->
            targetUuid == senderUuid || !filterPort.isBlockedBy(targetUuid, senderUuid)
        }
    }

    @JvmStatic
    fun filterWhisperTargets(
        source: CommandSourceStack,
        targets: Collection<ServerPlayer>
    ): Collection<ServerPlayer> {
        val sender = source.player ?: return targets
        val filterPort = SuitCoreRuntime.capabilities.getCapability<SocialWhisperFilterPort>() ?: return targets
        val allowed = targets.filter { target ->
            target.uuid == sender.uuid || !filterPort.isBlockedBy(target.uuid, sender.uuid)
        }
        if (allowed.isEmpty() && targets.isNotEmpty()) {
            sender.sendSystemMessage(
                Component.literal("[Suit] 차단된 대상에게는 귓속말을 보낼 수 없습니다.").withStyle(ChatFormatting.YELLOW)
            )
        }
        return allowed
    }

    /**
     * Wrapped from [prd.minecraft.suit.core.mixin.MsgCommandMixin] around {@link net.minecraft.server.commands.MsgCommand#sendMessage}.
     * Enforces {@code CHAT_MUTE}, filters blocked recipients via [SocialWhisperFilterPort], and audits allowed recipients as `mc_whisper`.
     */
    @JvmStatic
    fun prepareVanillaWhisper(
        source: CommandSourceStack,
        targets: Collection<ServerPlayer>,
        message: PlayerChatMessage
    ): Collection<ServerPlayer> {
        val sender = source.player
        if (sender != null && isMuted(sender.uuid)) {
            sender.sendSystemMessage(
                Component.literal("[Suit] 현재 채팅 이용이 제한되어 귓속말을 보낼 수 없습니다.").withStyle(ChatFormatting.RED)
            )
            return emptyList()
        }
        val filtered = filterWhisperTargets(source, targets)
        if (filtered.isEmpty()) return emptyList()
        recordWhisperAudit(source, filtered, message)
        return filtered
    }

    private fun recordWhisperAudit(
        source: CommandSourceStack,
        targets: Collection<ServerPlayer>,
        message: PlayerChatMessage
    ) {
        val text = message.signedContent()
        if (text.isBlank()) return
        val sender = source.player
        val senderName = sender?.scoreboardName ?: source.textName
        for (target in targets) {
            val channelId = if (sender != null) {
                canonicalWhisperChannelId(sender.uuid, target.uuid)
            } else {
                "whisper:console->${target.uuid}"
            }
            record(
                channelType = "mc_whisper",
                channelId = channelId,
                senderUuid = sender?.uuid,
                senderName = senderName,
                recipientUuid = target.uuid,
                content = text
            )
        }
    }

    @JvmStatic
    fun onVanillaWhisper(
        source: CommandSourceStack,
        targets: Collection<ServerPlayer>,
        message: PlayerChatMessage
    ): Boolean {
        val sender = source.player
        if (sender != null && isMuted(sender.uuid)) {
            sender.sendSystemMessage(
                Component.literal("[Suit] 현재 채팅 이용이 제한되어 귓속말을 보낼 수 없습니다.").withStyle(ChatFormatting.RED)
            )
            return false
        }
        if (targets.isEmpty()) return false
        recordWhisperAudit(source, targets, message)
        return true
    }

    /**
     * Hooked from [prd.minecraft.suit.core.mixin.TeamMsgCommandMixin] (`HEAD`, cancellable).
     * Blocks `CHAT_MUTE` senders uniformly on hot-reloaded `/teammsg` (`/tm`) and emits `mc_teammsg` audit records (`H-07`).
     */
    @JvmStatic
    fun onVanillaTeamMsg(
        source: CommandSourceStack,
        team: PlayerTeam,
        targets: List<ServerPlayer>,
        message: PlayerChatMessage
    ): Boolean {
        val sender = source.player
        if (sender != null && isMuted(sender.uuid)) {
            sender.sendSystemMessage(
                Component.literal("[Suit] 현재 채팅 이용이 제한되어 팀 채팅을 보낼 수 없습니다.").withStyle(ChatFormatting.RED)
            )
            return false
        }
        val text = message.signedContent()
        if (text.isNotBlank()) {
            record(
                channelType = "mc_teammsg",
                channelId = "team:${team.name}",
                senderUuid = sender?.uuid,
                senderName = sender?.scoreboardName ?: source.textName,
                recipientUuid = null,
                content = text
            )
        }
        return true
    }
}

/**
 * Capability SPI implemented by `:suit-social` so vanilla `/msg` (`/tell`, `/w`) respects social block lists (`M-06`).
 */
interface SocialWhisperFilterPort {
    fun isBlockedBy(recipientUuid: UUID, senderUuid: UUID): Boolean
}
