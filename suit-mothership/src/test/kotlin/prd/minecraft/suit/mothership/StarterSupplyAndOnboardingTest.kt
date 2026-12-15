package prd.minecraft.suit.mothership

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import net.minecraft.SharedConstants
import net.minecraft.server.Bootstrap
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.Items
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import prd.minecraft.suit.config.DynamicParameterRegistry
import prd.minecraft.suit.config.ParameterAccessTier
import prd.minecraft.suit.config.ParameterValueType
import prd.minecraft.suit.config.SystemParameterRecord
import prd.minecraft.suit.core.CoreModuleBootstrap
import prd.minecraft.suit.core.command.PlayerSettingsStore
import prd.minecraft.suit.core.command.PlayerUiSettings
import prd.minecraft.suit.core.module.CapabilityRegistry
import prd.minecraft.suit.core.module.getCapabilities
import prd.minecraft.suit.core.module.registerCapability
import prd.minecraft.suit.core.persistence.StarterSupplyOffer
import prd.minecraft.suit.core.persistence.StarterSupplyProviderPort
import prd.minecraft.suit.database.DatabaseConfig
import prd.minecraft.suit.database.DatabaseHandle
import prd.minecraft.suit.database.UserRepository
import prd.minecraft.suit.vessel.VesselCoreModule
import java.sql.DriverManager
import java.time.Instant
import java.util.UUID

class StarterSupplyAndOnboardingTest {
    private val schemasToDrop = mutableListOf<String>()

    companion object {
        @JvmStatic
        @BeforeAll
        fun bootstrapMinecraft() {
            SharedConstants.tryDetectVersion()
            Bootstrap.bootStrap()
        }
    }

    @AfterEach
    fun tearDown() {
        DynamicParameterRegistry.resetToDefaults()
        PlayerSettingsStore.clear()
        val cfg = DatabaseConfig.fromTestEnv() ?: return
        if (schemasToDrop.isEmpty()) return
        DriverManager.getConnection(cfg.jdbcUrl, cfg.username, cfg.password).use { conn ->
            conn.createStatement().use { st ->
                for (schema in schemasToDrop) {
                    st.execute("DROP SCHEMA IF EXISTS \"$schema\" CASCADE")
                }
            }
        }
        schemasToDrop.clear()
    }

    @Test
    fun `StarterSupplyProviderPort offers aggregate across modules and sort by category, price, and name`() {
        assertTrue(MothershipStarterSupplyGui.isEnabled(), "Starter supply must default to enabled")

        val snapWithFlag = DynamicParameterRegistry.buildSnapshot(
            listOf(
                SystemParameterRecord(
                    paramKey = "mothership.starter_supply.enabled",
                    category = "WORLD",
                    accessTier = ParameterAccessTier.DEV_DEBUG,
                    valueType = ParameterValueType.BOOLEAN,
                    paramValue = "false",
                    minValue = null,
                    maxValue = null,
                    description = "toggle test",
                    updatedBy = null,
                    updatedAt = Instant.now()
                )
            )
        )
        assertFalse(snapWithFlag.booleanOr("mothership.starter_supply.enabled", true))

        val caps = CapabilityRegistry()
        caps.registerCapability<StarterSupplyProviderPort>(object : StarterSupplyProviderPort {
            override fun listOffers(): List<StarterSupplyOffer> = listOf(
                StarterSupplyOffer("ammo_slug", "전투", "기본 레일 탄약 x16", "테스트 탄약", 200L, { Items.IRON_NUGGET }) { ItemStack(Items.IRON_NUGGET, 16) },
                StarterSupplyOffer("weapon_rifle", "전투", "표준 소총", "테스트 소총", 500L, { Items.CROSSBOW }) { ItemStack(Items.CROSSBOW) }
            )
        })
        caps.registerCapability<StarterSupplyProviderPort>(object : StarterSupplyProviderPort {
            override fun listOffers(): List<StarterSupplyOffer> = listOf(
                StarterSupplyOffer("suit_base", "기초 슈트", "기본 궤도 슈트", "테스트 슈트", 800L, { Items.IRON_CHESTPLATE }) { ItemStack(Items.IRON_CHESTPLATE) }
            )
        })

        val sorted = caps.getCapabilities<StarterSupplyProviderPort>()
            .flatMap { it.listOffers() }
            .sortedWith(compareBy<StarterSupplyOffer> { it.category }.thenBy { it.priceCoins }.thenBy { it.displayName })

        assertEquals(listOf("suit_base", "ammo_slug", "weapon_rifle"), sorted.map { it.id })
    }

    @Test
    fun `UserRepository reports isFirstJoin accurately and PlayerSettingsStore round-trips PostgreSQL V3 settings`() = runBlocking {
        val base = DatabaseConfig.fromTestEnv()
        assumeTrue(base != null, "SUIT_TEST_DB_* must be set for PostgreSQL StarterSupplyAndOnboardingTest")
        val schema = "suit_onb_${UUID.randomUUID().toString().replace("-", "").take(10)}"
        schemasToDrop += schema
        val cfg = base!!.copy(schema = schema)

        DatabaseHandle.connect(
            cfg,
            runMigrations = true,
            migrationSpecs = listOf(
                CoreModuleBootstrap.MIGRATION_SPEC,
                VesselCoreModule.MIGRATION_SPEC,
                MothershipModule.MIGRATION_SPEC
            )
        ).use { handle ->
            val users = UserRepository(handle)
            val playerUuid = UUID.randomUUID()

            val firstJoin = users.upsertOnJoin(playerUuid, "PioneerOne")
            assertTrue(firstJoin.isFirstJoin, "Initial join must report isFirstJoin=true")

            val secondJoin = users.upsertOnJoin(playerUuid, "PioneerOneRenamed")
            assertFalse(secondJoin.isFirstJoin, "Subsequent joins must report isFirstJoin=false")
            assertEquals("PioneerOneRenamed", secondJoin.username)
            assertEquals(firstJoin.balance, secondJoin.balance, "Re-join must not mutate coin balance")

            // V3 player_ui_settings round-trip
            val defaultLoaded = PlayerSettingsStore.loadFromDatabase(handle, playerUuid)
            assertTrue(defaultLoaded.recoilKick, "Missing DB row must default recoilKick=true")

            PlayerSettingsStore.saveToDatabase(handle, playerUuid, PlayerUiSettings(recoilKick = false))
            PlayerSettingsStore.remove(playerUuid)
            val reloadedFalse = PlayerSettingsStore.loadFromDatabase(handle, playerUuid)
            assertFalse(reloadedFalse.recoilKick)

            PlayerSettingsStore.saveToDatabase(handle, playerUuid, PlayerUiSettings(recoilKick = true))
            PlayerSettingsStore.remove(playerUuid)
            val reloadedTrue = PlayerSettingsStore.loadFromDatabase(handle, playerUuid)
            assertTrue(reloadedTrue.recoilKick)
        }
    }

    @Test
    fun `C-04 2-phase starter supply ledger prevents inflation across refunds and confirms treasury only after DELIVERED, plus V6 rollback parity`() = runBlocking {
        val base = DatabaseConfig.fromTestEnv()
        assumeTrue(base != null, "SUIT_TEST_DB_* must be set for PostgreSQL StarterSupplyAndOnboardingTest")
        val schema = "suit_ss_v6_${UUID.randomUUID().toString().replace("-", "").take(10)}"
        schemasToDrop += schema
        val cfg = base!!.copy(schema = schema)

        DatabaseHandle.connect(
            cfg,
            runMigrations = true,
            migrationSpecs = listOf(
                CoreModuleBootstrap.MIGRATION_SPEC,
                VesselCoreModule.MIGRATION_SPEC,
                MothershipModule.MIGRATION_SPEC
            )
        ).use { handle ->
            val users = UserRepository(handle)
            val treasury = MothershipTreasuryService(handle)
            val buyer = UUID.randomUUID()
            users.upsertOnJoin(buyer, "StarterSupplyBuyer")
            handle.dbQuery {
                connection.prepareStatement("UPDATE users SET balance = ? WHERE uuid = ?").use { st ->
                    st.setLong(1, 5_000L)
                    st.setObject(2, buyer)
                    st.executeUpdate()
                }
            }

            // 1. Reserve debits buyer (5000 -> 4200) without touching treasury (0 -> 0)
            val r1 = MothershipStarterSupplyGui.reservePurchase(handle, buyer, "StarterSupplyBuyer", "utility_pack", 800L)!!
            assertEquals(4_200L, users.findByUuid(buyer)!!.balance)
            assertEquals(0L, treasury.balance())

            // 2. Delivery failure refund returns 800 to buyer and keeps treasury at 0 (zero inflation)
            assertTrue(MothershipStarterSupplyGui.refundReservedPurchase(handle, r1))
            assertFalse(MothershipStarterSupplyGui.refundReservedPurchase(handle, r1), "Double refund must be rejected")
            assertEquals(5_000L, users.findByUuid(buyer)!!.balance)
            assertEquals(0L, treasury.balance())

            // 3. Confirmed delivery credits treasury strictly once
            val r2 = MothershipStarterSupplyGui.reservePurchase(handle, buyer, "StarterSupplyBuyer", "fuel_pack", 600L)!!
            assertEquals(4_400L, users.findByUuid(buyer)!!.balance)
            assertEquals(0L, treasury.balance())
            assertTrue(MothershipStarterSupplyGui.confirmDeliveredAndCreditTreasury(handle, treasury, r2, "confirmed"))
            assertFalse(MothershipStarterSupplyGui.confirmDeliveredAndCreditTreasury(handle, treasury, r2, "replay"))
            assertEquals(600L, treasury.balance())

            // 4. Stale DELIVERING audit + REOPEN_AVAILABLE (refunds buyer) vs CONFIRM_DELIVERED (credits treasury)
            val past = Instant.now().minusSeconds(600)
            val r3 = MothershipStarterSupplyGui.reservePurchase(handle, buyer, "StarterSupplyBuyer", "ammo_pack", 400L, nowOverride = past)!!
            val r4 = MothershipStarterSupplyGui.reservePurchase(handle, buyer, "StarterSupplyBuyer", "armor_pack", 500L, nowOverride = past)!!
            val staleIds = MothershipStarterSupplyGui.findStaleDeliveries(handle, staleThresholdMinutes = 5L).map { it.recordKey }.toSet()
            assertTrue(r3.deliveryId.toString() in staleIds && r4.deliveryId.toString() in staleIds)

            val refundOutcome = MothershipStarterSupplyGui.resolveStaleDelivery(
                handle, treasury, r3.deliveryId,
                prd.minecraft.suit.core.persistence.StaleResolutionAction.REOPEN_AVAILABLE,
                actorUuid = buyer, reason = "timeout refund", minAgeMinutes = 5L
            )
            assertTrue(refundOutcome.success, refundOutcome.message)
            assertEquals(3_900L, users.findByUuid(buyer)!!.balance)
            assertEquals(600L, treasury.balance())

            val confirmOutcome = MothershipStarterSupplyGui.resolveStaleDelivery(
                handle, treasury, r4.deliveryId,
                prd.minecraft.suit.core.persistence.StaleResolutionAction.CONFIRM_DELIVERED,
                actorUuid = buyer, reason = "ops confirm", minAgeMinutes = 5L
            )
            assertTrue(confirmOutcome.success, confirmOutcome.message)
            assertEquals(1_100L, treasury.balance())

            // 5. Explicit mothership V6 rollback + forward re-apply parity
            val cl = Thread.currentThread().contextClassLoader
            val rbV6 = cl.getResourceAsStream("db/rollback/mothership/V6__rollback_starter_supply_deliveries.sql")!!.bufferedReader().use { it.readText() }
            val fwV6 = cl.getResourceAsStream("db/migration/mothership/V6__starter_supply_deliveries.sql")!!.bufferedReader().use { it.readText() }
            handle.dbQuery {
                connection.createStatement().use { st ->
                    st.execute(rbV6)
                    st.execute(fwV6)
                }
            }
            val r5 = MothershipStarterSupplyGui.reservePurchase(handle, buyer, "StarterSupplyBuyer", "post_rb", 100L)!!
            assertTrue(MothershipStarterSupplyGui.confirmDeliveredAndCreditTreasury(handle, treasury, r5, "after rollback"))
            assertEquals(1_200L, treasury.balance())
        }
    }

    @Test
    fun `S6-02 concurrent reservePurchase and confirm-vs-refund race conserve buyer balance and mothership treasury`() = runBlocking {
        val base = DatabaseConfig.fromTestEnv()
        assumeTrue(base != null, "SUIT_TEST_DB_* must be set for PostgreSQL StarterSupplyAndOnboardingTest")
        val schema = "suit_sup_cnc_${UUID.randomUUID().toString().replace("-", "").take(10)}"
        schemasToDrop += schema
        val cfg = base!!.copy(schema = schema, maxPoolSize = 12)

        DatabaseHandle.connect(
            cfg,
            runMigrations = true,
            migrationSpecs = listOf(
                CoreModuleBootstrap.MIGRATION_SPEC,
                VesselCoreModule.MIGRATION_SPEC,
                MothershipModule.MIGRATION_SPEC
            )
        ).use { handle ->
            val users = UserRepository(handle)
            val treasury = MothershipTreasuryService(handle)
            val initialTreasury = treasury.balance()
            val buyer = UUID.randomUUID()
            users.upsertOnJoin(buyer, "ConcurrentBuyer")
            handle.dbQuery {
                connection.prepareStatement("UPDATE users SET balance = ? WHERE uuid = ?").use { st ->
                    st.setLong(1, 1_000L)
                    st.setObject(2, buyer)
                    st.executeUpdate()
                }
            }

            val reserveBarrier = java.util.concurrent.CountDownLatch(1)
            val reservations = coroutineScope {
                val jobs = (1..8).map { idx ->
                    async(Dispatchers.IO) {
                        reserveBarrier.await()
                        MothershipStarterSupplyGui.reservePurchase(
                            handle = handle,
                            buyerUuid = buyer,
                            buyerName = "ConcurrentBuyer",
                            offerId = "starter_pack_$idx",
                            priceCoins = 300L
                        )
                    }
                }
                reserveBarrier.countDown()
                jobs.map { it.await() }.filterNotNull()
            }
            assertEquals(3, reservations.size, "Only 3 x 300-coin purchases can succeed out of 1,000 coins")

            val balanceAfterReserve = handle.readOnlyJdbc { conn ->
                conn.prepareStatement("SELECT balance FROM users WHERE uuid = ?").use { st ->
                    st.setObject(1, buyer)
                    st.executeQuery().use { rs ->
                        rs.next()
                        rs.getLong(1)
                    }
                }
            }
            assertEquals(100L, balanceAfterReserve)
            assertEquals(initialTreasury, treasury.balance(), "DELIVERING phase must not credit treasury prematurely")

            val settleBarrier = java.util.concurrent.CountDownLatch(1)
            val settleOutcomes = coroutineScope {
                val jobs = reservations.map { res ->
                    val confirmJob = async(Dispatchers.IO) {
                        settleBarrier.await()
                        MothershipStarterSupplyGui.confirmDeliveredAndCreditTreasury(
                            handle = handle,
                            treasuryPort = treasury,
                            reservation = res,
                            reason = "concurrency race confirm"
                        )
                    }
                    val refundJob = async(Dispatchers.IO) {
                        settleBarrier.await()
                        MothershipStarterSupplyGui.refundReservedPurchase(
                            handle = handle,
                            reservation = res
                        )
                    }
                    confirmJob to refundJob
                }
                settleBarrier.countDown()
                jobs.map { (c, r) -> c.await() to r.await() }
            }

            settleOutcomes.forEachIndexed { idx, (confirmed, refunded) ->
                assertTrue(
                    confirmed xor refunded,
                    "Reservation #$idx must settle cleanly once as either DELIVERED or REFUNDED (confirmed=$confirmed, refunded=$refunded)"
                )
            }

            val finalBuyerBalance = handle.readOnlyJdbc { conn ->
                conn.prepareStatement("SELECT balance FROM users WHERE uuid = ?").use { st ->
                    st.setObject(1, buyer)
                    st.executeQuery().use { rs ->
                        rs.next()
                        rs.getLong(1)
                    }
                }
            }
            val deliveringLeft = handle.readOnlyJdbc { conn ->
                conn.prepareStatement(
                    "SELECT COUNT(*) FROM mothership_starter_deliveries WHERE buyer_uuid = ? AND delivery_status = 'DELIVERING'"
                ).use { st ->
                    st.setObject(1, buyer)
                    st.executeQuery().use { rs ->
                        rs.next()
                        rs.getInt(1)
                    }
                }
            }
            assertEquals(0, deliveringLeft)
            assertEquals(
                1_000L + initialTreasury,
                finalBuyerBalance + treasury.balance(),
                "Strict zero-inflation/zero-loss conservation across buyer + mothership treasury"
            )
        }
    }
}
