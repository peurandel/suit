package prd.minecraft.suit.bazaar

import prd.minecraft.suit.database.DatabaseHandle
import prd.minecraft.suit.database.jdbcConnection
import java.util.UUID

/**
 * Catalog registration, balance access, and read-only market/inbox queries extracted from [BazaarService] (`ADR-020` M1).
 */
internal class BazaarQueryService(
    private val db: DatabaseHandle,
    private val sqlSupport: BazaarSqlSupport
) {
    suspend fun registerItem(
        itemId: String,
        displayName: String,
        category: String = "GENERAL",
        active: Boolean = true
    ) {
        db.dbQuery {
            require(itemId.isNotBlank() && itemId.length <= 128) { "itemId must be 1..128 characters" }
            require(displayName.isNotBlank() && displayName.length <= 128) { "displayName must be 1..128 characters" }
            require(category.isNotBlank() && category.length <= 64) { "category must be 1..64 characters" }
            val conn = jdbcConnection()
            val sql = """
                INSERT INTO bazaar_items (item_id, display_name, category, active)
                VALUES (?, ?, ?, ?)
                ON CONFLICT (item_id) DO UPDATE
                    SET display_name = EXCLUDED.display_name,
                        category = EXCLUDED.category,
                        active = EXCLUDED.active
            """.trimIndent()
            conn.prepareStatement(sql).use { stmt ->
                stmt.setString(1, itemId)
                stmt.setString(2, displayName)
                stmt.setString(3, category)
                stmt.setBoolean(4, active)
                stmt.executeUpdate()
            }
        }
        BazaarReadGuard.invalidateActiveItemCache(itemId)
        BazaarReadGuard.invalidateMarketCache()
    }

    suspend fun creditBalance(userUuid: UUID, amount: Long): Long = db.dbQuery {
        require(amount > 0L) { "credit amount must be positive" }
        val conn = jdbcConnection()
        val current = sqlSupport.lockUserBalance(conn, userUuid)
        val updated = Math.addExact(current, amount)
        sqlSupport.updateUserBalance(conn, userUuid, updated)
        updated
    }

    suspend fun getBalance(userUuid: UUID): Long = db.readOnlyJdbc { conn ->
        conn.prepareStatement("SELECT balance FROM users WHERE uuid = ?").use { stmt ->
            stmt.setObject(1, userUuid)
            stmt.executeQuery().use { rs ->
                check(rs.next()) { "User not found: $userUuid" }
                rs.getLong("balance")
            }
        }
    }


    /**
     * Read-only pre-flight check verifying [itemId] is currently registered and active in `bazaar_items` (`H-8`).
     */
    suspend fun isActiveItem(itemId: String): Boolean = db.readOnlyJdbc { conn ->
        conn.prepareStatement("SELECT active FROM bazaar_items WHERE item_id = ?").use { stmt ->
            stmt.setString(1, itemId)
            stmt.executeQuery().use { rs ->
                rs.next() && rs.getBoolean("active")
            }
        }
    }


    suspend fun getOrder(orderId: Long): BazaarOrderRecord? = db.readOnlyJdbc { conn ->
        conn.prepareStatement("SELECT * FROM bazaar_orders WHERE id = ?").use { stmt ->
            stmt.setLong(1, orderId)
            stmt.executeQuery().use { rs ->
                if (rs.next()) rs.toOrderRecord() else null
            }
        }
    }

    suspend fun getEscrowForOrder(orderId: Long): BazaarEscrowRecord? = db.readOnlyJdbc { conn ->
        conn.prepareStatement("SELECT * FROM bazaar_escrow_ledger WHERE order_id = ?").use { stmt ->
            stmt.setLong(1, orderId)
            stmt.executeQuery().use { rs ->
                if (!rs.next()) null else BazaarEscrowRecord(
                    id = rs.getLong("id"),
                    orderId = rs.getLong("order_id"),
                    ownerUuid = rs.getObject("owner_uuid", UUID::class.java),
                    itemId = rs.getString("item_id"),
                    initialDepositedQty = rs.getInt("initial_deposited_qty"),
                    remainingQty = rs.getInt("remaining_qty"),
                    status = EscrowStatus.valueOf(rs.getString("status"))
                )
            }
        }
    }

    suspend fun listActiveItems(): List<BazaarItemRecord> = db.readOnlyJdbc { conn ->
        conn.prepareStatement(
            "SELECT item_id, display_name, category, active FROM bazaar_items WHERE active = TRUE ORDER BY category ASC, display_name ASC, item_id ASC"
        ).use { stmt ->
            stmt.executeQuery().use { rs ->
                buildList {
                    while (rs.next()) {
                        add(
                            BazaarItemRecord(
                                itemId = rs.getString("item_id"),
                                displayName = rs.getString("display_name"),
                                category = rs.getString("category"),
                                active = rs.getBoolean("active")
                            )
                        )
                    }
                }
            }
        }
    }

    /**
     * Single read-only `LEFT JOIN + GROUP BY` market catalog query (`OPT-04`), replacing the
     * two separate `listActiveItems()` + `getAllOrderBookSummaries()` transactions.
     */
    suspend fun listActiveItemsWithOrderBookSummaries(): List<Pair<BazaarItemRecord, OrderBookSummary>> =
        db.readOnlyJdbc { conn ->
            val sql = """
                SELECT
                    bi.item_id,
                    bi.display_name,
                    bi.category,
                    bi.active,
                    MAX(CASE WHEN bo.side = 'BUY' THEN bo.unit_price END) AS best_buy_price,
                    MIN(CASE WHEN bo.side = 'SELL' THEN bo.unit_price END) AS best_sell_price,
                    COALESCE(SUM(CASE WHEN bo.side = 'BUY' THEN (bo.initial_amount - bo.filled_amount) ELSE 0 END), 0) AS total_buy_volume,
                    COALESCE(SUM(CASE WHEN bo.side = 'SELL' THEN (bo.initial_amount - bo.filled_amount) ELSE 0 END), 0) AS total_sell_volume
                FROM bazaar_items bi
                LEFT JOIN bazaar_orders bo ON bo.item_id = bi.item_id AND bo.status = 'ACTIVE'
                WHERE bi.active = TRUE
                GROUP BY bi.item_id, bi.display_name, bi.category, bi.active
                ORDER BY bi.category ASC, bi.display_name ASC, bi.item_id ASC
            """.trimIndent()
            conn.prepareStatement(sql).use { stmt ->
                stmt.executeQuery().use { rs ->
                    buildList {
                        while (rs.next()) {
                            val itemId = rs.getString("item_id")
                            val item = BazaarItemRecord(
                                itemId = itemId,
                                displayName = rs.getString("display_name"),
                                category = rs.getString("category"),
                                active = rs.getBoolean("active")
                            )
                            val summary = OrderBookSummary(
                                itemId = itemId,
                                bestBuyPrice = rs.getObject("best_buy_price")?.let { (it as Number).toLong() },
                                bestSellPrice = rs.getObject("best_sell_price")?.let { (it as Number).toLong() },
                                totalBuyVolume = rs.getLong("total_buy_volume"),
                                totalSellVolume = rs.getLong("total_sell_volume")
                            )
                            add(item to summary)
                        }
                    }
                }
            }
        }

    suspend fun getOrderBookSummary(itemId: String): OrderBookSummary = db.readOnlyJdbc { conn ->
        val sql = """
            SELECT
                MAX(CASE WHEN side = 'BUY' THEN unit_price END) AS best_buy_price,
                MIN(CASE WHEN side = 'SELL' THEN unit_price END) AS best_sell_price,
                COALESCE(SUM(CASE WHEN side = 'BUY' THEN (initial_amount - filled_amount) ELSE 0 END), 0) AS total_buy_volume,
                COALESCE(SUM(CASE WHEN side = 'SELL' THEN (initial_amount - filled_amount) ELSE 0 END), 0) AS total_sell_volume
            FROM bazaar_orders
            WHERE item_id = ? AND status = 'ACTIVE'
        """.trimIndent()
        conn.prepareStatement(sql).use { stmt ->
            stmt.setString(1, itemId)
            stmt.executeQuery().use { rs ->
                if (!rs.next()) {
                    OrderBookSummary(itemId, null, null, 0L, 0L)
                } else {
                    val bestBuy = rs.getObject("best_buy_price")?.let { (it as Number).toLong() }
                    val bestSell = rs.getObject("best_sell_price")?.let { (it as Number).toLong() }
                    // H-7: Read BIGINT SUM(...) via getLong so high aggregate order volume never throws 22003 DoS.
                    OrderBookSummary(
                        itemId = itemId,
                        bestBuyPrice = bestBuy,
                        bestSellPrice = bestSell,
                        totalBuyVolume = rs.getLong("total_buy_volume"),
                        totalSellVolume = rs.getLong("total_sell_volume")
                    )
                }
            }
        }
    }

    /**
     * Batched single-query order book summary for all active items (`M-8`, eliminates N+1 GUI queries).
     */
    suspend fun getAllOrderBookSummaries(): Map<String, OrderBookSummary> = db.readOnlyJdbc { conn ->
        val sql = """
            SELECT
                item_id,
                MAX(CASE WHEN side = 'BUY' THEN unit_price END) AS best_buy_price,
                MIN(CASE WHEN side = 'SELL' THEN unit_price END) AS best_sell_price,
                COALESCE(SUM(CASE WHEN side = 'BUY' THEN (initial_amount - filled_amount) ELSE 0 END), 0) AS total_buy_volume,
                COALESCE(SUM(CASE WHEN side = 'SELL' THEN (initial_amount - filled_amount) ELSE 0 END), 0) AS total_sell_volume
            FROM bazaar_orders
            WHERE status = 'ACTIVE'
            GROUP BY item_id
        """.trimIndent()
        conn.prepareStatement(sql).use { stmt ->
            stmt.executeQuery().use { rs ->
                buildMap {
                    while (rs.next()) {
                        val itemId = rs.getString("item_id")
                        val bestBuy = rs.getObject("best_buy_price")?.let { (it as Number).toLong() }
                        val bestSell = rs.getObject("best_sell_price")?.let { (it as Number).toLong() }
                        put(
                            itemId,
                            OrderBookSummary(
                                itemId = itemId,
                                bestBuyPrice = bestBuy,
                                bestSellPrice = bestSell,
                                totalBuyVolume = rs.getLong("total_buy_volume"),
                                totalSellVolume = rs.getLong("total_sell_volume")
                            )
                        )
                    }
                }
            }
        }
    }

    suspend fun getSettlementById(ownerUuid: UUID, settlementId: Long): BazaarSettlementRecord? = db.readOnlyJdbc { conn ->
        conn.prepareStatement(
            "SELECT * FROM bazaar_settlements WHERE id = ? AND owner_uuid = ?"
        ).use { stmt ->
            stmt.setLong(1, settlementId)
            stmt.setObject(2, ownerUuid)
            stmt.executeQuery().use { rs ->
                if (rs.next()) rs.toSettlementRecord() else null
            }
        }
    }

    suspend fun listAvailableSettlementsForOwner(
        ownerUuid: UUID,
        limit: Int = 200
    ): List<BazaarSettlementRecord> = db.dbQuery {
        val safeLimit = limit.coerceIn(1, 1_000)
        jdbcConnection().prepareStatement(
            "SELECT * FROM bazaar_settlements WHERE owner_uuid = ? AND status = 'AVAILABLE' ORDER BY created_at ASC, id ASC LIMIT ?"
        ).use { stmt ->
            stmt.setObject(1, ownerUuid)
            stmt.setInt(2, safeLimit)
            stmt.executeQuery().use { rs ->
                buildList {
                    while (rs.next()) add(rs.toSettlementRecord())
                }
            }
        }
    }


    suspend fun listActiveOrdersForOwner(
        ownerUuid: UUID,
        limit: Int = 200
    ): List<BazaarOrderRecord> = db.dbQuery {
        val safeLimit = limit.coerceIn(1, 1_000)
        jdbcConnection().prepareStatement(
            "SELECT * FROM bazaar_orders WHERE owner_uuid = ? AND status = 'ACTIVE' ORDER BY created_at DESC, id DESC LIMIT ?"
        ).use { stmt ->
            stmt.setObject(1, ownerUuid)
            stmt.setInt(2, safeLimit)
            stmt.executeQuery().use { rs ->
                buildList {
                    while (rs.next()) add(rs.toOrderRecord())
                }
            }
        }
    }

    suspend fun listSettlementsForOwner(
        ownerUuid: UUID,
        newestFirst: Boolean = false,
        limit: Int = 500
    ): List<BazaarSettlementRecord> = db.dbQuery {
        val direction = if (newestFirst) "DESC" else "ASC"
        val safeLimit = limit.coerceIn(1, 2_000)
        jdbcConnection().prepareStatement(
            "SELECT * FROM bazaar_settlements WHERE owner_uuid = ? ORDER BY created_at $direction, id $direction LIMIT ?"
        ).use { stmt ->
            stmt.setObject(1, ownerUuid)
            stmt.setInt(2, safeLimit)
            stmt.executeQuery().use { rs ->
                buildList {
                    while (rs.next()) add(rs.toSettlementRecord())
                }
            }
        }
    }

    /**
     * Loads settlements for the player's inbox GUI (`M-06`):
     * always sorts `AVAILABLE` and `DELIVERING` ahead of `DELIVERED` history so unclaimed items/coins
     * are never truncated behind >225 historical `DELIVERED` rows, and returns the exact `COUNT(*)`
     * of `AVAILABLE` settlements in PostgreSQL.
     */
    suspend fun listSettlementsForInbox(
        ownerUuid: UUID,
        limit: Int = 225
    ): Pair<List<BazaarSettlementRecord>, Int> = db.dbQuery {
        val conn = jdbcConnection()
        val safeLimit = limit.coerceIn(1, 2_000)
        val totalAvailable = conn.prepareStatement(
            "SELECT COUNT(*) FROM bazaar_settlements WHERE owner_uuid = ? AND status = 'AVAILABLE'"
        ).use { stmt ->
            stmt.setObject(1, ownerUuid)
            stmt.executeQuery().use { rs ->
                if (rs.next()) rs.getInt(1) else 0
            }
        }
        val rows = conn.prepareStatement(
            """
            SELECT *
            FROM bazaar_settlements
            WHERE owner_uuid = ?
            ORDER BY CASE status
                WHEN 'AVAILABLE' THEN 0
                WHEN 'DELIVERING' THEN 1
                ELSE 2
            END ASC, created_at DESC, id DESC
            LIMIT ?
            """.trimIndent()
        ).use { stmt ->
            stmt.setObject(1, ownerUuid)
            stmt.setInt(2, safeLimit)
            stmt.executeQuery().use { rs ->
                buildList {
                    while (rs.next()) add(rs.toSettlementRecord())
                }
            }
        }
        rows to totalAvailable
    }

    suspend fun listTradesForOrder(orderId: Long): List<BazaarTradeRecord> = db.dbQuery {
        jdbcConnection().prepareStatement(
            "SELECT * FROM bazaar_trades WHERE order_id = ? ORDER BY id ASC"
        ).use { stmt ->
            stmt.setLong(1, orderId)
            stmt.executeQuery().use { rs ->
                buildList {
                    while (rs.next()) add(rs.toTradeRecord())
                }
            }
        }
    }

    /**
     * Sums net BUY coins committed by [ownerUuid] per item in `[sinceInclusive, untilExclusive)` (`AUD-04`).
     * For cancelled BUY orders, only the actually filled quantity `(initial_amount - remaining_amount)` counts,
     * so order consolidation cancels never double-count refunded escrow while restart budget enforcement stays exact.
     */
    suspend fun sumCommittedBuyCoinsByItem(
        ownerUuid: UUID,
        sinceInclusive: java.time.Instant,
        untilExclusive: java.time.Instant
    ): Map<String, Long> = db.readOnlyJdbc { conn ->
        conn.prepareStatement(
            """
            SELECT item_id,
                   COALESCE(
                       SUM(
                           unit_price::NUMERIC * (
                               CASE WHEN status = 'CANCELLED'
                                   THEN filled_amount
                                   ELSE initial_amount
                               END
                           )::NUMERIC
                       ),
                       0
                   ) AS committed_coins
            FROM bazaar_orders
            WHERE owner_uuid = ?
              AND side = 'BUY'
              AND created_at >= ?
              AND created_at < ?
            GROUP BY item_id
            """.trimIndent()
        ).use { stmt ->
            stmt.setObject(1, ownerUuid)
            stmt.setTimestamp(2, java.sql.Timestamp.from(sinceInclusive))
            stmt.setTimestamp(3, java.sql.Timestamp.from(untilExclusive))
            stmt.executeQuery().use { rs ->
                buildMap {
                    while (rs.next()) {
                        val raw = rs.getBigDecimal("committed_coins")
                        val capped = if (raw == null) 0L
                        else if (raw > java.math.BigDecimal.valueOf(Long.MAX_VALUE)) Long.MAX_VALUE
                        else raw.toLong().coerceAtLeast(0L)
                        put(rs.getString("item_id"), capped)
                    }
                }
            }
        }
    }

}
