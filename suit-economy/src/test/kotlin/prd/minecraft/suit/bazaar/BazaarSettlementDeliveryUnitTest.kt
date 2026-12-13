package prd.minecraft.suit.bazaar

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.UUID

/**
 * Pure unit verification for [BazaarSettlementDelivery.executeItemClaimBatches] (`INV-CONS-006`, `INV-CNC-005`):
 * ensures `finishItemDeliveriesBatch` failure stops further batches immediately, records full per-settlement
 * audit tuples (`settlementId`, `deliveryToken`, `itemId`, `delivered`/`reserved`), and reports failure instead
 * of completion to the player.
 */
class BazaarSettlementDeliveryUnitTest {

    private fun itemSettlement(id: Long, ownerUuid: UUID, itemId: String, amount: Int): BazaarSettlementRecord =
        BazaarSettlementRecord(
            id = id,
            ownerUuid = ownerUuid,
            kind = SettlementKind.ITEM,
            reason = SettlementReason.MAKER_BUY_ITEMS,
            itemId = itemId,
            coinAmount = 0L,
            initialItemAmount = amount,
            itemAmount = amount,
            orderId = null,
            tradeId = null,
            parentSettlementId = null,
            status = SettlementStatus.AVAILABLE,
            deliveryToken = null,
            reservedAt = null,
            deliveredAt = null,
            createdAt = Instant.EPOCH
        )

    @Test
    fun `INV-CONS-006 finishItemDeliveriesBatch failure breaks immediately, audits every entry, and warns player`() = runBlocking {
        val owner = UUID.randomUUID()
        // 30 settlements (> CLAIM_BATCH_SIZE = 24) -> 2 batches if not stopped
        val records = (1L..30L).map { id ->
            itemSettlement(id, owner, if (id % 2L == 0L) "minecraft:iron_ingot" else "minecraft:diamond", 10)
        }
        val tokensById = records.associate { it.id to UUID.randomUUID() }
        var reserveCalls = 0
        var insertCalls = 0
        var loggedEntries: List<BazaarSettlementDelivery.BatchDeliveryAuditEntry> = emptyList()

        val summary = BazaarSettlementDelivery.executeItemClaimBatches(
            playerUuid = owner,
            itemSettlements = records,
            isShuttingDown = { false },
            checkZeroCapacityItems = { true to emptySet() },
            reserveBatch = { ids ->
                reserveCalls++
                ids.map { id ->
                    val rec = records.first { it.id == id }
                    ItemReservation(id, owner, rec.itemId!!, rec.itemAmount, tokensById.getValue(id))
                }
            },
            insertBatch = { reservations ->
                insertCalls++
                // Mix of full (10), partial (4), and zero (0) deliveries within batch 1
                val counts = IntArray(reservations.size) { idx ->
                    when (idx % 3) {
                        0 -> 10
                        1 -> 4
                        else -> 0
                    }
                }
                true to counts
            },
            finishBatch = {
                throw IllegalStateException("Simulated PostgreSQL connection reset")
            },
            onBatchConfirmError = { entries, _ ->
                loggedEntries = entries
            }
        )

        assertTrue(summary.dbConfirmFailed, "dbConfirmFailed must be set on finishItemDeliveriesBatch failure")
        assertTrue(summary.sessionValid, "Active player session must still receive warning feedback")
        assertEquals(1, reserveCalls, "Batch loop MUST break immediately and never reserve batch 2")
        assertEquals(1, insertCalls, "Batch loop MUST break immediately and never insert batch 2")
        assertEquals(BazaarSettlementDelivery.CLAIM_BATCH_SIZE, summary.failedAuditEntries.size)
        assertEquals(summary.failedAuditEntries, loggedEntries)

        val formattedAudit = BazaarSettlementDelivery.formatBatchAuditDetails(loggedEntries)
        for (idx in 0 until BazaarSettlementDelivery.CLAIM_BATCH_SIZE) {
            val expectedId = (idx + 1).toLong()
            val expectedDelivered = when (idx % 3) {
                0 -> 10
                1 -> 4
                else -> 0
            }
            val expectedItem = if (expectedId % 2L == 0L) "minecraft:iron_ingot" else "minecraft:diamond"
            val entry = loggedEntries[idx]
            assertEquals(expectedId, entry.settlementId)
            assertEquals(tokensById.getValue(expectedId), entry.deliveryToken)
            assertEquals(expectedItem, entry.itemId)
            assertEquals(expectedDelivered, entry.deliveredQuantity)
            assertEquals(10, entry.reservedQuantity)
            assertTrue(formattedAudit.contains("#$expectedId(token=${entry.deliveryToken}, item=$expectedItem, delivered=$expectedDelivered/10)"))
        }

        val playerMsg = BazaarSettlementDelivery.formatClaimAllOutcomeMessage(
            coinCount = 2,
            totalCoins = 500L,
            summary = summary
        )
        assertFalse(playerMsg.contains("수령 완료"), "Player must NOT be told claim succeeded on DB confirm error: $playerMsg")
        assertTrue(playerMsg.contains("#1") && playerMsg.contains("#24"), "Warning must include affected settlement IDs: $playerMsg")
    }

    @Test
    fun `executeItemClaimBatches succeeds across multiple batches and skips full items cleanly`() = runBlocking {
        val owner = UUID.randomUUID()
        val records = (1L..28L).map { id ->
            itemSettlement(id, owner, if (id <= 25L) "minecraft:iron_ingot" else "minecraft:gold_ingot", 16)
        }
        var reserveCalls = 0
        val finishedBatches = mutableListOf<List<Triple<Long, UUID, Int>>>()

        val summary = BazaarSettlementDelivery.executeItemClaimBatches(
            playerUuid = owner,
            itemSettlements = records,
            isShuttingDown = { false },
            checkZeroCapacityItems = { true to emptySet() },
            reserveBatch = { ids ->
                reserveCalls++
                ids.map { id ->
                    val rec = records.first { it.id == id }
                    ItemReservation(id, owner, rec.itemId!!, rec.itemAmount, UUID.randomUUID())
                }
            },
            insertBatch = { reservations ->
                // Iron fills up on the last item of batch 1; gold fits in batch 2
                val counts = IntArray(reservations.size) { idx ->
                    val res = reservations[idx]
                    if (res.itemId == "minecraft:iron_ingot" && idx == reservations.lastIndex) 8 else res.itemAmount
                }
                true to counts
            },
            finishBatch = { completions ->
                finishedBatches.add(completions)
            }
        )

        assertFalse(summary.dbConfirmFailed)
        assertTrue(summary.sessionValid)
        assertEquals(2, reserveCalls)
        assertEquals(2, finishedBatches.size)
        // Batch 1: 24 iron (23*16 + 8 = 376); Batch 2: iron #25 skipped via fullItemIds, 3 gold delivered (3*16 = 48)
        assertEquals(3, finishedBatches[1].size)
        assertEquals(376 + 48, summary.totalItemsDelivered)
        assertEquals(27, summary.itemClaimsCompleted)
        assertEquals(2, summary.itemClaimsSkipped)
        val okMsg = BazaarSettlementDelivery.formatClaimAllOutcomeMessage(1, 100L, summary)
        assertTrue(okMsg.contains("정산 일괄 수령 완료"))
        assertTrue(okMsg.contains("공간 부족 보류 2건"))
    }

    @Test
    fun `executeItemClaimBatches rethrows CancellationException from finishBatch`() {
        val owner = UUID.randomUUID()
        val records = listOf(itemSettlement(1L, owner, "minecraft:iron_ingot", 5))

        assertThrows(CancellationException::class.java) {
            runBlocking {
                BazaarSettlementDelivery.executeItemClaimBatches(
                    playerUuid = owner,
                    itemSettlements = records,
                    isShuttingDown = { false },
                    checkZeroCapacityItems = { true to emptySet() },
                    reserveBatch = { ids ->
                        ids.map { id -> ItemReservation(id, owner, "minecraft:iron_ingot", 5, UUID.randomUUID()) }
                    },
                    insertBatch = { reservations -> true to IntArray(reservations.size) { 5 } },
                    finishBatch = { throw CancellationException("shutdown") }
                )
            }
        }
    }

    @Test
    fun `executeItemClaimBatches aborts cleanly with reserveFailed=true when reserveBatch fails`() = runBlocking {
        val owner = UUID.randomUUID()
        val records = listOf(itemSettlement(1L, owner, "minecraft:diamond", 4))

        val summary = BazaarSettlementDelivery.executeItemClaimBatches(
            playerUuid = owner,
            itemSettlements = records,
            isShuttingDown = { false },
            checkZeroCapacityItems = { true to emptySet() },
            reserveBatch = { throw IllegalStateException("TRADE_FREEZE 활성") },
            insertBatch = { error("insertBatch must not be invoked when reserveBatch fails") },
            finishBatch = { error("finishBatch must not be invoked when reserveBatch fails") }
        )

        assertTrue(summary.reserveFailed)
        assertEquals("TRADE_FREEZE 활성", summary.reserveFailureReason)
        assertEquals(0, summary.itemClaimsCompleted)
        val msg = BazaarSettlementDelivery.formatClaimAllOutcomeMessage(1, 250L, summary)
        assertFalse(msg.contains("정산 일괄 수령 완료"))
        assertTrue(msg.contains("중단되었습니다") && msg.contains("TRADE_FREEZE 활성"))
    }
}
