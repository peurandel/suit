package prd.minecraft.suit.social

import net.minecraft.ChatFormatting
import net.minecraft.network.chat.Component
import net.minecraft.server.level.ServerPlayer
import prd.minecraft.suit.core.chat.ChatAuditRuntime
import prd.minecraft.suit.core.command.CommandCooldownThrottle
import java.util.UUID

sealed interface ChatRouteResult {
    data class Deliver(
        val channelType: String,
        val channelId: String,
        val formattedPrefix: String,
        val cleanMessage: String,
        val recipientUuids: Set<UUID>
    ) : ChatRouteResult

    data class Rejected(val message: String) : ChatRouteResult
}

/**
 * O(1) lock-free Guild (`/gc`, `/guild chat`) & Party (`/pc`, `/party chat`) chat router (`INV-SOC-002`, `INV-THR-001`).
 * Enforces `CHAT_MUTE` uniformly and appends structured `mc_guild` / `mc_party` records to [ChatAuditRuntime].
 */
object SocialChatRouter {
    const val MAX_CHAT_LENGTH: Int = 256
    const val CHAT_COOLDOWN_MS: Long = 500L

    private val guildCooldown = CommandCooldownThrottle(CHAT_COOLDOWN_MS)
    private val partyCooldown = CommandCooldownThrottle(CHAT_COOLDOWN_MS)

    fun sanitizeChatMessage(raw: String): String? {
        val sb = StringBuilder(raw.length)
        var i = 0
        while (i < raw.length) {
            val ch = raw[i]
            val code = ch.code
            if (code == 0x00A7) {
                if (i + 1 < raw.length) {
                    val nextLower = raw[i + 1].lowercaseChar()
                    if (nextLower in '0'..'9' || nextLower in 'a'..'f' || nextLower in 'k'..'o' || nextLower == 'r' || nextLower == 'x') {
                        i += 2
                        continue
                    }
                }
                i++
                continue
            }
            if (code in 0x00..0x1F ||
                code == 0x7F ||
                code in 0x202A..0x202E ||
                code in 0x2066..0x2069
            ) {
                i++
                continue
            }
            sb.append(ch)
            i++
        }
        val trimmed = sb.toString().trim()
        if (trimmed.isEmpty()) return null
        return trimmed.take(MAX_CHAT_LENGTH)
    }

    fun resolveGuildChat(
        senderUuid: UUID,
        rawMessage: String,
        snapshot: SocialSnapshot,
        isMuted: (UUID) -> Boolean = ChatAuditRuntime::isMuted,
        isBlockedByRecipient: (UUID) -> Boolean = { recipient -> snapshot.isBlocked(recipient, senderUuid) }
    ): ChatRouteResult {
        if (isMuted(senderUuid)) {
            return ChatRouteResult.Rejected("[Suit] 현재 채팅 이용이 제한되어 길드 채팅을 보낼 수 없습니다.")
        }
        val member = snapshot.memberOf(senderUuid)
            ?: return ChatRouteResult.Rejected("[길드] 소속된 길드가 없습니다.")
        val clean = sanitizeChatMessage(rawMessage)
            ?: return ChatRouteResult.Rejected("[길드] 보낼 채팅 내용을 입력하세요.")
        val recipients = (snapshot.membersOfGuild(member.guildId).ifEmpty { setOf(senderUuid) })
            .filterTo(LinkedHashSet()) { it == senderUuid || !isBlockedByRecipient(it) }
            .ifEmpty { setOf(senderUuid) }
        val prefix = if (member.guildTag.isNotBlank()) "[길드][${member.guildTag}]" else "[길드]"
        return ChatRouteResult.Deliver(
            channelType = "mc_guild",
            channelId = "guild:${member.guildId}",
            formattedPrefix = prefix,
            cleanMessage = clean,
            recipientUuids = recipients
        )
    }

    fun resolvePartyChat(
        senderUuid: UUID,
        rawMessage: String,
        partySnapshot: PartySnapshot,
        isMuted: (UUID) -> Boolean = ChatAuditRuntime::isMuted,
        isBlockedByRecipient: (UUID) -> Boolean = { false }
    ): ChatRouteResult {
        if (isMuted(senderUuid)) {
            return ChatRouteResult.Rejected("[Suit] 현재 채팅 이용이 제한되어 파티 채팅을 보낼 수 없습니다.")
        }
        val party = partySnapshot.partyOf(senderUuid)
            ?: return ChatRouteResult.Rejected("[파티] 참여 중인 파티가 없습니다.")
        val clean = sanitizeChatMessage(rawMessage)
            ?: return ChatRouteResult.Rejected("[파티] 보낼 채팅 내용을 입력하세요.")
        val recipients = (party.members.ifEmpty { setOf(senderUuid) })
            .filterTo(LinkedHashSet()) { it == senderUuid || !isBlockedByRecipient(it) }
            .ifEmpty { setOf(senderUuid) }
        return ChatRouteResult.Deliver(
            channelType = "mc_party",
            channelId = "party:${party.partyId}",
            formattedPrefix = "[파티]",
            cleanMessage = clean,
            recipientUuids = recipients
        )
    }

    fun sendGuildChat(sender: ServerPlayer, rawMessage: String): Int {
        if (guildCooldown.tryAcquire(sender.uuid) > 0L) {
            sender.sendSystemMessage(Component.literal("[길드] 너무 빠르게 채팅할 수 없습니다.").withStyle(ChatFormatting.YELLOW))
            return 0
        }
        return when (val route = resolveGuildChat(sender.uuid, rawMessage, SocialRuntime.snapshotCache.snapshot())) {
            is ChatRouteResult.Rejected -> {
                sender.sendSystemMessage(Component.literal(route.message).withStyle(ChatFormatting.RED))
                0
            }
            is ChatRouteResult.Deliver -> {
                deliverAndAudit(sender, route, ChatFormatting.AQUA)
                1
            }
        }
    }

    fun sendPartyChat(sender: ServerPlayer, rawMessage: String): Int {
        if (partyCooldown.tryAcquire(sender.uuid) > 0L) {
            sender.sendSystemMessage(Component.literal("[파티] 너무 빠르게 채팅할 수 없습니다.").withStyle(ChatFormatting.YELLOW))
            return 0
        }
        val socialSnap = SocialRuntime.snapshotCache.snapshot()
        return when (
            val route = resolvePartyChat(
                senderUuid = sender.uuid,
                rawMessage = rawMessage,
                partySnapshot = SocialRuntime.partyManager.snapshot(),
                isBlockedByRecipient = { recipient -> socialSnap.isBlocked(recipient, sender.uuid) }
            )
        ) {
            is ChatRouteResult.Rejected -> {
                sender.sendSystemMessage(Component.literal(route.message).withStyle(ChatFormatting.RED))
                0
            }
            is ChatRouteResult.Deliver -> {
                deliverAndAudit(sender, route, ChatFormatting.GREEN)
                1
            }
        }
    }

    private fun deliverAndAudit(
        sender: ServerPlayer,
        route: ChatRouteResult.Deliver,
        prefixColor: ChatFormatting
    ) {
        val component = Component.literal("${route.formattedPrefix} ").withStyle(prefixColor)
            .append(Component.literal("${sender.scoreboardName}: ").withStyle(ChatFormatting.GRAY))
            .append(Component.literal(route.cleanMessage).withStyle(ChatFormatting.WHITE))

        val playerList = sender.level().server.playerList
        for (memberUuid in route.recipientUuids) {
            playerList.getPlayer(memberUuid)?.sendSystemMessage(component)
        }

        ChatAuditRuntime.record(
            channelType = route.channelType,
            channelId = route.channelId,
            senderUuid = sender.uuid,
            senderName = sender.scoreboardName,
            recipientUuid = null,
            content = route.cleanMessage
        )
    }
}
