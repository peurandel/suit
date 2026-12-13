package prd.minecraft.suit.economy

import prd.minecraft.suit.auction.AuctionService
import prd.minecraft.suit.config.DynamicParameterRegistry
import prd.minecraft.suit.core.persistence.EconomyAnomalyAlert
import prd.minecraft.suit.core.persistence.OpsAnomalyDetectorPort
import prd.minecraft.suit.core.persistence.OpsAuditContributorPort
import prd.minecraft.suit.core.persistence.OpsAuditSection
import prd.minecraft.suit.core.persistence.BazaarPartQuotePort
import prd.minecraft.suit.database.DatabaseHandle
import java.sql.Timestamp
import java.time.Instant
import java.util.UUID

/**
 * Contributes Bazaar + Auction anomaly rules to `:suit-ops` [OpsEconomyAnomalyMonitor] without cross-module SQL coupling (`ADR-027`).
 */
class EconomyAnomalyDetector : OpsAnomalyDetectorPort {
    override val detectorId: String = "suit-economy"

    override suspend fun detectAnomalies(handle: DatabaseHandle, now: Instant): List<EconomyAnomalyAlert> {
        val alerts = ArrayList<EconomyAnomalyAlert>()
        val coinThreshold = DynamicParameterRegistry.snapshot()
            .longOr("ops.anomaly.coin_spike_threshold", DEFAULT_COIN_SPIKE_THRESHOLD)
            .coerceAtLeast(10_000L)
        val priceDeviationMinTotal = DynamicParameterRegistry.snapshot()
            .longOr("ops.anomaly.price_deviation_min_total", DEFAULT_PRICE_DEVIATION_MIN_TOTAL)
            .coerceAtLeast(1_000L)
        val spikeWindowStart = now.minusSeconds(15L * 60L)
        val tradeLookbackStart = now.minusSeconds(24L * 3600L)
        val recentTradeStart = now.minusSeconds(10L * 60L)

        handle.readOnlyJdbc { conn ->
            // Rule 1: Single-account 15-minute Bazaar + Auction coin settlement spike.
            conn.prepareStatement(
                """
                WITH combined AS (
                    SELECT owner_uuid, coin_amount
                    FROM bazaar_settlements
                    WHERE kind = 'COIN' AND created_at >= ?
                    UNION ALL
                    SELECT owner_uuid, coin_amount
                    FROM auction_deliveries
                    WHERE kind = 'COIN' AND created_at >= ?
                )
                SELECT owner_uuid, SUM(coin_amount) AS total_coins
                FROM combined
                GROUP BY owner_uuid
                HAVING SUM(coin_amount) >= ?
                ORDER BY total_coins DESC
                LIMIT 5
                """.trimIndent()
            ).use { st ->
                val ts = Timestamp.from(spikeWindowStart)
                st.setTimestamp(1, ts)
                st.setTimestamp(2, ts)
                st.setLong(3, coinThreshold)
                st.executeQuery().use { rs ->
                    while (rs.next()) {
                        val uuid = rs.getObject("owner_uuid", UUID::class.java)
                        val sum = rs.getLong("total_coins")
                        alerts.add(
                            EconomyAnomalyAlert(
                                alertKey = "COIN_SPIKE:$uuid",
                                ruleId = "COIN_SETTLEMENT_SPIKE",
                                severity = "WARN",
                                summary = "15분 코인 정산 급증: 계정 $uuid (+${sum} 코인, 임계=${coinThreshold})",
                                details = "bazaar_settlements + auction_deliveries 합산 (경보 전용)"
                            )
                        )
                    }
                }
            }

            // Rule 2: Bazaar trades with >= 10x deviation above trailing 24h average AND high total value.
            conn.prepareStatement(
                """
                WITH avg_24h AS (
                    SELECT item_id,
                           (SUM(total_price)::DOUBLE PRECISION / NULLIF(SUM(quantity), 0)) AS avg_unit_price
                    FROM bazaar_trades
                    WHERE created_at >= ?
                    GROUP BY item_id
                    HAVING SUM(quantity) > 0
                )
                SELECT t.id, t.item_id, t.maker_uuid, t.taker_uuid, t.unit_price, t.total_price, a.avg_unit_price
                FROM bazaar_trades t
                JOIN avg_24h a ON a.item_id = t.item_id
                WHERE t.created_at >= ?
                  AND t.total_price >= ?
                  AND a.avg_unit_price > 0
                  AND t.unit_price >= a.avg_unit_price * 10.0
                ORDER BY t.total_price DESC
                LIMIT 5
                """.trimIndent()
            ).use { st ->
                st.setTimestamp(1, Timestamp.from(tradeLookbackStart))
                st.setTimestamp(2, Timestamp.from(recentTradeStart))
                st.setLong(3, priceDeviationMinTotal)
                st.executeQuery().use { rs ->
                    while (rs.next()) {
                        val tradeId = rs.getLong("id")
                        val itemId = rs.getString("item_id")
                        val unitPrice = rs.getLong("unit_price")
                        val totalPrice = rs.getLong("total_price")
                        val avgPrice = rs.getDouble("avg_unit_price").toLong().coerceAtLeast(1L)
                        alerts.add(
                            EconomyAnomalyAlert(
                                alertKey = "BAZAAR_10X_TRADE:$tradeId",
                                ruleId = "BAZAAR_PRICE_DEVIATION_10X",
                                severity = "HIGH",
                                summary = "바자 10배 이상 고가 체결: #$tradeId $itemId 단가=$unitPrice (24h평균≈$avgPrice, 총액=$totalPrice)",
                                details = "maker=${rs.getObject("maker_uuid")} taker=${rs.getObject("taker_uuid")}"
                            )
                        )
                    }
                }
            }
        }
        return alerts
    }

    companion object {
        const val DEFAULT_COIN_SPIKE_THRESHOLD: Long = 1_000_000L
        const val DEFAULT_PRICE_DEVIATION_MIN_TOTAL: Long = 100_000L
    }
}

/**
 * Contributes Bazaar + Auction summary lines to `/ops audit <player> [days]` (`ADR-027`).
 */
class EconomyAuditContributor : OpsAuditContributorPort {
    override val domainId: String = "economy"
    override val order: Int = 10

    override suspend fun collectPlayerAudit(handle: DatabaseHandle, targetUuid: UUID, since: Instant): OpsAuditSection {
        val sinceTs = Timestamp.from(since)
        val lines = handle.readOnlyJdbc { conn ->
            val out = ArrayList<String>()
            conn.prepareStatement(
                """
                SELECT COUNT(*) AS cnt, COALESCE(SUM(total_price), 0) AS volume
                FROM bazaar_trades
                WHERE created_at >= ? AND (maker_uuid = ? OR taker_uuid = ?)
                """.trimIndent()
            ).use { st ->
                st.setTimestamp(1, sinceTs)
                st.setObject(2, targetUuid)
                st.setObject(3, targetUuid)
                st.executeQuery().use { rs ->
                    if (rs.next()) {
                        out.add("바자 체결: ${rs.getInt("cnt")}건 | 총 거래액=${rs.getLong("volume")} 코인")
                    }
                }
            }

            conn.prepareStatement(
                """
                SELECT
                    COUNT(*) FILTER (WHERE seller_uuid = ? AND created_at >= ?) AS listed_cnt,
                    COUNT(*) FILTER (WHERE buyer_uuid = ? AND status = 'SOLD' AND settled_at >= ?) AS won_cnt,
                    COUNT(*) FILTER (WHERE seller_uuid = ? AND status = 'ACTIVE') AS active_cnt
                FROM auction_listings
                WHERE (seller_uuid = ? AND (created_at >= ? OR status = 'ACTIVE'))
                   OR (buyer_uuid = ? AND status = 'SOLD' AND settled_at >= ?)
                """.trimIndent()
            ).use { st ->
                st.setObject(1, targetUuid)
                st.setTimestamp(2, sinceTs)
                st.setObject(3, targetUuid)
                st.setTimestamp(4, sinceTs)
                st.setObject(5, targetUuid)
                st.setObject(6, targetUuid)
                st.setTimestamp(7, sinceTs)
                st.setObject(8, targetUuid)
                st.setTimestamp(9, sinceTs)
                st.executeQuery().use { rs ->
                    if (rs.next()) {
                        out.add(
                            "경매장: 등록 ${rs.getInt("listed_cnt")}건 (현재 활성 ${rs.getInt("active_cnt")}건) | 낙찰 ${rs.getInt("won_cnt")}건"
                        )
                    }
                }
            }

            conn.prepareStatement(
                """
                SELECT COUNT(*) AS bid_cnt, COALESCE(MAX(bid_amount), 0) AS max_bid
                FROM auction_bids
                WHERE bidder_uuid = ? AND created_at >= ?
                """.trimIndent()
            ).use { st ->
                st.setObject(1, targetUuid)
                st.setTimestamp(2, sinceTs)
                st.executeQuery().use { rs ->
                    if (rs.next()) {
                        out.add("경매 입찰: ${rs.getInt("bid_cnt")}회 (최고가=${rs.getLong("max_bid")} 코인)")
                    }
                }
            }
            out
        }
        return OpsAuditSection(domainId = domainId, title = "바자 · 경매 거래 요약", lines = lines)
    }
}

/**
 * Queries lowest active Bazaar SELL ask prices per itemId for Track B Showroom part cost quotes (`ADR-027`).
 */
class BazaarQuoteProvider : BazaarPartQuotePort {
    override suspend fun quoteLowestSellPrices(handle: DatabaseHandle, itemIds: List<String>): Map<String, Long> {
        val cleanIds = itemIds.map { it.trim().lowercase() }.filter { it.isNotBlank() }.distinct()
        if (cleanIds.isEmpty()) return emptyMap()
        return handle.readOnlyJdbc { conn ->
            val arr = conn.createArrayOf("varchar", cleanIds.toTypedArray())
            try {
                conn.prepareStatement(
                    """
                    SELECT item_id, MIN(unit_price) AS min_sell_price
                    FROM bazaar_orders
                    WHERE item_id = ANY(?) AND side = 'SELL' AND status = 'ACTIVE'
                    GROUP BY item_id
                    """.trimIndent()
                ).use { st ->
                    st.setArray(1, arr)
                    st.executeQuery().use { rs ->
                        val result = LinkedHashMap<String, Long>()
                        while (rs.next()) {
                            result[rs.getString("item_id")] = rs.getLong("min_sell_price")
                        }
                        result
                    }
                }
            } finally {
                runCatching { arr.free() }
            }
        }
    }
}
