package prd.minecraft.suit.bazaar

import kotlinx.coroutines.runBlocking
import net.minecraft.nbt.CompoundTag
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import prd.minecraft.suit.database.DatabaseConfig
import prd.minecraft.suit.database.DatabaseHandle
import prd.minecraft.suit.database.UserRepository
import prd.minecraft.suit.exosuit.ActiveSuitOwnershipTracker
import prd.minecraft.suit.exosuit.SuitAssemblyComposer
import prd.minecraft.suit.exosuit.SuitBakedSpec
import prd.minecraft.suit.exosuit.SuitCarrierCodec
import prd.minecraft.suit.exosuit.SuitCarrierData
import prd.minecraft.suit.exosuit.SuitCarrierIdentity
import prd.minecraft.suit.exosuit.SuitFlightState
import prd.minecraft.suit.exosuit.SuitPartLoadout
import java.sql.DriverManager
import java.util.UUID

class AuditBatch5BazaarSuitOptPostgresTest {
    companion object {
        private var baseConfig: DatabaseConfig? = null
        private var isolatedSchema: String? = null
        private var handle: DatabaseHandle? = null
        private lateinit var users: UserRepository
        private lateinit var bazaar: BazaarService

        @JvmStatic
        @BeforeAll
        fun setUpDatabase() = runBlocking {
            val cfg = DatabaseConfig.fromTestEnv()
            assumeTrue(cfg != null, "PostgreSQL test env (SUIT_TEST_DB_URL) not configured")
            val schemaName = "suit_b5baz_${UUID.randomUUID().toString().replace("-", "").take(12)}"
            baseConfig = cfg
            isolatedSchema = schemaName
            val connected = DatabaseHandle.connect(cfg!!.copy(schema = schemaName), runMigrations = true)
            handle = connected
            users = UserRepository(connected)
            bazaar = BazaarService(connected)
        }

        @JvmStatic
        @AfterAll
        fun tearDownDatabase() {
            handle?.close()
            val cfg = baseConfig ?: return
            val schemaName = isolatedSchema ?: return
            runCatching {
                DriverManager.getConnection(cfg.jdbcUrl, cfg.username, cfg.password).use { conn ->
                    conn.createStatement().use { st -> st.execute("DROP SCHEMA IF EXISTS \"$schemaName\" CASCADE") }
                }
            }
        }
    }

    private suspend fun newUser(prefix: String, balance: Long = 0L): UUID {
        val id = UUID.randomUUID()
        users.upsertOnJoin(id, "${prefix}_${id.toString().take(6)}")
        if (balance > 0L) bazaar.creditBalance(id, balance)
        return id
    }

    @Test
    fun `O-05 batched instantBuy and instantSell across 100 orders preserve exact FIFO order, escrow status, and coin conservation`() = runBlocking {
        val itemBuy = "minecraft:b5_opt_buy_${UUID.randomUUID().toString().take(8)}"
        val itemSell = "minecraft:b5_opt_sell_${UUID.randomUUID().toString().take(8)}"
        bazaar.registerItem(itemBuy, "B5 Buy Item", "TEST", active = true)
        bazaar.registerItem(itemSell, "B5 Sell Item", "TEST", active = true)

        val maker = newUser("B5Maker", balance = 10_000_000L)
        val buyer = newUser("B5Buyer", balance = 50_000L)
        val seller = newUser("B5Seller", balance = 0L)

        // Place 80 SELL orders (crosses 64-order batch boundary) at ascending prices 10..89 (qty 1 each)
        for (i in 0 until 80) {
            bazaar.placeSellOrder(maker, itemBuy, unitPrice = 10L + i, quantity = 1)
        }

        // InstantBuy 80 items: verifies batched UPDATE orders, batched UPDATE escrow, UNNEST RETURNING trades, batched coin settlements
        val buyRes = bazaar.instantBuy(buyer, itemBuy, requestedQuantity = 80)
        assertEquals(80, buyRes.filledQuantity)
        assertEquals(80, buyRes.trades.size)
        // Verify exact ascending price order preserved by UNNEST WITH ORDINALITY
        for (i in 0 until 80) {
            assertEquals(10L + i, buyRes.trades[i].unitPrice, "Trade #$i must match ascending price order")
        }
        val expectedSpend = (0 until 80).sumOf { 10L + it }
        assertEquals(expectedSpend, buyRes.totalSpent)
        assertEquals(50_000L - expectedSpend, bazaar.getBalance(buyer))

        // Place 80 BUY orders (crosses 64-order batch boundary) at descending prices 100..179 (qty 1 each)
        for (i in 0 until 80) {
            bazaar.placeBuyOrder(maker, itemSell, unitPrice = 100L + i, quantity = 1)
        }

        // InstantSell 80 items: verifies batched BUY fill, UNNEST trades, batched item settlements
        val sellRes = bazaar.instantSell(seller, itemSell, requestedQuantity = 80)
        assertEquals(80, sellRes.filledQuantity)
        assertEquals(80, sellRes.trades.size)
        for (i in 0 until 80) {
            assertEquals(179L - i, sellRes.trades[i].unitPrice, "Trade #$i must match descending price order")
        }
        assertEquals(sellRes.totalEarned, bazaar.getBalance(seller))
        val (_, makerAvailable) = bazaar.listSettlementsForInbox(maker, limit = 200)
        assertEquals(160, makerAvailable, "Maker must have 80 coin settlements + 80 item settlements")

        // Verify zero-balance break in instantBuy stops cleanly without over-spending
        val brokeBuyer = newUser("B5Broke", balance = 100L)
        bazaar.placeSellOrder(maker, itemBuy, unitPrice = 50L, quantity = 2)
        bazaar.placeSellOrder(maker, itemBuy, unitPrice = 50L, quantity = 2)
        val exactZero = bazaar.instantBuy(brokeBuyer, itemBuy, requestedQuantity = 4)
        assertEquals(2, exactZero.filledQuantity)
        assertEquals(100L, exactZero.totalSpent)
        assertEquals(0L, bazaar.getBalance(brokeBuyer))
    }

    @Test
    fun `O-06 and O-07 SuitPartLoadout single-pass JSON, lightweight codec identity readers, and lock-free ActiveSuitOwnershipTracker`() {
        val composed = SuitAssemblyComposer.composePreset(prd.minecraft.suit.exosuit.SuitPartCatalog.PRESET_MOBILITY)
        val loadout = composed.loadout
        val parsed = SuitPartLoadout.fromJson(loadout.toJson())
        assertNotNull(parsed)
        assertEquals(loadout.corePartId, parsed!!.corePartId)
        assertEquals(loadout.bakedParts.keys, parsed.bakedParts.keys)
        assertEquals(loadout.bakedParts[loadout.corePartId]?.displayName, parsed.bakedParts[loadout.corePartId]?.displayName)

        // Lightweight NBT identity readers (zero Gson / zero ItemStack registry binding required)
        val suitUuid = UUID.randomUUID()
        val carrier = SuitCarrierData(
            identity = SuitCarrierIdentity(
                suitUuid = suitUuid,
                blueprintId = "standard_mk1",
                blueprintRevision = 1,
                displayName = "O6 Carrier",
                projectionItemId = "minecraft:diamond_chestplate",
                tintRgb = 0x112233
            ),
            bakedSpec = SuitBakedSpec(1000, 40, 18.0, 100.0, 8.0, 2, 4000L, 0.3, 0.5, 1.15, 0.65),
            runtimeState = SuitFlightState(1000, 0.0, 2, 0L, 0L),
            loadout = loadout
        )
        val rootTag = CompoundTag()
        SuitCarrierCodec.writeToRootTag(rootTag, carrier)
        assertEquals("minecraft:diamond_chestplate", SuitCarrierCodec.readProjectionItemIdFromRootTag(rootTag))
        val identity = SuitCarrierCodec.readIdentityFromRootTag(rootTag)
        assertNotNull(identity)
        assertEquals(suitUuid, identity!!.suitUuid)
        assertEquals("O6 Carrier", identity.displayName)
        assertEquals(0x112233, identity.tintRgb)

        // Lock-free fast-path in ActiveSuitOwnershipTracker preserves single-wearer exclusivity
        val tracker = ActiveSuitOwnershipTracker()
        val p1 = UUID.randomUUID()
        val p2 = UUID.randomUUID()
        assertTrue(tracker.tryAcquire(suitUuid, p1))
        assertTrue(tracker.tryAcquire(suitUuid, p1)) // lock-free fast path
        assertFalse(tracker.tryAcquire(suitUuid, p2)) // duplicate rejected
        tracker.releaseWearer(p1)
        assertTrue(tracker.tryAcquire(suitUuid, p2))
    }
}
