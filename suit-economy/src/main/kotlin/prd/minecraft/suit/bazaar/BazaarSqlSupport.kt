package prd.minecraft.suit.bazaar

import prd.minecraft.suit.config.DynamicParameterRegistry
import prd.minecraft.suit.core.economy.SuitEconomyApi
import java.sql.Connection
import java.sql.ResultSet
import java.sql.Timestamp
import java.sql.Types
import java.time.Clock
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID

/**
 * Shared PostgreSQL JDBC statements, batch helpers, and row mappers for [BazaarService] (`ADR-020` M1).
 */
internal class BazaarSqlSupport(
    private val clock: Clock
) {
    fun requireActiveItem(conn: Connection, itemId: String) {
        conn.prepareStatement("SELECT active FROM bazaar_items WHERE item_id = ?").use { stmt ->
            stmt.setString(1, itemId)
            stmt.executeQuery().use { rs ->
                require(rs.next() && rs.getBoolean("active")) { "Unknown or inactive bazaar item: $itemId" }
            }
        }
    }

    fun lockUserBalance(conn: Connection, userUuid: UUID): Long =
        SuitEconomyApi.lockBalanceForNoKeyUpdate(conn, userUuid) ?: error("User not found: $userUuid")

    fun insertOrder(
        conn: Connection,
        ownerUuid: UUID,
        itemId: String,
        side: OrderSide,
        unitPrice: Long,
        quantity: Int
    ): BazaarOrderRecord {
        val nowInstant = clock.instant()
        val ttlDays = DynamicParameterRegistry.snapshot().intOr("bazaar.order_ttl_days", 14).coerceIn(1, 90)
        val now = Timestamp.from(nowInstant)
        val expiresAt = Timestamp.from(nowInstant.plus(ttlDays.toLong(), ChronoUnit.DAYS))
        val sql = """
            INSERT INTO bazaar_orders (owner_uuid, item_id, side, unit_price, initial_amount, filled_amount, status, created_at, updated_at, expires_at)
            VALUES (?, ?, ?, ?, ?, 0, 'ACTIVE', ?, ?, ?)
            RETURNING *
        """.trimIndent()
        return conn.prepareStatement(sql).use { stmt ->
            stmt.setObject(1, ownerUuid)
            stmt.setString(2, itemId)
            stmt.setString(3, side.name)
            stmt.setLong(4, unitPrice)
            stmt.setInt(5, quantity)
            stmt.setTimestamp(6, now)
            stmt.setTimestamp(7, now)
            stmt.setTimestamp(8, expiresAt)
            stmt.executeQuery().use { rs ->
                check(rs.next()) { "Expected RETURNING row from bazaar_orders insert" }
                rs.toOrderRecord()
            }
        }
    }

    fun insertEscrowLedger(
        conn: Connection,
        orderId: Long,
        ownerUuid: UUID,
        itemId: String,
        quantity: Int
    ) {
        val now = Timestamp.from(clock.instant())
        val sql = """
            INSERT INTO bazaar_escrow_ledger (order_id, owner_uuid, item_id, initial_deposited_qty, remaining_qty, status, created_at, updated_at)
            VALUES (?, ?, ?, ?, ?, 'LOCKED', ?, ?)
        """.trimIndent()
        conn.prepareStatement(sql).use { stmt ->
            stmt.setLong(1, orderId)
            stmt.setObject(2, ownerUuid)
            stmt.setString(3, itemId)
            stmt.setInt(4, quantity)
            stmt.setInt(5, quantity)
            stmt.setTimestamp(6, now)
            stmt.setTimestamp(7, now)
            stmt.executeUpdate()
        }
    }

    data class PendingOrderFill(
        val order: BazaarOrderRecord,
        val fillQty: Int,
        val newFilled: Int,
        val newStatus: OrderStatus,
        val totalPrice: Long,
        val storageFee: Long,
        val tradeTax: Long,
        val netProceeds: Long
    )

    fun consumeEscrowLedger(conn: Connection, orderId: Long, consumedQty: Int) {
        // O-05: Parent order row is already locked FOR UPDATE; collapse SELECT+UPDATE to 1 conditional UPDATE.
        val sql = """
            UPDATE bazaar_escrow_ledger
            SET remaining_qty = remaining_qty - ?,
                status = CASE WHEN remaining_qty - ? = 0 THEN 'CONSUMED' ELSE 'LOCKED' END,
                updated_at = NOW()
            WHERE order_id = ? AND remaining_qty >= ?
        """.trimIndent()
        conn.prepareStatement(sql).use { stmt ->
            stmt.setInt(1, consumedQty)
            stmt.setInt(2, consumedQty)
            stmt.setLong(3, orderId)
            stmt.setInt(4, consumedQty)
            check(stmt.executeUpdate() == 1) {
                "Escrow underflow or missing SELL escrow ledger for order $orderId (consumedQty=$consumedQty)"
            }
        }
    }

    fun releaseEscrowLedger(conn: Connection, orderId: Long, expectedRemaining: Int) {
        // O-05: Parent order row is already locked FOR UPDATE; collapse SELECT+UPDATE to 1 conditional UPDATE.
        val sql = """
            UPDATE bazaar_escrow_ledger
            SET remaining_qty = 0, status = 'RELEASED', updated_at = NOW()
            WHERE order_id = ? AND remaining_qty = ?
        """.trimIndent()
        conn.prepareStatement(sql).use { stmt ->
            stmt.setLong(1, orderId)
            stmt.setInt(2, expectedRemaining)
            check(stmt.executeUpdate() == 1) {
                "Escrow mismatch or missing SELL escrow ledger on cancel for order $orderId (expected=$expectedRemaining)"
            }
        }
    }

    fun batchUpdateOrderFills(conn: Connection, fills: List<PendingOrderFill>) {
        if (fills.size == 1) {
            val f = fills[0]
            updateOrderFill(conn, f.order.id, f.newFilled, f.newStatus)
            return
        }
        conn.prepareStatement(
            "UPDATE bazaar_orders SET filled_amount = ?, status = ?, updated_at = NOW() WHERE id = ? AND status = 'ACTIVE'"
        ).use { stmt ->
            for (f in fills) {
                stmt.setInt(1, f.newFilled)
                stmt.setString(2, f.newStatus.name)
                stmt.setLong(3, f.order.id)
                stmt.addBatch()
            }
            val counts = stmt.executeBatch()
            for (i in counts.indices) {
                check(counts[i] == 1) { "Concurrent modification detected on order ${fills[i].order.id}" }
            }
        }
    }

    fun batchConsumeEscrowLedgers(conn: Connection, fills: List<PendingOrderFill>) {
        if (fills.size == 1) {
            val f = fills[0]
            consumeEscrowLedger(conn, f.order.id, f.fillQty)
            return
        }
        val sql = """
            UPDATE bazaar_escrow_ledger
            SET remaining_qty = remaining_qty - ?,
                status = CASE WHEN remaining_qty - ? = 0 THEN 'CONSUMED' ELSE 'LOCKED' END,
                updated_at = NOW()
            WHERE order_id = ? AND remaining_qty >= ?
        """.trimIndent()
        conn.prepareStatement(sql).use { stmt ->
            for (f in fills) {
                stmt.setInt(1, f.fillQty)
                stmt.setInt(2, f.fillQty)
                stmt.setLong(3, f.order.id)
                stmt.setInt(4, f.fillQty)
                stmt.addBatch()
            }
            val counts = stmt.executeBatch()
            for (i in counts.indices) {
                check(counts[i] == 1) { "Escrow underflow or missing SELL escrow ledger for order ${fills[i].order.id}" }
            }
        }
    }

    fun insertTradesBatch(
        conn: Connection,
        itemId: String,
        takerUuid: UUID,
        makerSide: OrderSide,
        fills: List<PendingOrderFill>,
        createdAt: Instant
    ): List<BazaarTradeRecord> {
        if (fills.size == 1) {
            val f = fills[0]
            return listOf(
                insertTrade(
                    conn = conn,
                    orderId = f.order.id,
                    itemId = itemId,
                    makerUuid = f.order.ownerUuid,
                    takerUuid = takerUuid,
                    makerSide = makerSide,
                    quantity = f.fillQty,
                    unitPrice = f.order.unitPrice,
                    totalPrice = f.totalPrice,
                    storageFee = f.storageFee,
                    tradeTax = f.tradeTax,
                    createdAt = createdAt
                )
            )
        }
        val n = fills.size
        val orderIds = Array<Any>(n) { fills[it].order.id }
        val makerUuids = Array<Any>(n) { fills[it].order.ownerUuid }
        val quantities = Array<Any>(n) { fills[it].fillQty }
        val unitPrices = Array<Any>(n) { fills[it].order.unitPrice }
        val totalPrices = Array<Any>(n) { fills[it].totalPrice }
        val storageFees = Array<Any>(n) { fills[it].storageFee }
        val tradeTaxes = Array<Any>(n) { fills[it].tradeTax }

        val sql = """
            INSERT INTO bazaar_trades (
                order_id, item_id, maker_uuid, taker_uuid, maker_side,
                quantity, unit_price, total_price, storage_fee, trade_tax, created_at
            )
            SELECT t.order_id, ?, t.maker_uuid, ?, ?, t.quantity, t.unit_price, t.total_price, t.storage_fee, t.trade_tax, ?
            FROM UNNEST(?::bigint[], ?::uuid[], ?::int4[], ?::bigint[], ?::bigint[], ?::bigint[], ?::bigint[])
                 WITH ORDINALITY AS t(order_id, maker_uuid, quantity, unit_price, total_price, storage_fee, trade_tax, ord)
            ORDER BY t.ord
            RETURNING *
        """.trimIndent()

        return conn.prepareStatement(sql).use { stmt ->
            stmt.setString(1, itemId)
            stmt.setObject(2, takerUuid)
            stmt.setString(3, makerSide.name)
            stmt.setTimestamp(4, Timestamp.from(createdAt))
            stmt.setArray(5, conn.createArrayOf("bigint", orderIds))
            stmt.setArray(6, conn.createArrayOf("uuid", makerUuids))
            stmt.setArray(7, conn.createArrayOf("int4", quantities))
            stmt.setArray(8, conn.createArrayOf("bigint", unitPrices))
            stmt.setArray(9, conn.createArrayOf("bigint", totalPrices))
            stmt.setArray(10, conn.createArrayOf("bigint", storageFees))
            stmt.setArray(11, conn.createArrayOf("bigint", tradeTaxes))
            stmt.executeQuery().use { rs ->
                val out = ArrayList<BazaarTradeRecord>(n)
                while (rs.next()) out.add(rs.toTradeRecord())
                check(out.size == n) { "Expected $n trade rows from UNNEST batch insert, got ${out.size}" }
                out
            }
        }
    }

    fun batchInsertCoinSettlements(
        conn: Connection,
        fills: List<PendingOrderFill>,
        batchTrades: List<BazaarTradeRecord>,
        createdAt: Instant
    ) {
        val sql = """
            INSERT INTO bazaar_settlements (owner_uuid, kind, reason, coin_amount, initial_item_amount, item_amount, order_id, trade_id, status, created_at)
            VALUES (?, 'COIN', ?, ?, 0, 0, ?, ?, 'AVAILABLE', ?)
        """.trimIndent()
        val ts = Timestamp.from(createdAt)
        var added = 0
        conn.prepareStatement(sql).use { stmt ->
            for (i in fills.indices) {
                val f = fills[i]
                if (f.netProceeds <= 0L) continue
                stmt.setObject(1, f.order.ownerUuid)
                stmt.setString(2, SettlementReason.MAKER_SELL_PROCEEDS.name)
                stmt.setLong(3, f.netProceeds)
                stmt.setLong(4, f.order.id)
                stmt.setLong(5, batchTrades[i].id)
                stmt.setTimestamp(6, ts)
                stmt.addBatch()
                added++
            }
            if (added > 0) stmt.executeBatch()
        }
    }

    fun batchInsertItemSettlements(
        conn: Connection,
        itemId: String,
        fills: List<PendingOrderFill>,
        batchTrades: List<BazaarTradeRecord>,
        createdAt: Instant
    ) {
        val sql = """
            INSERT INTO bazaar_settlements (
                owner_uuid, kind, reason, item_id, coin_amount, initial_item_amount, item_amount,
                order_id, trade_id, parent_settlement_id, status, created_at
            )
            VALUES (?, 'ITEM', ?, ?, 0, ?, ?, ?, ?, NULL, 'AVAILABLE', ?)
        """.trimIndent()
        val ts = Timestamp.from(createdAt)
        conn.prepareStatement(sql).use { stmt ->
            for (i in fills.indices) {
                val f = fills[i]
                stmt.setObject(1, f.order.ownerUuid)
                stmt.setString(2, SettlementReason.MAKER_BUY_ITEMS.name)
                stmt.setString(3, itemId)
                stmt.setInt(4, f.fillQty)
                stmt.setInt(5, f.fillQty)
                stmt.setLong(6, f.order.id)
                stmt.setLong(7, batchTrades[i].id)
                stmt.setTimestamp(8, ts)
                stmt.addBatch()
            }
            stmt.executeBatch()
        }
    }

    fun countActiveOrdersForOwner(conn: Connection, ownerUuid: UUID): Int =
        conn.prepareStatement(
            "SELECT COUNT(*) FROM bazaar_orders WHERE owner_uuid = ? AND status = 'ACTIVE'"
        ).use { stmt ->
            stmt.setObject(1, ownerUuid)
            stmt.executeQuery().use { rs ->
                if (rs.next()) rs.getInt(1) else 0
            }
        }

    fun lockActiveOrders(
        conn: Connection,
        itemId: String,
        side: OrderSide,
        maxUnitPrice: Long?,
        minUnitPrice: Long?,
        excludeOwnerUuid: UUID? = null,
        afterOrder: BazaarOrderRecord? = null,
        limit: Int = BazaarService.ORDER_MATCH_BATCH_SIZE
    ): List<BazaarOrderRecord> {
        val priceOrder = if (side == OrderSide.SELL) "ASC" else "DESC"
        val priceCmp = if (side == OrderSide.SELL) ">" else "<"
        val filterClause = buildString {
            if (excludeOwnerUuid != null) append(" AND owner_uuid <> ?")
            if (maxUnitPrice != null) append(" AND unit_price <= ?")
            if (minUnitPrice != null) append(" AND unit_price >= ?")
            if (afterOrder != null) {
                // H-03: Strictly monotonic keyset cursor eliminates multi-batch AB-BA deadlocks (40P01)
                append(" AND (unit_price $priceCmp ? OR (unit_price = ? AND (created_at > ? OR (created_at = ? AND id > ?))))")
            }
        }
        val sql = """
            SELECT *
            FROM bazaar_orders
            WHERE item_id = ? AND side = ? AND status = 'ACTIVE'$filterClause
            ORDER BY unit_price $priceOrder, created_at ASC, id ASC
            LIMIT ?
            FOR UPDATE
        """.trimIndent()

        return conn.prepareStatement(sql).use { stmt ->
            var idx = 1
            stmt.setString(idx++, itemId)
            stmt.setString(idx++, side.name)
            if (excludeOwnerUuid != null) stmt.setObject(idx++, excludeOwnerUuid)
            if (maxUnitPrice != null) stmt.setLong(idx++, maxUnitPrice)
            if (minUnitPrice != null) stmt.setLong(idx++, minUnitPrice)
            if (afterOrder != null) {
                val ts = Timestamp.from(afterOrder.createdAt)
                stmt.setLong(idx++, afterOrder.unitPrice)
                stmt.setLong(idx++, afterOrder.unitPrice)
                stmt.setTimestamp(idx++, ts)
                stmt.setTimestamp(idx++, ts)
                stmt.setLong(idx++, afterOrder.id)
            }
            stmt.setInt(idx, limit.coerceAtLeast(1))
            stmt.executeQuery().use { rs ->
                buildList {
                    while (rs.next()) add(rs.toOrderRecord())
                }
            }
        }
    }

    fun updateOrderFill(conn: Connection, orderId: Long, newFilled: Int, newStatus: OrderStatus) {
        conn.prepareStatement(
            "UPDATE bazaar_orders SET filled_amount = ?, status = ?, updated_at = NOW() WHERE id = ? AND status = 'ACTIVE'"
        ).use { stmt ->
            stmt.setInt(1, newFilled)
            stmt.setString(2, newStatus.name)
            stmt.setLong(3, orderId)
            check(stmt.executeUpdate() == 1) { "Concurrent modification detected on order $orderId" }
        }
    }

    fun insertTrade(
        conn: Connection,
        orderId: Long,
        itemId: String,
        makerUuid: UUID,
        takerUuid: UUID,
        makerSide: OrderSide,
        quantity: Int,
        unitPrice: Long,
        totalPrice: Long,
        storageFee: Long,
        tradeTax: Long = 0L,
        createdAt: Instant
    ): BazaarTradeRecord {
        val sql = """
            INSERT INTO bazaar_trades (order_id, item_id, maker_uuid, taker_uuid, maker_side, quantity, unit_price, total_price, storage_fee, trade_tax, created_at)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            RETURNING *
        """.trimIndent()
        return conn.prepareStatement(sql).use { stmt ->
            stmt.setLong(1, orderId)
            stmt.setString(2, itemId)
            stmt.setObject(3, makerUuid)
            stmt.setObject(4, takerUuid)
            stmt.setString(5, makerSide.name)
            stmt.setInt(6, quantity)
            stmt.setLong(7, unitPrice)
            stmt.setLong(8, totalPrice)
            stmt.setLong(9, storageFee)
            stmt.setLong(10, tradeTax)
            stmt.setTimestamp(11, Timestamp.from(createdAt))
            stmt.executeQuery().use { rs ->
                check(rs.next()) { "Expected RETURNING row from bazaar_trades insert" }
                rs.toTradeRecord()
            }
        }
    }

    fun insertCoinSettlement(
        conn: Connection,
        ownerUuid: UUID,
        reason: SettlementReason,
        coinAmount: Long,
        orderId: Long?,
        tradeId: Long?
    ): Long {
        val sql = """
            INSERT INTO bazaar_settlements (owner_uuid, kind, reason, coin_amount, initial_item_amount, item_amount, order_id, trade_id, status, created_at)
            VALUES (?, 'COIN', ?, ?, 0, 0, ?, ?, 'AVAILABLE', ?)
            RETURNING id
        """.trimIndent()
        return conn.prepareStatement(sql).use { stmt ->
            stmt.setObject(1, ownerUuid)
            stmt.setString(2, reason.name)
            stmt.setLong(3, coinAmount)
            if (orderId != null) stmt.setLong(4, orderId) else stmt.setNull(4, Types.BIGINT)
            if (tradeId != null) stmt.setLong(5, tradeId) else stmt.setNull(5, Types.BIGINT)
            stmt.setTimestamp(6, Timestamp.from(clock.instant()))
            stmt.executeQuery().use { rs ->
                check(rs.next()) { "Expected RETURNING id from coin settlement insert" }
                rs.getLong("id")
            }
        }
    }

    fun ensureUserRow(conn: Connection, userUuid: UUID) =
        SuitEconomyApi.ensureUserRow(conn, userUuid)

    fun insertDeliveringItemSettlement(
        conn: Connection,
        ownerUuid: UUID,
        reason: SettlementReason,
        itemId: String,
        quantity: Int,
        orderId: Long?,
        tradeId: Long?,
        deliveryToken: UUID,
        reservedAt: Instant
    ): Long {
        val sql = """
            INSERT INTO bazaar_settlements (
                owner_uuid, kind, reason, item_id, coin_amount, initial_item_amount, item_amount,
                order_id, trade_id, parent_settlement_id, status, delivery_token, reserved_at, created_at
            )
            VALUES (?, 'ITEM', ?, ?, 0, ?, ?, ?, ?, NULL, 'DELIVERING', ?, ?, ?)
            RETURNING id
        """.trimIndent()
        val ts = Timestamp.from(reservedAt)
        return conn.prepareStatement(sql).use { stmt ->
            stmt.setObject(1, ownerUuid)
            stmt.setString(2, reason.name)
            stmt.setString(3, itemId)
            stmt.setInt(4, quantity)
            stmt.setInt(5, quantity)
            if (orderId != null) stmt.setLong(6, orderId) else stmt.setNull(6, Types.BIGINT)
            if (tradeId != null) stmt.setLong(7, tradeId) else stmt.setNull(7, Types.BIGINT)
            stmt.setObject(8, deliveryToken)
            stmt.setTimestamp(9, ts)
            stmt.setTimestamp(10, ts)
            stmt.executeQuery().use { rs ->
                check(rs.next()) { "Expected RETURNING id from delivering item settlement insert" }
                rs.getLong("id")
            }
        }
    }

    fun insertItemSettlement(
        conn: Connection,
        ownerUuid: UUID,
        reason: SettlementReason,
        itemId: String,
        quantity: Int,
        orderId: Long?,
        tradeId: Long?,
        parentSettlementId: Long?
    ): Long {
        val sql = """
            INSERT INTO bazaar_settlements (
                owner_uuid, kind, reason, item_id, coin_amount, initial_item_amount, item_amount,
                order_id, trade_id, parent_settlement_id, status, created_at
            )
            VALUES (?, 'ITEM', ?, ?, 0, ?, ?, ?, ?, ?, 'AVAILABLE', ?)
            RETURNING id
        """.trimIndent()
        return conn.prepareStatement(sql).use { stmt ->
            stmt.setObject(1, ownerUuid)
            stmt.setString(2, reason.name)
            stmt.setString(3, itemId)
            stmt.setInt(4, quantity)
            stmt.setInt(5, quantity)
            if (orderId != null) stmt.setLong(6, orderId) else stmt.setNull(6, Types.BIGINT)
            if (tradeId != null) stmt.setLong(7, tradeId) else stmt.setNull(7, Types.BIGINT)
            if (parentSettlementId != null) stmt.setLong(8, parentSettlementId) else stmt.setNull(8, Types.BIGINT)
            stmt.setTimestamp(9, Timestamp.from(clock.instant()))
            stmt.executeQuery().use { rs ->
                check(rs.next()) { "Expected RETURNING id from item settlement insert" }
                rs.getLong("id")
            }
        }
    }

    fun insertSellIdempotencyKey(
        conn: Connection,
        idempotencyKey: UUID,
        ownerUuid: UUID,
        operation: BazaarSellOperationKind,
        itemId: String,
        requestedQuantity: Int,
        filledQuantity: Int,
        totalEarned: Long,
        unfilledQuantity: Int,
        orderId: Long?,
        returnSettlementId: Long?,
        createdAt: Instant
    ) {
        val sql = """
            INSERT INTO bazaar_idempotency_keys (
                idempotency_key, owner_uuid, operation, item_id,
                requested_quantity, filled_quantity, total_earned, unfilled_quantity,
                order_id, return_settlement_id, created_at
            )
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
        """.trimIndent()
        conn.prepareStatement(sql).use { stmt ->
            stmt.setObject(1, idempotencyKey)
            stmt.setObject(2, ownerUuid)
            stmt.setString(3, operation.name)
            stmt.setString(4, itemId)
            stmt.setInt(5, requestedQuantity)
            stmt.setInt(6, filledQuantity)
            stmt.setLong(7, totalEarned)
            stmt.setInt(8, unfilledQuantity)
            if (orderId != null) stmt.setLong(9, orderId) else stmt.setNull(9, Types.BIGINT)
            if (returnSettlementId != null) stmt.setLong(10, returnSettlementId) else stmt.setNull(10, Types.BIGINT)
            stmt.setTimestamp(11, Timestamp.from(createdAt))
            stmt.executeUpdate()
        }
    }

    fun findCommittedSellOperationTx(
        conn: Connection,
        ownerUuid: UUID,
        idempotencyKey: UUID
    ): CommittedSellOperation? {
        val sql = """
            SELECT k.idempotency_key, k.owner_uuid, k.operation, k.item_id,
                   k.requested_quantity, k.filled_quantity, k.total_earned, k.unfilled_quantity,
                   k.order_id, k.return_settlement_id,
                   s.status AS settlement_status, s.item_amount AS settlement_item_amount,
                   s.delivery_token AS settlement_delivery_token
            FROM bazaar_idempotency_keys k
            LEFT JOIN bazaar_settlements s ON s.id = k.return_settlement_id
            WHERE k.idempotency_key = ? AND k.owner_uuid = ?
        """.trimIndent()
        return conn.prepareStatement(sql).use { stmt ->
            stmt.setObject(1, idempotencyKey)
            stmt.setObject(2, ownerUuid)
            stmt.executeQuery().use { rs ->
                if (!rs.next()) return null
                val itemId = rs.getString("item_id")
                val returnSettlementId = rs.getObject("return_settlement_id")?.let { (it as Number).toLong() }
                val settlementStatus = rs.getString("settlement_status")
                val deliveryToken = rs.getObject("settlement_delivery_token")?.let { it as UUID }
                val reservation = if (
                    returnSettlementId != null &&
                    settlementStatus == SettlementStatus.DELIVERING.name &&
                    deliveryToken != null
                ) {
                    ItemReservation(
                        settlementId = returnSettlementId,
                        ownerUuid = ownerUuid,
                        itemId = itemId,
                        itemAmount = rs.getInt("settlement_item_amount"),
                        deliveryToken = deliveryToken
                    )
                } else {
                    null
                }
                CommittedSellOperation(
                    idempotencyKey = rs.getObject("idempotency_key", UUID::class.java),
                    ownerUuid = rs.getObject("owner_uuid", UUID::class.java),
                    operation = BazaarSellOperationKind.valueOf(rs.getString("operation")),
                    itemId = itemId,
                    requestedQuantity = rs.getInt("requested_quantity"),
                    filledQuantity = rs.getInt("filled_quantity"),
                    totalEarned = rs.getLong("total_earned"),
                    unfilledQuantity = rs.getInt("unfilled_quantity"),
                    orderId = rs.getObject("order_id")?.let { (it as Number).toLong() },
                    returnReservation = reservation
                )
            }
        }
    }

    fun getOrderTx(conn: Connection, orderId: Long): BazaarOrderRecord? =
        conn.prepareStatement("SELECT * FROM bazaar_orders WHERE id = ?").use { stmt ->
            stmt.setLong(1, orderId)
            stmt.executeQuery().use { rs ->
                if (rs.next()) rs.toOrderRecord() else null
            }
        }

}

internal fun ResultSet.toOrderRecord(): BazaarOrderRecord = BazaarOrderRecord(
    id = getLong("id"),
    ownerUuid = getObject("owner_uuid", UUID::class.java),
    itemId = getString("item_id"),
    side = OrderSide.valueOf(getString("side")),
    unitPrice = getLong("unit_price"),
    initialAmount = getInt("initial_amount"),
    filledAmount = getInt("filled_amount"),
    status = OrderStatus.valueOf(getString("status")),
    createdAt = getTimestamp("created_at").toInstant(),
    updatedAt = getTimestamp("updated_at").toInstant(),
    expiresAt = runCatching { getTimestamp("expires_at")?.toInstant() }.getOrNull()
)

internal fun ResultSet.toTradeRecord(): BazaarTradeRecord = BazaarTradeRecord(
    id = getLong("id"),
    orderId = getLong("order_id"),
    itemId = getString("item_id"),
    makerUuid = getObject("maker_uuid", UUID::class.java),
    takerUuid = getObject("taker_uuid", UUID::class.java),
    makerSide = OrderSide.valueOf(getString("maker_side")),
    quantity = getInt("quantity"),
    unitPrice = getLong("unit_price"),
    totalPrice = getLong("total_price"),
    storageFee = getLong("storage_fee"),
    tradeTax = getLong("trade_tax"),
    createdAt = getTimestamp("created_at").toInstant()
)

internal fun ResultSet.toSettlementRecord(): BazaarSettlementRecord = BazaarSettlementRecord(
    id = getLong("id"),
    ownerUuid = getObject("owner_uuid", UUID::class.java),
    kind = SettlementKind.valueOf(getString("kind")),
    reason = SettlementReason.valueOf(getString("reason")),
    itemId = getString("item_id"),
    coinAmount = getLong("coin_amount"),
    initialItemAmount = getInt("initial_item_amount"),
    itemAmount = getInt("item_amount"),
    orderId = getObject("order_id")?.let { (it as Number).toLong() },
    tradeId = getObject("trade_id")?.let { (it as Number).toLong() },
    parentSettlementId = getObject("parent_settlement_id")?.let { (it as Number).toLong() },
    status = SettlementStatus.valueOf(getString("status")),
    deliveryToken = getObject("delivery_token")?.let { it as UUID },
    reservedAt = getTimestamp("reserved_at")?.toInstant(),
    deliveredAt = getTimestamp("delivered_at")?.toInstant(),
    createdAt = getTimestamp("created_at").toInstant()
)
