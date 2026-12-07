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
                    .first { it.parameterCount == 3 }
                    .apply { isAccessible = true }
                    .newInstance(null, null, null) as prd.minecraft.suit.database.DatabaseHandle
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
    fun `CommandCooldownThrottle throttles per player until cooldown expires`() {
        val throttle = prd.minecraft.suit.core.command.CommandCooldownThrottle(cooldownMs = 1_000L)
        val p1 = UUID.randomUUID()
        val p2 = UUID.randomUUID()

        assertEquals(0L, throttle.tryAcquire(p1, nowMs = 10_000L))
        assertEquals(750L, throttle.tryAcquire(p1, nowMs = 10_250L))
        assertEquals(0L, throttle.tryAcquire(p2, nowMs = 10_250L))
        assertEquals(0L, throttle.tryAcquire(p1, nowMs = 11_000L))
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

    @Test
    fun `LoadedChunkRaycast fails closed at unloaded boundary without reading unloaded blocks and DimensionKeyCache caches keys`() {
        net.minecraft.SharedConstants.tryDetectVersion()
        net.minecraft.server.Bootstrap.bootStrap()

        val dimKey = net.minecraft.resources.ResourceKey.create(
            net.minecraft.core.registries.Registries.DIMENSION,
            net.minecraft.resources.Identifier.fromNamespaceAndPath("suit", "test_orbit")
        )
        val first = prd.minecraft.suit.core.world.DimensionKeyCache.dimensionId(dimKey)
        val second = prd.minecraft.suit.core.world.DimensionKeyCache.dimensionId(dimKey)
        assertEquals("suit:test_orbit", first)
        assertTrue(first === second, "DimensionKeyCache must return the cached String instance")

        // BlockGetter test double whose blocks at x >= 16 are unloaded and throw if touched (mimicking Level.getBlockState VOID_AIR outside build height)
        val getter = object : net.minecraft.world.level.BlockGetter {
            override fun getHeight(): Int = 384
            override fun getMinY(): Int = -64
            override fun getBlockEntity(pos: net.minecraft.core.BlockPos): net.minecraft.world.level.block.entity.BlockEntity? = null
            override fun getBlockState(pos: net.minecraft.core.BlockPos): net.minecraft.world.level.block.state.BlockState {
                if (isOutsideBuildHeight(pos)) {
                    return net.minecraft.world.level.block.Blocks.VOID_AIR.defaultBlockState()
                }
                if (pos.x >= 16) error("syncLoad violation: touched unloaded block at $pos")
                return if ((pos.x == 5 && pos.y == 64 && pos.z == 0) || (pos.x == 5 && pos.y == 319 && pos.z == 0)) {
                    net.minecraft.world.level.block.Blocks.STONE.defaultBlockState()
                } else {
                    net.minecraft.world.level.block.Blocks.AIR.defaultBlockState()
                }
            }
            override fun getFluidState(pos: net.minecraft.core.BlockPos): net.minecraft.world.level.material.FluidState =
                net.minecraft.world.level.material.Fluids.EMPTY.defaultFluidState()
        }
        // Mimics MC 26.3 Level.isLoaded(pos): returns false both for horizontally unloaded chunks AND outside build height
        val simulatedLevelIsLoaded: (net.minecraft.core.BlockPos) -> Boolean = { pos ->
            !getter.isOutsideBuildHeight(pos) && pos.x < 16
        }

        // 1. Ray crossing unloaded chunk boundary at x=16 fails closed as BLOCK hit without calling getBlockState(16, ...)
        val unloadedCtx = net.minecraft.world.level.ClipContext(
            net.minecraft.world.phys.Vec3(8.5, 64.5, 0.5),
            net.minecraft.world.phys.Vec3(24.5, 64.5, 0.5),
            net.minecraft.world.level.ClipContext.Block.COLLIDER,
            net.minecraft.world.level.ClipContext.Fluid.NONE,
            net.minecraft.world.phys.shapes.CollisionContext.empty()
        )
        val unloadedHit = prd.minecraft.suit.core.world.LoadedChunkRaycast.clipLoaded(getter, unloadedCtx, simulatedLevelIsLoaded)
        assertEquals(net.minecraft.world.phys.HitResult.Type.BLOCK, unloadedHit.type)
        assertEquals(16, unloadedHit.blockPos.x)

        // 2. Ray hitting loaded stone block at x=5 hits STONE normally
        val stoneCtx = net.minecraft.world.level.ClipContext(
            net.minecraft.world.phys.Vec3(0.5, 64.5, 0.5),
            net.minecraft.world.phys.Vec3(10.5, 64.5, 0.5),
            net.minecraft.world.level.ClipContext.Block.COLLIDER,
            net.minecraft.world.level.ClipContext.Fluid.NONE,
            net.minecraft.world.phys.shapes.CollisionContext.empty()
        )
        val stoneHit = prd.minecraft.suit.core.world.LoadedChunkRaycast.clipLoaded(getter, stoneCtx, simulatedLevelIsLoaded)
        assertEquals(net.minecraft.world.phys.HitResult.Type.BLOCK, stoneHit.type)
        assertEquals(5, stoneHit.blockPos.x)

        // 3. Ray in loaded air misses cleanly
        val missCtx = net.minecraft.world.level.ClipContext(
            net.minecraft.world.phys.Vec3(8.5, 64.5, 0.5),
            net.minecraft.world.phys.Vec3(12.5, 64.5, 0.5),
            net.minecraft.world.level.ClipContext.Block.COLLIDER,
            net.minecraft.world.level.ClipContext.Fluid.NONE,
            net.minecraft.world.phys.shapes.CollisionContext.empty()
        )
        val missHit = prd.minecraft.suit.core.world.LoadedChunkRaycast.clipLoaded(getter, missCtx, simulatedLevelIsLoaded)
        assertEquals(net.minecraft.world.phys.HitResult.Type.MISS, missHit.type)

        // 4. High-altitude open sky (y=325 > maxY=319, isOutsideBuildHeight=true, Level.isLoaded=false) must NOT synthesize solid walls
        val skyCtx = net.minecraft.world.level.ClipContext(
            net.minecraft.world.phys.Vec3(8.5, 325.5, 0.5),
            net.minecraft.world.phys.Vec3(24.5, 325.5, 0.5),
            net.minecraft.world.level.ClipContext.Block.COLLIDER,
            net.minecraft.world.level.ClipContext.Fluid.NONE,
            net.minecraft.world.phys.shapes.CollisionContext.empty()
        )
        val skyHit = prd.minecraft.suit.core.world.LoadedChunkRaycast.clipLoaded(getter, skyCtx, simulatedLevelIsLoaded)
        assertEquals(net.minecraft.world.phys.HitResult.Type.MISS, skyHit.type)

        // 5. Standing on y=319 roof (eye.y=320.62) aiming down at (5, 319, 0) passes through open sky y=320 and hits STONE at y=319
        val roofAimDownCtx = net.minecraft.world.level.ClipContext(
            net.minecraft.world.phys.Vec3(5.5, 320.62, 0.5),
            net.minecraft.world.phys.Vec3(5.5, 318.5, 0.5),
            net.minecraft.world.level.ClipContext.Block.COLLIDER,
            net.minecraft.world.level.ClipContext.Fluid.NONE,
            net.minecraft.world.phys.shapes.CollisionContext.empty()
        )
        val roofHit = prd.minecraft.suit.core.world.LoadedChunkRaycast.clipLoaded(getter, roofAimDownCtx, simulatedLevelIsLoaded)
        assertEquals(net.minecraft.world.phys.HitResult.Type.BLOCK, roofHit.type)
        assertEquals(319, roofHit.blockPos.y)

        // 6. Grazing null fallback projects center onto [from, to] instead of collapsing distance to 0 at context.from
        val proj = prd.minecraft.suit.core.world.LoadedChunkRaycast.projectCenterOntoSegment(
            net.minecraft.world.phys.Vec3(0.0, 65.0, 0.5),
            net.minecraft.world.phys.Vec3(20.0, 65.0, 0.5),
            net.minecraft.core.BlockPos(16, 64, 0)
        )
        assertEquals(16.5, proj.x, 1e-6)
        assertEquals(65.0, proj.y, 1e-6)
        assertTrue(proj.distanceTo(net.minecraft.world.phys.Vec3(0.0, 65.0, 0.5)) > 16.0)
    }

    @Test
    fun `SuitGuiApi evaluateBlockContainerAccess delegates to ZoneContainerAccessPort and handles null pos, withdraw-only, and DENY`() {
        net.minecraft.SharedConstants.tryDetectVersion()
        net.minecraft.server.Bootstrap.bootStrap()
        val unsafeField = sun.misc.Unsafe::class.java.getDeclaredField("theUnsafe").apply { isAccessible = true }
        val unsafe = unsafeField.get(null) as sun.misc.Unsafe

        val withdrawUuid = UUID.randomUUID()
        val normalUuid = UUID.randomUUID()
        val withdrawPlayer = (unsafe.allocateInstance(net.minecraft.server.level.ServerPlayer::class.java) as net.minecraft.server.level.ServerPlayer)
            .apply { setUUID(withdrawUuid) }
        val normalPlayer = (unsafe.allocateInstance(net.minecraft.server.level.ServerPlayer::class.java) as net.minecraft.server.level.ServerPlayer)
            .apply { setUUID(normalUuid) }
        val dummyLevel = unsafe.allocateInstance(net.minecraft.server.level.ServerLevel::class.java) as net.minecraft.server.level.ServerLevel
        val containerPos = net.minecraft.core.BlockPos(10, 64, 10)
        val deniedPos = net.minecraft.core.BlockPos(99, 64, 99)

        val prev = prd.minecraft.suit.core.gui.SuitGuiApi.zoneContainerAccessPort
        try {
            prd.minecraft.suit.core.gui.SuitGuiApi.zoneContainerAccessPort = null
            assertEquals(
                prd.minecraft.suit.core.gui.ContainerAccessLevel.ALLOW_FULL,
                prd.minecraft.suit.core.gui.SuitGuiApi.evaluateBlockContainerAccess(withdrawPlayer, dummyLevel, containerPos)
            )

            // Default ZoneContainerAccessPort.evaluateBlockContainerAccess uses isWithdrawOnly when pos != null
            val defaultPort = object : prd.minecraft.suit.core.gui.SuitGuiApi.ZoneContainerAccessPort {
                override fun isWithdrawOnly(playerUuid: UUID): Boolean = playerUuid == withdrawUuid
            }
            prd.minecraft.suit.core.gui.SuitGuiApi.zoneContainerAccessPort = defaultPort
            assertTrue(prd.minecraft.suit.core.gui.SuitGuiApi.isWithdrawOnlySession(withdrawUuid))
            assertFalse(prd.minecraft.suit.core.gui.SuitGuiApi.isWithdrawOnlySession(normalUuid))
            assertEquals(
                prd.minecraft.suit.core.gui.ContainerAccessLevel.ALLOW_FULL,
                prd.minecraft.suit.core.gui.SuitGuiApi.evaluateBlockContainerAccess(withdrawPlayer, dummyLevel, null)
            )
            assertEquals(
                prd.minecraft.suit.core.gui.ContainerAccessLevel.WITHDRAW_ONLY,
                prd.minecraft.suit.core.gui.SuitGuiApi.evaluateBlockContainerAccess(withdrawPlayer, dummyLevel, containerPos)
            )
            assertEquals(
                prd.minecraft.suit.core.gui.ContainerAccessLevel.ALLOW_FULL,
                prd.minecraft.suit.core.gui.SuitGuiApi.evaluateBlockContainerAccess(normalPlayer, dummyLevel, containerPos)
            )

            // Custom override returning DENY propagates through SuitGuiApi.evaluateBlockContainerAccess
            prd.minecraft.suit.core.gui.SuitGuiApi.zoneContainerAccessPort = object : prd.minecraft.suit.core.gui.SuitGuiApi.ZoneContainerAccessPort {
                override fun isWithdrawOnly(playerUuid: UUID): Boolean = playerUuid == withdrawUuid
                override fun evaluateBlockContainerAccess(
                    player: net.minecraft.server.level.ServerPlayer,
                    level: net.minecraft.server.level.ServerLevel,
                    pos: net.minecraft.core.BlockPos?
                ): prd.minecraft.suit.core.gui.ContainerAccessLevel = when {
                    pos == deniedPos -> prd.minecraft.suit.core.gui.ContainerAccessLevel.DENY
                    else -> super.evaluateBlockContainerAccess(player, level, pos)
                }
            }
            assertEquals(
                prd.minecraft.suit.core.gui.ContainerAccessLevel.DENY,
                prd.minecraft.suit.core.gui.SuitGuiApi.evaluateBlockContainerAccess(withdrawPlayer, dummyLevel, deniedPos)
            )
        } finally {
            prd.minecraft.suit.core.gui.SuitGuiApi.zoneContainerAccessPort = prev
        }
    }
}
