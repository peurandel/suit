package prd.minecraft.suit

import com.sun.management.ThreadMXBean
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import prd.minecraft.suit.social.CanonicalUuidPair
import prd.minecraft.suit.social.DiplomacyStatus
import prd.minecraft.suit.social.GuildMemberSnapshot
import prd.minecraft.suit.social.IffContext
import prd.minecraft.suit.social.PartyManager
import prd.minecraft.suit.social.SocialIffResolver
import prd.minecraft.suit.social.SocialSnapshot
import prd.minecraft.suit.social.SocialSnapshotCache
import prd.minecraft.suit.zone.BoundaryActionKind
import prd.minecraft.suit.zone.FlagValue
import prd.minecraft.suit.zone.TrespassPolicy
import prd.minecraft.suit.zone.ZoneBounds
import prd.minecraft.suit.zone.ZoneFlag
import prd.minecraft.suit.zone.ZoneOperationalState
import prd.minecraft.suit.zone.ZonePolicyEvaluator
import prd.minecraft.suit.zone.ZoneRecord
import prd.minecraft.suit.zone.ZoneSnapshot
import prd.minecraft.suit.zone.ZoneSnapshotCache
import prd.minecraft.suit.zone.ZoneType
import java.lang.management.ManagementFactory
import java.time.Instant
import java.util.UUID

/**
 * Headless pure-engine micro-benchmarks (`ADR-020` M2) verifying 20 TPS headroom and low heap allocation
 * for [SocialIffResolver] and [ZonePolicyEvaluator] without requiring a live server or players.
 */
class EngineMicroBenchmarkTest {
    private val logger = LoggerFactory.getLogger(EngineMicroBenchmarkTest::class.java)

    private fun currentThreadAllocatedBytes(): Long {
        val bean = ManagementFactory.getThreadMXBean()
        return if (bean is ThreadMXBean && bean.isThreadAllocatedMemorySupported && bean.isThreadAllocatedMemoryEnabled) {
            bean.getCurrentThreadAllocatedBytes()
        } else {
            -1L
        }
    }

    @Test
    fun `ADR-020 M2 SocialIffResolver O(1) hot-path benchmark sustains 20 TPS headroom with near-zero allocation`() {
        val partyManager = PartyManager()
        val socialCache = SocialSnapshotCache()
        val now = Instant.now()
        val future = now.plusSeconds(3600)

        val guilds = List(20) { UUID.randomUUID() }
        val players = List(200) { UUID.randomUUID() }
        val members = HashMap<UUID, GuildMemberSnapshot>(200)
        val roleId = UUID.randomUUID()
        players.forEachIndexed { idx, uuid ->
            members[uuid] = GuildMemberSnapshot(
                userUuid = uuid,
                guildId = guilds[idx % guilds.size],
                roleId = roleId,
                permissionsMask = 0L,
                isLeader = idx < guilds.size
            )
        }
        val diplomacy = HashMap<CanonicalUuidPair, DiplomacyStatus>()
        for (i in 0 until guilds.size step 2) {
            diplomacy[CanonicalUuidPair.of(guilds[i], guilds[i + 1])] =
                if (i % 4 == 0) DiplomacyStatus.ALLY else DiplomacyStatus.WAR
        }
        val mercs = players.take(40).associateWith { mapOf(guilds[0] to future, guilds[1] to future) }

        socialCache.publish(
            SocialSnapshot(
                guildMemberByUser = members,
                diplomacyByPair = diplomacy,
                mercenaryExpiresByUser = mercs
            )
        )

        val resolver = SocialIffResolver(partyManager, socialCache)

        // Warmup JIT
        repeat(20_000) { i ->
            resolver.resolve(players[i % 200], players[(i * 7 + 3) % 200], IffContext.COMBAT_DAMAGE, now)
        }

        val iterations = 100_000
        val allocBefore = currentThreadAllocatedBytes()
        val startNs = System.nanoTime()
        var friendlyCount = 0
        for (i in 0 until iterations) {
            val res = resolver.resolve(players[i % 200], players[(i * 7 + 3) % 200], IffContext.COMBAT_DAMAGE, now)
            if (res.friendlyFireBlocked) friendlyCount++
        }
        val elapsedNs = System.nanoTime() - startNs
        val allocAfter = currentThreadAllocatedBytes()

        val nsPerOp = elapsedNs.toDouble() / iterations
        val bytesPerOp = if (allocBefore >= 0L && allocAfter >= allocBefore) {
            (allocAfter - allocBefore).toDouble() / iterations
        } else {
            -1.0
        }
        logger.info(
            "M2 Benchmark SocialIffResolver: {} ops in {} ms ({} ns/op, {} B/op, friendly={})",
            iterations,
            "%.2f".format(elapsedNs / 1_000_000.0),
            "%.1f".format(nsPerOp),
            "%.1f".format(bytesPerOp),
            friendlyCount
        )

        assertTrue(friendlyCount > 0)
        // Even on slow shared CI CPUs, 100k O(1) IFF resolutions must stay well under 1.5s (<15 us/op; typical <200 ns/op)
        assertTrue(nsPerOp < 15_000.0, "SocialIffResolver regressed beyond 15 us/op: $nsPerOp ns/op")
        if (bytesPerOp >= 0.0) {
            assertTrue(bytesPerOp < 256.0, "SocialIffResolver hot-path heap allocation regressed: $bytesPerOp B/op")
        }
    }

    @Test
    fun `ADR-020 M2 ZonePolicyEvaluator spatial chunk-index benchmark sustains 20 TPS headroom`() {
        val partyManager = PartyManager()
        val socialCache = SocialSnapshotCache()
        val iff = SocialIffResolver(partyManager, socialCache)
        val zoneCache = ZoneSnapshotCache()
        val now = Instant.now()
        val dim = "minecraft:overworld"

        val zones = ArrayList<ZoneRecord>(64)
        val flags = HashMap<UUID, Map<ZoneFlag, FlagValue>>(64)
        for (i in 0 until 64) {
            val gx = (i % 8) * 64
            val gz = (i / 8) * 64
            val zoneId = UUID.randomUUID()
            zones += ZoneRecord(
                zoneId = zoneId,
                zoneKey = "bench_zone_$i",
                displayName = "Bench $i",
                zoneType = ZoneType.GUILD_OUTPOST,
                subzoneRole = null,
                parentZoneId = null,
                ownerGuildId = UUID.randomUUID(),
                ownerUserUuid = null,
                dimensionId = dim,
                bounds = ZoneBounds.Aabb3D(gx, 0, gz, gx + 48, 256, gz + 48),
                priority = 30,
                operationalState = ZoneOperationalState.SAFE_HARBOR,
                stateReason = null,
                stateExpiresAt = null,
                trespassPolicy = TrespassPolicy.MARK_TRESPASSER,
                trespassGraceSeconds = 10,
                evictionPoint = null
            )
            flags[zoneId] = mapOf(
                ZoneFlag.BLOCK_BREAK to FlagValue.DENY,
                ZoneFlag.PVP_DAMAGE to FlagValue.DENY,
                ZoneFlag.PISTON_CROSS_BOUNDARY to FlagValue.DENY
            )
        }
        zoneCache.publish(
            ZoneSnapshot.buildFromRecords(
                zones = zones,
                flagsByZone = flags
            )
        )

        val evaluator = ZonePolicyEvaluator(zoneCache, iff)
        val actor = UUID.randomUUID()
        val target = UUID.randomUUID()

        // Warmup JIT
        repeat(10_000) { i ->
            val x = (i * 13) % 512
            val z = (i * 29) % 512
            evaluator.evaluateBlockBreak(actor, dim, x, 64, z, now = now)
            evaluator.evaluateBoundaryCross(dim, x - 2.0, 64.0, z.toDouble(), x + 2.0, 64.0, z.toDouble(), BoundaryActionKind.PISTON, now)
        }

        val iterations = 50_000
        val startNs = System.nanoTime()
        var denied = 0
        for (i in 0 until iterations) {
            val x = (i * 13) % 512
            val z = (i * 29) % 512
            if (!evaluator.evaluateBlockBreak(actor, dim, x, 64, z, now = now).allowed) denied++
            if (!evaluator.evaluateEntityDamage(actor, target, dim, x.toDouble(), 64.0, z.toDouble(), dim, x.toDouble(), 64.0, z.toDouble(), isVictimPlayer = true, isVictimNonHostile = false, now = now).allowed) denied++
            if (!evaluator.evaluateBoundaryCross(dim, x - 2.0, 64.0, z.toDouble(), x + 2.0, 64.0, z.toDouble(), BoundaryActionKind.PISTON, now).allowed) denied++
        }
        val elapsedNs = System.nanoTime() - startNs
        val totalOps = iterations * 3
        val nsPerOp = elapsedNs.toDouble() / totalOps

        logger.info(
            "M2 Benchmark ZonePolicyEvaluator: {} ops across 64 zones in {} ms ({} ns/op, denied={})",
            totalOps,
            "%.2f".format(elapsedNs / 1_000_000.0),
            "%.1f".format(nsPerOp),
            denied
        )

        assertTrue(denied > 0)
        // 150k spatial lookups must remain well below 25 us/op even on busy CI nodes (typical <1 us/op)
        assertTrue(nsPerOp < 25_000.0, "ZonePolicyEvaluator regressed beyond 25 us/op: $nsPerOp ns/op")
    }

    @Test
    fun `ADR-020 M3 VirtualProjectile 500-shot swept raycast benchmark stays well below 50ms server tick budget`() {
        val registry = prd.minecraft.suit.combat.CombatDefinitionRegistry()
        val ammo = registry.ammo("pulse_cell_std")!!
        val weapon = registry.weapon("pulse_carbine_mk1")!!
        val shooter = UUID.randomUUID()
        val targets = List(20) { i ->
            prd.minecraft.suit.combat.VirtualProjectileEngine.TargetEntity(
                entityId = UUID.randomUUID(),
                isPlayer = true,
                isNonHostile = false,
                box = prd.minecraft.suit.combat.AabbBox(10.0 + i * 2.0, 0.0, -0.4, 10.6 + i * 2.0, 1.8, 0.4)
            )
        }
        val blocks = listOf(
            prd.minecraft.suit.combat.VirtualProjectileEngine.BlockObstacle(5, 1, 0, prd.minecraft.suit.combat.MaterialClass.GLASS_OR_FOLIAGE)
        )
        val baseProj = prd.minecraft.suit.combat.VirtualProjectileEngine.VirtualProjectile(
            projectileId = UUID.randomUUID(),
            shooterUuid = shooter,
            dimensionId = "minecraft:overworld",
            weaponKey = weapon.weaponKey,
            ammo = ammo,
            falloff = weapon.falloff,
            origin = prd.minecraft.suit.combat.Vec3d(0.0, 1.2, 0.0),
            position = prd.minecraft.suit.combat.Vec3d(0.0, 1.2, 0.0),
            velocity = prd.minecraft.suit.combat.Vec3d(4.2, 0.0, 0.0)
        )

        // Warmup
        repeat(2_000) {
            prd.minecraft.suit.combat.VirtualProjectileEngine.simulateStep(baseProj, targets, blocks)
        }

        val shots = 500
        val startNs = System.nanoTime()
        var hits = 0
        repeat(shots) {
            var cur = baseProj
            var ticks = 0
            while (cur.active && ticks < 10) {
                val trace = prd.minecraft.suit.combat.VirtualProjectileEngine.simulateStep(cur, targets, blocks)
                hits += trace.entityImpacts.size
                cur = trace.nextProjectile
                ticks++
            }
        }
        val elapsedMs = (System.nanoTime() - startNs) / 1_000_000.0
        logger.info("M3 Benchmark VirtualProjectileEngine: {} full multi-tick shots in {} ms (hits={})", shots, "%.2f".format(elapsedMs), hits)

        assertEquals(shots, hits)
        val strictBench = System.getProperty("suit.bench.strict")?.toBooleanStrictOrNull() == true
        val maxMs = if (strictBench) 50.0 else 250.0
        assertTrue(
            elapsedMs < maxMs,
            "500 VirtualProjectile simulations exceeded ${maxMs}ms budget (strict=$strictBench): $elapsedMs ms"
        )
    }

    @Test
    fun `M5-3 Zanzibar SuitAuthzEngine check completes 100k lock-free checks under 150ms strict (500ms default)`() {
        val registry = prd.minecraft.suit.core.authz.ZanzibarNamespaceRegistry().apply {
            register {
                namespace("guild_role") { relation("assignee") { set(thisUserset()) } }
                namespace("guild") {
                    relation("leader") { set(thisUserset()) }
                    relation("zone_build") { set(union(thisUserset(), computed("leader"))) }
                }
                namespace("zone") {
                    relation("parent") { set(thisUserset()) }
                    relation("banned") { set(union(thisUserset(), tupleToUserset("parent", "banned"))) }
                    relation("allow_build") { set(union(thisUserset(), tupleToUserset("parent", "allow_build"))) }
                    relation("effective_build") { set(exclusion(computed("allow_build"), computed("banned"))) }
                }
            }
        }
        val guildId = UUID.randomUUID().toString()
        val roleId = UUID.randomUUID().toString()
        val zoneId = UUID.randomUUID().toString()
        val user = UUID.randomUUID()
        val snap = prd.minecraft.suit.core.authz.ZanzibarSnapshot(
            prd.minecraft.suit.core.authz.Zookie(1L),
            listOf(
                prd.minecraft.suit.core.authz.AuthzTuple("guild_role", roleId, "assignee", "user", user.toString()),
                prd.minecraft.suit.core.authz.AuthzTuple("guild", guildId, "zone_build", "guild_role", roleId, "assignee"),
                prd.minecraft.suit.core.authz.AuthzTuple("zone", zoneId, "allow_build", "guild_role", roleId, "assignee")
            )
        )
        val subj = prd.minecraft.suit.core.authz.AuthzSubject.user(user)
        val now = java.time.Instant.now()
        repeat(5_000) {
            snap.check(subj, "zone", zoneId, "effective_build", registry, now)
        }
        val iterations = 100_000
        val startNs = System.nanoTime()
        var ok = 0
        repeat(iterations) {
            if (snap.check(subj, "zone", zoneId, "effective_build", registry, now)) ok++
        }
        val elapsedMs = (System.nanoTime() - startNs) / 1_000_000.0
        logger.info("M5-3 Benchmark Zanzibar check: {} checks in {} ms", iterations, "%.2f".format(elapsedMs))
        assertEquals(iterations, ok)
        val maxMs = if (System.getProperty("suit.bench.strict")?.toBooleanStrictOrNull() == true) 150.0 else 500.0
        assertTrue(elapsedMs < maxMs, "Zanzibar 100k checks exceeded ${maxMs}ms: $elapsedMs ms")
    }
}
