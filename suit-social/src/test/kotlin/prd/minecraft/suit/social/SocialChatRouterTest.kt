package prd.minecraft.suit.social

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.Duration
import java.util.UUID

class SocialChatRouterTest {

    @Test
    fun `sanitizeChatMessage strips control, BiDi, and formatting section chars, rejects blank, and caps length`() {
        assertNull(SocialChatRouter.sanitizeChatMessage("   \u0007\u202E\n  "))
        assertEquals(
            "Hello 길드",
            SocialChatRouter.sanitizeChatMessage("  Hello\u202E 길드\u0000\u0008  ")
        )
        assertEquals(
            "alcolorless cnmessage",
            SocialChatRouter.sanitizeChatMessage("§a§lcolorless §c§nmessage")
        )
        val overLong = "a".repeat(SocialChatRouter.MAX_CHAT_LENGTH + 50)
        assertEquals(SocialChatRouter.MAX_CHAT_LENGTH, SocialChatRouter.sanitizeChatMessage(overLong)?.length)
    }

    @Test
    fun `resolveGuildChat routes to all guild members, filters blocked recipients, and enforces mute & membership`() {
        val alice = UUID.randomUUID()
        val bob = UUID.randomUUID()
        val charlie = UUID.randomUUID()
        val outsider = UUID.randomUUID()
        val guildId = UUID.randomUUID()
        val roleId = UUID.randomUUID()

        val snapshot = SocialSnapshot(
            guildMemberByUser = mapOf(
                alice to GuildMemberSnapshot(alice, guildId, roleId, 0L, true, guildTag = "NOVA"),
                bob to GuildMemberSnapshot(bob, guildId, roleId, 0L, false, guildTag = "NOVA"),
                charlie to GuildMemberSnapshot(charlie, guildId, roleId, 0L, false, guildTag = "NOVA")
            ),
            blocksByBlocker = mapOf(
                charlie to setOf(alice)
            )
        )
        assertEquals(setOf(alice, bob, charlie), snapshot.membersOfGuild(guildId))

        // Outsider rejected
        val noGuild = SocialChatRouter.resolveGuildChat(outsider, "hi", snapshot, isMuted = { false })
        assertTrue(noGuild is ChatRouteResult.Rejected)

        // Muted member rejected without leaking internal constant token
        val muted = SocialChatRouter.resolveGuildChat(alice, "hi", snapshot, isMuted = { it == alice })
        assertTrue(muted is ChatRouteResult.Rejected)
        val mutedMsg = (muted as ChatRouteResult.Rejected).message
        assertTrue(mutedMsg.isNotBlank() && !mutedMsg.contains("CHAT_MUTE"))

        // Valid route delivers to non-blocking members with mc_guild metadata
        val delivered = SocialChatRouter.resolveGuildChat(alice, "레이드 집결!", snapshot, isMuted = { false })
        assertTrue(delivered is ChatRouteResult.Deliver)
        delivered as ChatRouteResult.Deliver
        assertEquals("mc_guild", delivered.channelType)
        assertEquals("guild:$guildId", delivered.channelId)
        assertEquals("[길드][NOVA]", delivered.formattedPrefix)
        assertEquals("레이드 집결!", delivered.cleanMessage)
        assertEquals(setOf(alice, bob), delivered.recipientUuids)
    }

    @Test
    fun `resolvePartyChat routes to all party members, filters blocked recipients, and enforces mute & party membership`() {
        val leader = UUID.randomUUID()
        val member = UUID.randomUUID()
        val blockedMember = UUID.randomUUID()
        val outsider = UUID.randomUUID()

        val pm = PartyManager(reconnectGrace = Duration.ofMinutes(5))
        val party = pm.createParty(leader).data!!
        assertTrue(pm.invite(leader, member).success)
        assertTrue(pm.acceptInvite(member, party.partyId).success)
        assertTrue(pm.invite(leader, blockedMember).success)
        assertTrue(pm.acceptInvite(blockedMember, party.partyId).success)

        val snap = pm.snapshot()
        assertTrue(SocialChatRouter.resolvePartyChat(outsider, "hello", snap, isMuted = { false }) is ChatRouteResult.Rejected)
        assertTrue(SocialChatRouter.resolvePartyChat(leader, "hello", snap, isMuted = { it == leader }) is ChatRouteResult.Rejected)

        val delivered = SocialChatRouter.resolvePartyChat(
            senderUuid = member,
            rawMessage = "보스 발견",
            partySnapshot = snap,
            isMuted = { false },
            isBlockedByRecipient = { recipient -> recipient == blockedMember }
        )
        assertTrue(delivered is ChatRouteResult.Deliver)
        delivered as ChatRouteResult.Deliver
        assertEquals("mc_party", delivered.channelType)
        assertEquals("party:${party.partyId}", delivered.channelId)
        assertEquals("[파티]", delivered.formattedPrefix)
        assertEquals("보스 발견", delivered.cleanMessage)
        assertEquals(setOf(leader, member), delivered.recipientUuids)
    }
}
