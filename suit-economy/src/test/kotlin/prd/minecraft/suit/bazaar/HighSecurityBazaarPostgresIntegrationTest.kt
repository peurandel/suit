package prd.minecraft.suit.bazaar

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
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
import prd.minecraft.suit.database.jdbcConnection
import java.sql.DriverManager
import java.util.UUID
import java.util.concurrent.CountDownLatch

class HighSecurityBazaarPostgresIntegrationTest {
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
            val schemaName = "suit_high_sec_${UUID.randomUUID().toString().replace("-", "").take(12)}"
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
                    conn.createStatement().use { st ->
                        st.execute("DROP SCHEMA IF EXISTS \"$schemaName\" CASCADE")
                    }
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

    private suspend fun newItem(prefix: String, active: Boolean = true): String {
        val id = "minecraft:${prefix}_${UUID.randomUUID().toString().take(8)}"
        bazaar.registerItem(id, "Item $prefix", "TEST", active = active)
        return id
    }

    @Test
    fun `H-6 instantBuy with balance above Int MAX_VALUE does not overflow on 1-coin sell orders`() = runBlocking {
        val itemId = newItem("whale")
        val seller = newUser("seller")
        // 3,000,000,000L.toInt() overflows to negative (-1,294,967,296) without clamping!
        val whaleBalance = 3_000_000_000L
        val whale = newUser("whale", balance = whaleBalance)

        bazaar.placeSellOrder(seller, itemId, quantity = 50, unitPrice = 1L)

        val result = bazaar.instantBuy(whale, itemId, requestedQuantity = 50)
        assertEquals(50, result.filledQuantity)
        assertEquals(50L, result.totalSpent)
        assertEquals(whaleBalance - 50L, bazaar.getBalance(whale))
        val reservation = requireNotNull(result.deliveryReservation)
        assertEquals(50, reservation.itemAmount)
    }

    @Test
    fun `H-7 getOrderBookSummary reads BIGINT SUM without Int overflow DoS`() = runBlocking {
        val itemId = newItem("bigint_vol")
        val seller1 = newUser("s1")
        val seller2 = newUser("s2")
        val buyer1 = newUser("b1", balance = 1_500_000_000L)
        val buyer2 = newUser("b2", balance = 1_500_000_000L)

        // Two orders of 1.5B each -> total volume 3.0B > Int.MAX_VALUE (2,147,483,647)
        bazaar.placeSellOrder(seller1, itemId, quantity = 1_500_000_000, unitPrice = 10L)
        bazaar.placeSellOrder(seller2, itemId, quantity = 1_500_000_000, unitPrice = 11L)
        assertNotNull(bazaar.placeBuyOrder(buyer1, itemId, quantity = 1_500_000_000, unitPrice = 1L))
        assertNotNull(bazaar.placeBuyOrder(buyer2, itemId, quantity = 1_500_000_000, unitPrice = 1L))

        val summary = bazaar.getOrderBookSummary(itemId)
        assertEquals(1L, summary.bestBuyPrice)
        assertEquals(10L, summary.bestSellPrice)
        assertEquals(3_000_000_000L, summary.totalBuyVolume)
        assertEquals(3_000_000_000L, summary.totalSellVolume)
    }

    @Test
    fun `H-8 isActiveItem precheck rejects unregistered items and fallback settlement auto-ensures missing user row`() = runBlocking {
        val activeItem = newItem("active_check", active = true)
        val inactiveItem = newItem("inactive_check", active = false)

        assertTrue(bazaar.isActiveItem(activeItem))
        assertFalse(bazaar.isActiveItem(inactiveItem))
        assertFalse(bazaar.isActiveItem("minecraft:never_registered_item"))

        // Missing user row in `users` should NOT cause FK failure when saving fallback item settlement!
        val missingUserUuid = UUID.randomUUID()
        val settlementId = bazaar.createFallbackItemSettlement(
            ownerUuid = missingUserUuid,
            itemId = activeItem,
            quantity = 12,
            reason = SettlementReason.INSTANT_SELL_RETURN
        )
        val rows = bazaar.listSettlementsForOwner(missingUserUuid)
        assertEquals(1, rows.size)
        assertEquals(settlementId, rows.single().id)
        assertEquals(12, rows.single().itemAmount)
        assertEquals(SettlementStatus.AVAILABLE, rows.single().status)
    }

    @Test
    fun `H-9 concurrent instantBuy creates atomic DELIVERING settlements and survives disconnect or partial delivery`() = runBlocking {
        val itemId = newItem("atomic_buy")
        val seller = newUser("seller")
        bazaar.placeSellOrder(seller, itemId, quantity = 100, unitPrice = 100L)

        val buyers = (1..12).map { idx -> newUser("buyer_$idx", balance = 5_000L) }
        val latch = CountDownLatch(1)

        val results = buyers.map { buyer ->
            async(Dispatchers.IO) {
                latch.await()
                buyer to bazaar.instantBuy(buyer, itemId, requestedQuantity = 25)
            }
        }
        latch.countDown()
        val completed = results.awaitAll()

        val winners = completed.filter { it.second.filledQuantity > 0 }
        assertEquals(100, winners.sumOf { it.second.filledQuantity })

        // Every winning buyer must already have a durable DELIVERING row in PostgreSQL!
        for ((buyerUuid, buyRes) in winners) {
            val reservation = requireNotNull(buyRes.deliveryReservation)
            assertEquals(buyRes.filledQuantity, reservation.itemAmount)
            val dbRow = bazaar.listSettlementsForOwner(buyerUuid).single { it.id == reservation.settlementId }
            assertEquals(SettlementStatus.DELIVERING, dbRow.status)
            assertEquals(reservation.deliveryToken, dbRow.deliveryToken)
        }

        // Simulate disconnect on first winner (delivered=0 -> released to AVAILABLE -> recoverable via /bazaar claim)
        val (dcBuyer, dcRes) = winners.first()
        val dcReservation = requireNotNull(dcRes.deliveryReservation)
        val released = requireNotNull(
            bazaar.finishItemDelivery(dcReservation.settlementId, dcReservation.deliveryToken, deliveredQuantity = 0)
        )
        assertTrue(released.releasedToAvailable)
        val reclaimed = requireNotNull(bazaar.reserveItemSettlement(dcBuyer, dcReservation.settlementId))
        val finalClaim = requireNotNull(
            bazaar.finishItemDelivery(reclaimed.settlementId, reclaimed.deliveryToken, deliveredQuantity = reclaimed.itemAmount)
        )
        assertEquals(dcRes.filledQuantity, finalClaim.deliveredQuantity)

        // Simulate partial delivery on second winner (split remainder into child AVAILABLE row)
        val (partialBuyer, partialRes) = winners[1]
        val partialReservation = requireNotNull(partialRes.deliveryReservation)
        val partialDelivered = (partialRes.filledQuantity / 2).coerceAtLeast(1)
        val expectedRemainder = partialRes.filledQuantity - partialDelivered
        val partialDone = requireNotNull(
            bazaar.finishItemDelivery(partialReservation.settlementId, partialReservation.deliveryToken, deliveredQuantity = partialDelivered)
        )
        assertEquals(partialDelivered, partialDone.deliveredQuantity)
        if (expectedRemainder > 0) {
            val childId = requireNotNull(partialDone.remainderSettlementId)
            val childRow = bazaar.listSettlementsForOwner(partialBuyer).single { it.id == childId }
            assertEquals(SettlementStatus.AVAILABLE, childRow.status)
            assertEquals(expectedRemainder, childRow.itemAmount)
        }
    }

    @Test
    fun `claimAllAvailableCoinSettlements respects batchLimit and drains remaining rows on subsequent calls`() = runBlocking {
        val owner = UUID.randomUUID()
        users.upsertOnJoin(owner, "CoinBatchOwner")

        handle!!.dbQuery {
            val conn = jdbcConnection()
            conn.prepareStatement(
                """
                INSERT INTO bazaar_settlements (owner_uuid, kind, coin_amount, status, reason)
                VALUES (?, 'COIN', 100, 'AVAILABLE', 'MAKER_SELL_PROCEEDS')
                """.trimIndent()
            ).use { stmt ->
                repeat(3) {
                    stmt.setObject(1, owner)
                    stmt.executeUpdate()
                }
            }
        }

        val (count1, coins1) = bazaar.claimAllAvailableCoinSettlements(owner, batchLimit = 2)
        assertEquals(2, count1)
        assertEquals(200L, coins1)

        val (count2, coins2) = bazaar.claimAllAvailableCoinSettlements(owner, batchLimit = 2)
        assertEquals(1, count2)
        assertEquals(100L, coins2)

        assertEquals(300L, requireNotNull(users.findByUuid(owner)).balance)
    }

    @Test
    fun `SYSTEM_BAN blocks place, cancel, and claim while instantBuy and instantSell skip sanctioned makers`() = runBlocking {
        val db = requireNotNull(handle)
        prd.minecraft.suit.core.authz.SuitAuthzEngine.registerCoreNamespaces()
        val bannedMaker = newUser("banned_maker", balance = 50_000L)
        val frozenMaker = newUser("frozen_maker", balance = 50_000L)
        val cleanMaker = newUser("clean_maker", balance = 50_000L)
        val cleanTaker = newUser("clean_taker", balance = 50_000L)
        val itemSell = "suit:ban_skip_sell_${UUID.randomUUID().toString().take(8)}"
        val itemBuy = "suit:ban_skip_buy_${UUID.randomUUID().toString().take(8)}"
        bazaar.registerItem(itemSell, "Ban Skip Sell Item", "TEST")
        bazaar.registerItem(itemBuy, "Ban Skip Buy Item", "TEST")

        val bannedSell = bazaar.placeSellOrder(bannedMaker, itemSell, quantity = 5, unitPrice = 50L)
        val bannedBuy = requireNotNull(bazaar.placeBuyOrder(bannedMaker, itemBuy, quantity = 5, unitPrice = 200L))
        val frozenSell = bazaar.placeSellOrder(frozenMaker, itemSell, quantity = 5, unitPrice = 60L)
        val frozenBuy = requireNotNull(bazaar.placeBuyOrder(frozenMaker, itemBuy, quantity = 5, unitPrice = 190L))
        val cleanSell = bazaar.placeSellOrder(cleanMaker, itemSell, quantity = 10, unitPrice = 100L)
        val cleanBuy = requireNotNull(bazaar.placeBuyOrder(cleanMaker, itemBuy, quantity = 10, unitPrice = 150L))
        assertTrue(bannedBuy.remainingAmount == 5 && frozenSell.remainingAmount == 5 && frozenBuy.remainingAmount == 5 && cleanBuy.remainingAmount == 10 && cleanSell.remainingAmount == 10)

        var coinSettlementId = 0L
        var itemSettlementId = 0L
        db.dbQuery {
            val conn = jdbcConnection()
            conn.prepareStatement(
                "INSERT INTO bazaar_settlements (owner_uuid, kind, reason, coin_amount, status) VALUES (?, 'COIN', 'MAKER_SELL_PROCEEDS', 250, 'AVAILABLE') RETURNING id"
            ).use { st ->
                st.setObject(1, bannedMaker)
                st.executeQuery().use { rs -> rs.next(); coinSettlementId = rs.getLong("id") }
            }
            conn.prepareStatement(
                "INSERT INTO bazaar_settlements (owner_uuid, kind, reason, item_id, initial_item_amount, item_amount, status) VALUES (?, 'ITEM', 'MAKER_BUY_ITEMS', ?, 3, 3, 'AVAILABLE') RETURNING id"
            ).use { st ->
                st.setObject(1, bannedMaker)
                st.setString(2, itemSell)
                st.executeQuery().use { rs -> rs.next(); itemSettlementId = rs.getLong("id") }
            }
            prd.minecraft.suit.core.authz.SuitAuthzEngine.writeTuplesInTx(
                this,
                listOf(
                    prd.minecraft.suit.core.authz.TupleMutation.Upsert(
                        prd.minecraft.suit.core.authz.AuthzObject("server", "global"),
                        "banned",
                        prd.minecraft.suit.core.authz.AuthzSubject.user(bannedMaker)
                    ),
                    prd.minecraft.suit.core.authz.TupleMutation.Upsert(
                        prd.minecraft.suit.core.authz.AuthzObject("server", "global"),
                        "trade_frozen",
                        prd.minecraft.suit.core.authz.AuthzSubject.user(frozenMaker)
                    )
                ),
                null,
                "ban/freeze bazaar regression"
            )
        }
        prd.minecraft.suit.core.authz.SuitAuthzEngine.snapshotCache.refreshFromDatabase(db)

        try {
            org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException::class.java) {
                runBlocking { bazaar.placeBuyOrder(bannedMaker, itemBuy, 1, 100L) }
            }
            org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException::class.java) {
                runBlocking { bazaar.placeSellOrder(bannedMaker, itemSell, 1, 100L) }
            }
            org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException::class.java) {
                runBlocking { bazaar.cancelOrder(bannedMaker, bannedSell.id) }
            }
            org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException::class.java) {
                runBlocking { bazaar.claimCoinSettlement(bannedMaker, coinSettlementId) }
            }
            org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException::class.java) {
                runBlocking { bazaar.reserveItemSettlement(bannedMaker, itemSettlementId) }
            }
            org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException::class.java) {
                runBlocking { bazaar.claimAllAvailableCoinSettlements(bannedMaker) }
            }

            // Clean taker instantBuy skips banned (50) and trade_frozen (60) and fills cleanMaker (100)
            val buyRes = bazaar.instantBuy(cleanTaker, itemSell, requestedQuantity = 5)
            assertEquals(5, buyRes.filledQuantity)
            assertEquals(500L, buyRes.totalSpent)

            // Clean taker instantSell skips banned (200) and trade_frozen (190) and fills cleanMaker (150)
            val sellRes = bazaar.instantSell(cleanTaker, itemBuy, requestedQuantity = 5)
            assertEquals(5, sellRes.filledQuantity)
            assertEquals(750L, sellRes.totalEarned)
        } finally {
            prd.minecraft.suit.core.authz.SuitAuthzEngine.snapshotCache.clear()
            prd.minecraft.suit.core.authz.SuitAuthzEngine.registry.clearForTest()
            prd.minecraft.suit.core.authz.SuitAuthzEngine.registerCoreNamespaces()
        }
    }
}
