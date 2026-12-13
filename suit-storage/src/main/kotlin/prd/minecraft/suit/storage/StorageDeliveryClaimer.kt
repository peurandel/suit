package prd.minecraft.suit.storage

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import net.minecraft.ChatFormatting
import net.minecraft.core.registries.BuiltInRegistries
import net.minecraft.network.chat.Component
import net.minecraft.resources.Identifier
import net.minecraft.server.MinecraftServer
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.Items
import prd.minecraft.suit.core.SuitCoreRuntime
import prd.minecraft.suit.core.inventory.InventoryDelivery
import prd.minecraft.suit.database.DatabaseManager
import prd.minecraft.suit.thread.ServerSessionGuard
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Coordinates safe sequential delivery of `AVAILABLE` rows from `storage_deliveries` via
 * `AVAILABLE -> DELIVERING -> DELIVERED` (`INV-STR-001`, `INV-CNC-003 ~ 005`, `INV-CLM-001`).
 */
object StorageDeliveryClaimer {
    private val activePlayers = ConcurrentHashMap.newKeySet<UUID>()

    fun clearForShutdown() {
        activePlayers.clear()
    }

    fun triggerClaimAll(player: ServerPlayer, onComplete: () -> Unit = {}) {
        if (SuitCoreRuntime.isShuttingDown || !ServerSessionGuard.isLivePlayer(player)) {
            onComplete()
            return
        }
        val handle = DatabaseManager.handleOrNull() ?: run {
            player.sendSystemMessage(Component.literal("[Cargo] 데이터베이스가 아직 준비되지 않았습니다.").withStyle(ChatFormatting.RED))
            onComplete()
            return
        }
        val playerUuid = player.uuid
        if (!activePlayers.add(playerUuid)) {
            player.sendSystemMessage(Component.literal("[Cargo] 이미 카고 수령이 진행 중입니다.").withStyle(ChatFormatting.YELLOW))
            onComplete()
            return
        }

        val server = player.level().server
        val lookup = player.level().registryAccess()
        SuitCoreRuntime.ioScope.launch {
            try {
                val service = StorageService(handle)
                val rows = handle.readOnlyJdbc { conn ->
                    conn.prepareStatement(
                        """
                        SELECT *
                        FROM storage_deliveries
                        WHERE actor_uuid = ? AND status = 'AVAILABLE' AND resource_kind = 'ITEM_STACK'
                        ORDER BY created_at ASC, delivery_id ASC
                        LIMIT 200
                        """.trimIndent()
                    ).use { st ->
                        st.setObject(1, playerUuid)
                        st.executeQuery().use { rs ->
                            buildList {
                                while (rs.next()) {
                                    add(
                                        Triple(
                                            rs.getObject("delivery_id", UUID::class.java),
                                            rs.getString("resource_kind"),
                                            rs.getString("resource_key") to rs.getInt("quantity")
                                        )
                                    )
                                }
                            }
                        }
                    }
                }

                if (rows.isEmpty()) {
                    notifyOnValidated(server, playerUuid, player, "[Cargo] 수령 가능한 대기 카고 물품이 없습니다.", ChatFormatting.GRAY, onComplete)
                    return@launch
                }

                var deliveredEntries = 0
                var totalQty = 0
                var deferredEntries = 0
                var sessionValid = true
                var dbConfirmFailed = false

                for ((index, entry) in rows.withIndex()) {
                    if (SuitCoreRuntime.isShuttingDown || !sessionValid) {
                        deferredEntries += (rows.size - index)
                        break
                    }
                    val (deliveryId, _, _) = entry
                    val res = try {
                        service.reserveAvailableDelivery(playerUuid, deliveryId)
                    } catch (ex: IllegalStateException) {
                        notifyOnValidated(server, playerUuid, player, "[Cargo] ${ex.message}", ChatFormatting.RED, onComplete)
                        return@launch
                    } ?: continue

                    if (SuitCoreRuntime.isShuttingDown) {
                        service.finishDelivery(res.deliveryId, res.deliveryToken, 0)
                        deferredEntries += (rows.size - index)
                        break
                    }

                    val (stillValid, insertedQty) = awaitOnValidated(server, playerUuid, player) { live ->
                        if (SuitCoreRuntime.isShuttingDown) {
                            0
                        } else {
                            val stackTemplate = resolveTemplate(res, lookup)
                            if (stackTemplate.isEmpty) {
                                0
                            } else {
                                val r = InventoryDelivery.insertUpTo(live.inventory, stackTemplate, res.quantity)
                                live.inventoryMenu.broadcastChanges()
                                r.inserted
                            }
                        }
                    }

                    var ackOk = false
                    var lastErr: Exception? = null
                    for (attempt in 1..3) {
                        try {
                            val completion = service.finishDelivery(res.deliveryId, res.deliveryToken, insertedQty)
                            if (completion != null) {
                                ackOk = true
                                lastErr = null
                            } else {
                                lastErr = IllegalStateException("finishDelivery returned null for ${res.deliveryId}")
                            }
                            break
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (ex: Exception) {
                            lastErr = ex
                            if (attempt < 3) delay(attempt * 150L)
                        }
                    }
                    if (!ackOk || lastErr != null) {
                        SuitCoreRuntime.logger.error(
                            "CRITICAL: storage finishDelivery failed (deliveryId={}, token={}, inserted={})",
                            res.deliveryId, res.deliveryToken, insertedQty, lastErr
                        )
                        dbConfirmFailed = true
                        break
                    }

                    if (insertedQty > 0) {
                        deliveredEntries++
                        totalQty += insertedQty
                    } else {
                        deferredEntries++
                    }
                    if (!stillValid) {
                        sessionValid = false
                        deferredEntries += (rows.size - index - 1)
                        break
                    }
                }

                if (sessionValid && !SuitCoreRuntime.isShuttingDown) {
                    val msg = if (dbConfirmFailed) {
                        "[Cargo] 카고 수령 DB 확정 기록 중 오류가 발생했습니다. 관리자에게 문의하세요."
                    } else {
                        val suffix = if (deferredEntries > 0) " (공간 부족/미지원 보류 ${deferredEntries}건)" else ""
                        "[Cargo] 대기 카고 수령 완료: ${deliveredEntries}건 (총 ${totalQty}개 지급)$suffix"
                    }
                    val color = if (dbConfirmFailed) ChatFormatting.RED else if (deliveredEntries > 0) ChatFormatting.GREEN else ChatFormatting.YELLOW
                    notifyOnValidated(server, playerUuid, player, msg, color, onComplete)
                } else {
                    runCatching { server.execute { onComplete() } }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (ex: Exception) {
                SuitCoreRuntime.logger.error("StorageDeliveryClaimer failed for {}", playerUuid, ex)
                notifyOnValidated(server, playerUuid, player, "[Cargo] 카고 수령 중 오류가 발생했습니다.", ChatFormatting.RED, onComplete)
            } finally {
                activePlayers.remove(playerUuid)
            }
        }
    }

    private fun resolveTemplate(
        res: StorageReservation,
        lookup: net.minecraft.core.HolderLookup.Provider
    ): ItemStack {
        if (res.resourceKind != StorageResourceKind.ITEM_STACK) {
            return ItemStack.EMPTY
        }
        if (res.payloadBytes.isNotEmpty()) {
            val decoded = NbtStorageCodec.decodeStackBytes(res.payloadBytes, lookup)
            if (!decoded.isEmpty) return decoded
        }
        val id = Identifier.tryParse(res.resourceKey.trim().lowercase()) ?: return ItemStack.EMPTY
        val item = BuiltInRegistries.ITEM.getValue(id)
        return if (item == Items.AIR) ItemStack.EMPTY else ItemStack(item, 1)
    }

    private fun notifyOnValidated(
        server: MinecraftServer,
        playerUuid: UUID,
        expected: ServerPlayer,
        msg: String,
        color: ChatFormatting,
        onComplete: () -> Unit
    ) {
        ServerSessionGuard.runWithSessionCheck(
            runtime = ServerSessionGuard.minecraftRuntime(server),
            playerUuid = playerUuid,
            expectedSession = expected,
            onValidSession = { live ->
                live.sendSystemMessage(Component.literal(msg).withStyle(color))
            },
            onInvalidSession = {}
        ) { _, _ ->
            onComplete()
        }
    }

    private suspend fun awaitOnValidated(
        server: MinecraftServer,
        playerUuid: UUID,
        expected: ServerPlayer,
        block: (ServerPlayer) -> Int
    ): Pair<Boolean, Int> {
        val def = CompletableDeferred<Pair<Boolean, Int>>()
        ServerSessionGuard.runWithSessionCheck(
            runtime = ServerSessionGuard.minecraftRuntime(server),
            playerUuid = playerUuid,
            expectedSession = expected,
            onValidSession = { active ->
                try {
                    block(active)
                } catch (ex: Throwable) {
                    def.completeExceptionally(ex)
                    throw ex
                }
            },
            onInvalidSession = { 0 }
        ) { valid, count ->
            def.complete(valid to count)
        }
        return def.await()
    }
}
