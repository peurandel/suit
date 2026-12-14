package prd.minecraft.suit.core.chat

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import prd.minecraft.suit.core.authz.AuthzTuple
import prd.minecraft.suit.core.authz.SuitAuthzEngine
import prd.minecraft.suit.core.authz.ZanzibarSnapshot
import prd.minecraft.suit.core.authz.Zookie
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID

class ChatAuditLogServiceTest {

    @Test
    fun `ChatAuditRecord serializes strict single-line RFC-8259 JSON with escaped chars and Korean UTF-8`() {
        val sender = UUID.fromString("11111111-1111-1111-1111-111111111111")
        val rec = ChatAuditRecord(
            ts = 1_765_632_000_123L,
            channelType = "mc_whisper",
            channelId = "whisper:a->b",
            senderId = sender.toString(),
            senderName = "Tester",
            recipientId = null,
            content = "안녕 \"세상\" \\ 경로\n둘째줄\t탭\u0007벨"
        )
        val json = rec.toJsonLine()
        assertFalse(json.contains('\n'))
        assertFalse(json.contains('\r'))
        assertTrue(json.startsWith("{\"ts\":1765632000123,"))
        assertTrue(json.contains("\"channel_type\":\"mc_whisper\""))
        assertTrue(json.contains("\"sender_id\":\"11111111-1111-1111-1111-111111111111\""))
        assertTrue(json.contains("\"recipient_id\":null"))
        assertTrue(json.contains("안녕 \\\"세상\\\" \\\\ 경로\\n둘째줄\\t탭\\u0007벨"))
    }

    @Test
    fun `ChatAuditLogService writes async on background thread, survives rotation, and flushes on stop`(@TempDir dir: Path) {
        val logFile = dir.resolve("logs").resolve("suit-chat-events.jsonl")
        val svc = ChatAuditLogService(logFile, maxQueueCapacity = 64)
        svc.start()
        try {
            assertTrue(svc.enqueue(ChatAuditRecord(1000L, "mc_public", "mc:public", null, "Alice", null, "첫째")))
            assertTrue(svc.enqueue(ChatAuditRecord(2000L, "mc_guild", "guild:g1", null, "Bob", null, "둘째")))
        } finally {
            svc.stop()
        }

        val firstBatch = Files.readAllLines(logFile)
        assertEquals(2, firstBatch.size)
        assertEquals(2L, svc.writtenCount())
        assertEquals(0L, svc.droppedCount())

        // Simulate external logrotate deleting/truncating the log file and reopening service
        Files.deleteIfExists(logFile)
        val rotatedSvc = ChatAuditLogService(logFile, maxQueueCapacity = 64)
        rotatedSvc.start()
        try {
            assertTrue(rotatedSvc.enqueue(ChatAuditRecord(3000L, "mc_party", "party:p1", null, "Carol", null, "회전후")))
        } finally {
            rotatedSvc.stop()
        }
        val afterRotate = Files.readAllLines(logFile)
        assertEquals(1, afterRotate.size)
        assertTrue(afterRotate[0].contains("회전후"))
    }

    @Test
    fun `ChatAuditLogService drops cleanly without blocking when bounded queue is saturated`(@TempDir dir: Path) {
        val logFile = dir.resolve("saturated.jsonl")
        // Intentionally do not start writer thread so bounded queue fills deterministically
        val svc = ChatAuditLogService(logFile, maxQueueCapacity = 16)
        var accepted = 0
        var rejected = 0
        for (i in 1..25) {
            if (svc.enqueue(ChatAuditRecord(i.toLong(), "mc_public", "mc:public", null, "U", null, "msg-$i"))) {
                accepted++
            } else {
                rejected++
            }
        }
        assertEquals(16, accepted)
        assertEquals(9, rejected)
        assertEquals(9L, svc.droppedCount())
        svc.stop()
        assertEquals(16, Files.readAllLines(logFile).size)
    }

    @Test
    fun `resolveLogPath, canonicalWhisperChannelId, and ChatAuditRuntime isMuted work deterministically`(@TempDir dir: Path) {
        assertEquals(
            dir.resolve("logs").resolve("suit-chat-events.jsonl"),
            ChatAuditRuntime.resolveLogPath(dir, null)
        )
        assertNull(ChatAuditRuntime.resolveLogPath(dir, "off"))
        assertNull(ChatAuditRuntime.resolveLogPath(dir, "DISABLED"))
        assertEquals(Path.of("/tmp/custom-chat.jsonl"), ChatAuditRuntime.resolveLogPath(dir, "/tmp/custom-chat.jsonl"))

        val u1 = UUID.fromString("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa")
        val u2 = UUID.fromString("bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb")
        assertEquals(
            ChatAuditRuntime.canonicalWhisperChannelId(u1, u2),
            ChatAuditRuntime.canonicalWhisperChannelId(u2, u1)
        )

        SuitAuthzEngine.registerCoreNamespaces()
        try {
            SuitAuthzEngine.snapshotCache.publishLoaded(
                ZanzibarSnapshot(
                    zookie = Zookie(10L),
                    tuples = listOf(
                        AuthzTuple("server", "global", "muted", "user", u1.toString(), zookieSeq = 10L)
                    )
                ),
                versionAtStart = 10L
            )
            assertTrue(ChatAuditRuntime.isMuted(u1))
            assertFalse(ChatAuditRuntime.isMuted(u2))
        } finally {
            SuitAuthzEngine.snapshotCache.clear()
        }
    }

    @Test
    fun `ChatAuditLogService counts IOException drops and falls back safely on invalid custom log path`(@TempDir dir: Path) {
        val directoryUsedAsFile = Files.createDirectory(dir.resolve("existing-dir"))
        val svc = ChatAuditLogService(directoryUsedAsFile, maxQueueCapacity = 8)
        svc.enqueue(ChatAuditRecord(1L, "mc_public", "mc:public", null, "U", null, "line-1"))
        svc.enqueue(ChatAuditRecord(2L, "mc_public", "mc:public", null, "U", null, "line-2"))
        svc.stop()
        assertEquals(2L, svc.droppedCount())

        val invalidFallback = ChatAuditRuntime.resolveLogPath(dir, "bad\u0000path.jsonl")
        assertEquals(dir.resolve("logs").resolve("suit-chat-events.jsonl"), invalidFallback)
    }

    @Test
    fun `M-06 filterWhisperTargetIds drops blocked recipients and H-07 mc_teammsg serializes cleanly`(@TempDir dir: Path) {
        val sender = UUID.randomUUID()
        val blockedTarget = UUID.randomUUID()
        val allowedTarget = UUID.randomUUID()
        val filter = object : SocialWhisperFilterPort {
            override fun isBlockedBy(recipientUuid: UUID, senderUuid: UUID): Boolean =
                recipientUuid == blockedTarget && senderUuid == sender
        }

        val filtered = ChatAuditRuntime.filterWhisperTargetIds(
            senderUuid = sender,
            recipientUuids = listOf(blockedTarget, allowedTarget, sender),
            filterPort = filter
        )
        assertEquals(setOf(allowedTarget, sender), filtered)

        val teamFile = dir.resolve("teammsg-audit.jsonl")
        val svc = ChatAuditLogService(teamFile, maxQueueCapacity = 16)
        svc.start()
        try {
            assertTrue(
                svc.enqueue(
                    ChatAuditRecord(
                        ts = 5_000L,
                        channelType = "mc_teammsg",
                        channelId = "team:alpha",
                        senderId = sender.toString(),
                        senderName = "TeamLeader",
                        recipientId = null,
                        content = "집결!"
                    )
                )
            )
        } finally {
            svc.stop()
        }
        val lines = Files.readAllLines(teamFile)
        assertEquals(1, lines.size)
        assertTrue(lines[0].contains("\"channel_type\":\"mc_teammsg\""))
        assertTrue(lines[0].contains("\"channel_id\":\"team:alpha\""))
    }
}
