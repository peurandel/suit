package prd.minecraft.suit.bazaar.command

import com.mojang.brigadier.CommandDispatcher
import com.mojang.brigadier.arguments.IntegerArgumentType
import com.mojang.brigadier.arguments.LongArgumentType
import com.mojang.brigadier.arguments.StringArgumentType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import net.minecraft.commands.CommandSourceStack
import net.minecraft.commands.Commands
import net.minecraft.commands.arguments.IdentifierArgument
import net.minecraft.network.chat.Component
import prd.minecraft.suit.core.SuitCoreRuntime
import prd.minecraft.suit.bazaar.BazaarCoordinator
import prd.minecraft.suit.bazaar.BazaarItemResolver
import prd.minecraft.suit.bazaar.BazaarReadGuard
import prd.minecraft.suit.bazaar.gui.BazaarMarketGui
import prd.minecraft.suit.bazaar.gui.BazaarSettlementGui
import prd.minecraft.suit.bazaar.cancelOrder
import prd.minecraft.suit.bazaar.claimAllSettlements
import prd.minecraft.suit.bazaar.claimSingleSettlement
import prd.minecraft.suit.bazaar.instantBuy
import prd.minecraft.suit.bazaar.instantSell
import prd.minecraft.suit.bazaar.listActiveOrdersForOwner
import prd.minecraft.suit.bazaar.placeBuyOrder
import prd.minecraft.suit.bazaar.placeSellOrder
import prd.minecraft.suit.bazaar.registerItem

/**
 * `/bazaar` (`/bz`) player command tree + `/ops bazaar register` admin branch (`ADR-023`).
 * Stale delivery audit/resolution is unified under `/ops stale` (`suit-ops`).
 * Security: All player actions derive actor UUID strictly from `source.playerOrException.uuid` (INV-IDN-001).
 */
object BazaarCommand {
    fun register(dispatcher: CommandDispatcher<CommandSourceStack>) {
        prd.minecraft.suit.core.command.SuitCommandRegistry.registerMenuEntry(
            prd.minecraft.suit.core.command.MenuEntry(
                id = "bazaar",
                label = "바자 거래소 (/bazaar)",
                description = "실시간 주문서 · 즉시 매수/매도 · 정산함",
                icon = { net.minecraft.world.item.Items.EMERALD },
                order = 10,
                onClick = { player -> BazaarMarketGui.openFor(player) }
            )
        )
        prd.minecraft.suit.core.command.SuitCommandRegistry.registerHelpTopic(
            prd.minecraft.suit.core.command.HelpTopic(
                topic = "bazaar",
                title = "바자 거래소 (/bazaar, /bz)",
                summary = "즉시 구매/판매와 지정가 주문서를 제공하는 실시간 통합 거래소입니다.",
                examples = listOf(
                    "/bazaar" to "바자 거래소 GUI 열기 (별칭: /bz)",
                    "/bazaar buy " to "즉시 구매: /bazaar buy <item> <qty> [maxPrice]",
                    "/bazaar sell " to "즉시 판매: /bazaar sell <item> <qty> [minPrice]",
                    "/bazaar orders" to "내 활성 주문 조회",
                    "/bazaar claim" to "정산 코인/아이템 일괄 수령"
                )
            )
        )
        prd.minecraft.suit.core.command.SuitCommandRegistry.registerOpsBranch { buildOpsBazaarSubtree() }
        prd.minecraft.suit.core.command.SuitCommandRegistry.registerWithAliases(dispatcher, "bazaar", listOf("bz")) {
            executes { ctx ->
                val player = ctx.source.playerOrException
                BazaarMarketGui.openFor(player)
                1
            }
            .then(
                Commands.literal("help").executes { ctx ->
                    ctx.source.server.commands.performPrefixedCommand(ctx.source, "help bazaar")
                    1
                }
            )
            .then(
                Commands.literal("buy")
                    .then(
                        Commands.argument("item", IdentifierArgument.id())
                            .suggests { _, builder ->
                                prd.minecraft.suit.core.command.SuitCommandAuthz.suggestMatches(
                                    builder,
                                    BazaarReadGuard.cachedKnownItemIds()
                                )
                            }
                            .then(
                                Commands.argument("qty", IntegerArgumentType.integer(1))
                                    .executes { ctx ->
                                        val player = ctx.source.playerOrException
                                        val item = IdentifierArgument.getId(ctx, "item").toString()
                                        val qty = IntegerArgumentType.getInteger(ctx, "qty")
                                        BazaarCoordinator.instantBuy(player, item, qty, maxUnitPrice = null)
                                        1
                                    }
                                    .then(
                                        Commands.argument("maxPrice", LongArgumentType.longArg(1L))
                                            .executes { ctx ->
                                                val player = ctx.source.playerOrException
                                                val item = IdentifierArgument.getId(ctx, "item").toString()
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
                        Commands.argument("item", IdentifierArgument.id())
                            .suggests { _, builder ->
                                prd.minecraft.suit.core.command.SuitCommandAuthz.suggestMatches(
                                    builder,
                                    BazaarReadGuard.cachedKnownItemIds()
                                )
                            }
                            .then(
                                Commands.argument("qty", IntegerArgumentType.integer(1))
                                    .executes { ctx ->
                                        val player = ctx.source.playerOrException
                                        val item = IdentifierArgument.getId(ctx, "item").toString()
                                        val qty = IntegerArgumentType.getInteger(ctx, "qty")
                                        BazaarCoordinator.instantSell(player, item, qty, minUnitPrice = null)
                                        1
                                    }
                                    .then(
                                        Commands.argument("minPrice", LongArgumentType.longArg(1L))
                                            .executes { ctx ->
                                                val player = ctx.source.playerOrException
                                                val item = IdentifierArgument.getId(ctx, "item").toString()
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
                                Commands.argument("item", IdentifierArgument.id())
                                    .suggests { _, builder ->
                                        prd.minecraft.suit.core.command.SuitCommandAuthz.suggestMatches(
                                            builder,
                                            BazaarReadGuard.cachedKnownItemIds()
                                        )
                                    }
                                    .then(
                                        Commands.argument("qty", IntegerArgumentType.integer(1))
                                            .then(
                                                Commands.argument("unitPrice", LongArgumentType.longArg(1L))
                                                    .executes { ctx ->
                                                        val player = ctx.source.playerOrException
                                                        BazaarCoordinator.placeBuyOrder(
                                                            player = player,
                                                            rawItemId = IdentifierArgument.getId(ctx, "item").toString(),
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
                                Commands.argument("item", IdentifierArgument.id())
                                    .suggests { _, builder ->
                                        prd.minecraft.suit.core.command.SuitCommandAuthz.suggestMatches(
                                            builder,
                                            BazaarReadGuard.cachedKnownItemIds()
                                        )
                                    }
                                    .then(
                                        Commands.argument("qty", IntegerArgumentType.integer(1))
                                            .then(
                                                Commands.argument("unitPrice", LongArgumentType.longArg(1L))
                                                    .executes { ctx ->
                                                        val player = ctx.source.playerOrException
                                                        BazaarCoordinator.placeSellOrder(
                                                            player = player,
                                                            rawItemId = IdentifierArgument.getId(ctx, "item").toString(),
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
                            ctx.source.sendFailure(Component.literal("[바자] 서버 저장소가 아직 준비되지 않았거나 서버가 종료 중입니다."))
                            return@executes 0
                        }
                        if (!BazaarReadGuard.tryAcquireRead(playerUuid)) {
                            ctx.source.sendFailure(Component.literal("[바자] 잠시 후 다시 시도하세요."))
                            return@executes 0
                        }
                        SuitCoreRuntime.ioScope.launch {
                            try {
                                val orders = service.listActiveOrdersForOwner(playerUuid)
                                BazaarCoordinator.runOnValidatedPlayer(server, playerUuid, player) {
                                    if (orders.isEmpty()) {
                                        player.sendSystemMessage(Component.literal("[바자] 진행 중인 주문이 없습니다."))
                                    } else {
                                        val displayed = orders.take(20)
                                        player.sendSystemMessage(Component.literal("[바자] 활성 주문 (${orders.size}건, 최근 ${displayed.size}건 표시):"))
                                        for (o in displayed) {
                                            val sideLabel = if (o.side == prd.minecraft.suit.bazaar.OrderSide.BUY) "매수" else "매도"
                                            val expText = o.expiresAt?.let { " | 만료 ${BazaarMarketGui.KST_TIMESTAMP_FORMATTER.format(it)}" } ?: ""
                                            player.sendSystemMessage(
                                                Component.literal(
                                                    "  #${o.id} [$sideLabel] ${o.itemId} ${o.filledAmount}/${o.initialAmount} @ ${String.format("%,d", o.unitPrice)} 코인$expText"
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
                                    player.sendSystemMessage(Component.literal("[바자] 주문 목록 조회 중 오류가 발생했습니다."))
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
        }
    }

    private fun buildOpsBazaarSubtree() =
        Commands.literal("bazaar")
            .requires { src -> prd.minecraft.suit.core.command.SuitCommandAuthz.isAdmin(src) }
            .then(
                Commands.literal("register")
                    .then(
                        Commands.argument("item", IdentifierArgument.id())
                            .then(
                                Commands.argument("displayName", StringArgumentType.string())
                                    .executes { ctx ->
                                        registerItem(
                                            ctx.source,
                                            IdentifierArgument.getId(ctx, "item").toString(),
                                            StringArgumentType.getString(ctx, "displayName"),
                                            "GENERAL"
                                        )
                                    }
                                    .then(
                                        Commands.argument("category", StringArgumentType.word())
                                            .executes { ctx ->
                                                registerItem(
                                                    ctx.source,
                                                    IdentifierArgument.getId(ctx, "item").toString(),
                                                    StringArgumentType.getString(ctx, "displayName"),
                                                    StringArgumentType.getString(ctx, "category")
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
}

