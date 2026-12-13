package prd.minecraft.suit.social

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.Duration
import java.util.UUID

class SocialChatRouterTest {

    @Test
    fun `sanitizeChatMessage strips control and BiDi chars, rejects blank, and caps length`() {
        assertNull(SocialChatRouter.sanitizeChatMessage("   \u0007\u202E\n  "))
        assertEquals(
            "Hello 길드",
            SocialChatRouter.sanitizeChatMessage("  Hello\u202E 길드\u0000\u0008  ")
        )
        val overLong = "a".repeat(SocialChatRouter.MAX_CHAT_LENGTH + 50)
        assertEquals(SocialChatRouter.MAX_CHAT_LENGTH, SocialChatRouter.sanitizeChatMessage(overLong)?.length)
    }

    @Test
    fun `resolveGuildChat routes to all guild members, includes guildTag, and enforces mute & membership`() {
        val alice = UUID.randomUUID()
        val bob = UUID.randomUUID()
        val outsider = UUID.randomUUID()
        val guildId = UUID.randomUUID()
        val roleId = UUID.randomUUID()

        val snapshot = SocialSnapshot(
            guildMemberByUser = mapOf(
                alice to GuildMemberSnapshot(alice, guildId, roleId, 0L, true, guildTag = "NOVA"),
                bob to GuildMemberSnapshot(bob, guildId, roleId, 0L, false, guildTag = "NOVA")
            )
        )
        assertEquals(setOf(alice, bob), snapshot.membersOfGuild(guildId))

        // Outsider rejected
        val noGuild = SocialChatRouter.resolveGuildChat(outsider, "hi", snapshot) { false }
        assertTrue(noGuild is ChatRouteResult.Rejected)

        // Muted member rejected
        val muted = SocialChatRouter.resolveGuildChat(alice, "hi", snapshot) { it == alice }
        assertTrue(muted is ChatRouteResult.Rejected)
        assertTrue((muted as ChatRouteResult.Rejected).message.contains("CHAT_MUTE"))

        // Valid route delivers to all members with mc_guild metadata
        val delivered = SocialChatRouter.resolveGuildChat(alice, "레이드 집결!", snapshot) { false }
        assertTrue(delivered is ChatRouteResult.Deliver)
        delivered as ChatRouteResult.Deliver
        assertEquals("mc_guild", delivered.channelType)
        assertEquals("guild:$guildId", delivered.channelId)
        assertEquals("[길드][NOVA]", delivered.formattedPrefix)
        assertEquals("레이드 집결!", delivered.cleanMessage)
        assertEquals(setOf(alice, bob), delivered.recipientUuids)
    }

    @Test
    fun `resolvePartyChat routes to all party members and enforces mute & party membership`() {
        val leader = UUID.randomUUID()
        val member = UUID.randomUUID()
        val outsider = UUID.randomUUID()

        val pm = PartyManager(reconnectGrace = Duration.ofMinutes(5))
        val party = pm.createParty(leader).data!!
        val invite = pm.invite(leader, member)
        assertTrue(invite.success)
        assertTrue(pm.acceptInvite(member, party.partyId).success)

        val snap = pm.snapshot()
        assertTrue(SocialChatRouter.resolvePartyChat(outsider, "hello", snap) { false } is ChatRouteResult.Rejected)
        assertTrue(SocialChatRouter.resolvePartyChat(leader, "hello", snap) { it == leader } is ChatRouteResult.Rejected)

        val delivered = SocialChatRouter.resolvePartyChat(member, "보스 발견", snap) { false }
        assertTrue(delivered is ChatRouteResult.Deliver)
        delivered as ChatRouteResult.Deliver
        assertEquals("mc_party", delivered.channelType)
        assertEquals("party:${party.partyId}", delivered.channelId)
        assertEquals("[파티]", delivered.formattedPrefix)
        assertEquals("보스 발견", delivered.cleanMessage)
        assertEquals(setOf(leader, member), delivered.recipientUuids)
    }
}
