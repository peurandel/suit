package prd.minecraft.suit.social

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import prd.minecraft.suit.core.CoreModuleBootstrap

class SocialModuleTest {
    @Test
    fun `suit-social module depends only on suit-core`() {
        assertEquals("suit-social", SocialModule.MODULE_ID)
        assertEquals(listOf(CoreModuleBootstrap.MODULE_ID), SocialModule.requiredModules)
    }

    @Test
    fun `SocialRuntime orders guild disband guards and listeners deterministically by priority then key`() = runBlocking {
        val kLate = "test-zone-cleanup-z"
        val kEarlyB = "test-validator-b"
        val kEarlyA = "test-validator-a"
        val kMid = "test-mid-50"

        val guardOrder = mutableListOf<String>()
        val listenerOrder = mutableListOf<String>()

        try {
            // Register higher-priority (later) cleanup FIRST to prove ordering is by (priority, key), not insertion/hash order
            SocialRuntime.registerGuildDisbandHooks(
                key = kLate,
                guard = GuildDisbandGuard { _, _ -> guardOrder.add(kLate); null },
                listener = GuildDisbandListener { listenerOrder.add(kLate) },
                priority = 100
            )
            SocialRuntime.registerGuildDisbandHooks(
                key = kMid,
                guard = GuildDisbandGuard { _, _ -> guardOrder.add(kMid); null },
                listener = GuildDisbandListener { listenerOrder.add(kMid) },
                priority = 50
            )
            // Default priority = 0 (source/binary compat)
            SocialRuntime.registerGuildDisbandHooks(
                key = kEarlyB,
                guard = GuildDisbandGuard { _, _ -> guardOrder.add(kEarlyB); null },
                listener = GuildDisbandListener { listenerOrder.add(kEarlyB) }
            )
            SocialRuntime.registerGuildDisbandHooks(
                key = kEarlyA,
                guard = GuildDisbandGuard { _, _ -> guardOrder.add(kEarlyA); null },
                listener = GuildDisbandListener { listenerOrder.add(kEarlyA) }
            )

            // Invoke ordered listeners directly (no JDBC needed) and check relative order of our test hooks
            val guildId = java.util.UUID.randomUUID()
            for (listener in SocialRuntime.orderedDisbandListeners()) {
                listener.onGuildDisbanded(guildId)
            }
            assertEquals(listOf(kEarlyA, kEarlyB, kMid, kLate), listenerOrder)

            // Verify guard list has identical deterministic order using a dummy proxy Connection
            val dummyConn = java.lang.reflect.Proxy.newProxyInstance(
                java.sql.Connection::class.java.classLoader,
                arrayOf(java.sql.Connection::class.java)
            ) { _, _, _ -> null } as java.sql.Connection
            for (guard in SocialRuntime.orderedDisbandGuards()) {
                guard.validateAndPrepareDisband(dummyConn, guildId)
            }
            assertEquals(listOf(kEarlyA, kEarlyB, kMid, kLate), guardOrder)
        } finally {
            SocialRuntime.unregisterGuildDisbandHooks(kLate)
            SocialRuntime.unregisterGuildDisbandHooks(kMid)
            SocialRuntime.unregisterGuildDisbandHooks(kEarlyB)
            SocialRuntime.unregisterGuildDisbandHooks(kEarlyA)
        }
    }
}
