package prd.minecraft.suit.research

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import prd.minecraft.suit.core.CoreModuleBootstrap
import prd.minecraft.suit.core.module.CapabilityRegistry
import prd.minecraft.suit.core.module.ResearchGate
import prd.minecraft.suit.core.module.SuitResearchApi
import prd.minecraft.suit.core.module.registerCapability
import prd.minecraft.suit.database.DatabaseConfig
import prd.minecraft.suit.database.DatabaseHandle
import java.sql.DriverManager
import java.time.Instant
import java.util.UUID

/**
 * Real PostgreSQL concurrency & invariant verification for `:suit-research` (`INV-RES-001`, `INV-MOD-001`).
 */
class ResearchPostgresConcurrencyIntegrationTest {

    private val schemasToDrop = mutableListOf<String>()

    private fun testDbConfig(): DatabaseConfig? {
        val cfg = DatabaseConfig.fromTestEnv() ?: return null
        val schema = "suit_res_${UUID.randomUUID().toString().replace("-", "").take(12)}"
        schemasToDrop.add(schema)
        return cfg.copy(schema = schema, maxPoolSize = 16)
    }

    @AfterEach
    fun cleanupSchemas() {
        val base = DatabaseConfig.fromTestEnv() ?: return
        if (schemasToDrop.isEmpty()) return
        DriverManager.getConnection(base.jdbcUrl, base.username, base.password).use { conn ->
            conn.createStatement().use { stmt ->
                for (schema in schemasToDrop) {
                    stmt.execute("DROP SCHEMA IF EXISTS \"$schema\" CASCADE")
                }
            }
        }
        schemasToDrop.clear()
    }

    private fun openHandle(cfg: DatabaseConfig): DatabaseHandle = DatabaseHandle.connect(
        config = cfg,
        runMigrations = true,
        migrationSpecs = listOf(CoreModuleBootstrap.MIGRATION_SPEC, ResearchModule.MIGRATION_SPEC)
    )

    @Test
    fun `INV-MOD-001 SuitResearchApi falls back to UNLOCKED when ResearchGate is absent and uses O(1) cache when registered`() {
        val emptyCaps = CapabilityRegistry()
        assertTrue(SuitResearchApi.isUnlocked("suit:tier2_rail_blueprint", emptyCaps))

        val cache = ResearchSnapshotCache()
        emptyCaps.registerCapability<ResearchGate>(cache)
        assertFalse(SuitResearchApi.isUnlocked("suit:tier2_rail_blueprint", emptyCaps))

        val now = Instant.parse("2026-12-05T00:00:00Z")
        cache.publish(
            listOf(
                ResearchNodeRecord(
                    nodeKey = "suit:tier2_rail_blueprint",
                    seasonId = "S1",
                    tier = 2,
                    status = ResearchNodeStatus.UNLOCKED,
                    requiredPoints = 1000,
                    currentPoints = 1000,
                    donationPointsApplied = 200,
                    maxDonationRatio = 0.30,
                    minUnlockAt = now,
                    unlockedAt = now,
                    createdAt = now,
                    updatedAt = now
                )
            )
        )
        assertTrue(SuitResearchApi.isUnlocked("suit:tier2_rail_blueprint", emptyCaps))
    }

    @Test
    fun `INV-RES-001 concurrent duplicate receipt donations commit once and Pacing Cap clamps strictly`() = runBlocking {
        val cfg = testDbConfig()
        assumeTrue(cfg != null, "SUIT_TEST_DB_* must be set for PostgreSQL concurrency verification")

        openHandle(cfg!!).use { handle ->
            val cache = ResearchSnapshotCache()
            val service = ResearchService(handle, cache)
            val unlockGate = Instant.parse("2026-12-10T00:00:00Z")
            val beforeGate = Instant.parse("2026-12-05T00:00:00Z")

            val created = service.createNode(
                nodeKey = "tech:tier2_plasma_core",
                seasonId = "S1",
                tier = 2,
                requiredPoints = 1_000L,
                minUnlockAt = unlockGate,
                maxDonationRatio = 0.30, // max 300 donation points
                initialStatus = ResearchNodeStatus.ACTIVE
            )
            assertTrue(created.success)

            // 1. 12 concurrent calls with the EXACT same receiptId must commit points exactly once
            val donor = UUID.randomUUID()
            val duplicateReceipt = "rcpt-${UUID.randomUUID()}"
            val dupResults = coroutineScope {
                List(12) {
                    async(Dispatchers.IO) {
                        service.applyDonationAcceleration(
                            nodeKey = "tech:tier2_plasma_core",
                            actorUuid = donor,
                            requestedPoints = 120L,
                            receiptId = duplicateReceipt,
                            cosmeticKey = "title:mothership_patron_s1",
                            cosmeticKind = CosmeticKind.TITLE,
                            nowOverride = beforeGate
                        )
                    }
                }.awaitAll()
            }
            assertTrue(dupResults.all { it.success })
            assertEquals(1, dupResults.count { !it.data!!.idempotentReplay })
            assertEquals(120L, service.getNode("tech:tier2_plasma_core")!!.donationPointsApplied)

            // 2. 10 different donors concurrently donate 100 pts each (1000 requested vs 180 remaining cap)
            val capResults = coroutineScope {
                List(10) { idx ->
                    async(Dispatchers.IO) {
                        service.applyDonationAcceleration(
                            nodeKey = "tech:tier2_plasma_core",
                            actorUuid = UUID.randomUUID(),
                            requestedPoints = 100L,
                            receiptId = "rcpt-cap-$idx-${UUID.randomUUID()}",
                            nowOverride = beforeGate
                        )
                    }
                }.awaitAll()
            }
            val totalNewDonation = capResults.filter { it.success }.sumOf { it.data!!.appliedPoints }
            assertEquals(180L, totalNewDonation)

            val afterCap = service.getNode("tech:tier2_plasma_core")!!
            assertEquals(300L, afterCap.donationPointsApplied)
            assertEquals(300L, afterCap.currentPoints)
            assertEquals(ResearchNodeStatus.ACTIVE, afterCap.status)

            // Further donations rejected once cap reached
            val overCap = service.applyDonationAcceleration(
                nodeKey = "tech:tier2_plasma_core",
                actorUuid = donor,
                requestedPoints = 10L,
                receiptId = "rcpt-over-${UUID.randomUUID()}",
                nowOverride = beforeGate
            )
            assertFalse(overCap.success)
        }
    }

    @Test
    fun `INV-RES-001 min_unlock_at blocks early unlock, unlock is monotonic, and cosmetics survive seasons`() = runBlocking {
        val cfg = testDbConfig()
        assumeTrue(cfg != null, "SUIT_TEST_DB_* must be set for PostgreSQL concurrency verification")

        openHandle(cfg!!).use { handle ->
            val cache = ResearchSnapshotCache()
            val service = ResearchService(handle, cache)
            val minUnlockAt = Instant.parse("2026-12-10T00:00:00Z")
            val early = Instant.parse("2026-12-08T00:00:00Z")
            val onTime = Instant.parse("2026-12-10T00:00:01Z")

            val donor = UUID.randomUUID()
            service.createNode(
                nodeKey = "tech:tier3_rail_array",
                seasonId = "S1",
                tier = 3,
                requiredPoints = 500L,
                minUnlockAt = minUnlockAt,
                maxDonationRatio = 0.20,
                initialStatus = ResearchNodeStatus.LOCKED
            )
            assertTrue(service.activateNode("tech:tier3_rail_array").success)

            // Grant permanent cosmetic via donation
            val donated = service.applyDonationAcceleration(
                nodeKey = "tech:tier3_rail_array",
                actorUuid = donor,
                requestedPoints = 100L,
                receiptId = "rcpt-cosmetic-1",
                cosmeticKey = "skin:exosuit_aurora_chrome",
                cosmeticKind = CosmeticKind.SKIN,
                nowOverride = early
            )
            assertTrue(donated.success)
            assertTrue(donated.data!!.cosmeticGranted)

            // Fill remaining 400 pts via in-game resources BEFORE min_unlock_at -> must stay ACTIVE (not UNLOCKED)
            val filledEarly = service.addProgress(
                nodeKey = "tech:tier3_rail_array",
                actorUuid = donor,
                sourceType = ResearchContributionSource.INGAME_RESOURCE,
                pointsDelta = 400L,
                nowOverride = early
            )
            assertTrue(filledEarly.success)
            val filledNode = filledEarly.data!!
            assertEquals(500L, filledNode.currentPoints)
            assertEquals(ResearchNodeStatus.ACTIVE, filledNode.status)
            assertNull(filledNode.unlockedAt)
            assertFalse(cache.isUnlocked("tech:tier3_rail_array"))

            // Early finalize rejected
            assertFalse(service.tryFinalizeEligibleUnlock("tech:tier3_rail_array", nowOverride = early).success)

            // Finalize once time >= min_unlock_at -> transitions to UNLOCKED and updates ResearchGate cache
            val unlocked = service.tryFinalizeEligibleUnlock("tech:tier3_rail_array", nowOverride = onTime)
            assertTrue(unlocked.success)
            val unlockedNode = unlocked.data!!
            assertEquals(ResearchNodeStatus.UNLOCKED, unlockedNode.status)
            assertNotNull(unlockedNode.unlockedAt)
            assertTrue(cache.isUnlocked("tech:tier3_rail_array"))

            // Monotonicity: cannot revert UNLOCKED back to ACTIVE
            assertFalse(service.activateNode("tech:tier3_rail_array").success)

            // New season S2 node created -> permanent account cosmetic from S1 remains intact
            service.createNode(
                nodeKey = "tech:s2_tier1_drive",
                seasonId = "S2",
                tier = 1,
                requiredPoints = 100L,
                minUnlockAt = onTime,
                initialStatus = ResearchNodeStatus.ACTIVE
            )
            val cosmetics = service.listPermanentCosmetics(donor)
            assertEquals(1, cosmetics.size)
            assertEquals("skin:exosuit_aurora_chrome", cosmetics.single().cosmeticKey)
            assertTrue(cosmetics.single().permanent)
        }
    }

    @Test
    fun `AUD-19 rejects donations on filled nodes waiting min_unlock_at, validates actor on receipt replay, and reset advances monotonic version`() = runBlocking {
        val cfg = testDbConfig()
        assumeTrue(cfg != null, "SUIT_TEST_DB_* must be set for PostgreSQL concurrency verification")

        openHandle(cfg!!).use { handle ->
            val cache = ResearchSnapshotCache()
            val service = ResearchService(handle, cache)
            val futureUnlock = Instant.parse("2099-01-01T00:00:00Z")
            val actorA = UUID.randomUUID()
            val actorB = UUID.randomUUID()

            service.createNode(
                nodeKey = "tech:filled_wait_node",
                seasonId = "S1",
                tier = 1,
                requiredPoints = 100L,
                minUnlockAt = futureUnlock,
                maxDonationRatio = 0.50,
                initialStatus = ResearchNodeStatus.ACTIVE
            )

            // Donate 40 points with actorA; actorB replaying same receiptId must be rejected!
            val firstDonate = service.applyDonationAcceleration(
                nodeKey = "tech:filled_wait_node",
                actorUuid = actorA,
                requestedPoints = 40L,
                receiptId = "rcpt-actor-bound-1",
                nowOverride = Instant.parse("2026-12-01T00:00:00Z")
            )
            assertTrue(firstDonate.success)
            val replaySameActor = service.applyDonationAcceleration(
                nodeKey = "tech:filled_wait_node",
                actorUuid = actorA,
                requestedPoints = 40L,
                receiptId = "rcpt-actor-bound-1",
                nowOverride = Instant.parse("2026-12-01T00:00:00Z")
            )
            assertTrue(replaySameActor.success && replaySameActor.data!!.idempotentReplay)
            val replayOtherActor = service.applyDonationAcceleration(
                nodeKey = "tech:filled_wait_node",
                actorUuid = actorB,
                requestedPoints = 40L,
                receiptId = "rcpt-actor-bound-1",
                nowOverride = Instant.parse("2026-12-01T00:00:00Z")
            )
            assertFalse(replayOtherActor.success, "Different actor replaying someone else's receiptId must be rejected")

            // Fill remaining 60 points via in-game resource -> node is now 100/100 ACTIVE waiting for min_unlock_at
            assertTrue(
                service.addProgress(
                    nodeKey = "tech:filled_wait_node",
                    actorUuid = actorA,
                    sourceType = ResearchContributionSource.INGAME_RESOURCE,
                    pointsDelta = 60L,
                    nowOverride = Instant.parse("2026-12-01T00:00:00Z")
                ).success
            )

            // Donation on already-filled node waiting for min_unlock_at must be rejected even though donation allowance remains
            val wastedDonation = service.applyDonationAcceleration(
                nodeKey = "tech:filled_wait_node",
                actorUuid = actorB,
                requestedPoints = 10L,
                receiptId = "rcpt-after-filled",
                nowOverride = Instant.parse("2026-12-01T00:00:00Z")
            )
            assertFalse(wastedDonation.success, "Donations on already-filled nodes waiting for min_unlock_at must be rejected")

            // ResearchSnapshotCache.reset() advances monotonic version
            val snapBefore = cache.refresh(handle)
            cache.reset()
            val snapAfterReset = cache.snapshot()
            assertTrue(snapAfterReset.version > snapBefore.version, "reset() must advance monotonic version")
        }
    }
}
