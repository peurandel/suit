package prd.minecraft.suit.bazaar

import com.mojang.brigadier.CommandDispatcher
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import net.minecraft.commands.CommandSourceStack
import net.minecraft.server.MinecraftServer
import net.minecraft.server.level.ServerPlayer
import prd.minecraft.suit.auction.AuctionCategory
import prd.minecraft.suit.auction.AuctionCoordinator
import prd.minecraft.suit.auction.AuctionQueryFilter
import prd.minecraft.suit.auction.AuctionService
import prd.minecraft.suit.auction.AuctionSortOrder
import prd.minecraft.suit.auction.command.AuctionCommand
import prd.minecraft.suit.auction.gui.AuctionHouseGui
import prd.minecraft.suit.bazaar.command.BazaarCommand
import prd.minecraft.suit.core.CoreModuleBootstrap
import prd.minecraft.suit.core.SuitCoreRuntime
import prd.minecraft.suit.core.event.PlayerDisconnectedEvent
import prd.minecraft.suit.core.module.ModuleMigrationSpec
import prd.minecraft.suit.core.module.ModuleTier
import prd.minecraft.suit.core.module.SuitModuleBootstrap
import prd.minecraft.suit.core.module.SuitModuleContext
import prd.minecraft.suit.core.module.registerCapability
import prd.minecraft.suit.core.persistence.AuctionShowcaseProviderPort
import prd.minecraft.suit.core.persistence.BazaarPartQuotePort
import prd.minecraft.suit.core.persistence.OpsAnomalyDetectorPort
import prd.minecraft.suit.core.persistence.OpsAuditContributorPort
import prd.minecraft.suit.core.persistence.ShowcaseAuctionEntry
import prd.minecraft.suit.core.persistence.StaleDeliveryAuditor
import prd.minecraft.suit.core.persistence.StaleDeliveryEntry
import prd.minecraft.suit.core.persistence.StaleResolutionAction
import prd.minecraft.suit.core.persistence.StaleResolutionOutcome
import prd.minecraft.suit.core.persistence.UnifiedClaimPort
import prd.minecraft.suit.core.persistence.UnifiedClaimSummary
import prd.minecraft.suit.database.DatabaseHandle
import prd.minecraft.suit.database.DatabaseManager
import prd.minecraft.suit.economy.BazaarQuoteProvider
import prd.minecraft.suit.economy.EconomyAnomalyDetector
import prd.minecraft.suit.economy.EconomyAuditContributor
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference

/**
 * Marker metadata for the `:suit-economy` Service JAR module (`ADR-017`, `ADR-027`).
 * Zero compile-time or runtime dependency on `suit-exosuit`, `suit-social`, `suit-mothership`, or `suit-zone`.
 */
object EconomyModule {
    const val MODULE_ID: String = "suit-economy"

    val requiredModules: List<String> = listOf(CoreModuleBootstrap.MODULE_ID)

    val MIGRATION_SPEC = ModuleMigrationSpec(
        moduleId = MODULE_ID,
        historyTable = "flyway_history_economy",
        location = "classpath:db/migration/economy",
        legacyBaselineVersion = "2",
        requiredLegacyTables = listOf(
            "bazaar_items",
            "bazaar_orders",
            "bazaar_escrow_ledger",
            "bazaar_trades",
            "bazaar_settlements",
            "bazaar_idempotency_keys"
        )
    )

    fun formatStaleSummary(record: BazaarSettlementRecord): String =
        "#${record.id} | owner=${record.ownerUuid} | item=${record.itemId ?: "-"} x${record.itemAmount} | reservedAt=${record.reservedAt} | token=${record.deliveryToken}"
}

/**
 * Fabric `suit:module` entrypoint for `:suit-economy` (`ADR-017`, `ADR-027`).
 */
class EconomyModuleBootstrap : SuitModuleBootstrap {
    override val moduleId: String = EconomyModule.MODULE_ID
    override val tier: ModuleTier = ModuleTier.SERVICE
    override val requiredModules: List<String> = EconomyModule.requiredModules
    override val migrationSpec: ModuleMigrationSpec = EconomyModule.MIGRATION_SPEC

    private val backgroundPollerJob = AtomicReference<Job?>(null)

    override fun onInitialize(context: SuitModuleContext) {
        context.capabilities.registerCapability<StaleDeliveryAuditor>(object : StaleDeliveryAuditor {
            override val domainName: String = "bazaar-settlement"

            override suspend fun findStaleDeliveries(
                handle: DatabaseHandle,
                staleThresholdMinutes: Long
            ): List<StaleDeliveryEntry> = BazaarService(handle)
                .findStaleDeliveries(staleThresholdMinutes)
                .map {
                    StaleDeliveryEntry(
                        domain = domainName,
                        summary = EconomyModule.formatStaleSummary(it),
                        recordKey = it.id.toString(),
                        reservedAt = it.reservedAt
                    )
                }

            override suspend fun resolveStale(
                handle: DatabaseHandle,
                recordId: String,
                action: StaleResolutionAction,
                actorUuid: UUID?,
                reason: String,
                minAgeMinutes: Long
            ): StaleResolutionOutcome {
                val id = recordId.toLongOrNull()
                    ?: return StaleResolutionOutcome(false, "잘못된 바자 정산 ID입니다: $recordId")
                val ok = BazaarService(handle).resolveStaleDelivery(id, action, minAgeMinutes)
                return if (ok) StaleResolutionOutcome(true, "바자 정산 #$id -> ${action.name} 처리 완료")
                else StaleResolutionOutcome(false, "조건(DELIVERING + 최소 경과 ${minAgeMinutes}분)을 만족하는 바자 정산 #$id 가 없습니다.")
            }
        })

        context.capabilities.registerCapability<StaleDeliveryAuditor>(object : StaleDeliveryAuditor {
            override val domainName: String = "auction-delivery"

            override suspend fun findStaleDeliveries(
                handle: DatabaseHandle,
                staleThresholdMinutes: Long
            ): List<StaleDeliveryEntry> = AuctionService(handle).findStaleDeliveries(staleThresholdMinutes)

            override suspend fun resolveStale(
                handle: DatabaseHandle,
                recordId: String,
                action: StaleResolutionAction,
                actorUuid: UUID?,
                reason: String,
                minAgeMinutes: Long
            ): StaleResolutionOutcome {
                val id = recordId.toLongOrNull()
                    ?: return StaleResolutionOutcome(false, "잘못된 경매 지급 ID입니다: $recordId")
                val ok = AuctionService(handle).resolveStaleDelivery(id, action, minAgeMinutes)
                return if (ok) StaleResolutionOutcome(true, "경매 지급 #$id -> ${action.name} 처리 완료")
                else StaleResolutionOutcome(false, "조건(DELIVERING + 최소 경과 ${minAgeMinutes}분)을 만족하는 경매 지급 #$id 가 없습니다.")
            }
        })

        context.capabilities.registerCapability<UnifiedClaimPort>(object : UnifiedClaimPort {
            override val domainId: String = "bazaar"
            override val displayName: String = "바자 정산함 (/bazaar claim)"
            override val order: Int = 10

            override suspend fun summarize(handle: DatabaseHandle, playerUuid: UUID): UnifiedClaimSummary {
                val (itemCnt, coinSum, staleCnt) = handle.readOnlyJdbc { conn ->
                    conn.prepareStatement(
                        """
                        SELECT
                            COUNT(*) FILTER (WHERE kind = 'ITEM' AND status = 'AVAILABLE') AS item_cnt,
                            COALESCE(SUM(coin_amount) FILTER (WHERE kind = 'COIN' AND status = 'AVAILABLE'), 0) AS coin_sum,
                            COUNT(*) FILTER (WHERE status = 'DELIVERING') AS stale_cnt
                        FROM bazaar_settlements
                        WHERE owner_uuid = ?
                        """.trimIndent()
                    ).use { st ->
                        st.setObject(1, playerUuid)
                        st.executeQuery().use { rs ->
                            if (!rs.next()) Triple(0, 0L, 0)
                            else Triple(rs.getInt("item_cnt"), rs.getLong("coin_sum"), rs.getInt("stale_cnt"))
                        }
                    }
                }
                return UnifiedClaimSummary(domainId, displayName, itemCnt, coinSum, staleCnt)
            }

            override fun triggerClaim(player: ServerPlayer, onComplete: () -> Unit) {
                BazaarCoordinator.claimAllSettlements(player, onComplete)
            }
        })

        context.capabilities.registerCapability<UnifiedClaimPort>(object : UnifiedClaimPort {
            override val domainId: String = "auction"
            override val displayName: String = "경매장 정산함 (/ah claim)"
            override val order: Int = 20

            override suspend fun summarize(handle: DatabaseHandle, playerUuid: UUID): UnifiedClaimSummary {
                val (itemCnt, coinSum, staleCnt) = AuctionService(handle).summarizeClaimableForOwner(playerUuid)
                return UnifiedClaimSummary(domainId, displayName, itemCnt, coinSum, staleCnt)
            }

            override fun triggerClaim(player: ServerPlayer, onComplete: () -> Unit) {
                AuctionCoordinator.claimAllAuctionDeliveries(player, onComplete)
            }
        })

        context.capabilities.registerCapability<OpsAuditContributorPort>(EconomyAuditContributor())
        context.capabilities.registerCapability<OpsAnomalyDetectorPort>(EconomyAnomalyDetector())
        context.capabilities.registerCapability<BazaarPartQuotePort>(BazaarQuoteProvider())
        context.capabilities.registerCapability<AuctionShowcaseProviderPort>(object : AuctionShowcaseProviderPort {
            override suspend fun listPromotedSuitListings(handle: DatabaseHandle, limit: Int): List<ShowcaseAuctionEntry> {
                val page = AuctionService(handle).queryListings(
                    AuctionQueryFilter(
                        category = AuctionCategory.SUIT,
                        sortOrder = AuctionSortOrder.PRICE_DESC,
                        onlyPromotedShowroom = true,
                        includeOnlyActive = true,
                        page = 0,
                        pageSize = limit.coerceIn(1, 64)
                    )
                )
                return page.items.map {
                    ShowcaseAuctionEntry(
                        listingId = it.listingId,
                        sellerUuid = it.sellerUuid,
                        title = it.itemDisplayName,
                        category = it.category.name,
                        listingMode = it.listingMode.name,
                        currentPrice = it.displayCurrentPrice,
                        binPrice = it.binPrice,
                        bidCount = it.bidCount,
                        expiresAt = it.expiresAt,
                        specSummaryJson = it.specSummaryJson,
                        suitLoadoutCode = it.suitLoadoutCode,
                        cosmeticHintJson = it.cosmeticHintJson
                    )
                }
            }

            override suspend fun listTopTrendingSuitLoadouts(handle: DatabaseHandle, limit: Int): List<Pair<String, String>> =
                AuctionService(handle).listTopTrendingSuitLoadouts(limit)

            override fun openListingDetailGui(player: ServerPlayer, listingId: Long) {
                AuctionHouseGui.openFor(player, listingId = listingId)
            }

            override fun openShowroomBrowserGui(player: ServerPlayer) {
                AuctionHouseGui.openFor(player, category = AuctionCategory.SUIT, showroomOnly = true)
            }
        })

        context.events.subscribeSync<PlayerDisconnectedEvent> { ev ->
            BazaarReadGuard.clearPlayer(ev.playerUuid)
        }
    }

    override fun onRegisterCommands(
        dispatcher: CommandDispatcher<CommandSourceStack>,
        context: SuitModuleContext
    ) {
        BazaarCommand.register(dispatcher)
        AuctionCommand.register(dispatcher)
    }

    override suspend fun onPreloadDatabase(handle: DatabaseHandle, prodMode: Boolean) {
        val activeItems = BazaarService(handle).listActiveItems()
        BazaarReadGuard.seedActiveItemsSnapshot(activeItems)
    }

    override fun onServerStarted(server: MinecraftServer, context: SuitModuleContext) {
        val job = SuitCoreRuntime.ioScope.launch {
            var cycle = 0
            var cachedHandle: DatabaseHandle? = null
            var marketMaker: ColdStartMarketMaker? = null
            while (isActive && !SuitCoreRuntime.isShuttingDown) {
                val handle = DatabaseManager.handleOrNull()
                if (handle != null && handle.isOpen) {
                    try {
                        AuctionService(handle).expireDueListings(50)
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (ex: Exception) {
                        SuitCoreRuntime.logger.warn("Auction expireDueListings sweep error", ex)
                    }
                    if (cycle % 3 == 0) {
                        try {
                            BazaarTreasurySweepService(handle).sweepOnce(500)
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (ex: Exception) {
                            SuitCoreRuntime.logger.warn("BazaarTreasurySweepService error", ex)
                        }
                    }
                    if (cycle % 6 == 0) {
                        try {
                            val svc = BazaarService(handle)
                            var processed = 0
                            while (processed < 500) {
                                val batch = svc.expireDueOrders(50)
                                processed += batch
                                if (batch < 50) break
                            }
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (ex: Exception) {
                            SuitCoreRuntime.logger.warn("Bazaar expireDueOrders sweep error", ex)
                        }
                    }
                    if (cycle % 12 == 0 &&
                        prd.minecraft.suit.config.DynamicParameterRegistry.snapshot().booleanOr("bazaar.cold_start_mm.enabled", true)
                    ) {
                        try {
                            if (cachedHandle !== handle || marketMaker == null) {
                                cachedHandle = handle
                                marketMaker = ColdStartMarketMaker(
                                    bazaar = BazaarService(handle),
                                    users = prd.minecraft.suit.database.UserRepository(handle),
                                    rules = DEFAULT_STARTER_MM_RULES
                                )
                            }
                            marketMaker.runCycle()
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (ex: Exception) {
                            SuitCoreRuntime.logger.warn("ColdStartMarketMaker cycle error", ex)
                        }
                    }
                }
                cycle++
                delay(5_000L)
            }
        }
        backgroundPollerJob.getAndSet(job)?.cancel()
    }

    override fun onServerStoppingBeforeDrain(server: MinecraftServer, context: SuitModuleContext) {
        backgroundPollerJob.getAndSet(null)?.cancel()
    }

    override fun onServerStoppingAfterDrain(server: MinecraftServer, context: SuitModuleContext) {
        BazaarCoordinator.clearInFlightForShutdown()
        AuctionCoordinator.clearInFlightForShutdown()
    }

    companion object {
        val DEFAULT_STARTER_MM_RULES: List<MarketMakerRule> = listOf(
            MarketMakerRule("minecraft:iron_ingot", referencePrice = 150L, spreadBps = 500, targetDepth = 64, dailyBuyCoinBudget = 80_000L),
            MarketMakerRule("minecraft:copper_ingot", referencePrice = 60L, spreadBps = 500, targetDepth = 64, dailyBuyCoinBudget = 50_000L),
            MarketMakerRule("minecraft:gold_ingot", referencePrice = 300L, spreadBps = 500, targetDepth = 64, dailyBuyCoinBudget = 100_000L),
            MarketMakerRule("minecraft:coal", referencePrice = 50L, spreadBps = 500, targetDepth = 64, dailyBuyCoinBudget = 50_000L),
            MarketMakerRule("minecraft:redstone", referencePrice = 120L, spreadBps = 500, targetDepth = 64, dailyBuyCoinBudget = 60_000L),
            MarketMakerRule("minecraft:diamond", referencePrice = 1_200L, spreadBps = 500, targetDepth = 64, dailyBuyCoinBudget = 150_000L),
            MarketMakerRule("minecraft:oak_log", referencePrice = 40L, spreadBps = 500, targetDepth = 64, dailyBuyCoinBudget = 40_000L),
            MarketMakerRule("minecraft:cobblestone", referencePrice = 15L, spreadBps = 500, targetDepth = 64, dailyBuyCoinBudget = 30_000L),
            MarketMakerRule("minecraft:glass", referencePrice = 45L, spreadBps = 500, targetDepth = 64, dailyBuyCoinBudget = 40_000L),
            MarketMakerRule("minecraft:cooked_beef", referencePrice = 80L, spreadBps = 500, targetDepth = 64, dailyBuyCoinBudget = 50_000L)
        )
    }
}
