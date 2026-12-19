package prd.minecraft.suit

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import prd.minecraft.suit.bazaar.BazaarService
import prd.minecraft.suit.bazaar.EconomyModule
import prd.minecraft.suit.bazaar.EconomyModuleBootstrap
import prd.minecraft.suit.combat.CombatModuleBootstrap
import prd.minecraft.suit.config.DynamicParameterRegistry
import prd.minecraft.suit.core.CoreModuleBootstrap
import prd.minecraft.suit.core.SuitBootstrapOutcome
import prd.minecraft.suit.core.SuitCoreRuntime
import prd.minecraft.suit.core.combat.CombatTagTracker
import prd.minecraft.suit.core.economy.SuitEconomyApi
import prd.minecraft.suit.core.event.SuitEventBus
import prd.minecraft.suit.core.module.CapabilityRegistry
import prd.minecraft.suit.core.module.ModuleLifecycleState
import prd.minecraft.suit.core.module.ModuleTier
import prd.minecraft.suit.core.module.SuitModuleBootstrap
import prd.minecraft.suit.core.module.SuitModuleContext
import prd.minecraft.suit.core.module.SuitModuleRegistry
import prd.minecraft.suit.core.module.getCapabilities
import prd.minecraft.suit.core.module.getCapability
import prd.minecraft.suit.core.permission.SuitPermissionApi
import prd.minecraft.suit.core.persistence.StaleDeliveryAuditor
import prd.minecraft.suit.core.registry.SuitContentRegistry
import prd.minecraft.suit.database.DatabaseConfig
import prd.minecraft.suit.database.DatabaseHandle
import prd.minecraft.suit.database.LegacyFlywayMigrationBridge
import prd.minecraft.suit.database.UserRepository
import prd.minecraft.suit.exosuit.ExosuitModule
import prd.minecraft.suit.exosuit.ExosuitModuleBootstrap
import prd.minecraft.suit.exosuit.SuitArmoryService
import prd.minecraft.suit.exosuit.SuitPartRegistry
import prd.minecraft.suit.exosuit.SuitService
import prd.minecraft.suit.guildships.GuildShipsModule
import prd.minecraft.suit.guildships.GuildShipsModuleBootstrap
import prd.minecraft.suit.mothership.MothershipModule
import prd.minecraft.suit.mothership.MothershipModuleBootstrap
import prd.minecraft.suit.newsquest.NewsQuestModule
import prd.minecraft.suit.newsquest.NewsQuestModuleBootstrap
import prd.minecraft.suit.discord.DiscordModuleBootstrap
import prd.minecraft.suit.ops.OpsModuleBootstrap
import prd.minecraft.suit.planets.PlanetsModuleBootstrap
import prd.minecraft.suit.research.ResearchModule
import prd.minecraft.suit.research.ResearchModuleBootstrap
import prd.minecraft.suit.social.SocialModule
import prd.minecraft.suit.social.SocialModuleBootstrap
import prd.minecraft.suit.storage.StorageModule
import prd.minecraft.suit.storage.StorageModuleBootstrap
import prd.minecraft.suit.vessel.VesselCoreBootstrap
import prd.minecraft.suit.vessel.VesselCoreModule
import prd.minecraft.suit.zone.ZoneModuleBootstrap
import prd.minecraft.suit.zone.ZoneProtectionModule
import prd.minecraft.suit.zone.ZoneSuitEnforcementHook
import java.sql.Connection
import java.sql.DriverManager
import java.util.UUID
import prd.minecraft.suit.bazaar.creditBalance
import prd.minecraft.suit.bazaar.listActiveOrdersForOwner
import prd.minecraft.suit.bazaar.placeBuyOrder
import prd.minecraft.suit.bazaar.registerItem

/**
 * End-to-end modular JAR architecture invariant verification (`ADR-017`, `ADR-024`, `INV-MOD-001 ~ 003`):
 * - `INV-MOD-001`: Optional JAR subset isolation & capability/event decoupling without ClassNotFound/NPE.
 * - `INV-MOD-002`: Per-module independent Flyway history tables (`flyway_history_<module>`), incremental
 *   module addition on an existing schema, and zero-data-loss upgrade from legacy single-history V8.4 DB.
 * - `INV-MOD-003`: Topological DAG cycle/missing-dependency rejection, fail-closed PROD per-module preload
 *   abort, and cross-module `users FOR NO KEY UPDATE` deadlock-free concurrency.
 */
class ModularJarArchitectureIntegrationTest {

    private val schemasToDrop = mutableListOf<String>()

    private fun testDbBaseConfig(): DatabaseConfig? =
        DatabaseConfig.fromTestEnv()?.copy(maxPoolSize = 8)

    private fun newIsolatedSchema(prefix: String): String {
        val s = "${prefix}_${UUID.randomUUID().toString().replace("-", "").take(12)}"
        schemasToDrop.add(s)
        return s
    }

    @AfterEach
    fun tearDownSchemas() {
        DynamicParameterRegistry.resetToDefaults()
        SuitPartRegistry.resetToDefaults()
        CombatTagTracker.clearAll()
        val cfg = testDbBaseConfig() ?: return
        if (schemasToDrop.isEmpty()) return
        DriverManager.getConnection(cfg.jdbcUrl, cfg.username, cfg.password).use { conn ->
            conn.createStatement().use { stmt ->
                for (schema in schemasToDrop) {
                    stmt.execute("DROP SCHEMA IF EXISTS \"$schema\" CASCADE")
                }
            }
        }
        schemasToDrop.clear()
    }

    private fun createIsolatedContext(): Pair<SuitModuleRegistry, SuitModuleContext> {
        val reg = SuitModuleRegistry()
        val caps = CapabilityRegistry()
        val content = SuitContentRegistry()
        val events = SuitEventBus { SuitCoreRuntime.ioScope }
        val ctx = object : SuitModuleContext {
            override val registry: SuitModuleRegistry = reg
            override val capabilities: CapabilityRegistry = caps
            override val events: SuitEventBus = events
            override val content: SuitContentRegistry = content
        }
        return reg to ctx
    }

    private fun tableExists(cfg: DatabaseConfig, schema: String, tableName: String): Boolean {
        DriverManager.getConnection(cfg.jdbcUrl, cfg.username, cfg.password).use { conn ->
            conn.prepareStatement(
                "SELECT 1 FROM information_schema.tables WHERE table_schema = ? AND table_name = ? LIMIT 1"
            ).use { stmt ->
                stmt.setString(1, schema)
                stmt.setString(2, tableName)
                stmt.executeQuery().use { return it.next() }
            }
        }
    }

    private fun full15ModuleBootstraps(): List<SuitModuleBootstrap> = SuitModuleRegistry().registerAll(
        listOf(
            PlanetsModuleBootstrap(),
            GuildShipsModuleBootstrap(),
            ExosuitModuleBootstrap(),
            ResearchModuleBootstrap(),
            MothershipModuleBootstrap(),
            NewsQuestModuleBootstrap(),
            OpsModuleBootstrap(),
            DiscordModuleBootstrap(),
            StorageModuleBootstrap(),
            EconomyModuleBootstrap(),
            CombatModuleBootstrap(),
            VesselCoreBootstrap(),
            ZoneModuleBootstrap(),
            SocialModuleBootstrap(),
            CoreModuleBootstrap()
        )
    )

    private fun full15MigrationSpecs() = full15ModuleBootstraps().mapNotNull { it.migrationSpec }

    @Test
    fun `INV-MOD-001 optional subset boot isolates missing feature modules and full 15-module stack wires all SPI hooks`() {
        // 1. Subset [suit-core, suit-social, suit-zone] boots cleanly WITHOUT suit-exosuit, suit-economy, or suit-planets.
        val (zoneReg, zoneCtx) = createIsolatedContext()
        val zoneSubset = listOf(CoreModuleBootstrap(), SocialModuleBootstrap(), ZoneModuleBootstrap())
        val sortedZone = zoneReg.registerAll(zoneSubset)
        assertEquals(listOf("suit-core", "suit-social", "suit-zone"), sortedZone.map { it.moduleId })

        // Verify optional ZoneSuitEnforcementHook is absent (no exosuit loaded), while permission SPI is bound.
        SocialModuleBootstrap().onInitialize(zoneCtx)
        ZoneModuleBootstrap().onInitialize(zoneCtx)
        assertNull(zoneCtx.capabilities.getCapability<ZoneSuitEnforcementHook>())
        assertNotNull(zoneCtx.capabilities.getCapability<SuitPermissionApi>())

        // Core CombatTagTracker operates independently of suit-exosuit.
        val fighter = UUID.randomUUID()
        CombatTagTracker.recordCombatActivity(fighter, 10_000L)
        assertEquals(10_000L, CombatTagTracker.lastCombatActivityMsOrNull(fighter))

        // 2. Subset [suit-core, suit-economy] boots cleanly WITHOUT suit-exosuit, suit-social, or suit-zone.
        val (econReg, econCtx) = createIsolatedContext()
        val econSubset = listOf(CoreModuleBootstrap(), EconomyModuleBootstrap())
        val sortedEcon = econReg.registerAll(econSubset)
        assertEquals(listOf("suit-core", "suit-economy"), sortedEcon.map { it.moduleId })
        EconomyModuleBootstrap().onInitialize(econCtx)
        val econAuditors = econCtx.capabilities.getCapabilities<StaleDeliveryAuditor>()
        assertEquals(listOf("bazaar-settlement", "auction-delivery"), econAuditors.map { it.domainName })
        assertNull(econCtx.capabilities.getCapability<SuitPermissionApi>())

        // 3. Full 15-module stack sorts cleanly and wires all core/service/feature SPI capabilities (AUD-45, ADR-024).
        val (_, fullCtx) = createIsolatedContext()
        val sortedFull = full15ModuleBootstraps()
        assertEquals(15, sortedFull.size)
        assertEquals(15, sortedFull.mapNotNull { it.migrationSpec }.size)
        SocialModuleBootstrap().onInitialize(fullCtx)
        ZoneModuleBootstrap().onInitialize(fullCtx)
        EconomyModuleBootstrap().onInitialize(fullCtx)
        StorageModuleBootstrap().onInitialize(fullCtx)
        MothershipModuleBootstrap().onInitialize(fullCtx)
        ResearchModuleBootstrap().onInitialize(fullCtx)
        PlanetsModuleBootstrap().onInitialize(fullCtx)
        assertNotNull(fullCtx.capabilities.getCapability<SuitPermissionApi>())
        assertNotNull(fullCtx.capabilities.getCapability<prd.minecraft.suit.core.persistence.PlanetarySecurityPolicyPort>())
        assertNotNull(fullCtx.capabilities.getCapability<prd.minecraft.suit.core.persistence.CouncilDecreeExecutionPort>())
        assertNotNull(fullCtx.capabilities.getCapability<prd.minecraft.suit.core.persistence.CouncilOpsReviewPort>())
        assertNotNull(fullCtx.capabilities.getCapability<prd.minecraft.suit.core.persistence.GuildMembershipHistoryPort>())
        assertNotNull(fullCtx.capabilities.getCapability<prd.minecraft.suit.core.persistence.CataclysmOpsPort>())
        val fullAuditors = fullCtx.capabilities.getCapabilities<StaleDeliveryAuditor>()
        assertTrue(fullAuditors.any { it.domainName == "bazaar-settlement" })
        assertTrue(fullAuditors.any { it.domainName == "storage-delivery" })
    }

    @Test
    fun `INV-MOD-002 per-module independent Flyway history tables support subset init and incremental module addition`() = runBlocking {
        val base = testDbBaseConfig()
        assumeTrue(base != null, "SUIT_TEST_DB_* must be set for PostgreSQL integration verification")
        val schema = newIsolatedSchema("suit_mod_sub")
        val cfg = base!!.copy(schema = schema)

        // Phase A: Install ONLY [suit-core, suit-social, suit-zone] on a fresh schema.
        val phaseASpecs = listOf(
            CoreModuleBootstrap.MIGRATION_SPEC,
            SocialModule.MIGRATION_SPEC,
            ZoneProtectionModule.MIGRATION_SPEC
        )
        DatabaseHandle.connect(cfg, runMigrations = true, migrationSpecs = phaseASpecs).use { handle ->
            assertTrue(tableExists(cfg, schema, "flyway_history_core"))
            assertTrue(tableExists(cfg, schema, "flyway_history_social"))
            assertTrue(tableExists(cfg, schema, "flyway_history_zone"))
            assertFalse(tableExists(cfg, schema, "flyway_history_economy"))
            assertFalse(tableExists(cfg, schema, "flyway_history_exosuit"))
            assertFalse(tableExists(cfg, schema, "bazaar_orders"))
            assertFalse(tableExists(cfg, schema, "suits"))

            // Core user & dynamic parameters work cleanly without economy/exosuit tables.
            val userId = UUID.randomUUID()
            UserRepository(handle).upsertOnJoin(userId, "SubsetPlayer")
            val snap = DynamicParameterRegistry.loadFromDatabase(handle)
            assertTrue(snap.doubleOr("mothership.safezone.radius", -1.0) > 0.0)
        }

        // Phase B: Later drop in `suit-economy.jar` + `suit-exosuit.jar` on the SAME existing schema!
        val phaseBSpecs = phaseASpecs + listOf(
            EconomyModule.MIGRATION_SPEC,
            ExosuitModule.MIGRATION_SPEC
        )
        DatabaseHandle.connect(cfg, runMigrations = true, migrationSpecs = phaseBSpecs).use { handle ->
            assertTrue(tableExists(cfg, schema, "flyway_history_economy"))
            assertTrue(tableExists(cfg, schema, "flyway_history_exosuit"))
            assertTrue(tableExists(cfg, schema, "bazaar_orders"))
            assertTrue(tableExists(cfg, schema, "suits"))
            assertTrue(tableExists(cfg, schema, "armory_deliveries"))

            // Verify both newly added modules execute live queries cleanly.
            val player = UUID.randomUUID()
            val users = UserRepository(handle)
            users.upsertOnJoin(player, "AddedModulesPlayer")
            val bazaar = BazaarService(handle)
            bazaar.creditBalance(player, 200_000L)
            assertEquals(200_000L, requireNotNull(users.findByUuid(player)).balance)
            val partLoad = SuitPartRegistry.loadFromDatabaseOrFallback(handle)
            assertTrue(partLoad.snapshot.allActive().isNotEmpty())
        }

        // Phase C: Drop in the remaining 10 modules on the SAME existing schema -> all 15 history tables exist!
        val all15Specs = full15MigrationSpecs()
        DatabaseHandle.connect(cfg, runMigrations = true, migrationSpecs = all15Specs).use { _ ->
            for (spec in all15Specs) {
                assertTrue(
                    tableExists(cfg, schema, spec.historyTable),
                    "Incremental addition must create ${spec.historyTable}"
                )
            }
        }
    }

    @Test
    fun `INV-MOD-002 LegacyFlywayMigrationBridge upgrades legacy V8_4 single-history DB without data loss and fails closed if incomplete`() = runBlocking {
        val base = testDbBaseConfig()
        assumeTrue(base != null, "SUIT_TEST_DB_* must be set for PostgreSQL integration verification")

        // 1. Fail-closed check: legacy flyway_schema_history exists at version 7 (missing 8.4) -> MUST abort!
        val incompleteSchema = newIsolatedSchema("suit_leg_bad")
        DriverManager.getConnection(base!!.jdbcUrl, base.username, base.password).use { conn ->
            conn.createStatement().use { stmt ->
                stmt.execute("CREATE SCHEMA \"$incompleteSchema\"")
                stmt.execute(
                    """
                    CREATE TABLE "$incompleteSchema"."${LegacyFlywayMigrationBridge.LEGACY_HISTORY_TABLE}" (
                        installed_rank INT PRIMARY KEY,
                        version VARCHAR(50),
                        description VARCHAR(200) NOT NULL,
                        type VARCHAR(20) NOT NULL,
                        script VARCHAR(1000) NOT NULL,
                        checksum INT,
                        installed_by VARCHAR(100) NOT NULL,
                        installed_on TIMESTAMP NOT NULL DEFAULT NOW(),
                        execution_time INT NOT NULL,
                        success BOOLEAN NOT NULL
                    )
                    """.trimIndent()
                )
                stmt.execute(
                    """
                    INSERT INTO "$incompleteSchema"."${LegacyFlywayMigrationBridge.LEGACY_HISTORY_TABLE}"
                    (installed_rank, version, description, type, script, installed_by, execution_time, success)
                    VALUES (1, '7', 'legacy v7', 'SQL', 'V7__legacy.sql', 'suit', 10, TRUE)
                    """.trimIndent()
                )
            }
        }
        val badCfg = base.copy(schema = incompleteSchema)
        val allSpecs = full15MigrationSpecs()
        val ex = assertThrows(IllegalStateException::class.java) {
            DatabaseHandle.connect(badCfg, runMigrations = true, migrationSpecs = allSpecs).close()
        }
        assertTrue(ex.message!!.contains("8.4"), "Fail-closed error must report missing legacy 8.4: ${ex.message}")

        // 2. Successful zero-data-loss upgrade from a complete V8.4 schema!
        val upgradeSchema = newIsolatedSchema("suit_leg_ok")
        val upCfg = base.copy(schema = upgradeSchema)
        val livePlayer = UUID.randomUUID()
        val liveItem = "minecraft:iron_ingot"
        val liveOrderId: Long

        DatabaseHandle.connect(upCfg, runMigrations = true, migrationSpecs = allSpecs).use { seedHandle ->
            UserRepository(seedHandle).upsertOnJoin(livePlayer, "LegacyCommander")
            val bazaar = BazaarService(seedHandle)
            bazaar.registerItem(liveItem, "Iron Ingot", "METALS")
            bazaar.creditBalance(livePlayer, 500_000L)
            val order = requireNotNull(bazaar.placeBuyOrder(livePlayer, liveItem, quantity = 10, unitPrice = 100L))
            liveOrderId = order.id
        }

        // Simulate legacy pre-Phase-3M state: drop per-module history tables, install flyway_schema_history with 8.4!
        DriverManager.getConnection(base.jdbcUrl, base.username, base.password).use { conn ->
            conn.createStatement().use { stmt ->
                for (spec in allSpecs) {
                    stmt.execute("DROP TABLE \"$upgradeSchema\".\"${spec.historyTable}\"")
                }
                stmt.execute(
                    """
                    CREATE TABLE "$upgradeSchema"."${LegacyFlywayMigrationBridge.LEGACY_HISTORY_TABLE}" (
                        installed_rank INT PRIMARY KEY,
                        version VARCHAR(50),
                        description VARCHAR(200) NOT NULL,
                        type VARCHAR(20) NOT NULL,
                        script VARCHAR(1000) NOT NULL,
                        checksum INT,
                        installed_by VARCHAR(100) NOT NULL,
                        installed_on TIMESTAMP NOT NULL DEFAULT NOW(),
                        execution_time INT NOT NULL,
                        success BOOLEAN NOT NULL
                    )
                    """.trimIndent()
                )
                stmt.execute(
                    """
                    INSERT INTO "$upgradeSchema"."${LegacyFlywayMigrationBridge.LEGACY_HISTORY_TABLE}"
                    (installed_rank, version, description, type, script, installed_by, execution_time, success)
                    VALUES (1, '8.4', 'bazaar indexes and shield param seed', 'SQL', 'V8_4__bazaar_indexes_and_shield_param_seed.sql', 'suit', 12, TRUE)
                    """.trimIndent()
                )
            }
        }

        // Now boot with new modular DatabaseHandle.connect -> LegacyFlywayMigrationBridge baselines all 5 history tables!
        DatabaseHandle.connect(upCfg, runMigrations = true, migrationSpecs = allSpecs).use { upgraded ->
            for (spec in allSpecs) {
                assertTrue(
                    tableExists(base, upgradeSchema, spec.historyTable),
                    "Legacy bridge must create ${spec.historyTable}"
                )
            }
            // Verify 100% of live data was preserved untouched!
            assertEquals(499_000L, requireNotNull(UserRepository(upgraded).findByUuid(livePlayer)).balance)
            val activeOrders = BazaarService(upgraded).listActiveOrdersForOwner(livePlayer)
            assertEquals(1, activeOrders.size)
            assertEquals(liveOrderId, activeOrders.first().id)

            // Re-connecting a second time must be a complete idempotent no-op.
            DatabaseHandle.connect(upCfg, runMigrations = true, migrationSpecs = allSpecs).use { secondBoot ->
                assertEquals(499_000L, requireNotNull(UserRepository(secondBoot).findByUuid(livePlayer)).balance)
            }
        }
    }

    @Test
    fun `INV-MOD-003 topological sort rejects cycles and missing deps, and PROD preload failure fails closed`() = runBlocking {
        // 1. Cycle rejection
        val cycleA = object : SuitModuleBootstrap {
            override val moduleId = "cycle-a"
            override val tier = ModuleTier.SERVICE
            override val requiredModules = listOf("cycle-b")
        }
        val cycleB = object : SuitModuleBootstrap {
            override val moduleId = "cycle-b"
            override val tier = ModuleTier.SERVICE
            override val requiredModules = listOf("cycle-a")
        }
        assertThrows(IllegalStateException::class.java) {
            SuitModuleRegistry().registerAll(listOf(cycleA, cycleB))
        }

        // 2. Missing required dependency rejection
        val orphan = object : SuitModuleBootstrap {
            override val moduleId = "orphan-feature"
            override val tier = ModuleTier.FEATURE
            override val requiredModules = listOf("non-existent-module")
        }
        val missingEx = assertThrows(IllegalArgumentException::class.java) {
            SuitModuleRegistry().registerAll(listOf(orphan))
        }
        assertTrue(missingEx.message!!.contains("non-existent-module"))

        // 3. PROD fail-closed per-module preload abort (e.g., suit-zone preload throws -> DB handle NOT published)
        val base = testDbBaseConfig()
        assumeTrue(base != null, "SUIT_TEST_DB_* must be set for PostgreSQL integration verification")
        val schema = newIsolatedSchema("suit_mod_fc")
        val cfg = base!!.copy(schema = schema)

        val failingCriticalModule = object : SuitModuleBootstrap {
            override val moduleId = "suit-zone-sim"
            override val tier = ModuleTier.SERVICE
            override val requiredModules = emptyList<String>()
            override val failClosedInProdOnPreloadFailure = true
            override suspend fun onPreloadDatabase(handle: DatabaseHandle, prodMode: Boolean) {
                throw IllegalStateException("Simulated zone cache preload corruption")
            }
        }
        var published = false
        val outcome = SuitCoreRuntime.executeDatabaseBootstrap(
            prodMode = true,
            modules = listOf(CoreModuleBootstrap(), failingCriticalModule),
            openHandle = {
                DatabaseHandle.connect(
                    cfg,
                    runMigrations = true,
                    migrationSpecs = listOf(CoreModuleBootstrap.MIGRATION_SPEC)
                ) to cfg
            },
            publishHandle = { _, _ -> published = true }
        )
        assertTrue(outcome is SuitBootstrapOutcome.Failed, "Fail-closed module preload error must return Failed in PROD")
        assertFalse(published, "DatabaseHandle must NOT be published when a fail-closed module preload fails in PROD")
        assertEquals(ModuleLifecycleState.FAILED, SuitCoreRuntime.registry.stateOf("suit-zone-sim"))
    }

    @Test
    fun `INV-MOD-003 INV-CNC-002 cross-module concurrent economy debits via SuitEconomyApi and BazaarService preserve balance with zero deadlocks`() = runBlocking {
        val base = testDbBaseConfig()
        assumeTrue(base != null, "SUIT_TEST_DB_* must be set for PostgreSQL integration verification")
        val schema = newIsolatedSchema("suit_mod_cnc")
        val cfg = base!!.copy(schema = schema)

        val allSpecs = listOf(
            CoreModuleBootstrap.MIGRATION_SPEC,
            SocialModule.MIGRATION_SPEC,
            ZoneProtectionModule.MIGRATION_SPEC,
            EconomyModule.MIGRATION_SPEC,
            ExosuitModule.MIGRATION_SPEC
        )
        DatabaseHandle.connect(cfg, runMigrations = true, migrationSpecs = allSpecs).use { handle ->
            val player = UUID.randomUUID()
            val users = UserRepository(handle)
            users.upsertOnJoin(player, "CrossModuleTrader")
            SuitPartRegistry.loadFromDatabaseOrFallback(handle)

            val bazaar = BazaarService(handle)
            val armory = SuitArmoryService(handle)
            val itemIds = (1..6).map { i -> "minecraft:iron_block_$i" }
            for (itemId in itemIds) {
                bazaar.registerItem(itemId, "Alloy $itemId", "METALS")
            }
            val initialBalance = 1_000_000L
            bazaar.creditBalance(player, initialBalance)

            // 16 concurrent operations across 3 independent modules all contending on the SAME player's users row:
            // - 6 Bazaar BUY orders (10,000 each -> 60,000 total)
            // - 5 SuitCore purchases via purchaseCoreAndReserve (priceOverride=50,000 -> 250,000 total)
            // - 5 Core SuitEconomyApi debits simulating zone shield recharge (5,000 each -> 25,000 total)
            val results: List<Long> = coroutineScope {
                val bazaarJobs = itemIds.map { itemId ->
                    async<Long> {
                        val order = requireNotNull(bazaar.placeBuyOrder(player, itemId, quantity = 10, unitPrice = 1_000L))
                        assertTrue(order.id > 0L)
                        10_000L
                    }
                }
                val armoryJobs = (1..5).map {
                    async<Long> {
                        val res = requireNotNull(
                            armory.purchaseCoreAndReserve(
                                buyerUuid = player,
                                corePartId = "core_standard_mk1",
                                priceOverride = 50_000L,
                                idempotencyKey = UUID.randomUUID()
                            )
                        )
                        res.core.purchasePrice
                    }
                }
                val coreDebitJobs = (1..5).map {
                    async<Long> {
                        handle.dbQuery {
                            val jdbc = connection
                            val remaining = SuitEconomyApi.tryDebitLocked(jdbc, player, 5_000L)
                            check(remaining != null) { "Expected sufficient funds for core debit" }
                        }
                        5_000L
                    }
                }
                (bazaarJobs + armoryJobs + coreDebitJobs).awaitAll()
            }

            val totalSpent = results.sum()
            assertEquals(335_000L, totalSpent)
            val expectedRemaining = initialBalance - totalSpent
            val actualRemaining = requireNotNull(users.findByUuid(player)).balance
            assertEquals(expectedRemaining, actualRemaining, "Cross-module balance conservation failed (INV-CONS-001, INV-CNC-002)")
            assertTrue(SuitService(handle).findStaleSuitDeliveries(0).isEmpty())
        }
    }

    @Test
    fun `INV-MOD-002 LegacyFlywayMigrationBridge succeeds with maxPoolSize=2 and fails closed on partial tables or failed legacy history`() {
        val base = testDbBaseConfig()
        assumeTrue(base != null, "SUIT_TEST_DB_* not configured")
        val coreOnly = listOf(CoreModuleBootstrap.MIGRATION_SPEC)

        fun createLegacyHistorySchema(schema: String, setupSql: java.sql.Statement.() -> Unit) {
            DriverManager.getConnection(base!!.jdbcUrl, base.username, base.password).use { conn ->
                conn.createStatement().use { stmt ->
                    stmt.execute("CREATE SCHEMA \"$schema\"")
                    stmt.execute(
                        """
                        CREATE TABLE "$schema".flyway_schema_history (
                            installed_rank INT PRIMARY KEY,
                            version VARCHAR(50),
                            description VARCHAR(200) NOT NULL,
                            type VARCHAR(20) NOT NULL,
                            script VARCHAR(1000) NOT NULL,
                            checksum INT,
                            installed_by VARCHAR(100) NOT NULL,
                            installed_on TIMESTAMP NOT NULL DEFAULT NOW(),
                            execution_time INT NOT NULL,
                            success BOOLEAN NOT NULL
                        )
                        """.trimIndent()
                    )
                    stmt.setupSql()
                }
            }
        }

        // 1. maxPoolSize=2 (Flyway's minimum: 1 main + 1 migration conn) must not deadlock when baselining legacy V8.4.
        val minPoolSchema = newIsolatedSchema("suit_mod_pool2")
        createLegacyHistorySchema(minPoolSchema) {
            execute(
                """
                INSERT INTO "$minPoolSchema".flyway_schema_history
                (installed_rank, version, description, type, script, installed_by, execution_time, success)
                VALUES (1, '8.4', 'legacy final', 'SQL', 'V8_4__legacy.sql', 'test', 1, TRUE)
                """.trimIndent()
            )
            execute("CREATE TABLE \"$minPoolSchema\".users (uuid UUID PRIMARY KEY)")
            execute(
                """
                CREATE TABLE "$minPoolSchema".system_parameters (
                    param_key VARCHAR(128) PRIMARY KEY,
                    category VARCHAR(32) NOT NULL DEFAULT '',
                    access_tier VARCHAR(16) NOT NULL DEFAULT 'DEV_DEBUG',
                    value_type VARCHAR(16) NOT NULL DEFAULT 'BOOLEAN',
                    param_value TEXT NOT NULL DEFAULT 'false',
                    min_value TEXT NULL,
                    max_value TEXT NULL,
                    description TEXT NOT NULL DEFAULT ''
                )
                """.trimIndent()
            )
            execute("CREATE TABLE \"$minPoolSchema\".parameter_audit_log (id BIGSERIAL PRIMARY KEY)")
        }
        DatabaseHandle.connect(
            base!!.copy(schema = minPoolSchema, maxPoolSize = 2),
            runMigrations = true,
            migrationSpecs = coreOnly
        ).use { handle ->
            assertTrue(handle.isOpen)
        }

        // 2. Partial legacy tables (1 of 3 core tables present) must fail closed.
        val partialSchema = newIsolatedSchema("suit_mod_partial")
        createLegacyHistorySchema(partialSchema) {
            execute(
                """
                INSERT INTO "$partialSchema".flyway_schema_history
                (installed_rank, version, description, type, script, installed_by, execution_time, success)
                VALUES (1, '8.4', 'legacy final', 'SQL', 'V8_4__legacy.sql', 'test', 1, TRUE)
                """.trimIndent()
            )
            execute("CREATE TABLE \"$partialSchema\".users (uuid UUID PRIMARY KEY)")
        }
        val partialEx = assertThrows(IllegalStateException::class.java) {
            DatabaseHandle.connect(base.copy(schema = partialSchema), runMigrations = true, migrationSpecs = coreOnly)
        }
        assertTrue(partialEx.message!!.contains("Partial legacy schema"), "Expected partial schema fail-closed error, got: ${partialEx.message}")

        // 3. Failed migration row (success = FALSE) in legacy flyway_schema_history must fail closed.
        val failedRowSchema = newIsolatedSchema("suit_mod_failrow")
        createLegacyHistorySchema(failedRowSchema) {
            execute(
                """
                INSERT INTO "$failedRowSchema".flyway_schema_history
                (installed_rank, version, description, type, script, installed_by, execution_time, success)
                VALUES
                    (1, '8.4', 'legacy final', 'SQL', 'V8_4__legacy.sql', 'test', 1, TRUE),
                    (2, '8.5', 'broken migration', 'SQL', 'V8_5__broken.sql', 'test', 1, FALSE)
                """.trimIndent()
            )
        }
        val failedRowEx = assertThrows(IllegalStateException::class.java) {
            DatabaseHandle.connect(base.copy(schema = failedRowSchema), runMigrations = true, migrationSpecs = coreOnly)
        }
        assertTrue(failedRowEx.message!!.contains("success = FALSE"), "Expected failed legacy row fail-closed error, got: ${failedRowEx.message}")
    }

    @Test
    fun `INV-MOD-002 full 15-module 46-migration UP then 46-rollback DOWN then 46 RE-UP leaves clean schema and succeeds`() {
        val base = testDbBaseConfig()
        assumeTrue(base != null, "SUIT_TEST_DB_* must be set for PostgreSQL integration verification")
        val schema = newIsolatedSchema("suit_mod_rb")
        val cfg = base!!.copy(schema = schema)

        val sortedModules = full15ModuleBootstraps()
        val all15Specs = sortedModules.mapNotNull { it.migrationSpec }
        assertEquals(15, all15Specs.size)

        // Reverse-version rollback resource paths per module (all 15 domains, 44 scripts)
        val rollbackResourcesByModule = mapOf(
            "suit-planets" to listOf(
                "db/rollback/planets/V2__rollback.sql",
                "db/rollback/planets/V1__rollback.sql"
            ),
            "suit-exosuit" to listOf(
                "db/rollback/exosuit/V6__rollback_starter_core_grants.sql",
                "db/rollback/exosuit/V5__rollback_loadout_blueprints_and_expand_slots.sql",
                "db/rollback/exosuit/V4__rollback_phase3a2_nanoparticles_docks_and_utilities.sql",
                "db/rollback/exosuit/V3__rollback_harden_armory_integrity_and_deliveries.sql",
                "db/rollback/exosuit/V2__rollback_suit_cores_and_armory.sql",
                "db/rollback/exosuit/V1__rollback_create_suits_and_blueprints.sql"
            ),
            "suit-guild-ships" to listOf(
                "db/rollback/guild_ships/V2__rollback_relax_duel_fks_for_disband.sql",
                "db/rollback/guild_ships/V1__rollback_create_guild_ships_and_duels.sql"
            ),
            "suit-news-quest" to listOf(
                "db/rollback/news_quest/V5__rollback.sql",
                "db/rollback/news_quest/V4__rollback.sql",
                "db/rollback/news_quest/V3__rollback.sql",
                "db/rollback/news_quest/V2__rollback.sql",
                "db/rollback/news_quest/V1__rollback_create_quest_contracts_and_claims.sql"
            ),
            "suit-ops" to listOf(
                "db/rollback/ops/V2__rollback.sql",
                "db/rollback/ops/V1__rollback.sql"
            ),
            "suit-discord" to listOf(
                "db/rollback/discord/V1__rollback.sql"
            ),
            "suit-research" to listOf(
                "db/rollback/research/V1__rollback.sql"
            ),
            "suit-mothership" to listOf(
                "db/rollback/mothership/V6__rollback_starter_supply_deliveries.sql",
                "db/rollback/mothership/V5__rollback_mothership_showroom.sql",
                "db/rollback/mothership/V4__rollback.sql",
                "db/rollback/mothership/V3__rollback.sql",
                "db/rollback/mothership/V2__rollback_scope_shipyard_idempotency_to_buyer.sql",
                "db/rollback/mothership/V1__rollback_create_mothership_council_and_shipyard.sql"
            ),
            "suit-vessel-core" to listOf(
                "db/rollback/vessel/V1__rollback_create_vessels_and_warp_waves.sql"
            ),
            "suit-storage" to listOf(
                "db/rollback/storage/V3__rollback.sql",
                "db/rollback/storage/V2__rollback.sql",
                "db/rollback/storage/V1__rollback.sql"
            ),
            "suit-economy" to listOf(
                "db/rollback/economy/V5__rollback_economy_query_performance_indexes.sql",
                "db/rollback/economy/V4__rollback_bazaar_order_ttl_and_starter_catalog.sql",
                "db/rollback/economy/V3__rollback_auction_house_and_treasury_sweep.sql",
                "db/rollback/economy/V2__rollback_bazaar_sell_idempotency_and_indexes.sql",
                "db/rollback/economy/V1__rollback_create_bazaar_tables.sql"
            ),
            "suit-combat" to listOf(
                "db/rollback/combat/V2__rollback.sql",
                "db/rollback/combat/V1__rollback.sql"
            ),
            "suit-zone" to listOf(
                "db/rollback/zone/V2__rollback_zone_shield_epoch_and_param_seed.sql",
                "db/rollback/zone/V1__rollback_zone_protection_tables.sql"
            ),
            "suit-social" to listOf(
                "db/rollback/social/V4__rollback_guild_membership_history.sql",
                "db/rollback/social/V3__rollback_social_guild_invitations_and_index_cleanup.sql",
                "db/rollback/social/V2__rollback_social_consent_and_constraints.sql",
                "db/rollback/social/V1__rollback_social_tables.sql"
            ),
            "suit-core" to listOf(
                "db/rollback/core/V4__rollback_vanilla_runtime_policy_parameters.sql",
                "db/rollback/core/V3__rollback_governance_modes_and_player_settings.sql",
                "db/rollback/core/V2__rollback.sql",
                "db/rollback/core/V1__rollback_core_users_and_parameters.sql"
            )
        )
        assertEquals(46, rollbackResourcesByModule.values.sumOf { it.size }, "Expected 46 rollback SQL scripts across 15 modules")

        fun countAppliedMigrations(): Int {
            var total = 0
            DriverManager.getConnection(cfg.jdbcUrl, cfg.username, cfg.password).use { conn ->
                for (spec in all15Specs) {
                    conn.createStatement().use { st ->
                        st.executeQuery(
                            "SELECT COUNT(*) FROM \"$schema\".\"${spec.historyTable}\" WHERE success = TRUE AND type = 'SQL'"
                        ).use { rs ->
                            if (rs.next()) total += rs.getInt(1)
                        }
                    }
                }
            }
            return total
        }

        // 1. UP: Run all 46 migrations across all 15 modules
        DatabaseHandle.connect(cfg, runMigrations = true, migrationSpecs = all15Specs).use { handle ->
            assertTrue(handle.isOpen)
        }
        assertEquals(46, countAppliedMigrations(), "All 46 migrations across 15 modules must apply cleanly on UP")

        // 2. DOWN: Execute all 46 rollback scripts in reverse module dependency & reverse version order
        val cl = this::class.java.classLoader
        DriverManager.getConnection(cfg.jdbcUrl, cfg.username, cfg.password).use { conn ->
            conn.autoCommit = false
            try {
                conn.createStatement().use { st ->
                    st.execute("SET LOCAL search_path TO \"$schema\"")
                    for (mod in sortedModules.reversed()) {
                        val scripts = requireNotNull(rollbackResourcesByModule[mod.moduleId]) {
                            "Missing rollback mapping for ${mod.moduleId}"
                        }
                        for (resPath in scripts) {
                            val sql = requireNotNull(cl.getResourceAsStream(resPath)) {
                                "Rollback script missing from classpath: $resPath"
                            }.bufferedReader().use { it.readText() }
                            st.execute(sql)
                        }
                    }
                    for (spec in all15Specs) {
                        st.execute("DROP TABLE IF EXISTS \"$schema\".\"${spec.historyTable}\"")
                    }
                }
                conn.commit()
            } catch (t: Throwable) {
                conn.rollback()
                throw t
            }
        }

        DriverManager.getConnection(cfg.jdbcUrl, cfg.username, cfg.password).use { conn ->
            conn.prepareStatement("SELECT COUNT(*) FROM information_schema.tables WHERE table_schema = ?").use { ps ->
                ps.setString(1, schema)
                ps.executeQuery().use { rs ->
                    assertTrue(rs.next())
                    assertEquals(0, rs.getInt(1), "All tables must be removed after 46-script DOWN rollback")
                }
            }
        }

        // 3. RE-UP: Re-apply all 46 migrations on the rolled-back schema
        DatabaseHandle.connect(cfg, runMigrations = true, migrationSpecs = all15Specs).use { handle ->
            assertTrue(handle.isOpen)
        }
        assertEquals(46, countAppliedMigrations(), "All 46 migrations across 15 modules must re-apply cleanly on RE-UP")
    }
}
