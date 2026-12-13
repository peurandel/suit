package prd.minecraft.suit.bazaar

import prd.minecraft.suit.config.DynamicParameterRegistry
import prd.minecraft.suit.core.SuitCoreRuntime
import prd.minecraft.suit.core.module.CapabilityRegistry
import prd.minecraft.suit.core.module.getCapability
import prd.minecraft.suit.core.persistence.MothershipTreasuryPort
import prd.minecraft.suit.database.DatabaseHandle
import prd.minecraft.suit.database.jdbcConnection
import java.math.BigDecimal
import java.math.RoundingMode

data class BazaarTreasurySweepResult(
    val tradesSwept: Int,
    val previousTradeId: Long,
    val newLastTradeId: Long,
    val totalFeesCoins: Long,
    val creditedToTreasuryCoins: Long,
    val burnedSinkCoins: Long
)

/**
 * Lossless, cursor-monotonic batch sweeper routing `bazaar_trades(trade_tax + storage_fee)` into
 * `mothership_treasury('MAIN')` without adding single-row contention on Bazaar matching hot paths (`INV-AUC-004`).
 *
 * When `:suit-mothership` ([MothershipTreasuryPort]) is unloaded, fees are safely finalized as deflationary sink
 * while advancing `last_trade_id` so restarts never double-count or stall.
 */
class BazaarTreasurySweepService(
    private val db: DatabaseHandle,
    private val capabilities: CapabilityRegistry = SuitCoreRuntime.capabilities,
    private val treasuryShareRateProvider: () -> Double = {
        DynamicParameterRegistry.snapshot().doubleOr("bazaar.treasury_share_rate", 1.0).coerceIn(0.0, 1.0)
    }
) {
    suspend fun sweepOnce(maxTradesPerBatch: Int = 500): BazaarTreasurySweepResult {
        val boundedBatch = maxTradesPerBatch.coerceIn(1, 5_000)

        // Fast read-only precheck so idle ticks do not acquire MAIN treasury FOR UPDATE lock.
        val hasPending = db.readOnlyJdbc { conn ->
            conn.prepareStatement(
                "SELECT 1 FROM bazaar_trades WHERE treasury_swept = FALSE LIMIT 1"
            ).use { st ->
                st.executeQuery().use { rs -> rs.next() }
            }
        }
        if (!hasPending) {
            return BazaarTreasurySweepResult(0, 0L, 0L, 0L, 0L, 0L)
        }

        val treasuryPort = capabilities.getCapability<MothershipTreasuryPort>()
        val shareRate = treasuryShareRateProvider().takeIf { it.isFinite() }?.coerceIn(0.0, 1.0) ?: 1.0

        return db.dbQuery {
            val conn = jdbcConnection()
            // Strict Lock DAG Level 2 -> Level 3: lock MAIN treasury BEFORE bazaar_treasury_sweeps!
            treasuryPort?.lockMainTreasuryInConnection(conn)

            conn.prepareStatement(
                "INSERT INTO bazaar_treasury_sweeps (sweep_id, last_trade_id, total_swept_coins) VALUES ('BAZAAR_MAIN', 0, 0) ON CONFLICT (sweep_id) DO NOTHING"
            ).use { it.executeUpdate() }

            val lastId = conn.prepareStatement(
                "SELECT last_trade_id FROM bazaar_treasury_sweeps WHERE sweep_id = 'BAZAAR_MAIN' FOR UPDATE"
            ).use { st ->
                st.executeQuery().use { rs ->
                    check(rs.next())
                    rs.getLong("last_trade_id")
                }
            }

            val sweptIds = ArrayList<Long>()
            var maxId = lastId
            var totalFees = 0L
            conn.prepareStatement(
                """
                SELECT id, (trade_tax + storage_fee) AS fee
                FROM bazaar_trades
                WHERE treasury_swept = FALSE
                ORDER BY id ASC
                LIMIT ?
                FOR UPDATE SKIP LOCKED
                """.trimIndent()
            ).use { st ->
                st.setInt(1, boundedBatch)
                st.executeQuery().use { rs ->
                    while (rs.next()) {
                        val id = rs.getLong("id")
                        sweptIds.add(id)
                        if (id > maxId) maxId = id
                        val fee = rs.getLong("fee").coerceAtLeast(0L)
                        totalFees = Math.addExact(totalFees, fee)
                    }
                }
            }

            if (sweptIds.isEmpty()) {
                return@dbQuery BazaarTreasurySweepResult(0, lastId, lastId, 0L, 0L, 0L)
            }

            val arr = conn.createArrayOf("bigint", sweptIds.toTypedArray())
            try {
                conn.prepareStatement(
                    "UPDATE bazaar_trades SET treasury_swept = TRUE WHERE id = ANY(?) AND treasury_swept = FALSE"
                ).use { st ->
                    st.setArray(1, arr)
                    st.executeUpdate()
                }
            } finally {
                runCatching { arr.free() }
            }

            val treasuryCredit = if (treasuryPort == null || totalFees <= 0L || shareRate <= 0.0) {
                0L
            } else if (shareRate >= 1.0) {
                totalFees
            } else {
                BigDecimal.valueOf(totalFees)
                    .multiply(BigDecimal.valueOf(shareRate))
                    .setScale(0, RoundingMode.FLOOR)
                    .toLong()
                    .coerceIn(0L, totalFees)
            }
            val burnedCoins = totalFees - treasuryCredit
            val nextLastTradeId = maxOf(lastId, maxId)

            if (treasuryCredit > 0L && treasuryPort != null) {
                treasuryPort.depositInConnection(
                    conn = conn,
                    sourceTag = "BAZAAR_SWEEP",
                    amount = treasuryCredit,
                    actorUuid = null,
                    referenceId = null,
                    reason = "Bazaar tax/storage sweep (${sweptIds.size} trades, maxId=#$nextLastTradeId)"
                )
            }

            conn.prepareStatement(
                """
                UPDATE bazaar_treasury_sweeps
                SET last_trade_id = GREATEST(last_trade_id, ?),
                    total_swept_coins = total_swept_coins + ?,
                    updated_at = NOW()
                WHERE sweep_id = 'BAZAAR_MAIN'
                """.trimIndent()
            ).use { st ->
                st.setLong(1, nextLastTradeId)
                st.setLong(2, treasuryCredit)
                st.executeUpdate()
            }

            BazaarTreasurySweepResult(
                tradesSwept = sweptIds.size,
                previousTradeId = lastId,
                newLastTradeId = nextLastTradeId,
                totalFeesCoins = totalFees,
                creditedToTreasuryCoins = treasuryCredit,
                burnedSinkCoins = burnedCoins
            )
        }
    }
}
