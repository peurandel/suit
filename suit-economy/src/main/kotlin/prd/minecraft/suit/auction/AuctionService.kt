package prd.minecraft.suit.auction

import kotlinx.coroutines.CancellationException
import prd.minecraft.suit.config.DynamicParameterRegistry
import prd.minecraft.suit.core.SuitCoreRuntime
import prd.minecraft.suit.core.authz.AuthzSubject
import prd.minecraft.suit.core.authz.SuitAuthzEngine
import prd.minecraft.suit.core.economy.SuitEconomyApi
import prd.minecraft.suit.core.module.CapabilityRegistry
import prd.minecraft.suit.core.module.getCapabilities
import prd.minecraft.suit.core.module.getCapability
import prd.minecraft.suit.core.persistence.AuctionOwnershipTransferPort
import prd.minecraft.suit.core.persistence.MothershipTreasuryPort
import prd.minecraft.suit.core.persistence.OpsCircuitBreakerGate
import prd.minecraft.suit.core.persistence.StaleDeliveryEntry
import prd.minecraft.suit.core.persistence.StaleResolutionAction
import prd.minecraft.suit.core.persistence.staleCutoffTimestamp
import prd.minecraft.suit.database.DatabaseHandle
import prd.minecraft.suit.database.fetchDbNow
import prd.minecraft.suit.database.isPostgresUniqueViolation
import prd.minecraft.suit.database.jdbcConnection
import java.math.BigDecimal
import java.math.RoundingMode
import java.sql.Timestamp
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID

/**
 * Core PostgreSQL-backed Non-Fungible Auction House service (`ADR-027`, `INV-AUC-001 ~ 004`).
 *
 * Strictly obeys the 4-level monotonic Global Lock DAG (`INV-MOD-003`):
 * 1. `users` (`SuitEconomyApi.lockUsersCanonical`, ascending UUID `FOR NO KEY UPDATE`)
 * 2. `mothership_treasury` (`'MAIN' FOR UPDATE` via [MothershipTreasuryPort])
 * 3. `auction_listings` (`FOR UPDATE` / `FOR UPDATE SKIP LOCKED`)
 * 4. `auction_bids` / `auction_deliveries`
 */
class AuctionService(
    private val db: DatabaseHandle,
    private val capabilities: CapabilityRegistry = SuitCoreRuntime.capabilities,
    private val clock: Clock = Clock.systemUTC(),
    private val configProvider: () -> AuctionConfigSnapshot = { DynamicParameterRegistry.snapshot().auctionConfig },
    private val isSanctionedChecker: (UUID) -> Boolean = Companion::defaultIsSanctioned,
    private val circuitBreakerTrippedChecker: () -> Pair<Boolean, String?> = Companion::defaultCircuitCheck
) {
    private sealed interface RetryOutcome<out T> {
        data class Done<T>(val result: AuctionActionResult<T>) : RetryOutcome<T>
        data object Retry : RetryOutcome<Nothing>
    }

    internal fun enforceTradingAllowed(actorUuid: UUID) {
        checkTradingAllowed(actorUuid)?.let { throw IllegalStateException(it) }
    }

    private fun checkTradingAllowed(actorUuid: UUID): String? {
        val (tripped, reason) = circuitBreakerTrippedChecker()
        if (tripped) {
            return "경매장 거래가 일시 중단되었습니다${if (!reason.isNullOrBlank()) ": $reason" else "."}"
        }
        if (isSanctionedChecker === Companion::defaultIsSanctioned) {
            checkPlayerTradeSanctionReason(actorUuid)?.let { return it }
        } else if (isSanctionedChecker(actorUuid)) {
            return "거래 제한 상태에서는 경매장을 이용할 수 없습니다."
        }
        return null
    }

    suspend fun listItem(
        request: AuctionListRequest,
        nowOverride: Instant? = null
    ): AuctionActionResult<AuctionListingRecord> {
        checkTradingAllowed(request.sellerUuid)?.let { return AuctionActionResult.fail(it) }
        if (request.category == AuctionCategory.ALL) {
            return AuctionActionResult.fail("올바른 경매 카테고리를 선택해야 합니다.")
        }
        if (request.itemCount !in 1..64) {
            return AuctionActionResult.fail("아이템 수량은 1..64 범위여야 합니다.")
        }
        if (request.itemPayloadBytes.isEmpty() || request.itemPayloadBytes.size > AuctionItemCodec.MAX_PAYLOAD_BYTES) {
            return AuctionActionResult.fail("아이템 직렬화 크기가 허용 범위(1..${AuctionItemCodec.MAX_PAYLOAD_BYTES}B)를 벗어났습니다.")
        }
        if (request.itemDisplayName.isBlank()) {
            return AuctionActionResult.fail("아이템 표시 이름이 비어 있습니다.")
        }

        val cfg = configProvider()
        val effectiveStart: Long
        val effectiveBin: Long?
        when (request.listingMode) {
            AuctionListingMode.BIN -> {
                val bin = request.binPrice ?: return AuctionActionResult.fail("즉시구매(BIN) 가격을 입력하세요.")
                if (bin < cfg.minStartPrice) {
                    return AuctionActionResult.fail("즉시구매가는 최소 ${cfg.minStartPrice} 코인 이상이어야 합니다.")
                }
                effectiveStart = bin
                effectiveBin = bin
            }
            AuctionListingMode.AUCTION -> {
                if (request.binPrice != null) {
                    return AuctionActionResult.fail("입찰 전용 경매에는 즉시구매가를 설정할 수 없습니다.")
                }
                if (request.startingPrice < cfg.minStartPrice) {
                    return AuctionActionResult.fail("시작가는 최소 ${cfg.minStartPrice} 코인 이상이어야 합니다.")
                }
                effectiveStart = request.startingPrice
                effectiveBin = null
            }
            AuctionListingMode.BOTH -> {
                val bin = request.binPrice ?: return AuctionActionResult.fail("복합 경매에는 즉시구매가를 함께 입력해야 합니다.")
                if (request.startingPrice < cfg.minStartPrice) {
                    return AuctionActionResult.fail("시작가는 최소 ${cfg.minStartPrice} 코인 이상이어야 합니다.")
                }
                if (bin <= request.startingPrice) {
                    return AuctionActionResult.fail("즉시구매가($bin)는 시작가(${request.startingPrice})보다 커야 합니다.")
                }
                effectiveStart = request.startingPrice
                effectiveBin = bin
            }
        }

        val basePrice = if (request.listingMode == AuctionListingMode.BIN) effectiveBin!! else effectiveStart
        val listingFee = cfg.computeListingFee(basePrice, request.duration)
        var showroomFee = 0L
        if (request.requestShowroom) {
            if (request.category != AuctionCategory.SUIT) {
                return AuctionActionResult.fail("럭셔리 전시장은 슈트(SUIT) 매물만 등록할 수 있습니다.")
            }
            if (basePrice < cfg.showroomSuitMinPrice) {
                return AuctionActionResult.fail("전시장 유료 홍보는 최소 ${cfg.showroomSuitMinPrice} 코인 이상 매물만 가능합니다.")
            }
            showroomFee = cfg.showroomSuitListingFee
        }

        val totalUpfrontFee = try {
            Math.addExact(listingFee, showroomFee)
        } catch (_: ArithmeticException) {
            return AuctionActionResult.fail("수수료 계산이 허용 범위를 초과했습니다.")
        }

        val treasuryPort = capabilities.getCapability<MothershipTreasuryPort>()
        val treasuryShareRate = cfg.treasuryShareRate.takeIf { it.isFinite() }?.coerceIn(0.0, 1.0) ?: 1.0
        val listingTreasuryCredit = computeTreasuryShare(listingFee, treasuryShareRate)
        val showroomTreasuryCredit = computeTreasuryShare(showroomFee, treasuryShareRate)

        return try {
            db.dbQuery {
                val conn = jdbcConnection()
                val now = nowOverride ?: conn.fetchDbNow()

                // Level 1: Lock seller user row first.
                SuitEconomyApi.ensureUserRow(conn, request.sellerUuid)
                SuitEconomyApi.lockUserForNoKeyUpdate(conn, request.sellerUuid)

                // Idempotent replay before cap & fee checks.
                val existing = AuctionSqlSupport.findByIdempotencyTx(conn, request.sellerUuid, request.idempotencyKey)
                if (existing != null) {
                    return@dbQuery AuctionActionResult.ok(existing, "이미 처리된 경매 등록입니다.", idempotentReplay = true)
                }

                val activeCount = AuctionSqlSupport.countActiveForSellerTx(conn, request.sellerUuid)
                if (activeCount >= cfg.maxActivePerPlayer) {
                    return@dbQuery AuctionActionResult.fail(
                        "동시 활성 경매 상한(${cfg.maxActivePerPlayer}칸)에 도달했습니다. (현재 ${activeCount}건)"
                    )
                }

                val dailyCount = AuctionSqlSupport.countRecent24hForSellerTx(
                    conn,
                    request.sellerUuid,
                    now.minusSeconds(86_400L)
                )
                if (dailyCount >= cfg.maxDailyListingsPerPlayer) {
                    return@dbQuery AuctionActionResult.fail(
                        "최근 24시간 누적 경매 등록 상한(${cfg.maxDailyListingsPerPlayer}회)에 도달했습니다."
                    )
                }

                // Level 2: Lock MAIN treasury before child table writes.
                if (treasuryPort != null && (listingTreasuryCredit > 0L || showroomTreasuryCredit > 0L)) {
                    treasuryPort.lockMainTreasuryInConnection(conn)
                }

                if (totalUpfrontFee > 0L) {
                    val after = SuitEconomyApi.tryDebitLocked(conn, request.sellerUuid, totalUpfrontFee)
                        ?: return@dbQuery AuctionActionResult.fail("선차감 등록 수수료(${totalUpfrontFee} 코인) 잔고가 부족합니다.")
                    check(after >= 0L)
                }

                if (treasuryPort != null) {
                    if (listingTreasuryCredit > 0L) {
                        treasuryPort.depositInConnection(
                            conn = conn,
                            sourceTag = "AUCTION_FEE",
                            amount = listingTreasuryCredit,
                            actorUuid = request.sellerUuid,
                            referenceId = request.idempotencyKey,
                            reason = "Auction listing fee (${request.duration.hours}h, item=${request.itemId})"
                        )
                    }
                    if (showroomTreasuryCredit > 0L) {
                        treasuryPort.depositInConnection(
                            conn = conn,
                            sourceTag = "SHOWROOM_FEE",
                            amount = showroomTreasuryCredit,
                            actorUuid = request.sellerUuid,
                            referenceId = request.idempotencyKey,
                            reason = "Showroom suit promotion fee (item=${request.itemId})"
                        )
                    }
                }

                val expiresAt = now.plusSeconds(request.duration.hours.toLong() * 3_600L)
                val inserted = AuctionSqlSupport.insertListingTx(
                    conn = conn,
                    req = request,
                    effectiveStartingPrice = effectiveStart,
                    listingFeePaid = listingFee,
                    showroomPromoted = request.requestShowroom,
                    showroomFeePaid = showroomFee,
                    createdAt = now,
                    expiresAt = expiresAt
                )
                AuctionActionResult.ok(inserted, "경매 #${inserted.listingId} 등록 완료 (수수료 ${totalUpfrontFee} 코인)")
            }
        } catch (ex: CancellationException) {
            throw ex
        } catch (ex: Exception) {
            if (isPostgresUniqueViolation(ex)) {
                db.readOnlyJdbc { conn ->
                    val existing = AuctionSqlSupport.findByIdempotencyTx(conn, request.sellerUuid, request.idempotencyKey)
                    if (existing != null) {
                        AuctionActionResult.ok(existing, "이미 처리된 경매 등록입니다.", idempotentReplay = true)
                    } else {
                        AuctionActionResult.fail("동시 요청 충돌로 경매 등록에 실패했습니다.")
                    }
                }
            } else {
                throw ex
            }
        }
    }

    suspend fun placeBid(
        listingId: Long,
        bidderUuid: UUID,
        bidAmount: Long,
        nowOverride: Instant? = null
    ): AuctionActionResult<AuctionListingRecord> {
        checkTradingAllowed(bidderUuid)?.let { return AuctionActionResult.fail(it) }
        if (bidAmount <= 0L) {
            return AuctionActionResult.fail("입찰 금액은 1 이상이어야 합니다.")
        }

        val cfg = configProvider()
        for (attempt in 1..MAX_RETRY_ATTEMPTS) {
            val step = db.dbQuery {
                val conn = jdbcConnection()
                val now = nowOverride ?: conn.fetchDbNow()
                val (exists, sellerUuid, observedPrev) = AuctionSqlSupport.peekSellerAndHighestBidder(conn, listingId)
                if (!exists) {
                    return@dbQuery RetryOutcome.Done(AuctionActionResult.fail("존재하지 않는 경매 매물입니다: #$listingId"))
                }
                if (sellerUuid == bidderUuid) {
                    return@dbQuery RetryOutcome.Done(AuctionActionResult.fail("본인의 경매 매물에는 입찰할 수 없습니다."))
                }

                // Level 1: Canonical user lock (newBidder + observed previous highest bidder) before listing lock.
                SuitEconomyApi.ensureUserRow(conn, bidderUuid)
                val lockedAll = SuitEconomyApi.lockUsersCanonical(conn, listOfNotNull(bidderUuid, observedPrev))
                if (!lockedAll) {
                    return@dbQuery RetryOutcome.Done(AuctionActionResult.fail("입찰자 계정 검증에 실패했습니다."))
                }

                // Level 3: Lock listing FOR UPDATE and verify observedPrev did not change concurrently.
                val listing = AuctionSqlSupport.lockListingForUpdate(conn, listingId)
                    ?: return@dbQuery RetryOutcome.Done(AuctionActionResult.fail("존재하지 않는 경매 매물입니다: #$listingId"))
                if (listing.highestBidderUuid != observedPrev) {
                    return@dbQuery RetryOutcome.Retry
                }

                if (listing.status != AuctionListingStatus.ACTIVE) {
                    return@dbQuery RetryOutcome.Done(AuctionActionResult.fail("이미 종료되거나 취소된 경매입니다 (${listing.status})."))
                }
                if (!now.isBefore(listing.expiresAt)) {
                    return@dbQuery RetryOutcome.Done(AuctionActionResult.fail("이미 마감 시각이 지난 경매입니다."))
                }
                if (listing.listingMode == AuctionListingMode.BIN) {
                    return@dbQuery RetryOutcome.Done(AuctionActionResult.fail("즉시구매(BIN) 전용 매물은 입찰할 수 없습니다."))
                }
                if (listing.sellerUuid == bidderUuid) {
                    return@dbQuery RetryOutcome.Done(AuctionActionResult.fail("본인의 경매 매물에는 입찰할 수 없습니다."))
                }
                if (listing.highestBidderUuid == bidderUuid) {
                    return@dbQuery RetryOutcome.Done(AuctionActionResult.fail("현재 본인이 최고 입찰자입니다."))
                }

                val minNext = cfg.computeMinimumNextBid(listing)
                if (bidAmount < minNext) {
                    return@dbQuery RetryOutcome.Done(
                        AuctionActionResult.fail("최소 입찰 금액(${minNext} 코인) 이상을 입력해야 합니다.")
                    )
                }
                if (listing.listingMode == AuctionListingMode.BOTH && listing.binPrice != null && bidAmount >= listing.binPrice) {
                    return@dbQuery RetryOutcome.Done(
                        AuctionActionResult.fail("즉시구매가(${listing.binPrice} 코인) 이상이므로 즉시 구매를 이용하세요.")
                    )
                }

                val afterDebit = SuitEconomyApi.tryDebitLocked(conn, bidderUuid, bidAmount)
                    ?: return@dbQuery RetryOutcome.Done(AuctionActionResult.fail("잔고가 부족합니다 (입찰 필요: $bidAmount 코인)."))
                check(afterDebit >= 0L)

                if (listing.highestBidderUuid != null && listing.highestBid != null && listing.highestBid > 0L) {
                    SuitEconomyApi.creditLocked(conn, listing.highestBidderUuid, listing.highestBid)
                        ?: error("Missing previous highest bidder ${listing.highestBidderUuid}")
                }

                var newExpiresAt = listing.expiresAt
                var newExtendedSec = listing.extendedSeconds
                if (cfg.antiSnipeWindowSec > 0 && cfg.antiSnipeExtendSec > 0 && newExtendedSec < cfg.antiSnipeMaxTotalExtendSec) {
                    val remainingSec = Duration.between(now, listing.expiresAt).seconds
                    if (remainingSec in 0L..cfg.antiSnipeWindowSec.toLong()) {
                        val headroom = cfg.antiSnipeMaxTotalExtendSec - newExtendedSec
                        val addSec = minOf(cfg.antiSnipeExtendSec, headroom).coerceAtLeast(0)
                        if (addSec > 0) {
                            newExpiresAt = listing.expiresAt.plusSeconds(addSec.toLong())
                            newExtendedSec += addSec
                        }
                    }
                }

                val updated = conn.prepareStatement(
                    """
                    UPDATE auction_listings
                    SET highest_bid = ?,
                        highest_bidder_uuid = ?,
                        bid_count = bid_count + 1,
                        expires_at = ?,
                        extended_seconds = ?
                    WHERE listing_id = ? AND status = 'ACTIVE'
                    RETURNING *
                    """.trimIndent()
                ).use { st ->
                    st.setLong(1, bidAmount)
                    st.setObject(2, bidderUuid)
                    st.setTimestamp(3, Timestamp.from(newExpiresAt))
                    st.setInt(4, newExtendedSec)
                    st.setLong(5, listingId)
                    st.executeQuery().use { rs ->
                        check(rs.next())
                        rs.toAuctionListingRecord()
                    }
                }

                // Level 4: Append bid audit record.
                AuctionSqlSupport.insertBidTx(conn, listingId, bidderUuid, bidAmount, now)
                RetryOutcome.Done(AuctionActionResult.ok(updated, "경매 #$listingId 에 ${bidAmount} 코인 입찰 완료"))
            }
            when (step) {
                is RetryOutcome.Done -> return step.result
                RetryOutcome.Retry -> continue
            }
        }
        return AuctionActionResult.fail("동시 입찰 경합이 집중되어 잠시 후 다시 시도하세요.")
    }

    suspend fun buyNow(
        listingId: Long,
        buyerUuid: UUID,
        nowOverride: Instant? = null
    ): AuctionActionResult<AuctionListingRecord> {
        checkTradingAllowed(buyerUuid)?.let { return AuctionActionResult.fail(it) }
        val cfg = configProvider()
        val treasuryPort = capabilities.getCapability<MothershipTreasuryPort>()
        val shareRate = cfg.treasuryShareRate.takeIf { it.isFinite() }?.coerceIn(0.0, 1.0) ?: 1.0

        for (attempt in 1..MAX_RETRY_ATTEMPTS) {
            val step = db.dbQuery {
                val conn = jdbcConnection()
                val now = nowOverride ?: conn.fetchDbNow()
                val (exists, sellerUuid, observedPrev) = AuctionSqlSupport.peekSellerAndHighestBidder(conn, listingId)
                if (!exists) {
                    return@dbQuery RetryOutcome.Done(AuctionActionResult.fail("존재하지 않는 경매 매물입니다: #$listingId"))
                }
                if (sellerUuid == buyerUuid) {
                    return@dbQuery RetryOutcome.Done(AuctionActionResult.fail("본인의 경매 매물은 즉시 구매할 수 없습니다."))
                }

                // Level 1: Canonical user lock (buyer + observed previous highest bidder).
                SuitEconomyApi.ensureUserRow(conn, buyerUuid)
                val lockedAll = SuitEconomyApi.lockUsersCanonical(conn, listOfNotNull(buyerUuid, observedPrev))
                if (!lockedAll) {
                    return@dbQuery RetryOutcome.Done(AuctionActionResult.fail("구매자 계정 검증에 실패했습니다."))
                }

                // Level 2: Lock MAIN treasury before listing lock when treasury routing is active.
                if (treasuryPort != null && shareRate > 0.0) {
                    treasuryPort.lockMainTreasuryInConnection(conn)
                }

                // Level 3: Lock listing FOR UPDATE.
                val listing = AuctionSqlSupport.lockListingForUpdate(conn, listingId)
                    ?: return@dbQuery RetryOutcome.Done(AuctionActionResult.fail("존재하지 않는 경매 매물입니다: #$listingId"))
                if (listing.highestBidderUuid != observedPrev) {
                    return@dbQuery RetryOutcome.Retry
                }

                if (listing.status != AuctionListingStatus.ACTIVE) {
                    return@dbQuery RetryOutcome.Done(AuctionActionResult.fail("이미 판매되었거나 종료된 매물입니다 (${listing.status})."))
                }
                if (!now.isBefore(listing.expiresAt)) {
                    return@dbQuery RetryOutcome.Done(AuctionActionResult.fail("이미 마감 시각이 지난 경매입니다."))
                }
                if (listing.listingMode == AuctionListingMode.AUCTION || listing.binPrice == null) {
                    return@dbQuery RetryOutcome.Done(AuctionActionResult.fail("입찰 전용 경매는 즉시 구매할 수 없습니다."))
                }
                if (listing.listingMode == AuctionListingMode.BOTH &&
                    listing.highestBid != null &&
                    listing.highestBid >= listing.binPrice
                ) {
                    return@dbQuery RetryOutcome.Done(AuctionActionResult.fail("현재 최고 입찰가가 즉시구매가에 도달했습니다."))
                }

                val binPrice = listing.binPrice
                val sameHighestBidder = listing.highestBidderUuid == buyerUuid && listing.highestBid != null && listing.highestBid > 0L
                val delta = if (sameHighestBidder) binPrice - listing.highestBid else binPrice
                if (delta > 0L) {
                    val afterDebit = SuitEconomyApi.tryDebitLocked(conn, buyerUuid, delta)
                        ?: return@dbQuery RetryOutcome.Done(AuctionActionResult.fail("잔고가 부족합니다 (즉시구매 필요 코인: $delta 코인)."))
                    check(afterDebit >= 0L)
                } else if (delta < 0L) {
                    SuitEconomyApi.creditLocked(conn, buyerUuid, -delta)
                        ?: error("Missing buyer account $buyerUuid")
                }

                if (!sameHighestBidder && listing.highestBidderUuid != null && listing.highestBid != null && listing.highestBid > 0L) {
                    SuitEconomyApi.creditLocked(conn, listing.highestBidderUuid, listing.highestBid)
                        ?: error("Missing previous highest bidder ${listing.highestBidderUuid}")
                }

                val salesTax = cfg.computeSalesTax(binPrice)
                val sellerProceeds = (binPrice - salesTax).coerceAtLeast(0L)
                val treasuryTaxCredit = computeTreasuryShare(salesTax, shareRate)

                if (treasuryTaxCredit > 0L && treasuryPort != null) {
                    treasuryPort.depositInConnection(
                        conn = conn,
                        sourceTag = "AUCTION_TAX",
                        amount = treasuryTaxCredit,
                        actorUuid = buyerUuid,
                        referenceId = listing.idempotencyKey,
                        reason = "Auction #$listingId BIN sales tax"
                    )
                }

                val settled = conn.prepareStatement(
                    """
                    UPDATE auction_listings
                    SET status = 'SOLD',
                        sales_tax_paid = ?,
                        settled_at = ?,
                        buyer_uuid = ?,
                        final_price = ?
                    WHERE listing_id = ? AND status = 'ACTIVE'
                    RETURNING *
                    """.trimIndent()
                ).use { st ->
                    st.setLong(1, salesTax)
                    st.setTimestamp(2, Timestamp.from(now))
                    st.setObject(3, buyerUuid)
                    st.setLong(4, binPrice)
                    st.setLong(5, listingId)
                    st.executeQuery().use { rs ->
                        check(rs.next())
                        rs.toAuctionListingRecord()
                    }
                }

                // Level 4: Enqueue seller coin proceeds & buyer item into delivery inbox.
                if (sellerProceeds > 0L) {
                    AuctionSqlSupport.insertCoinDeliveryTx(
                        conn = conn,
                        ownerUuid = listing.sellerUuid,
                        listingId = listingId,
                        reason = AuctionDeliveryReason.AUCTION_SOLD_PROCEEDS,
                        coinAmount = sellerProceeds,
                        createdAt = now
                    )
                }
                AuctionSqlSupport.insertItemDeliveryTx(
                    conn = conn,
                    ownerUuid = buyerUuid,
                    listingId = listingId,
                    reason = AuctionDeliveryReason.AUCTION_WIN_ITEM,
                    itemId = listing.itemId,
                    itemCount = listing.itemCount,
                    itemDisplayName = listing.itemDisplayName,
                    payloadBytes = listing.itemPayloadBytes,
                    createdAt = now
                )
                for (port in capabilities.getCapabilities<AuctionOwnershipTransferPort>()) {
                    port.onItemSoldInConnection(
                        conn = conn,
                        category = listing.category.name,
                        itemId = listing.itemId,
                        specSummaryJson = listing.specSummaryJson,
                        sellerUuid = listing.sellerUuid,
                        buyerUuid = buyerUuid,
                        listingId = listingId
                    )
                }
                RetryOutcome.Done(AuctionActionResult.ok(settled, "경매 #$listingId 즉시구매 완료 (${binPrice} 코인) — `/claim`에서 수령하세요."))
            }
            when (step) {
                is RetryOutcome.Done -> return step.result
                RetryOutcome.Retry -> continue
            }
        }
        return AuctionActionResult.fail("동시 경합이 집중되어 잠시 후 다시 시도하세요.")
    }

    suspend fun persistFallbackCancelReturn(
        request: AuctionListRequest,
        fallbackIdempotencyKey: UUID,
        nowOverride: Instant? = null
    ): Long {
        val safeCategory = if (request.category == AuctionCategory.ALL) AuctionCategory.MISC else request.category
        val safeStart = request.startingPrice.coerceAtLeast(1L)
        val safeBin = when (request.listingMode) {
            AuctionListingMode.AUCTION -> null
            AuctionListingMode.BIN -> (request.binPrice ?: safeStart).coerceAtLeast(1L)
            AuctionListingMode.BOTH -> (request.binPrice ?: (safeStart + 1L)).coerceAtLeast(safeStart + 1L)
        }
        val safeDisplayName = request.itemDisplayName.ifBlank { request.itemId }.take(160)
        val safeReq = request.copy(
            idempotencyKey = fallbackIdempotencyKey,
            category = safeCategory,
            itemDisplayName = safeDisplayName,
            startingPrice = safeStart,
            binPrice = safeBin,
            requestShowroom = false
        )
        return db.dbQuery {
            val conn = jdbcConnection()
            val now = nowOverride ?: conn.fetchDbNow()
            SuitEconomyApi.ensureUserRow(conn, safeReq.sellerUuid)
            SuitEconomyApi.lockUserForNoKeyUpdate(conn, safeReq.sellerUuid)
            val existing = AuctionSqlSupport.findByIdempotencyTx(conn, safeReq.sellerUuid, fallbackIdempotencyKey)
            if (existing != null) {
                val existingDeliveryId = conn.prepareStatement(
                    "SELECT delivery_id FROM auction_deliveries WHERE listing_id = ? AND owner_uuid = ? ORDER BY delivery_id ASC LIMIT 1"
                ).use { st ->
                    st.setLong(1, existing.listingId)
                    st.setObject(2, safeReq.sellerUuid)
                    st.executeQuery().use { rs -> if (rs.next()) rs.getLong(1) else null }
                }
                if (existingDeliveryId != null) return@dbQuery existingDeliveryId
            }
            val cancelled = AuctionSqlSupport.insertListingTx(
                conn = conn,
                req = safeReq,
                effectiveStartingPrice = safeStart,
                listingFeePaid = 0L,
                showroomPromoted = false,
                showroomFeePaid = 0L,
                createdAt = now,
                expiresAt = now,
                status = AuctionListingStatus.CANCELLED,
                settledAt = now
            )
            AuctionSqlSupport.insertItemDeliveryTx(
                conn = conn,
                ownerUuid = safeReq.sellerUuid,
                listingId = cancelled.listingId,
                reason = AuctionDeliveryReason.AUCTION_CANCEL_RETURN,
                itemId = safeReq.itemId,
                itemCount = safeReq.itemCount,
                itemDisplayName = safeReq.itemDisplayName,
                payloadBytes = safeReq.itemPayloadBytes,
                createdAt = now
            ).deliveryId
        }
    }

    suspend fun cancelListing(
        listingId: Long,
        actorUuid: UUID,
        nowOverride: Instant? = null
    ): AuctionActionResult<AuctionListingRecord> {
        checkTradingAllowed(actorUuid)?.let { return AuctionActionResult.fail(it) }
        return db.dbQuery {
            val conn = jdbcConnection()
            val now = nowOverride ?: conn.fetchDbNow()

            // Level 1 -> Level 3: lock actor user before locking listing.
            SuitEconomyApi.ensureUserRow(conn, actorUuid)
            SuitEconomyApi.lockUserForNoKeyUpdate(conn, actorUuid)

            val listing = AuctionSqlSupport.lockListingForUpdate(conn, listingId)
                ?: return@dbQuery AuctionActionResult.fail("존재하지 않는 경매 매물입니다: #$listingId")
            if (listing.sellerUuid != actorUuid) {
                return@dbQuery AuctionActionResult.fail("본인이 등록한 경매만 취소할 수 있습니다.")
            }
            if (listing.status != AuctionListingStatus.ACTIVE) {
                return@dbQuery AuctionActionResult.fail("활성 상태인 경매만 취소할 수 있습니다 (${listing.status}).")
            }
            if (listing.bidCount > 0) {
                return@dbQuery AuctionActionResult.fail("입찰이 1건 이상 존재하는 경매는 취소할 수 없습니다.")
            }

            val updated = conn.prepareStatement(
                """
                UPDATE auction_listings
                SET status = 'CANCELLED',
                    settled_at = ?
                WHERE listing_id = ? AND status = 'ACTIVE' AND bid_count = 0
                RETURNING *
                """.trimIndent()
            ).use { st ->
                st.setTimestamp(1, Timestamp.from(now))
                st.setLong(2, listingId)
                st.executeQuery().use { rs ->
                    check(rs.next())
                    rs.toAuctionListingRecord()
                }
            }

            // Upfront listingFee & showroomFee are strictly non-refundable; only the escrowed item returns via delivery inbox.
            AuctionSqlSupport.insertItemDeliveryTx(
                conn = conn,
                ownerUuid = actorUuid,
                listingId = listingId,
                reason = AuctionDeliveryReason.AUCTION_CANCEL_RETURN,
                itemId = listing.itemId,
                itemCount = listing.itemCount,
                itemDisplayName = listing.itemDisplayName,
                payloadBytes = listing.itemPayloadBytes,
                createdAt = now
            )
            AuctionActionResult.ok(updated, "경매 #$listingId 취소 완료 (등록 수수료 미환불, 아이템은 `/claim`으로 반환됨)")
        }
    }

    /**
     * Settles all due ACTIVE auctions (`expires_at <= now`) in bounded batch using `FOR UPDATE SKIP LOCKED` (`INV-AUC-002`).
     */
    suspend fun expireDueListings(
        batchSize: Int = 50,
        nowOverride: Instant? = null
    ): Int {
        val boundedBatch = batchSize.coerceIn(1, 500)
        val precheckNow = nowOverride ?: clock.instant()
        val hasDue = db.readOnlyJdbc { conn ->
            conn.prepareStatement(
                "SELECT 1 FROM auction_listings WHERE status = 'ACTIVE' AND expires_at <= ? LIMIT 1"
            ).use { st ->
                st.setTimestamp(1, Timestamp.from(precheckNow))
                st.executeQuery().use { rs -> rs.next() }
            }
        }
        if (!hasDue) return 0

        val cfg = configProvider()
        val treasuryPort = capabilities.getCapability<MothershipTreasuryPort>()
        val shareRate = cfg.treasuryShareRate.takeIf { it.isFinite() }?.coerceIn(0.0, 1.0) ?: 1.0

        return db.dbQuery {
            val conn = jdbcConnection()
            val now = nowOverride ?: conn.fetchDbNow()

            // Level 2 -> Level 3: lock MAIN treasury before auction_listings.
            // Pass actorUuid = null to depositInConnection so Level 1 users is never touched after Level 2!
            if (treasuryPort != null && shareRate > 0.0) {
                treasuryPort.lockMainTreasuryInConnection(conn)
            }

            val dueListings = conn.prepareStatement(
                """
                SELECT *
                FROM auction_listings
                WHERE status = 'ACTIVE' AND expires_at <= ?
                ORDER BY listing_id ASC
                LIMIT ?
                FOR UPDATE SKIP LOCKED
                """.trimIndent()
            ).use { st ->
                st.setTimestamp(1, Timestamp.from(now))
                st.setInt(2, boundedBatch)
                st.executeQuery().use { rs ->
                    buildList {
                        while (rs.next()) add(rs.toAuctionListingRecord())
                    }
                }
            }

            var processed = 0
            for (listing in dueListings) {
                if (listing.bidCount > 0 && listing.highestBidderUuid != null && listing.highestBid != null) {
                    val winningPrice = listing.highestBid
                    val salesTax = cfg.computeSalesTax(winningPrice)
                    val sellerProceeds = (winningPrice - salesTax).coerceAtLeast(0L)
                    val treasuryTaxCredit = computeTreasuryShare(salesTax, shareRate)

                    if (treasuryTaxCredit > 0L && treasuryPort != null) {
                        treasuryPort.depositInConnection(
                            conn = conn,
                            sourceTag = "AUCTION_TAX",
                            amount = treasuryTaxCredit,
                            actorUuid = null,
                            referenceId = listing.idempotencyKey,
                            reason = "Auction #${listing.listingId} winning bid tax"
                        )
                    }

                    conn.prepareStatement(
                        "UPDATE auction_listings SET status = 'SOLD', sales_tax_paid = ?, settled_at = ?, buyer_uuid = ?, final_price = ? WHERE listing_id = ? AND status = 'ACTIVE'"
                    ).use { st ->
                        st.setLong(1, salesTax)
                        st.setTimestamp(2, Timestamp.from(now))
                        st.setObject(3, listing.highestBidderUuid)
                        st.setLong(4, winningPrice)
                        st.setLong(5, listing.listingId)
                        st.executeUpdate()
                    }

                    if (sellerProceeds > 0L) {
                        AuctionSqlSupport.insertCoinDeliveryTx(
                            conn = conn,
                            ownerUuid = listing.sellerUuid,
                            listingId = listing.listingId,
                            reason = AuctionDeliveryReason.AUCTION_SOLD_PROCEEDS,
                            coinAmount = sellerProceeds,
                            createdAt = now
                        )
                    }
                    AuctionSqlSupport.insertItemDeliveryTx(
                        conn = conn,
                        ownerUuid = listing.highestBidderUuid,
                        listingId = listing.listingId,
                        reason = AuctionDeliveryReason.AUCTION_WIN_ITEM,
                        itemId = listing.itemId,
                        itemCount = listing.itemCount,
                        itemDisplayName = listing.itemDisplayName,
                        payloadBytes = listing.itemPayloadBytes,
                        createdAt = now
                    )
                    for (port in capabilities.getCapabilities<AuctionOwnershipTransferPort>()) {
                        port.onItemSoldInConnection(
                            conn = conn,
                            category = listing.category.name,
                            itemId = listing.itemId,
                            specSummaryJson = listing.specSummaryJson,
                            sellerUuid = listing.sellerUuid,
                            buyerUuid = listing.highestBidderUuid,
                            listingId = listing.listingId
                        )
                    }
                } else {
                    conn.prepareStatement(
                        "UPDATE auction_listings SET status = 'EXPIRED', settled_at = ? WHERE listing_id = ? AND status = 'ACTIVE'"
                    ).use { st ->
                        st.setTimestamp(1, Timestamp.from(now))
                        st.setLong(2, listing.listingId)
                        st.executeUpdate()
                    }
                    AuctionSqlSupport.insertItemDeliveryTx(
                        conn = conn,
                        ownerUuid = listing.sellerUuid,
                        listingId = listing.listingId,
                        reason = AuctionDeliveryReason.AUCTION_EXPIRED_RETURN,
                        itemId = listing.itemId,
                        itemCount = listing.itemCount,
                        itemDisplayName = listing.itemDisplayName,
                        payloadBytes = listing.itemPayloadBytes,
                        createdAt = now
                    )
                }
                processed++
            }
            processed
        }
    }

    suspend fun claimAllCoinDeliveries(ownerUuid: UUID, batchLimit: Int = 500): Pair<Int, Long> {
        checkTradingAllowed(ownerUuid)?.let { throw IllegalStateException(it) }
        return db.dbQuery {
            val safeLimit = batchLimit.coerceIn(1, 2_000)
            val conn = jdbcConnection()
            SuitEconomyApi.ensureUserRow(conn, ownerUuid)
            val currentBal = SuitEconomyApi.lockBalanceForNoKeyUpdate(conn, ownerUuid)
                ?: error("Missing user $ownerUuid")

            val ids = ArrayList<Long>()
            var totalCoins = 0L
            conn.prepareStatement(
                """
                SELECT delivery_id, coin_amount
                FROM auction_deliveries
                WHERE owner_uuid = ? AND kind = 'COIN' AND status = 'AVAILABLE'
                ORDER BY delivery_id ASC
                LIMIT ?
                FOR UPDATE
                """.trimIndent()
            ).use { st ->
                st.setObject(1, ownerUuid)
                st.setInt(2, safeLimit)
                st.executeQuery().use { rs ->
                    while (rs.next()) {
                        ids += rs.getLong("delivery_id")
                        totalCoins = Math.addExact(totalCoins, rs.getLong("coin_amount"))
                    }
                }
            }
            if (ids.isEmpty()) return@dbQuery (0 to 0L)

            val arr = conn.createArrayOf("bigint", ids.toTypedArray())
            try {
                conn.prepareStatement(
                    """
                    UPDATE auction_deliveries
                    SET status = 'DELIVERED', delivered_at = NOW()
                    WHERE delivery_id = ANY(?) AND status = 'AVAILABLE'
                    """.trimIndent()
                ).use { st ->
                    st.setArray(1, arr)
                    st.executeUpdate()
                }
            } finally {
                runCatching { arr.free() }
            }
            Math.addExact(currentBal, totalCoins)
            SuitEconomyApi.creditLocked(conn, ownerUuid, totalCoins)
            ids.size to totalCoins
        }
    }

    suspend fun reserveItemDelivery(ownerUuid: UUID, deliveryId: Long): AuctionItemDeliveryReservation? {
        checkTradingAllowed(ownerUuid)?.let { throw IllegalStateException(it) }
        val token = UUID.randomUUID()
        return db.dbQuery {
            val conn = jdbcConnection()
            SuitEconomyApi.ensureUserRow(conn, ownerUuid)
            SuitEconomyApi.lockUserForNoKeyUpdate(conn, ownerUuid)

            conn.prepareStatement(
                """
                UPDATE auction_deliveries
                SET status = 'DELIVERING',
                    delivery_token = ?,
                    reserved_at = NOW()
                WHERE delivery_id = ?
                  AND owner_uuid = ?
                  AND kind = 'ITEM'
                  AND status = 'AVAILABLE'
                RETURNING *
                """.trimIndent()
            ).use { st ->
                st.setObject(1, token)
                st.setLong(2, deliveryId)
                st.setObject(3, ownerUuid)
                st.executeQuery().use { rs ->
                    if (!rs.next()) null
                    else {
                        val rec = rs.toAuctionDeliveryRecord()
                        AuctionItemDeliveryReservation(
                            deliveryId = rec.deliveryId,
                            ownerUuid = rec.ownerUuid,
                            listingId = rec.listingId,
                            itemId = rec.itemId!!,
                            itemCount = rec.itemCount,
                            itemDisplayName = rec.itemDisplayName,
                            itemPayloadBytes = rec.itemPayloadBytes!!,
                            deliveryToken = token
                        )
                    }
                }
            }
        }
    }

    suspend fun finishItemDelivery(
        deliveryId: Long,
        deliveryToken: UUID,
        delivered: Boolean
    ): Boolean = db.dbQuery {
        val conn = jdbcConnection()
        val sql = if (delivered) {
            """
            UPDATE auction_deliveries
            SET status = 'DELIVERED',
                delivery_token = NULL,
                delivered_at = NOW()
            WHERE delivery_id = ?
              AND delivery_token = ?
              AND status = 'DELIVERING'
            """.trimIndent()
        } else {
            """
            UPDATE auction_deliveries
            SET status = 'AVAILABLE',
                delivery_token = NULL,
                reserved_at = NULL
            WHERE delivery_id = ?
              AND delivery_token = ?
              AND status = 'DELIVERING'
            """.trimIndent()
        }
        conn.prepareStatement(sql).use { st ->
            st.setLong(1, deliveryId)
            st.setObject(2, deliveryToken)
            st.executeUpdate() == 1
        }
    }

    suspend fun listAvailableItemDeliveries(ownerUuid: UUID, limit: Int = 200): List<AuctionDeliveryRecord> =
        db.readOnlyJdbc { conn ->
            conn.prepareStatement(
                """
                SELECT *
                FROM auction_deliveries
                WHERE owner_uuid = ? AND kind = 'ITEM' AND status = 'AVAILABLE'
                ORDER BY delivery_id ASC
                LIMIT ?
                """.trimIndent()
            ).use { st ->
                st.setObject(1, ownerUuid)
                st.setInt(2, limit.coerceIn(1, 500))
                st.executeQuery().use { rs ->
                    buildList { while (rs.next()) add(rs.toAuctionDeliveryRecord()) }
                }
            }
        }

    suspend fun summarizeClaimableForOwner(ownerUuid: UUID): Triple<Int, Long, Int> = db.readOnlyJdbc { conn ->
        conn.prepareStatement(
            """
            SELECT
                COUNT(*) FILTER (WHERE kind = 'ITEM' AND status = 'AVAILABLE') AS item_cnt,
                COALESCE(SUM(coin_amount) FILTER (WHERE kind = 'COIN' AND status = 'AVAILABLE'), 0) AS coin_sum,
                COUNT(*) FILTER (WHERE status = 'DELIVERING') AS stale_cnt
            FROM auction_deliveries
            WHERE owner_uuid = ?
            """.trimIndent()
        ).use { st ->
            st.setObject(1, ownerUuid)
            st.executeQuery().use { rs ->
                if (!rs.next()) Triple(0, 0L, 0)
                else Triple(rs.getInt("item_cnt"), rs.getLong("coin_sum"), rs.getInt("stale_cnt"))
            }
        }
    }

    suspend fun findStaleDeliveries(thresholdMinutes: Long): List<StaleDeliveryEntry> = db.readOnlyJdbc { conn ->
        val cutoff = staleCutoffTimestamp(clock, thresholdMinutes, MAX_STALE_MINUTES)
        conn.prepareStatement(
            """
            SELECT *
            FROM auction_deliveries
            WHERE status = 'DELIVERING' AND reserved_at IS NOT NULL AND reserved_at <= ?
            ORDER BY reserved_at ASC
            LIMIT 200
            """.trimIndent()
        ).use { st ->
            st.setTimestamp(1, cutoff)
            st.executeQuery().use { rs ->
                buildList {
                    while (rs.next()) {
                        val rec = rs.toAuctionDeliveryRecord()
                        add(
                            StaleDeliveryEntry(
                                domain = "auction-delivery",
                                summary = AuctionSqlSupport.formatStaleDeliverySummary(rec),
                                recordKey = rec.deliveryId.toString(),
                                reservedAt = rec.reservedAt
                            )
                        )
                    }
                }
            }
        }
    }

    suspend fun resolveStaleDelivery(
        deliveryId: Long,
        action: StaleResolutionAction,
        minAgeMinutes: Long
    ): Boolean = db.dbQuery {
        val conn = jdbcConnection()
        val cutoff = staleCutoffTimestamp(clock, minAgeMinutes, MAX_STALE_MINUTES)
        val sql = when (action) {
            StaleResolutionAction.CONFIRM_DELIVERED ->
                """
                UPDATE auction_deliveries
                SET status = 'DELIVERED', delivery_token = NULL, delivered_at = NOW()
                WHERE delivery_id = ? AND status = 'DELIVERING' AND reserved_at IS NOT NULL AND reserved_at <= ?
                """.trimIndent()
            StaleResolutionAction.REOPEN_AVAILABLE ->
                """
                UPDATE auction_deliveries
                SET status = 'AVAILABLE', delivery_token = NULL, reserved_at = NULL
                WHERE delivery_id = ? AND status = 'DELIVERING' AND reserved_at IS NOT NULL AND reserved_at <= ?
                """.trimIndent()
        }
        conn.prepareStatement(sql).use { st ->
            st.setLong(1, deliveryId)
            st.setTimestamp(2, cutoff)
            st.executeUpdate() == 1
        }
    }

    suspend fun getListing(listingId: Long): AuctionListingRecord? = db.readOnlyJdbc { conn ->
        conn.prepareStatement("SELECT * FROM auction_listings WHERE listing_id = ?").use { st ->
            st.setLong(1, listingId)
            st.executeQuery().use { rs -> if (rs.next()) rs.toAuctionListingRecord() else null }
        }
    }

    suspend fun findByIdempotencyKey(sellerUuid: UUID, idempotencyKey: UUID): AuctionListingRecord? =
        db.readOnlyJdbc { conn ->
            AuctionSqlSupport.findByIdempotencyTx(conn, sellerUuid, idempotencyKey)
        }

    suspend fun queryListings(filter: AuctionQueryFilter): AuctionPageResult = db.readOnlyJdbc { conn ->
        val conditions = ArrayList<String>()
        val params = ArrayList<Any>()

        if (filter.includeOnlyActive) {
            conditions.add("status = 'ACTIVE'")
        }
        if (filter.category != AuctionCategory.ALL) {
            conditions.add("category = ?")
            params.add(filter.category.name)
        }
        when (filter.modeFilter) {
            AuctionBrowseModeFilter.ALL -> Unit
            AuctionBrowseModeFilter.BIN -> conditions.add("listing_mode IN ('BIN', 'BOTH')")
            AuctionBrowseModeFilter.AUCTION -> conditions.add("listing_mode IN ('AUCTION', 'BOTH')")
        }
        if (filter.sellerUuid != null) {
            conditions.add("seller_uuid = ?")
            params.add(filter.sellerUuid)
        }
        if (filter.onlyPromotedShowroom) {
            conditions.add("showroom_promoted = TRUE")
        }
        val search = filter.searchQuery.trim()
        if (search.isNotEmpty()) {
            val escaped = search.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")
            conditions.add("(item_display_name ILIKE ? ESCAPE '\\' OR item_id ILIKE ? ESCAPE '\\')")
            params.add("%$escaped%")
            params.add("%$escaped%")
        }

        val whereSql = if (conditions.isEmpty()) "" else "WHERE " + conditions.joinToString(" AND ")
        val orderSql = when (filter.sortOrder) {
            AuctionSortOrder.ENDING_SOON -> "ORDER BY expires_at ASC, listing_id ASC"
            AuctionSortOrder.PRICE_ASC -> "ORDER BY COALESCE(highest_bid, bin_price, starting_price) ASC, listing_id ASC"
            AuctionSortOrder.PRICE_DESC -> "ORDER BY COALESCE(highest_bid, bin_price, starting_price) DESC, listing_id DESC"
            AuctionSortOrder.MOST_BIDS -> "ORDER BY bid_count DESC, expires_at ASC, listing_id DESC"
            AuctionSortOrder.NEWEST -> "ORDER BY created_at DESC, listing_id DESC"
        }

        val pageSize = filter.pageSize.coerceIn(1, 100)
        val total = conn.prepareStatement("SELECT COUNT(*) FROM auction_listings $whereSql").use { st ->
            params.forEachIndexed { idx, p -> st.setObject(idx + 1, p) }
            st.executeQuery().use { rs -> if (rs.next()) rs.getInt(1) else 0 }
        }
        val totalPages = ((total + pageSize - 1) / pageSize).coerceAtLeast(1)
        val safePage = filter.page.coerceIn(0, totalPages - 1)
        val offset = safePage * pageSize

        val items = conn.prepareStatement("SELECT * FROM auction_listings $whereSql $orderSql LIMIT ? OFFSET ?").use { st ->
            var idx = 1
            for (p in params) st.setObject(idx++, p)
            st.setInt(idx++, pageSize)
            st.setInt(idx, offset)
            st.executeQuery().use { rs ->
                buildList { while (rs.next()) add(rs.toAuctionListingRecord()) }
            }
        }
        AuctionPageResult(items = items, totalCount = total, page = safePage, pageSize = pageSize)
    }

    suspend fun listTopTrendingSuitLoadouts(limit: Int): List<Pair<String, String>> = db.readOnlyJdbc { conn ->
        conn.prepareStatement(
            """
            SELECT MIN(item_display_name) AS title, suit_loadout_code, COUNT(*) AS cnt
            FROM auction_listings
            WHERE category = 'SUIT'
              AND suit_loadout_code IS NOT NULL
              AND length(trim(suit_loadout_code)) > 0
              AND status IN ('ACTIVE', 'SOLD')
            GROUP BY suit_loadout_code
            ORDER BY cnt DESC, MAX(created_at) DESC
            LIMIT ?
            """.trimIndent()
        ).use { st ->
            st.setInt(1, limit.coerceIn(1, 32))
            st.executeQuery().use { rs ->
                buildList {
                    while (rs.next()) {
                        add(rs.getString("title") to rs.getString("suit_loadout_code"))
                    }
                }
            }
        }
    }

    companion object {
        const val MAX_RETRY_ATTEMPTS: Int = 8
        const val MAX_STALE_MINUTES: Long = 525_600L

        internal fun checkPlayerTradeSanctionReason(actorUuid: UUID): String? {
            val subj = AuthzSubject.user(actorUuid)
            if (SuitAuthzEngine.check(subj, "server", "global", "banned")) {
                return "서비스 이용 제한 상태에서는 경매장을 이용할 수 없습니다."
            }
            if (SuitAuthzEngine.check(subj, "server", "global", "trade_frozen")) {
                return "거래 제한 상태에서는 경매장을 이용할 수 없습니다."
            }
            if (SuitAuthzEngine.check(subj, "mothership", "main", "exiled")) {
                return "모선 추방 상태에서는 경매장을 이용할 수 없습니다."
            }
            val secPort = SuitCoreRuntime.capabilities
                .getCapability<prd.minecraft.suit.core.persistence.PlanetarySecurityPolicyPort>()
            if (secPort != null && secPort.isOrbitalSecurityActive() && secPort.isTradeSanctioned(actorUuid)) {
                return "보안 등급 제재 상태에서는 경매장을 이용할 수 없습니다."
            }
            return null
        }

        internal fun defaultIsSanctioned(actorUuid: UUID): Boolean =
            checkPlayerTradeSanctionReason(actorUuid) != null

        internal fun defaultCircuitCheck(): Pair<Boolean, String?> =
            OpsCircuitBreakerGate.isTrippedGlobal(OpsCircuitBreakerGate.GATE_AUCTION_TRADING) to
                OpsCircuitBreakerGate.reasonGlobal(OpsCircuitBreakerGate.GATE_AUCTION_TRADING)

        internal fun computeTreasuryShare(amount: Long, shareRate: Double): Long {
            if (amount <= 0L || shareRate <= 0.0 || !shareRate.isFinite()) return 0L
            if (shareRate >= 1.0) return amount
            return BigDecimal.valueOf(amount)
                .multiply(BigDecimal.valueOf(shareRate))
                .setScale(0, RoundingMode.FLOOR)
                .toLong()
                .coerceIn(0L, amount)
        }
    }
}
