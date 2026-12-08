package prd.minecraft.suit.core

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import prd.minecraft.suit.core.combat.CombatTagTracker
import prd.minecraft.suit.core.event.CancellableServerEvent
import prd.minecraft.suit.core.event.DomainAsyncEvent
import prd.minecraft.suit.core.event.SuitEventBus
import prd.minecraft.suit.core.module.CapabilityRegistry
import prd.minecraft.suit.core.module.ModuleTier
import prd.minecraft.suit.core.module.SuitModuleBootstrap
import prd.minecraft.suit.core.module.SuitModuleRegistry
import prd.minecraft.suit.core.module.getCapability
import prd.minecraft.suit.core.module.registerCapability
import prd.minecraft.suit.core.registry.ContentKind
import prd.minecraft.suit.core.registry.SuitContentRegistry
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class SuitCoreApiUnitTest {
    private class StubModule(
        override val moduleId: String,
        override val tier: ModuleTier,
        override val requiredModules: List<String> = emptyList(),
        override val optionalModules: List<String> = emptyList()
    ) : SuitModuleBootstrap

    private interface TestCapability {
        fun ping(): String
    }

    private data class TestSyncEvent(var trace: String = "", override var isCancelled: Boolean = false) : CancellableServerEvent
    private data class TestAsyncEvent(val value: Int) : DomainAsyncEvent

    @Test
    fun `ADR-017 SuitCoreRuntime exposes suit-core modId, active IO scope, and ServiceLoader discovers CoreModuleBootstrap`() {
        assertEquals("suit-core", SuitCoreRuntime.MOD_ID)
        assertTrue(SuitCoreRuntime.ioScope.isActive)
        val discovered = SuitModuleRegistry.discoverFromEnvironment()
        assertTrue(discovered.any { it.moduleId == CoreModuleBootstrap.MODULE_ID })
    }

    @Test
    fun `INV-MOD-001 and INV-MOD-003 topologicalSort orders dependencies, tolerates missing optional modules, and rejects missing required or cycles`() {
        val core = StubModule("suit-core", ModuleTier.CORE)
        val social = StubModule("suit-social", ModuleTier.SERVICE, requiredModules = listOf("suit-core"))
        val robotics = StubModule(
            "suit-robotics",
            ModuleTier.FEATURE,
            requiredModules = listOf("suit-core"),
            optionalModules = listOf("suit-storage", "suit-social")
        )

        // suit-storage is absent (optional), suit-social is present (optional -> ordered before robotics)
        val sorted = SuitModuleRegistry.topologicalSort(listOf(robotics, social, core))
        assertEquals(listOf("suit-core", "suit-social", "suit-robotics"), sorted.map { it.moduleId })

        // Missing required dependency fails fast
        val broken = StubModule("suit-zone", ModuleTier.SERVICE, requiredModules = listOf("suit-core", "suit-social"))
        assertThrows(IllegalArgumentException::class.java) {
            SuitModuleRegistry.topologicalSort(listOf(core, broken))
        }

        // Cycle fails fast
        val a = StubModule("mod-a", ModuleTier.SERVICE, requiredModules = listOf("mod-b"))
        val b = StubModule("mod-b", ModuleTier.SERVICE, requiredModules = listOf("mod-a"))
        assertThrows(IllegalStateException::class.java) {
            SuitModuleRegistry.topologicalSort(listOf(a, b))
        }
    }

    @Test
    fun `INV-MOD-001 CapabilityRegistry binds optional implementations cleanly and returns null when absent`() {
        val caps = CapabilityRegistry()
        assertNull(caps.getCapability<TestCapability>())
        assertFalse(caps.isAvailable(TestCapability::class.java))

        val impl = object : TestCapability {
            override fun ping(): String = "pong"
        }
        caps.registerCapability<TestCapability>(impl)
        assertTrue(caps.isAvailable(TestCapability::class.java))
        assertEquals("pong", caps.getCapability<TestCapability>()?.ping())
    }

    @Test
    fun `ADR-017 SuitEventBus dispatches sync events by priority and async events on IO scope`() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val bus = SuitEventBus { scope }
            bus.subscribeSync<TestSyncEvent>(priority = 20) { ev -> ev.trace += "B" }
            bus.subscribeSync<TestSyncEvent>(priority = 10) { ev ->
                ev.trace += "A"
                ev.isCancelled = true
            }
            val result = bus.postSync(TestSyncEvent())
            assertEquals("AB", result.trace)
            assertTrue(result.isCancelled)

            val asyncLatch = CountDownLatch(1)
            val asyncObserved = AtomicInteger(0)
            bus.subscribeAsync<TestAsyncEvent> { ev ->
                asyncObserved.set(ev.value)
                asyncLatch.countDown()
            }
            bus.postAsync(TestAsyncEvent(42))
            assertTrue(asyncLatch.await(5, TimeUnit.SECONDS))
            assertEquals(42, asyncObserved.get())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `ADR-017 SuitContentRegistry rejects duplicate content identifiers across modules`() {
        val registry = SuitContentRegistry()
        registry.register("suit-exosuit", ContentKind.ITEM, "suit:exosuit_carrier", "carrier")
        assertTrue(registry.isRegistered(ContentKind.ITEM, "suit:exosuit_carrier"))
        assertThrows(IllegalStateException::class.java) {
            registry.register("suit-other", ContentKind.ITEM, "suit:exosuit_carrier", "dup")
        }
    }

    @Test
    fun `ADR-017 CombatTagTracker isolates PvP tags from general combat tags with 10s window`() {
        CombatTagTracker.clearAll()
        val u = UUID.randomUUID()
        CombatTagTracker.recordCombatActivity(u, nowMs = 1_000L)
        assertTrue(CombatTagTracker.isCombatTagged(u, nowMs = 5_000L))
        assertFalse(CombatTagTracker.isPvpCombatTagged(u, nowMs = 5_000L))

        CombatTagTracker.recordPvpCombatActivity(u, nowMs = 2_000L)
        assertTrue(CombatTagTracker.isPvpCombatTagged(u, nowMs = 11_999L))
        assertFalse(CombatTagTracker.isPvpCombatTagged(u, nowMs = 12_000L))
        CombatTagTracker.clearAll()
    }

    @Test
    fun `C-01 and C-02 SuitCoreRuntime drainIoAndServerTasksForShutdown pumps chained tasks and awaitBootstrap fails closed in PROD`() {
        val prodFailed = AtomicBoolean(false)
        assertThrows(IllegalStateException::class.java) {
            SuitCoreRuntime.awaitBootstrapBeforeStart(
                deferred = CompletableDeferred(SuitBootstrapOutcome.Failed("db down")),
                prodMode = true,
                onProdFailure = { prodFailed.set(true) }
            )
        }
        assertTrue(prodFailed.get())

        val devOutcome = SuitCoreRuntime.awaitBootstrapBeforeStart(
            deferred = CompletableDeferred(SuitBootstrapOutcome.DisabledInDev),
            prodMode = false
        )
        assertEquals(SuitBootstrapOutcome.DisabledInDev, devOutcome)

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val serverQueue = ConcurrentLinkedQueue<Runnable>()
        val finalPersisted = AtomicBoolean(false)
        try {
            scope.launch {
                delay(20)
                serverQueue.add(Runnable {
                    scope.launch {
                        delay(20)
                        finalPersisted.set(true)
                    }
                })
            }
            val drained = SuitCoreRuntime.drainIoAndServerTasksForShutdown(
                scope = scope,
                pollServerTask = {
                    val next = serverQueue.poll() ?: return@drainIoAndServerTasksForShutdown false
                    next.run()
                    true
                },
                timeoutMs = 2_000L,
                sliceMs = 10L
            )
            assertTrue(drained)
            assertTrue(finalPersisted.get())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `DatabaseConfig trims valid SUIT_DB_SCHEMA and rejects whitespace or comma-separated search paths`() {
        val valid = prd.minecraft.suit.database.DatabaseConfig.fromEnv(
            mapOf(
                "SUIT_DB_PASSWORD" to "secret",
                "SUIT_DB_SCHEMA" to "  suit_prod_1  "
            )
        )
        assertEquals("suit_prod_1", valid?.schema)

        assertThrows(IllegalArgumentException::class.java) {
            prd.minecraft.suit.database.DatabaseConfig.fromEnv(
                mapOf(
                    "SUIT_DB_PASSWORD" to "secret",
                    "SUIT_DB_SCHEMA" to "suit_prod,public"
                )
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            prd.minecraft.suit.database.DatabaseConfig.fromEnv(
                mapOf(
                    "SUIT_DB_PASSWORD" to "secret",
                    "SUIT_DB_SCHEMA" to "bad schema"
                )
            )
        }
    }

    @Test
    fun `SuitCoreRuntime executeDatabaseBootstrap rethrows CancellationException during module preload`() {
        val cancellingModule = object : SuitModuleBootstrap {
            override val moduleId: String = "test-cancelling"
            override val tier: ModuleTier = ModuleTier.FEATURE
            override val requiredModules: List<String> = emptyList()
            override val failClosedInProdOnPreloadFailure: Boolean = false

            override suspend fun onPreloadDatabase(
                handle: prd.minecraft.suit.database.DatabaseHandle,
                prodMode: Boolean
            ) {
                throw kotlinx.coroutines.CancellationException("shutdown cancel")
            }
        }
        // Only run when a handle is provided; verify CancellationException propagates cleanly out of preload loop
        assertThrows(kotlinx.coroutines.CancellationException::class.java) {
            runBlocking {
                val fakeHandle = prd.minecraft.suit.database.DatabaseHandle::class.java.declaredConstructors
                    .first { it.parameterCount == 5 }
                    .apply { isAccessible = true }
                    .newInstance(null, null, null, null, 500L) as prd.minecraft.suit.database.DatabaseHandle
                val cfg = prd.minecraft.suit.database.DatabaseConfig(
                    jdbcUrl = "jdbc:postgresql://localhost:5432/unused",
                    username = "u",
                    password = "p"
                )
                SuitCoreRuntime.executeDatabaseBootstrap(
                    prodMode = false,
                    modules = listOf(cancellingModule),
                    openHandle = { fakeHandle to cfg },
                    publishHandle = { _, _ -> }
                )
            }
        }
    }

    @Test
    fun `M-09 CombatTagTracker gates blocked or dying hits and tags killer without re-tagging dead victim`() {
        CombatTagTracker.clearAll()
        try {
            val methods = CombatTagTracker::class.java.declaredMethods.map { it.name }.toSet()
            assertTrue("onLivingDamaged" in methods)
            assertTrue("onLivingKilled" in methods)

            assertTrue(CombatTagTracker.shouldTagOnDamage(damageTaken = 0.0f, blocked = false, isDeadOrDying = false))
            assertTrue(CombatTagTracker.shouldTagOnDamage(damageTaken = 1.5f, blocked = true, isDeadOrDying = false))
            assertFalse(CombatTagTracker.shouldTagOnDamage(damageTaken = 0.0f, blocked = true, isDeadOrDying = false))
            assertFalse(CombatTagTracker.shouldTagOnDamage(damageTaken = Float.NaN, blocked = true, isDeadOrDying = false))
            assertFalse(CombatTagTracker.shouldTagOnDamage(damageTaken = 10.0f, blocked = false, isDeadOrDying = true))

            val killer = UUID.randomUUID()
            val victim = UUID.randomUUID()

            // Non-fatal PvP hit tags both players for general & PvP combat
            CombatTagTracker.applyCombatTag(victimUuid = victim, attackerUuid = killer, includeVictim = true, nowMs = 1_000L)
            assertTrue(CombatTagTracker.isCombatTagged(victim, nowMs = 2_000L))
            assertTrue(CombatTagTracker.isPvpCombatTagged(victim, nowMs = 2_000L))
            assertTrue(CombatTagTracker.isCombatTagged(killer, nowMs = 2_000L))
            assertTrue(CombatTagTracker.isPvpCombatTagged(killer, nowMs = 2_000L))

            // Killing blow (AFTER_DEATH): clears/skips dead victim, tags PvP killer
            CombatTagTracker.clearAll()
            CombatTagTracker.applyCombatTag(victimUuid = victim, attackerUuid = killer, includeVictim = false, nowMs = 3_000L)
            assertFalse(CombatTagTracker.isCombatTagged(victim, nowMs = 3_500L))
            assertFalse(CombatTagTracker.isPvpCombatTagged(victim, nowMs = 3_500L))
            assertTrue(CombatTagTracker.isCombatTagged(killer, nowMs = 3_500L))
            assertTrue(CombatTagTracker.isPvpCombatTagged(killer, nowMs = 3_500L))

            // Self-kill on AFTER_DEATH must NOT re-tag the dead player
            CombatTagTracker.clearAll()
            CombatTagTracker.applyCombatTag(victimUuid = victim, attackerUuid = victim, includeVictim = false, nowMs = 4_000L)
            assertFalse(CombatTagTracker.isCombatTagged(victim, nowMs = 4_100L))
            assertFalse(CombatTagTracker.isPvpCombatTagged(victim, nowMs = 4_100L))

            // PvE kill tags killer for general combat only (not PvP)
            CombatTagTracker.clearAll()
            CombatTagTracker.applyCombatTag(victimUuid = null, attackerUuid = killer, includeVictim = false, nowMs = 5_000L)
            assertTrue(CombatTagTracker.isCombatTagged(killer, nowMs = 5_100L))
            assertFalse(CombatTagTracker.isPvpCombatTagged(killer, nowMs = 5_100L))
        } finally {
            CombatTagTracker.clearAll()
        }
    }

    @Test
    fun `CommandCooldownThrottle throttles per player until cooldown expires`() {
        val throttle = prd.minecraft.suit.core.command.CommandCooldownThrottle(cooldownMs = 1_000L)
        val p1 = UUID.randomUUID()
        val p2 = UUID.randomUUID()

        assertEquals(0L, throttle.tryAcquire(p1, nowMs = 10_000L))
        assertEquals(750L, throttle.tryAcquire(p1, nowMs = 10_250L))
        assertEquals(0L, throttle.tryAcquire(p2, nowMs = 10_250L))
        assertEquals(0L, throttle.tryAcquire(p1, nowMs = 11_000L))

        val monoThrottle = prd.minecraft.suit.core.command.CommandCooldownThrottle(cooldownMs = 60_000L)
        val p3 = UUID.randomUUID()
        assertEquals(0L, monoThrottle.tryAcquire(p3))
        assertTrue(monoThrottle.tryAcquire(p3) in 1L..60_000L)
    }

    @Test
    fun `SuitCoreRuntime drainIoAndServerTasksForShutdown rechecks activeChildren spawned during pollServerTask`() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val spawned = AtomicBoolean(false)
        val childDone = AtomicBoolean(false)
        try {
            val drained = SuitCoreRuntime.drainIoAndServerTasksForShutdown(
                scope = scope,
                pollServerTask = {
                    if (spawned.compareAndSet(false, true)) {
                        scope.launch {
                            delay(25)
                            childDone.set(true)
                        }
                    }
                    false
                },
                timeoutMs = 2_000L,
                sliceMs = 10L
            )
            assertTrue(drained)
            assertTrue(childDone.get())
        } finally {
            scope.cancel()
        }
    }
}
