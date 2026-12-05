package prd.minecraft.suit

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import prd.minecraft.suit.bazaar.BazaarReadGuard
import prd.minecraft.suit.bazaar.BazaarService
import prd.minecraft.suit.bazaar.SettlementReason
import prd.minecraft.suit.bazaar.SettlementStatus
import prd.minecraft.suit.config.DynamicParameterRegistry
import prd.minecraft.suit.core.CoreModuleBootstrap
import prd.minecraft.suit.core.SuitBootstrapOutcome
import prd.minecraft.suit.core.SuitCoreRuntime
import prd.minecraft.suit.core.event.CancellableServerEvent
import prd.minecraft.suit.core.event.DomainAsyncEvent
import prd.minecraft.suit.core.event.ServerSyncEvent
import prd.minecraft.suit.core.event.SuitEventBus
import prd.minecraft.suit.core.persistence.StaleDeliveryMonitor
import prd.minecraft.suit.database.DatabaseConfig
import prd.minecraft.suit.database.DatabaseHandle
import prd.minecraft.suit.database.UserRepository
import prd.minecraft.suit.social.CanonicalUuidPair
import prd.minecraft.suit.social.DiplomacyStatus
import prd.minecraft.suit.social.PartyManager
import prd.minecraft.suit.social.SocialIffResolver
import prd.minecraft.suit.social.SocialSnapshot
import prd.minecraft.suit.social.SocialSnapshotCache
import prd.minecraft.suit.zone.Point2D
import prd.minecraft.suit.zone.ZoneBounds
import prd.minecraft.suit.zone.ZoneOperationalState
import prd.minecraft.suit.zone.ZonePolicyEvaluator
import prd.minecraft.suit.zone.ZoneRecord
import prd.minecraft.suit.zone.ZoneShieldCombatEngine
import prd.minecraft.suit.zone.ZoneShieldDamageKind
import prd.minecraft.suit.zone.ZoneShieldScheduleRecord
import prd.minecraft.suit.zone.ZoneSnapshot
import prd.minecraft.suit.zone.ZoneSnapshotCache
import prd.minecraft.suit.zone.ZoneType
import prd.minecraft.suit.zone.TrespassPolicy
import java.sql.DriverManager
import java.time.Instant
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class Audit2026HardeningAndOptTest {

    private fun testShieldZone(
        zoneId: UUID,
        parentZoneId: UUID? = null,
        ownerGuildId: UUID? = UUID.randomUUID(),
        state: ZoneOperationalState = ZoneOperationalState.SHIELD_ENGAGED,
        bounds: ZoneBounds = ZoneBounds.Aabb3D(0, 0, 0, 50, 100, 50)
    ) = ZoneRecord(
        zoneId = zoneId,
        zoneKey = "z_${zoneId.toString().take(8)}",
        displayName = "ShieldZone",
        zoneType = ZoneType.GUILD_OUTPOST,
        subzoneRole = null,
        parentZoneId = parentZoneId,
        ownerGuildId = ownerGuildId,
        ownerUserUuid = null,
        dimensionId = "minecraft:overworld",
        bounds = bounds,
        priority = 20,
        operationalState = state,
        stateReason = null,
        stateExpiresAt = null,
        trespassPolicy = TrespassPolicy.ALLOW_PASS,
        trespassGraceSeconds = 0,
        evictionPoint = null
    )

    private fun testSchedule(zoneId: UUID, hp: Long, maxHp: Long = 10_000L, epoch: Long = 1L) =
        ZoneShieldScheduleRecord(
            zoneId = zoneId,
            activeDayMask = 127,
            activeStartMinuteUtc = 0,
            activeDurationMinutes = 60,
            pendingDayMask = null,
            pendingStartMinuteUtc = null,
            pendingDurationMinutes = null,
            pendingEffectiveAt = null,
            warGraceHours = 24,
            shieldHp = hp,
            shieldMaxHp = maxHp,
            shieldInvulnerable = false,
            shieldRebootLockedUntil = null,
            shieldEpoch = epoch
        )

    @Test
    fun `BUG-02 ZoneShieldCombatEngine prevents double recharge credit, torn hp-epoch reads, and dirty checkpoint loss under concurrency`() {
        val iff = SocialIffResolver(PartyManager(), SocialSnapshotCache())
        val cache = ZoneSnapshotCache()
        val engine = ZoneShieldCombatEngine(cache)
        val evaluator = ZonePolicyEvaluator(cache, iff)
        val zoneId = UUID.randomUUID()
        val zone = testShieldZone(zoneId)

        // 1. Epoch-idempotent recharge: snapshot syncs epoch=2 hp=4000 BEFORE applyRechargeDelta(addedHp=3000, newEpoch=2)
        val snap1 = ZoneSnapshot.buildFromRecords(listOf(zone), shieldSchedules = mapOf(zoneId to testSchedule(zoneId, hp = 1_000L, epoch = 1L)))
        cache.publish(snap1)
        engine.syncFromSnapshot(snap1)
        val snap2 = ZoneSnapshot.buildFromRecords(listOf(zone), shieldSchedules = mapOf(zoneId to testSchedule(zoneId, hp = 4_000L, epoch = 2L)))
        cache.publish(snap2)
        engine.syncFromSnapshot(snap2)
        engine.applyRechargeDelta(zoneId, addedHp = 3_000L, maxHp = 10_000L, newEpoch = 2L)
        assertEquals(4_000L, engine.currentHp(zoneId), "Already-synced epoch=2 recharge MUST NOT be double-credited to 7000")

        // 2. Concurrent torn-read stress test: applyRechargeDelta(epoch=2..200) + drainDirtyCheckpointsWithEpoch + absorbHostileHit
        val stressCache = ZoneSnapshotCache()
        val stressEngine = ZoneShieldCombatEngine(stressCache)
        val stressEvaluator = ZonePolicyEvaluator(stressCache, iff)
        val stressZoneId = UUID.randomUUID()
        val stressZone = testShieldZone(stressZoneId)
        val stressSnap = ZoneSnapshot.buildFromRecords(
            listOf(stressZone),
            shieldSchedules = mapOf(stressZoneId to testSchedule(stressZoneId, hp = 1_000L, maxHp = 1_000_000L, epoch = 1L))
        )
        stressCache.publish(stressSnap)
        stressEngine.syncFromSnapshot(stressSnap)
        val pool = Executors.newFixedThreadPool(4)
        val tornReadDetected = AtomicBoolean(false)
        val done = AtomicBoolean(false)
        try {
            val recharger = pool.submit(Callable {
                for (epoch in 2L..200L) {
                    // Each epoch adds +1000 HP while hits subtract small damage; epoch >= 5 must have hp >= 2000
                    stressEngine.applyRechargeDelta(stressZoneId, addedHp = 1_000L, maxHp = 1_000_000L, newEpoch = epoch)
                }
                done.set(true)
            })
            val hitter = pool.submit(Callable {
                var hits = 0
                while (!done.get() && hits < 400) {
                    stressEngine.absorbHostileHit(stressZone, rawDamage = 1.0, kind = ZoneShieldDamageKind.SUIT_WEAPON, evaluator = stressEvaluator)
                    hits++
                }
            })
            val drainer = pool.submit(Callable {
                while (!done.get()) {
                    val cp = stressEngine.drainDirtyCheckpointsWithEpoch()[stressZoneId] ?: continue
                    if (cp.epoch >= 5L && cp.hp < 2_000L) {
                        tornReadDetected.set(true)
                    }
                }
            })
            recharger.get()
            hitter.get()
            drainer.get()
            assertFalse(tornReadDetected.get(), "Atomic ShieldLiveTuple CAS must never emit torn (oldHp, newEpoch) checkpoint")
        } finally {
            pool.shutdownNow()
        }

        // 3. restoreDirtyCheckpoints restores dirty flag on transient DB failure, while ignoring stale epochs
        engine.absorbHostileHit(zone, rawDamage = 50.0, kind = ZoneShieldDamageKind.SUIT_WEAPON, evaluator = evaluator)
        val drained = engine.drainDirtyCheckpointsWithEpoch()
        assertEquals(1, drained.size)
        assertTrue(engine.drainDirtyCheckpointsWithEpoch().isEmpty())
        engine.restoreDirtyCheckpoints(drained)
        val reDrained = engine.drainDirtyCheckpointsWithEpoch()
        assertEquals(1, reDrained.size)
        assertEquals(drained[zoneId], reDrained[zoneId])

        // AUD-01: Recharge with zero unpersisted pendingDamage does not create a redundant dirty checkpoint,
        // and stale epoch=2 restoreDirtyCheckpoints is ignored once epoch advances to 3.
        engine.applyRechargeDelta(zoneId, addedHp = 500L, maxHp = 10_000L, newEpoch = 3L)
        assertTrue(engine.drainDirtyCheckpointsWithEpoch().isEmpty())
        engine.restoreDirtyCheckpoints(drained) // epoch=2 is stale vs current epoch=3
        assertTrue(engine.drainDirtyCheckpointsWithEpoch().isEmpty())
    }

    @Test
    fun `BUG-03 CoreModuleBootstrap is fail-closed in PROD, shutdown drain resists spin-starvation, and bootstrap timeout cancels deferred`() = runBlocking {
        // 1. CoreModuleBootstrap must be failClosedInProdOnPreloadFailure = true
        assertTrue(CoreModuleBootstrap().failClosedInProdOnPreloadFailure)

        // 2. drainIoAndServerTasksForShutdown interleaves bounded server task pumping (<=64/slice) with activeChildren.joinAll()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val childFinished = AtomicBoolean(false)
            val remainingServerTasks = AtomicInteger(200)
            scope.launch {
                delay(25L)
                childFinished.set(true)
            }
            val pollCalls = AtomicInteger(0)
            val drained = SuitCoreRuntime.drainIoAndServerTasksForShutdown(
                scope = scope,
                pollServerTask = {
                    pollCalls.incrementAndGet()
                    remainingServerTasks.getAndDecrement() > 0
                },
                timeoutMs = 1_500L,
                sliceMs = 20L
            )
            assertTrue(drained, "Bounded task pump must interleave with activeChildren.joinAll() and finish cleanly")
            assertTrue(childFinished.get())
            assertTrue(pollCalls.get() >= 200)
        } finally {
            scope.cancel()
        }

        // 3. awaitBootstrapBeforeStart cancels timed-out deferred so late completion cannot publish handles
        val bgScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val lateCancelled = AtomicBoolean(false)
            val hungDeferred = bgScope.async {
                try {
                    delay(10_000L)
                    SuitBootstrapOutcome.DisabledInDev
                } finally {
                    lateCancelled.set(true)
                }
            }
            val outcome = SuitCoreRuntime.awaitBootstrapBeforeStart(
                deferred = hungDeferred,
                prodMode = false,
                timeoutMs = 30L
            )
            assertTrue(outcome is SuitBootstrapOutcome.Failed)
            assertTrue(hungDeferred.isCancelled, "Timed-out bootstrap Deferred must be cancelled")
        } finally {
            bgScope.cancel()
        }
    }

    @Test
    fun `BUG-06 BazaarReadGuard coalesces concurrent market fetches, blocks stale version overwrites, and separates buckets`() = runBlocking {
        BazaarReadGuard.clearAll()
        try {
            // 1. Separate cooldown buckets (MARKET vs SETTLEMENT)
            val player = UUID.randomUUID()
            assertTrue(BazaarReadGuard.tryAcquireRead(player, nowMs = 10_000L, bucket = BazaarReadGuard.ReadBucket.MARKET))
            BazaarReadGuard.releaseRead(player, bucket = BazaarReadGuard.ReadBucket.MARKET)
            assertFalse(BazaarReadGuard.tryAcquireRead(player, nowMs = 10_200L, bucket = BazaarReadGuard.ReadBucket.MARKET))
            assertTrue(BazaarReadGuard.tryAcquireRead(player, nowMs = 10_200L, bucket = BazaarReadGuard.ReadBucket.SETTLEMENT))
            BazaarReadGuard.releaseRead(player, bucket = BazaarReadGuard.ReadBucket.SETTLEMENT)

            // Negative elapsed clock jump does not permanently lock cooldown
            assertTrue(BazaarReadGuard.tryAcquireRead(player, nowMs = 9_500L, bucket = BazaarReadGuard.ReadBucket.MARKET))
            BazaarReadGuard.releaseRead(player, bucket = BazaarReadGuard.ReadBucket.MARKET)

            // 2. Global Single-Flight coalesces 16 concurrent callers into 1 fetch
            val fetchCount = AtomicInteger(0)
            val results = (1..16).map {
                async(Dispatchers.IO) {
                    BazaarReadGuard.loadOrFetchMarketSnapshot(bypassCache = false) {
                        fetchCount.incrementAndGet()
                        delay(40L)
                        emptyList()
                    }
                }
            }.awaitAll()
            assertEquals(16, results.size)
            assertEquals(1, fetchCount.get(), "16 concurrent callers must share 1 single-flight DB fetch")

            // 3. Monotonic version guard prevents an in-flight fetch from caching stale data after invalidateMarketCache()
            BazaarReadGuard.invalidateMarketCache()
            BazaarReadGuard.loadOrFetchMarketSnapshot(bypassCache = true, nowProvider = { 50_000L }) {
                // Simulate concurrent write invalidating cache while this DB query was in-flight
                BazaarReadGuard.invalidateMarketCache()
                emptyList()
            }
            assertEquals(null, BazaarReadGuard.getCachedMarketSnapshot(nowMs = 50_001L))
        } finally {
            BazaarReadGuard.clearAll()
        }
    }

    @Test
    fun `BUG-07 computeTradeTax saturates safely at grossCoins for rate above 1_0 and Long MAX_VALUE`() {
        assertEquals(1_000L, BazaarService.computeTradeTax(1_000L, 1.0))
        assertEquals(1_000L, BazaarService.computeTradeTax(1_000L, 1.5))
        assertEquals(Long.MAX_VALUE, BazaarService.computeTradeTax(Long.MAX_VALUE, 1.0))
        assertEquals(Long.MAX_VALUE, BazaarService.computeTradeTax(Long.MAX_VALUE, 2.5))
        val twoPercentMax = BazaarService.computeTradeTax(Long.MAX_VALUE, 0.02)
        assertTrue(twoPercentMax in 1L..Long.MAX_VALUE, "2% of Long.MAX_VALUE must stay positive and in Long range, got $twoPercentMax")
        assertEquals(0L, BazaarService.computeTradeTax(1_000L, 0.0))
        assertEquals(0L, BazaarService.computeTradeTax(0L, 0.02))
    }

    @Test
    fun `BUG-08 ZonePolicyEvaluator handles cyclic parents, protects interior and ally-merc shield blocks, and honors WAR override`() {
        val guildOwner = UUID.randomUUID()
        val guildAlly = UUID.randomUUID()
        val allyMerc = UUID.randomUUID()
        val hostileOutsider = UUID.randomUUID()
        val now = Instant.parse("2026-06-01T12:00:00Z")

        val socialSnap = SocialSnapshot(
            diplomacyByPair = mapOf(CanonicalUuidPair.of(guildOwner, guildAlly) to DiplomacyStatus.ALLY),
            mercenaryExpiresByUser = mapOf(allyMerc to mapOf(guildAlly to now.plusSeconds(3600)))
        )
        val socialCache = SocialSnapshotCache().apply { publish(socialSnap) }
        val iff = SocialIffResolver(PartyManager(), socialCache)
        assertTrue(iff.isFriendlyToGuild(allyMerc, guildOwner, now), "Active mercenary hired by ALLY guild must be friendly to owner guild")
        assertFalse(iff.isFriendlyToGuild(hostileOutsider, guildOwner, now))

        // Cyclic parent zones A -> B -> A must terminate without StackOverflowError
        val zoneAId = UUID.randomUUID()
        val zoneBId = UUID.randomUUID()
        val zoneA = testShieldZone(zoneAId, parentZoneId = zoneBId, ownerGuildId = guildOwner, state = ZoneOperationalState.SHIELD_ENGAGED)
        val zoneB = testShieldZone(zoneBId, parentZoneId = zoneAId, ownerGuildId = guildOwner, state = ZoneOperationalState.SAFE_HARBOR)
        val zoneSnap = ZoneSnapshot.buildFromRecords(listOf(zoneA, zoneB))
        val zoneCache = ZoneSnapshotCache().apply { publish(zoneSnap) }
        val evaluator = ZonePolicyEvaluator(zoneCache, iff)

        assertEquals(ZoneOperationalState.SHIELD_ENGAGED, evaluator.effectiveOperationalState(zoneA, zoneSnap, now))
        assertEquals(ZoneOperationalState.SHIELD_ENGAGED, evaluator.effectiveOperationalState(zoneB, zoneSnap, now))

        // Block break inside same SHIELD_ENGAGED dome or by ally-hired mercenary must NOT emit "shield_absorbed"
        val interiorDecision = evaluator.evaluateBlockBreak(
            actorUuid = hostileOutsider,
            dimensionId = "minecraft:overworld",
            bx = 25, by = 50, bz = 25,
            isAdminBypass = false,
            now = now,
            actorX = 24.0, actorY = 50.0, actorZ = 24.0
        )
        assertFalse(interiorDecision.allowed)
        assertNotEquals("shield_absorbed", interiorDecision.reason, "Interior block break must not drain own/same shield")

        val allyMercDecision = evaluator.evaluateBlockBreak(
            actorUuid = allyMerc,
            dimensionId = "minecraft:overworld",
            bx = 25, by = 50, bz = 25,
            isAdminBypass = false,
            now = now,
            actorX = 200.0, actorY = 50.0, actorZ = 200.0
        )
        assertFalse(allyMercDecision.allowed)
        assertNotEquals("shield_absorbed", allyMercDecision.reason, "Ally-hired mercenary must not drain friendly shield")

        val exteriorHostileDecision = evaluator.evaluateBlockBreak(
            actorUuid = hostileOutsider,
            dimensionId = "minecraft:overworld",
            bx = 25, by = 50, bz = 25,
            isAdminBypass = false,
            now = now,
            actorX = 200.0, actorY = 50.0, actorZ = 200.0
        )
        assertFalse(exteriorHostileDecision.allowed)
        assertEquals("shield_absorbed", exteriorHostileDecision.reason)
    }

    @Test
    fun `BUG-10-B, BUG-10-C, BUG-10-F StaleDeliveryMonitor clamp, SuitEventBus Error rethrow and ignoreCancelled, ZoneGeometry exact polygon overlaps`() {
        // BUG-10-B: min interval constant
        assertEquals(10_000L, StaleDeliveryMonitor.MIN_CHECK_INTERVAL_MS)

        // BUG-10-C: SuitEventBus rethrows Error and honors ignoreCancelled
        val busScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val bus = SuitEventBus { busScope }
            class TestCancellableEvent : CancellableServerEvent {
                override var isCancelled: Boolean = false
            }
            val order = mutableListOf<String>()
            bus.subscribeSync<TestCancellableEvent>(priority = 10) { ev ->
                order += "first"
                ev.isCancelled = true
            }
            bus.subscribeSync<TestCancellableEvent>(priority = 20, ignoreCancelled = true) {
                order += "skipped"
            }
            bus.subscribeSync<TestCancellableEvent>(priority = 30, ignoreCancelled = false) {
                order += "still_called"
            }
            bus.postSync(TestCancellableEvent())
            assertEquals(listOf("first", "still_called"), order)

            val asyncErrDeferred = CompletableDeferred<Throwable>()
            val errHandler = CoroutineExceptionHandler { _, throwable -> asyncErrDeferred.complete(throwable) }
            val errScope = CoroutineScope(SupervisorJob() + Dispatchers.IO + errHandler)
            try {
                val errBus = SuitEventBus { errScope }
                class FatalSyncEvent : ServerSyncEvent
                class FatalAsyncEvent : DomainAsyncEvent
                errBus.subscribeSync<FatalSyncEvent> { throw AssertionError("fatal sync error") }
                assertThrows(AssertionError::class.java) { errBus.postSync(FatalSyncEvent()) }
                errBus.subscribeAsync<FatalAsyncEvent> { throw AssertionError("fatal async error") }
                errBus.postAsync(FatalAsyncEvent())
                val propagated = runBlocking { withTimeout(2_000L) { asyncErrDeferred.await() } }
                assertTrue(propagated is AssertionError, "postAsync must rethrow fatal Error instead of swallowing it")
            } finally {
                errScope.cancel()
            }
        } finally {
            busScope.cancel()
        }

        // BUG-10-F: Rotated diamond polygon vs AABB and Circle
        val diamond = ZoneBounds.Polygon2DWithY(
            vertices = listOf(Point2D(10.0, 0.0), Point2D(20.0, 10.0), Point2D(10.0, 20.0), Point2D(0.0, 10.0)),
            minY = 0,
            maxY = 64
        )
        // Corner box [0..2, 0..2] overlaps diamond's bounding box [0..20, 0..20] but lies strictly OUTSIDE diamond!
        assertFalse(
            diamond.overlaps(ZoneBounds.Aabb3D(0, 0, 0, 2, 64, 2)),
            "AABB strictly outside diamond corner must NOT report false-positive overlap"
        )
        // Circle at (1, 1) radius 2 lies strictly outside diamond (distance to edge (10,0)-(0,10) is ~5.65)
        assertFalse(
            diamond.overlaps(ZoneBounds.CylinderY(1.0, 1.0, 2.0, 0, 64)),
            "Cylinder strictly outside diamond corner must NOT report false-positive overlap"
        )
        // Narrow box slicing through center edge with no diamond vertices inside box and no box corners inside diamond
        assertTrue(
            diamond.overlaps(ZoneBounds.Aabb3D(2, 0, 9, 18, 64, 11)),
            "AABB cutting across diamond must report overlap"
        )
        // Circle touching diamond edge near (5, 5)
        assertTrue(
            diamond.overlaps(ZoneBounds.CylinderY(4.0, 4.0, 2.0, 0, 64)),
            "Cylinder intersecting diamond edge must report overlap"
        )
    }

    @Test
    fun `BUG-05, BUG-10-D, OPT-04 PostgreSQL batch settlement concurrency, combined market query, and DynamicParameterRegistry readOnlyJdbc`() = runBlocking {
        val cfg = DatabaseConfig.fromTestEnv()
        assumeTrue(cfg != null, "PostgreSQL test env (SUIT_TEST_DB_URL) not configured")
        val schemaName = "suit_opt4_${UUID.randomUUID().toString().replace("-", "").take(12)}"
        val db = DatabaseHandle.connect(cfg!!.copy(schema = schemaName), runMigrations = true)
        try {
            val users = UserRepository(db)
            val bazaar = BazaarService(db)
            val owner = UUID.randomUUID()
            val buyer = UUID.randomUUID()
            users.upsertOnJoin(owner, "BatchOwner")
            users.upsertOnJoin(buyer, "BatchBuyer")
            bazaar.creditBalance(buyer, 500_000L)

            bazaar.registerItem("minecraft:diamond", "Diamond", "MINERALS", active = true)
            bazaar.registerItem("minecraft:emerald", "Emerald", "MINERALS", active = true)
            bazaar.placeBuyOrder(buyer, "minecraft:diamond", 10, 500L)
            bazaar.placeSellOrder(owner, "minecraft:diamond", 25, 600L)

            // OPT-04: Combined single-query listActiveItemsWithOrderBookSummaries matches separate queries
            val combined = bazaar.listActiveItemsWithOrderBookSummaries().associateBy { it.first.itemId }
            assertEquals(2, combined.size)
            val diaSummary = combined["minecraft:diamond"]!!.second
            assertEquals(500L, diaSummary.bestBuyPrice)
            assertEquals(600L, diaSummary.bestSellPrice)
            assertEquals(10L, diaSummary.totalBuyVolume)
            assertEquals(25L, diaSummary.totalSellVolume)
            val emSummary = combined["minecraft:emerald"]!!.second
            assertEquals(null, emSummary.bestBuyPrice)
            assertEquals(0L, emSummary.totalSellVolume)

            // OPT-04 / BUG-05 Concurrency: 12 settlements contended by 8 concurrent batch claimers
            val ids = (1..12).map { idx ->
                bazaar.createFallbackItemSettlement(
                    ownerUuid = owner,
                    itemId = "minecraft:diamond",
                    quantity = idx,
                    reason = SettlementReason.INSTANT_BUY_REMAINDER
                )
            }
            val startLatch = CountDownLatch(1)
            val workers = (1..8).map {
                async(Dispatchers.IO) {
                    startLatch.await()
                    val reserved = bazaar.reserveItemSettlementsBatch(owner, ids)
                    if (reserved.isEmpty()) return@async 0
                    val completions = reserved.map { res ->
                        // Partially deliver settlement #1 (leave 0 if qty=1 -> full), leave partial on qty>=10
                        val deliverQty = if (res.itemAmount >= 10) res.itemAmount - 3 else res.itemAmount
                        Triple(res.settlementId, res.deliveryToken, deliverQty)
                    }
                    bazaar.finishItemDeliveriesBatch(completions).sumOf { it.deliveredQuantity }
                }
            }
            startLatch.countDown()
            val totalDelivered = workers.awaitAll().sum()
            // Expected total created = 1+2+...+12 = 78; settlements 10,11,12 each leave 3 remainder = 9 remaining
            assertEquals(69, totalDelivered, "Every item must be delivered at most once across 8 racing batch claimers")
            val allSettlements = bazaar.listSettlementsForOwner(owner)
            val remainingAvailable = allSettlements.filter { it.status == SettlementStatus.AVAILABLE }
            assertEquals(9, remainingAvailable.sumOf { it.itemAmount }, "Partial remainders must be preserved as AVAILABLE child rows")
            assertEquals(78, allSettlements.sumOf { it.itemAmount }, "Total delivered + available child rows must equal original 78")

            // BUG-10-D: DynamicParameterRegistry updates with new actor UUID (ensureUserRow before lock) & readOnlyJdbc reads
            DynamicParameterRegistry.loadFromDatabase(db)
            val freshAdmin = UUID.randomUUID()
            val updated = DynamicParameterRegistry.updateParameter(
                db = db,
                paramKey = "bazaar.trade_tax_rate",
                newValue = "0.03",
                actorUuid = freshAdmin,
                reason = "BUG-10-D verification"
            )
            assertEquals("0.03", updated.paramValue)
            assertEquals(0.03, DynamicParameterRegistry.snapshot().bazaarPricing.tradeTaxRate, 1e-9)
            assertTrue(DynamicParameterRegistry.listParameters(db).any { it.paramKey == "bazaar.trade_tax_rate" && it.paramValue == "0.03" })
            assertTrue(DynamicParameterRegistry.listAuditLogs(db, limit = 5).any { it.paramKey == "bazaar.trade_tax_rate" })
        } finally {
            DynamicParameterRegistry.resetToDefaults()
            db.close()
            DriverManager.getConnection(cfg.jdbcUrl, cfg.username, cfg.password).use { conn ->
                conn.createStatement().use { it.execute("DROP SCHEMA IF EXISTS \"$schemaName\" CASCADE") }
            }
        }
    }
}
