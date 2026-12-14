package prd.minecraft.suit.newsquest

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import net.minecraft.ChatFormatting
import net.minecraft.core.registries.BuiltInRegistries
import net.minecraft.network.chat.Component
import net.minecraft.resources.Identifier
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.item.ItemStack
import prd.minecraft.suit.core.SuitCoreRuntime
import prd.minecraft.suit.core.economy.SuitEconomyApi
import prd.minecraft.suit.core.gui.SuitUiSounds
import prd.minecraft.suit.core.inventory.InventoryDelivery
import prd.minecraft.suit.core.persistence.MAX_STALE_AUDIT_MINUTES
import prd.minecraft.suit.core.persistence.StaleDeliveryEntry
import prd.minecraft.suit.core.persistence.StaleResolutionAction
import prd.minecraft.suit.database.DatabaseHandle
import prd.minecraft.suit.database.DatabaseManager
import prd.minecraft.suit.database.jdbcConnection
import prd.minecraft.suit.thread.ServerSessionGuard
import java.sql.ResultSet
import java.sql.Timestamp
import java.sql.Types
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

data class QuestDeliveryRefundRecord(
    val refundId: UUID,
    val ownerUuid: UUID,
    val contractId: UUID?,
    val itemId: String,
    val quantity: Int,
    val deliveryStatus: String,
    val deliveryToken: UUID?,
    val deliveryReservedAt: Instant?,
    val deliveredAt: Instant?,
    val reason: String,
    val createdAt: Instant
)

/**
 * Durable 3-step delivery refund service for failed/disconnected `/quest deliver` item returns
 * (`quest_delivery_refunds`, `news_quest V4`, `INV-CONS-001`, `INV-CNC-003`, `INV-CNC-005`).
 */
class QuestDeliveryRefundService(
    private val db: DatabaseHandle
) {
    suspend fun recordRefundAvailable(
        ownerUuid: UUID,
        contractId: UUID?,
        itemId: String,
        quantity: Int,
        reason: String,
        nowOverride: Instant? = null
    ): UUID {
        require(quantity > 0) { "quantity must be positive, got $quantity" }
        val cleanItemId = itemId.trim()
        require(cleanItemId.isNotEmpty()) { "itemId must not be blank" }
        val refundId = UUID.randomUUID()
        val nowTs = Timestamp.from(nowOverride ?: Instant.now())
        db.dbQuery {
            val conn = jdbcConnection()
            SuitEconomyApi.ensureUserRow(conn, ownerUuid)
            SuitEconomyApi.lockUserForNoKeyUpdate(conn, ownerUuid)
            conn.prepareStatement(
                """
                INSERT INTO quest_delivery_refunds (
                    refund_id, owner_uuid, contract_id, item_id, quantity,
                    delivery_status, delivery_token, delivery_reserved_at, delivered_at, reason, created_at
                ) VALUES (?, ?, ?, ?, ?, 'AVAILABLE', NULL, NULL, NULL, ?, ?)
                """.trimIndent()
            ).use { st ->
                st.setObject(1, refundId)
                st.setObject(2, ownerUuid)
                if (contractId != null) st.setObject(3, contractId) else st.setNull(3, Types.OTHER)
                st.setString(4, cleanItemId.take(128))
                st.setInt(5, quantity)
                st.setString(6, reason.trim().take(128))
                st.setTimestamp(7, nowTs)
                st.executeUpdate()
            }
        }
        return refundId
    }

    suspend fun summarizeForOwner(ownerUuid: UUID): Triple<Int, Int, Int> = db.readOnlyJdbc { conn ->
        conn.prepareStatement(
            """
            SELECT
                COUNT(*) FILTER (WHERE delivery_status = 'AVAILABLE') AS avail_rows,
                COALESCE(SUM(quantity) FILTER (WHERE delivery_status = 'AVAILABLE'), 0) AS avail_qty,
                COUNT(*) FILTER (WHERE delivery_status = 'DELIVERING') AS stale_cnt
            FROM quest_delivery_refunds
            WHERE owner_uuid = ?
            """.trimIndent()
        ).use { st ->
            st.setObject(1, ownerUuid)
            st.executeQuery().use { rs ->
                if (rs.next()) {
                    Triple(rs.getInt("avail_rows"), rs.getInt("avail_qty"), rs.getInt("stale_cnt"))
                } else {
                    Triple(0, 0, 0)
                }
            }
        }
    }

    suspend fun reserveNextAvailable(
        ownerUuid: UUID,
        nowOverride: Instant? = null
    ): QuestDeliveryRefundRecord? {
        val token = UUID.randomUUID()
        val nowTs = Timestamp.from(nowOverride ?: Instant.now())
        return db.dbQuery {
            val conn = jdbcConnection()
            SuitEconomyApi.ensureUserRow(conn, ownerUuid)
            SuitEconomyApi.lockUserForNoKeyUpdate(conn, ownerUuid)
            val candidateId = conn.prepareStatement(
                """
                SELECT refund_id
                FROM quest_delivery_refunds
                WHERE owner_uuid = ? AND delivery_status = 'AVAILABLE'
                ORDER BY created_at ASC, refund_id ASC
                LIMIT 1
                FOR UPDATE SKIP LOCKED
                """.trimIndent()
            ).use { st ->
                st.setObject(1, ownerUuid)
                st.executeQuery().use { rs -> if (rs.next()) rs.getObject("refund_id", UUID::class.java) else null }
            } ?: return@dbQuery null

            conn.prepareStatement(
                """
                UPDATE quest_delivery_refunds
                SET delivery_status = 'DELIVERING',
                    delivery_token = ?,
                    delivery_reserved_at = ?
                WHERE refund_id = ? AND delivery_status = 'AVAILABLE'
                RETURNING *
                """.trimIndent()
            ).use { st ->
                st.setObject(1, token)
                st.setTimestamp(2, nowTs)
                st.setObject(3, candidateId)
                st.executeQuery().use { rs -> if (rs.next()) rs.toRefundRecord() else null }
            }
        }
    }

    suspend fun finishDelivery(
        refundId: UUID,
        deliveryToken: UUID,
        deliveredQuantity: Int,
        nowOverride: Instant? = null
    ): Boolean {
        val nowTs = Timestamp.from(nowOverride ?: Instant.now())
        return db.dbQuery {
            val conn = jdbcConnection()
            val row = conn.prepareStatement(
                """
                SELECT * FROM quest_delivery_refunds
                WHERE refund_id = ? AND delivery_status = 'DELIVERING' AND delivery_token = ?
                FOR UPDATE
                """.trimIndent()
            ).use { st ->
                st.setObject(1, refundId)
                st.setObject(2, deliveryToken)
                st.executeQuery().use { rs -> if (rs.next()) rs.toRefundRecord() else null }
            } ?: return@dbQuery false

            when {
                deliveredQuantity <= 0 -> {
                    conn.prepareStatement(
                        """
                        UPDATE quest_delivery_refunds
                        SET delivery_status = 'AVAILABLE',
                            delivery_token = NULL,
                            delivery_reserved_at = NULL
                        WHERE refund_id = ? AND delivery_status = 'DELIVERING' AND delivery_token = ?
                        """.trimIndent()
                    ).use { st ->
                        st.setObject(1, refundId)
                        st.setObject(2, deliveryToken)
                        st.executeUpdate() == 1
                    }
                }

                deliveredQuantity >= row.quantity -> {
                    conn.prepareStatement(
                        """
                        UPDATE quest_delivery_refunds
                        SET delivery_status = 'DELIVERED',
                            delivery_token = NULL,
                            delivery_reserved_at = NULL,
                            delivered_at = ?
                        WHERE refund_id = ? AND delivery_status = 'DELIVERING' AND delivery_token = ?
                        """.trimIndent()
                    ).use { st ->
                        st.setTimestamp(1, nowTs)
                        st.setObject(2, refundId)
                        st.setObject(3, deliveryToken)
                        st.executeUpdate() == 1
                    }
                }

                else -> {
                    conn.prepareStatement(
                        """
                        UPDATE quest_delivery_refunds
                        SET quantity = quantity - ?,
                            delivery_status = 'AVAILABLE',
                            delivery_token = NULL,
                            delivery_reserved_at = NULL
                        WHERE refund_id = ? AND delivery_status = 'DELIVERING' AND delivery_token = ?
                        """.trimIndent()
                    ).use { st ->
                        st.setInt(1, deliveredQuantity)
                        st.setObject(2, refundId)
                        st.setObject(3, deliveryToken)
                        st.executeUpdate() == 1
                    }
                }
            }
        }
    }

    suspend fun findStaleDeliveries(
        staleThresholdMinutes: Long,
        nowOverride: Instant? = null
    ): List<StaleDeliveryEntry> {
        val clamped = staleThresholdMinutes.coerceIn(0L, MAX_STALE_AUDIT_MINUTES)
        val cutoff = Timestamp.from((nowOverride ?: Instant.now()).minusSeconds(clamped * 60L))
        return db.readOnlyJdbc { conn ->
            conn.prepareStatement(
                """
                SELECT refund_id, owner_uuid, item_id, quantity, delivery_reserved_at
                FROM quest_delivery_refunds
                WHERE delivery_status = 'DELIVERING'
                  AND delivery_reserved_at IS NOT NULL
                  AND delivery_reserved_at < ?
                ORDER BY delivery_reserved_at ASC
                LIMIT 200
                """.trimIndent()
            ).use { st ->
                st.setTimestamp(1, cutoff)
                st.executeQuery().use { rs ->
                    buildList {
                        while (rs.next()) {
                            val id = rs.getObject("refund_id", UUID::class.java)
                            val owner = rs.getObject("owner_uuid", UUID::class.java)
                            val item = rs.getString("item_id")
                            val qty = rs.getInt("quantity")
                            val reservedAt = rs.getTimestamp("delivery_reserved_at")?.toInstant()
                            add(
                                StaleDeliveryEntry(
                                    domain = "quest-delivery-refund",
                                    summary = "questRefund=$id | owner=$owner | item=$item x$qty | reservedAt=$reservedAt",
                                    recordKey = id.toString(),
                                    reservedAt = reservedAt
                                )
                            )
                        }
                    }
                }
            }
        }
    }

    suspend fun resolveStaleDelivery(
        refundId: UUID,
        action: StaleResolutionAction,
        minAgeMinutes: Long,
        nowOverride: Instant? = null
    ): Boolean {
        val clamped = minAgeMinutes.coerceIn(0L, MAX_STALE_AUDIT_MINUTES)
        val now = nowOverride ?: Instant.now()
        val cutoff = Timestamp.from(now.minusSeconds(clamped * 60L))
        val nowTs = Timestamp.from(now)
        return db.dbQuery {
            val conn = jdbcConnection()
            when (action) {
                StaleResolutionAction.CONFIRM_DELIVERED -> conn.prepareStatement(
                    """
                    UPDATE quest_delivery_refunds
                    SET delivery_status = 'DELIVERED',
                        delivery_token = NULL,
                        delivery_reserved_at = NULL,
                        delivered_at = ?
                    WHERE refund_id = ?
                      AND delivery_status = 'DELIVERING'
                      AND delivery_reserved_at IS NOT NULL
                      AND delivery_reserved_at <= ?
                    """.trimIndent()
                ).use { st ->
                    st.setTimestamp(1, nowTs)
                    st.setObject(2, refundId)
                    st.setTimestamp(3, cutoff)
                    st.executeUpdate() == 1
                }

                StaleResolutionAction.REOPEN_AVAILABLE -> conn.prepareStatement(
                    """
                    UPDATE quest_delivery_refunds
                    SET delivery_status = 'AVAILABLE',
                        delivery_token = NULL,
                        delivery_reserved_at = NULL
                    WHERE refund_id = ?
                      AND delivery_status = 'DELIVERING'
                      AND delivery_reserved_at IS NOT NULL
                      AND delivery_reserved_at <= ?
                    """.trimIndent()
                ).use { st ->
                    st.setObject(1, refundId)
                    st.setTimestamp(2, cutoff)
                    st.executeUpdate() == 1
                }
            }
        }
    }

    private fun ResultSet.toRefundRecord(): QuestDeliveryRefundRecord = QuestDeliveryRefundRecord(
        refundId = getObject("refund_id", UUID::class.java),
        ownerUuid = getObject("owner_uuid", UUID::class.java),
        contractId = getObject("contract_id", UUID::class.java),
        itemId = getString("item_id"),
        quantity = getInt("quantity"),
        deliveryStatus = getString("delivery_status"),
        deliveryToken = getObject("delivery_token", UUID::class.java),
        deliveryReservedAt = getTimestamp("delivery_reserved_at")?.toInstant(),
        deliveredAt = getTimestamp("delivered_at")?.toInstant(),
        reason = getString("reason") ?: "",
        createdAt = getTimestamp("created_at").toInstant()
    )

    companion object {
        private val inFlightClaims = ConcurrentHashMap.newKeySet<UUID>()

        fun clearInFlightForShutdown() {
            inFlightClaims.clear()
        }

        fun claimAllRefundsForPlayer(player: ServerPlayer, onComplete: () -> Unit = {}) {
            val playerUuid = player.uuid
            if (SuitCoreRuntime.isShuttingDown || !ServerSessionGuard.isLivePlayer(player)) {
                onComplete()
                return
            }
            val handle = DatabaseManager.handleOrNull() ?: run {
                player.sendSystemMessage(Component.literal("[퀘스트 수령함] 서버 저장소가 준비되지 않았습니다.").withStyle(ChatFormatting.RED))
                onComplete()
                return
            }
            if (!inFlightClaims.add(playerUuid)) {
                player.sendSystemMessage(Component.literal("[퀘스트 수령함] 이미 반환 물품을 수령하고 있습니다.").withStyle(ChatFormatting.YELLOW))
                onComplete()
                return
            }
            val server = player.level().server
            val service = QuestDeliveryRefundService(handle)
            SuitCoreRuntime.ioScope.launch {
                var totalClaimedQty = 0
                var totalClaimedBatches = 0
                var blockedByInventory = false
                try {
                    while (!SuitCoreRuntime.isShuttingDown) {
                        val reserved = service.reserveNextAvailable(playerUuid) ?: break
                        val token = reserved.deliveryToken ?: break
                        val itemIdent = Identifier.tryParse(reserved.itemId)
                        val itemOpt = if (itemIdent != null) {
                            BuiltInRegistries.ITEM.getOptional(itemIdent)
                        } else {
                            java.util.Optional.empty()
                        }
                        if (itemOpt.isEmpty) {
                            withContext(NonCancellable) {
                                service.finishDelivery(reserved.refundId, token, 0)
                            }
                            break
                        }
                        val targetItem = itemOpt.get()
                        val deliveryDeferred = CompletableDeferred<Int>()
                        try {
                            ServerSessionGuard.runWithSessionCheck(
                                runtime = ServerSessionGuard.minecraftRuntime(server),
                                playerUuid = playerUuid,
                                expectedSession = player,
                                onValidSession = { live ->
                                    if (!ServerSessionGuard.isLivePlayer(live)) {
                                        0
                                    } else {
                                        var remaining = reserved.quantity
                                        var inserted = 0
                                        val template = ItemStack(targetItem)
                                        val maxStack = template.maxStackSize.coerceAtLeast(1)
                                        while (remaining > 0) {
                                            val chunk = minOf(remaining, maxStack)
                                            val res = InventoryDelivery.insertUpTo(live.inventory, template.copyWithCount(chunk), chunk)
                                            inserted += res.inserted
                                            remaining -= res.inserted
                                            if (res.remainder > 0) break
                                        }
                                        if (inserted > 0) {
                                            live.inventory.setChanged()
                                        }
                                        inserted
                                    }
                                },
                                onInvalidSession = { 0 },
                                onResult = { _, qty -> deliveryDeferred.complete(qty) }
                            )
                        } catch (ex: Exception) {
                            deliveryDeferred.complete(0)
                            withContext(NonCancellable) {
                                service.finishDelivery(reserved.refundId, token, 0)
                            }
                            throw ex
                        }

                        val deliveredQty = withContext(NonCancellable) {
                            val qty = deliveryDeferred.await()
                            service.finishDelivery(reserved.refundId, token, qty)
                            qty
                        }
                        if (deliveredQty > 0) {
                            totalClaimedQty += deliveredQty
                            totalClaimedBatches++
                        }
                        if (deliveredQty < reserved.quantity) {
                            blockedByInventory = true
                            break
                        }
                    }

                    ServerSessionGuard.runOnValidatedPlayer(server, playerUuid, player) { live ->
                        when {
                            totalClaimedQty > 0 && !blockedByInventory -> {
                                SuitUiSounds.playSuccess(live)
                                live.sendSystemMessage(
                                    Component.literal("[퀘스트 수령함] 미지급 반환 물품 ${totalClaimedBatches}건(총 ${totalClaimedQty}개)을 모두 수령했습니다.")
                                        .withStyle(ChatFormatting.GREEN)
                                )
                            }
                            totalClaimedQty > 0 && blockedByInventory -> {
                                SuitUiSounds.playToggle(live)
                                live.sendSystemMessage(
                                    Component.literal("[퀘스트 수령함] ${totalClaimedQty}개를 수령했습니다. 인벤토리 공간이 부족해 잔여 물품은 `/claim`에 보관됩니다.")
                                        .withStyle(ChatFormatting.YELLOW)
                                )
                            }
                            blockedByInventory -> {
                                SuitUiSounds.playError(live)
                                live.sendSystemMessage(
                                    Component.literal("[퀘스트 수령함] 인벤토리 공간이 부족합니다. 칸을 비운 뒤 다시 `/claim`을 시도해 주세요.")
                                        .withStyle(ChatFormatting.RED)
                                )
                            }
                        }
                        onComplete()
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (ex: Exception) {
                    SuitCoreRuntime.logger.error("Failed claiming quest delivery refunds for {}", playerUuid, ex)
                    ServerSessionGuard.runOnValidatedPlayer(server, playerUuid, player) { live ->
                        live.sendSystemMessage(
                            Component.literal("[퀘스트 수령함] 반환 물품 수령 중 오류가 발생했습니다.").withStyle(ChatFormatting.RED)
                        )
                        onComplete()
                    }
                } finally {
                    inFlightClaims.remove(playerUuid)
                }
            }
        }
    }
}
