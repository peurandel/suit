package prd.minecraft.suit.bazaar.command

import com.mojang.brigadier.CommandDispatcher
import com.mojang.brigadier.arguments.IntegerArgumentType
import com.mojang.brigadier.arguments.LongArgumentType
import com.mojang.brigadier.arguments.StringArgumentType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import net.minecraft.commands.CommandSourceStack
import net.minecraft.commands.Commands
import net.minecraft.network.chat.Component
import net.minecraft.server.permissions.Permissions
import prd.minecraft.suit.core.SuitCoreRuntime
import prd.minecraft.suit.bazaar.BazaarCoordinator
import prd.minecraft.suit.bazaar.BazaarItemResolver
import prd.minecraft.suit.bazaar.BazaarReadGuard
import prd.minecraft.suit.bazaar.EconomyModule
import prd.minecraft.suit.core.persistence.StaleDeliveryMonitor
import prd.minecraft.suit.core.persistence.StaleResolutionAction
import prd.minecraft.suit.bazaar.gui.BazaarMarketGui
import prd.minecraft.suit.bazaar.gui.BazaarSettlementGui

/**
 * `/bazaar` command tree:
 * - `/bazaar` -> opens sgui Bazaar Market UI
 * - `/bazaar buy <item> <qty> [maxPrice]`
 * - `/bazaar sell <item> <qty> [minPrice]`
 * - `/bazaar order buy|sell <item> <qty> <unitPrice>`
 * - `/bazaar orders`
 * - `/bazaar cancel <orderId>`
 * - `/bazaar history` -> opens sgui Settlement Inbox / Trade Log UI
 * - `/bazaar claim [settlementId]`
 * - `/bazaar admin register <item> <displayName> [category]`
 * - `/bazaar admin stale list [minutes]`
 * - `/bazaar admin stale resolve <settlementId> <confirm-delivered|reopen-available>`
 *
 * Security: All player actions derive actor UUID strictly from `source.playerOrException.uuid` (INV-IDN-001).
 */
object BazaarCommand {
    fun register(dispatcher: CommandDispatcher<CommandSourceStack>) {
        val root = Commands.literal("bazaar")
            .executes { ctx ->
                val player = ctx.source.playerOrException
                BazaarMarketGui.openFor(player)
                1
            }
            .then(
                Commands.literal("buy")
                    .then(
                        Commands.argument("item", StringArgumentType.string())
                            .then(
                                Commands.argument("qty", IntegerArgumentType.integer(1))
                                    .executes { ctx ->
                                        val player = ctx.source.playerOrException
                                        val item = StringArgumentType.getString(ctx, "item")
                                        val qty = IntegerArgumentType.getInteger(ctx, "qty")
                                        BazaarCoordinator.instantBuy(player, item, qty, maxUnitPrice = null)
                                        1
                                    }
                                    .then(
                                        Commands.argument("maxPrice", LongArgumentType.longArg(1L))
                                            .executes { ctx ->
                                                val player = ctx.source.playerOrException
                                                val item = StringArgumentType.getString(ctx, "item")
                                                val qty = IntegerArgumentType.getInteger(ctx, "qty")
                                                val maxPrice = LongArgumentType.getLong(ctx, "maxPrice")
                                                BazaarCoordinator.instantBuy(player, item, qty, maxUnitPrice = maxPrice)
                                                1
                                            }
                                    )
                            )
                    )
            )
            .then(
                Commands.literal("sell")
                    .then(
                        Commands.argument("item", StringArgumentType.string())
                            .then(
                                Commands.argument("qty", IntegerArgumentType.integer(1))
                                    .executes { ctx ->
                                        val player = ctx.source.playerOrException
                                        val item = StringArgumentType.getString(ctx, "item")
                                        val qty = IntegerArgumentType.getInteger(ctx, "qty")
                                        BazaarCoordinator.instantSell(player, item, qty, minUnitPrice = null)
                                        1
                                    }
                                    .then(
                                        Commands.argument("minPrice", LongArgumentType.longArg(1L))
                                            .executes { ctx ->
                                                val player = ctx.source.playerOrException
                                                val item = StringArgumentType.getString(ctx, "item")
                                                val qty = IntegerArgumentType.getInteger(ctx, "qty")
                                                val minPrice = LongArgumentType.getLong(ctx, "minPrice")
                                                BazaarCoordinator.instantSell(player, item, qty, minUnitPrice = minPrice)
                                                1
                                            }
                                    )
                            )
                    )
            )
            .then(
                Commands.literal("order")
                    .then(
                        Commands.literal("buy")
                            .then(
                                Commands.argument("item", StringArgumentType.string())
                                    .then(
                                        Commands.argument("qty", IntegerArgumentType.integer(1))
                                            .then(
                                                Commands.argument("unitPrice", LongArgumentType.longArg(1L))
                                                    .executes { ctx ->
                                                        val player = ctx.source.playerOrException
                                                        BazaarCoordinator.placeBuyOrder(
                                                            player = player,
                                                            rawItemId = StringArgumentType.getString(ctx, "item"),
                                                            quantity = IntegerArgumentType.getInteger(ctx, "qty"),
                                                            unitPrice = LongArgumentType.getLong(ctx, "unitPrice")
                                                        )
                                                        1
                                                    }
                                            )
                                    )
                            )
                    )
                    .then(
                        Commands.literal("sell")
                            .then(
                                Commands.argument("item", StringArgumentType.string())
                                    .then(
                                        Commands.argument("qty", IntegerArgumentType.integer(1))
                                            .then(
                                                Commands.argument("unitPrice", LongArgumentType.longArg(1L))
                                                    .executes { ctx ->
                                                        val player = ctx.source.playerOrException
                                                        BazaarCoordinator.placeSellOrder(
                                                            player = player,
                                                            rawItemId = StringArgumentType.getString(ctx, "item"),
                                                            quantity = IntegerArgumentType.getInteger(ctx, "qty"),
                                                            unitPrice = LongArgumentType.getLong(ctx, "unitPrice")
                                                        )
                                                        1
                                                    }
                                            )
                                    )
                            )
                    )
            )
            .then(
                Commands.literal("orders")
                    .executes { ctx ->
                        val player = ctx.source.playerOrException
                        val playerUuid = player.uuid
                        val server = ctx.source.server
                        val service = BazaarCoordinator.serviceOrNull()
                        if (service == null || SuitCoreRuntime.isShuttingDown) {
                            ctx.source.sendFailure(Component.literal("[Bazaar] 데이터베이스가 아직 준비되지 않았거나 서버가 종료 중입니다."))
                            return@executes 0
                        }
                        if (!BazaarReadGuard.tryAcquireRead(playerUuid)) {
                            ctx.source.sendFailure(Component.literal("[Bazaar] 잠시 후 다시 시도하세요 (조회 쿨다운)."))
                            return@executes 0
                        }
                        SuitCoreRuntime.ioScope.launch {
                            try {
                                val orders = service.listActiveOrdersForOwner(playerUuid)
                                BazaarCoordinator.runOnValidatedPlayer(server, playerUuid, player) {
                                    if (orders.isEmpty()) {
                                        player.sendSystemMessage(Component.literal("[Bazaar] 진행 중인 주문이 없습니다."))
                                    } else {
                                        val displayed = orders.take(20)
                                        player.sendSystemMessage(Component.literal("[Bazaar] 활성 주문 (${orders.size}건, 최근 ${displayed.size}건 표시):"))
                                        for (o in displayed) {
                                            player.sendSystemMessage(
                                                Component.literal(
                                                    "  #${o.id} [${o.side}] ${o.itemId} ${o.filledAmount}/${o.initialAmount} @ ${o.unitPrice} 코인"
                                                )
                                            )
                                        }
                                        if (orders.size > displayed.size) {
                                            player.sendSystemMessage(
                                                Component.literal("  ... 외 ${orders.size - displayed.size}건 더 있음")
                                            )
                                        }
                                    }
                                }
                            } catch (ex: CancellationException) {
                                throw ex
                            } catch (ex: Exception) {
                                SuitCoreRuntime.logger.error("Failed to list active orders for {}", playerUuid, ex)
                                BazaarCoordinator.runOnValidatedPlayer(server, playerUuid, player) {
                                    player.sendSystemMessage(Component.literal("[Bazaar] 주문 목록 조회 중 오류가 발생했습니다."))
                                }
                            } finally {
                                BazaarReadGuard.releaseRead(playerUuid)
                            }
                        }
                        1
                    }
            )
            .then(
                Commands.literal("cancel")
                    .then(
                        Commands.argument("orderId", LongArgumentType.longArg(1L))
                            .executes { ctx ->
                                val player = ctx.source.playerOrException
                                val orderId = LongArgumentType.getLong(ctx, "orderId")
                                BazaarCoordinator.cancelOrder(player, orderId)
                                1
                            }
                    )
            )
            .then(
                Commands.literal("history")
                    .executes { ctx ->
                        val player = ctx.source.playerOrException
                        BazaarSettlementGui.openFor(player)
                        1
                    }
            )
            .then(
                Commands.literal("claim")
                    .executes { ctx ->
                        val player = ctx.source.playerOrException
                        BazaarCoordinator.claimAllSettlements(player)
                        1
                    }
                    .then(
                        Commands.argument("settlementId", LongArgumentType.longArg(1L))
                            .executes { ctx ->
                                val player = ctx.source.playerOrException
                                val settlementId = LongArgumentType.getLong(ctx, "settlementId")
                                BazaarCoordinator.claimSingleSettlement(player, settlementId)
                                1
                            }
                    )
            )
            .then(buildAdminSubtree())

        dispatcher.register(root)
    }

    private fun buildAdminSubtree() =
        Commands.literal("admin")
            .requires { source ->
                source.permissions().hasPermission(Permissions.COMMANDS_GAMEMASTER) ||
                    source.permissions().hasPermission(Permissions.COMMANDS_ADMIN)
            }
            .then(
                Commands.literal("register")
                    .then(
                        Commands.argument("item", StringArgumentType.string())
                            .then(
                                Commands.argument("displayName", StringArgumentType.string())
                                    .executes { ctx ->
                                        registerItem(
                                            ctx.source,
                                            StringArgumentType.getString(ctx, "item"),
                                            StringArgumentType.getString(ctx, "displayName"),
                                            "GENERAL"
                                        )
                                    }
                                    .then(
                                        Commands.argument("category", StringArgumentType.word())
                                            .executes { ctx ->
                                                registerItem(
                                                    ctx.source,
                                                    StringArgumentType.getString(ctx, "item"),
                                                    StringArgumentType.getString(ctx, "displayName"),
                                                    StringArgumentType.getString(ctx, "category")
                                                )
                                            }
                                    )
                            )
                    )
            )
            .then(
                Commands.literal("stale")
                    .then(
                        Commands.literal("list")
                            .executes { ctx ->
                                listStaleDeliveries(ctx.source, StaleDeliveryMonitor.DEFAULT_STALE_THRESHOLD_MINUTES)
                            }
                            .then(
                                Commands.argument("minutes", LongArgumentType.longArg(0L, prd.minecraft.suit.bazaar.BazaarService.MAX_STALE_MINUTES))
                                    .executes { ctx ->
                                        listStaleDeliveries(ctx.source, LongArgumentType.getLong(ctx, "minutes"))
                                    }
                            )
                    )
                    .then(
                        Commands.literal("resolve")
                            .then(
                                Commands.argument("settlementId", LongArgumentType.longArg(1L))
                                    .then(
                                        Commands.literal("confirm-delivered")
                                            .executes { ctx ->
                                                resolveStaleDelivery(
                                                    ctx.source,
                                                    LongArgumentType.getLong(ctx, "settlementId"),
                                                    StaleResolutionAction.CONFIRM_DELIVERED
                                                )
                                            }
                                    )
                                    .then(
                                        Commands.literal("reopen-available")
                                            .executes { ctx ->
                                                resolveStaleDelivery(
                                                    ctx.source,
                                                    LongArgumentType.getLong(ctx, "settlementId"),
                                                    StaleResolutionAction.REOPEN_AVAILABLE
                                                )
                                            }
                                    )
                            )
                    )
            )

    private fun registerItem(
        source: CommandSourceStack,
        rawItem: String,
        displayName: String,
        category: String
    ): Int {
        val itemId = BazaarItemResolver.normalizeItemId(rawItem)
        val trimmedName = displayName.trim()
        val trimmedCategory = category.trim()
        if (itemId.length > 128 || trimmedName.isBlank() || trimmedName.length > 128 || trimmedCategory.isBlank() || trimmedCategory.length > 64) {
            source.sendFailure(Component.literal("[Bazaar Admin] itemId/displayName(<=128자), category(<=64자)가 비어 있거나 길이를 초과했습니다."))
            return 0
        }
        if (BazaarItemResolver.resolveItem(itemId) == null) {
            source.sendFailure(Component.literal("[Bazaar Admin] 바자에 등록할 수 없는 아이템입니다 (air 및 상태형 슈트 아이템 제외): $itemId"))
            return 0
        }
        val service = BazaarCoordinator.serviceOrNull()
        if (service == null) {
            source.sendFailure(Component.literal("[Bazaar Admin] 데이터베이스가 아직 준비되지 않았습니다."))
            return 0
        }
        val server = source.server
        SuitCoreRuntime.ioScope.launch {
            try {
                service.registerItem(itemId, trimmedName, trimmedCategory, active = true)
                server.execute {
                    source.sendSuccess(
                        { Component.literal("[Bazaar Admin] 품목 등록 완료: $itemId ($trimmedName / $trimmedCategory)") },
                        true
                    )
                }
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: Exception) {
                SuitCoreRuntime.logger.error("Failed to register bazaar item {}", itemId, ex)
                server.execute {
                    source.sendFailure(Component.literal("[Bazaar Admin] 품목 등록 실패: ${ex.message ?: "오류"}"))
                }
            }
        }
        return 1
    }

    private fun listStaleDeliveries(source: CommandSourceStack, minutes: Long): Int {
        val service = BazaarCoordinator.serviceOrNull()
        if (service == null) {
            source.sendFailure(Component.literal("[Bazaar Admin] 데이터베이스가 아직 준비되지 않았습니다."))
            return 0
        }
        val server = source.server
        SuitCoreRuntime.ioScope.launch {
            try {
                val stale = service.findStaleDeliveries(minutes)
                server.execute {
                    if (stale.isEmpty()) {
                        source.sendSuccess(
                            { Component.literal("[Bazaar Admin] ${minutes}분 이상 고착된 DELIVERING 정산이 없습니다.") },
                            false
                        )
                    } else {
                        source.sendSuccess(
                            { Component.literal("[Bazaar Admin] 고착 DELIVERING 정산 ${stale.size}건 (${minutes}분 초과):") },
                            false
                        )
                        for (record in stale) {
                            source.sendSuccess(
                                { Component.literal("  ${EconomyModule.formatStaleSummary(record)}") },
                                false
                            )
                        }
                    }
                }
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: Exception) {
                SuitCoreRuntime.logger.error("Failed to list stale deliveries", ex)
                server.execute {
                    source.sendFailure(Component.literal("[Bazaar Admin] Stale 목록 조회 실패: ${ex.message ?: "오류"}"))
                }
            }
        }
        return 1
    }

    private fun resolveStaleDelivery(
        source: CommandSourceStack,
        settlementId: Long,
        action: StaleResolutionAction
    ): Int {
        val service = BazaarCoordinator.serviceOrNull()
        if (service == null) {
            source.sendFailure(Component.literal("[Bazaar Admin] 데이터베이스가 아직 준비되지 않았습니다."))
            return 0
        }
        val minAgeMinutes = StaleDeliveryMonitor.DEFAULT_STALE_THRESHOLD_MINUTES
        val operator = source.textName
        val server = source.server
        SuitCoreRuntime.ioScope.launch {
            try {
                val updated = service.resolveStaleDelivery(settlementId, action, minAgeMinutes = minAgeMinutes)
                server.execute {
                    if (updated) {
                        SuitCoreRuntime.logger.warn(
                            "Operator {} manually resolved stale bazaar settlement #{} with action={} (minAgeMinutes={})",
                            operator, settlementId, action, minAgeMinutes
                        )
                        source.sendSuccess(
                            { Component.literal("[Bazaar Admin] 정산 #$settlementId 수동 복구 완료: $action") },
                            true
                        )
                    } else {
                        source.sendFailure(
                            Component.literal("[Bazaar Admin] 정산 #$settlementId 을(를) 처리할 수 없습니다. (DELIVERING 상태가 아니거나 ${minAgeMinutes}분 미만 진행 중)")
                        )
                    }
                }
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: Exception) {
                SuitCoreRuntime.logger.error("Failed to resolve stale delivery {}", settlementId, ex)
                server.execute {
                    source.sendFailure(Component.literal("[Bazaar Admin] 수동 복구 실패: ${ex.message ?: "오류"}"))
                }
            }
        }
        return 1
    }
}

