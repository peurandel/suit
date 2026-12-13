package prd.minecraft.suit.auction

import prd.minecraft.suit.config.SystemParameterSnapshot
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.Instant
import java.util.UUID

enum class AuctionCategory(val displayName: String) {
    ALL("전체"),
    SUIT("엑소슈트 · 코어/파츠"),
    WEAPON("SF 무기 · 탄약"),
    TOOL_ARMOR("장비 · 마법부여"),
    BLUEPRINT_SLB("슈트 청사진 (SLB1)"),
    BUILDING_BPC("건축 청사진 (BPC)"),
    MISC("희귀 · 기타");

    companion object {
        val LISTABLE: List<AuctionCategory> = listOf(SUIT, WEAPON, TOOL_ARMOR, BLUEPRINT_SLB, BUILDING_BPC, MISC)

        fun fromStorage(raw: String): AuctionCategory =
            runCatching { valueOf(raw.trim().uppercase()) }.getOrDefault(MISC)
    }
}

enum class AuctionListingMode(val displayName: String) {
    BIN("즉시구매(BIN)"),
    AUCTION("경매(AUCTION)"),
    BOTH("입찰+즉시구매");

    companion object {
        fun fromStorage(raw: String): AuctionListingMode =
            runCatching { valueOf(raw.trim().uppercase()) }.getOrDefault(BIN)
    }
}

enum class AuctionBrowseModeFilter(val displayName: String) {
    ALL("전체 모드"),
    BIN("즉시구매만"),
    AUCTION("입찰 경매만")
}

enum class AuctionSortOrder(val displayName: String) {
    ENDING_SOON("마감 임박순"),
    PRICE_ASC("가격 낮은순"),
    PRICE_DESC("가격 높은순"),
    MOST_BIDS("입찰 많은순"),
    NEWEST("최신 등록순")
}

enum class AuctionDurationBucket(val hours: Int, val label: String) {
    H12(12, "12시간"),
    H24(24, "24시간"),
    H48(48, "48시간"),
    H72(72, "72시간");

    companion object {
        fun fromHours(hours: Int): AuctionDurationBucket? =
            entries.firstOrNull { it.hours == hours }
    }
}

enum class AuctionListingStatus {
    ACTIVE,
    SOLD,
    EXPIRED,
    CANCELLED
}

enum class AuctionDeliveryKind {
    COIN,
    ITEM
}

enum class AuctionDeliveryReason {
    AUCTION_SOLD_PROCEEDS,
    AUCTION_WIN_ITEM,
    AUCTION_EXPIRED_RETURN,
    AUCTION_CANCEL_RETURN
}

enum class AuctionDeliveryStatus {
    AVAILABLE,
    DELIVERING,
    DELIVERED
}

/**
 * Dynamic COUNCIL-tunable auction & showroom parameters read lock-free from [SystemParameterSnapshot].
 */
data class AuctionConfigSnapshot(
    val minListingFee: Long = 100L,
    val listingFeeRate12h: Double = 0.010,
    val listingFeeRate24h: Double = 0.015,
    val listingFeeRate48h: Double = 0.020,
    val listingFeeRate72h: Double = 0.030,
    val salesTaxRate: Double = 0.020,
    val maxActivePerPlayer: Int = 5,
    val maxDailyListingsPerPlayer: Int = 20,
    val minStartPrice: Long = 100L,
    val minBidIncrementRate: Double = 0.05,
    val antiSnipeWindowSec: Int = 60,
    val antiSnipeExtendSec: Int = 60,
    val antiSnipeMaxTotalExtendSec: Int = 1800,
    val treasuryShareRate: Double = 1.0,
    val showroomSuitMinPrice: Long = 50_000L,
    val showroomSuitListingFee: Long = 2_500L
) {
    fun feeRateFor(duration: AuctionDurationBucket): Double = when (duration) {
        AuctionDurationBucket.H12 -> listingFeeRate12h
        AuctionDurationBucket.H24 -> listingFeeRate24h
        AuctionDurationBucket.H48 -> listingFeeRate48h
        AuctionDurationBucket.H72 -> listingFeeRate72h
    }.coerceIn(0.0, 0.25)

    fun computeListingFee(basePrice: Long, duration: AuctionDurationBucket): Long {
        if (basePrice <= 0L) return minListingFee.coerceAtLeast(0L)
        val rate = feeRateFor(duration)
        val proportional = ceilMultiply(basePrice, rate)
        return maxOf(minListingFee.coerceAtLeast(0L), proportional)
    }

    fun computeSalesTax(grossPrice: Long): Long {
        if (grossPrice <= 0L || salesTaxRate <= 0.0 || !salesTaxRate.isFinite()) return 0L
        if (salesTaxRate >= 1.0) return grossPrice
        return ceilMultiply(grossPrice, salesTaxRate).coerceIn(0L, grossPrice)
    }

    fun computeMinimumNextBid(listing: AuctionListingRecord): Long =
        if (listing.bidCount == 0 || listing.highestBid == null) {
            listing.startingPrice
        } else {
            val inc = maxOf(1L, ceilMultiply(listing.highestBid, minBidIncrementRate.coerceIn(0.01, 0.50)))
            Math.addExact(listing.highestBid, inc)
        }

    companion object {
        fun from(snapshot: SystemParameterSnapshot): AuctionConfigSnapshot = AuctionConfigSnapshot(
            minListingFee = snapshot.longOr("auction.min_listing_fee", 100L).coerceIn(0L, 1_000_000L),
            listingFeeRate12h = snapshot.doubleOr("auction.listing_fee_rate_12h", 0.010).coerceIn(0.0, 0.25),
            listingFeeRate24h = snapshot.doubleOr("auction.listing_fee_rate_24h", 0.015).coerceIn(0.0, 0.25),
            listingFeeRate48h = snapshot.doubleOr("auction.listing_fee_rate_48h", 0.020).coerceIn(0.0, 0.25),
            listingFeeRate72h = snapshot.doubleOr("auction.listing_fee_rate_72h", 0.030).coerceIn(0.0, 0.25),
            salesTaxRate = snapshot.doubleOr("auction.sales_tax_rate", 0.020).coerceIn(0.0, 0.50),
            maxActivePerPlayer = snapshot.intOr("auction.max_active_per_player", 5).coerceIn(1, 30),
            maxDailyListingsPerPlayer = snapshot.intOr("auction.max_daily_listings_per_player", 20).coerceIn(1, 200),
            minStartPrice = snapshot.longOr("auction.min_start_price", 100L).coerceIn(1L, 100_000_000L),
            minBidIncrementRate = snapshot.doubleOr("auction.min_bid_increment_rate", 0.05).coerceIn(0.01, 0.50),
            antiSnipeWindowSec = snapshot.intOr("auction.anti_snipe_window_sec", 60).coerceIn(0, 600),
            antiSnipeExtendSec = snapshot.intOr("auction.anti_snipe_extend_sec", 60).coerceIn(0, 600),
            antiSnipeMaxTotalExtendSec = snapshot.intOr("auction.anti_snipe_max_total_extend_sec", 1800).coerceIn(0, 7200),
            treasuryShareRate = snapshot.doubleOr("auction.treasury_share_rate", 1.0).coerceIn(0.0, 1.0),
            showroomSuitMinPrice = snapshot.longOr("showroom.suit_min_price", 50_000L).coerceIn(0L, 100_000_000L),
            showroomSuitListingFee = snapshot.longOr("showroom.suit_listing_fee", 2_500L).coerceIn(0L, 10_000_000L)
        )

        internal fun ceilMultiply(amount: Long, rate: Double): Long {
            if (amount <= 0L || rate <= 0.0 || !rate.isFinite()) return 0L
            val prod = BigDecimal.valueOf(amount).multiply(BigDecimal.valueOf(rate))
                .setScale(0, RoundingMode.CEILING)
            return if (prod > BigDecimal.valueOf(Long.MAX_VALUE)) Long.MAX_VALUE else prod.longValueExact()
        }
    }
}

val SystemParameterSnapshot.auctionConfig: AuctionConfigSnapshot
    get() = AuctionConfigSnapshot.from(this)

data class AuctionListingRecord(
    val listingId: Long,
    val sellerUuid: UUID,
    val idempotencyKey: UUID,
    val category: AuctionCategory,
    val listingMode: AuctionListingMode,
    val itemId: String,
    val itemCount: Int,
    val itemDisplayName: String,
    val itemPayloadBytes: ByteArray,
    val specSummaryJson: String,
    val suitLoadoutCode: String?,
    val cosmeticHintJson: String,
    val buildingEditionUuid: UUID?,
    val showroomPromoted: Boolean,
    val showroomFeePaid: Long,
    val startingPrice: Long,
    val binPrice: Long?,
    val highestBid: Long?,
    val highestBidderUuid: UUID?,
    val bidCount: Int,
    val listingFeePaid: Long,
    val salesTaxPaid: Long,
    val durationHours: Int,
    val extendedSeconds: Int,
    val status: AuctionListingStatus,
    val expiresAt: Instant,
    val createdAt: Instant,
    val settledAt: Instant?,
    val buyerUuid: UUID? = null,
    val finalPrice: Long? = null
) {
    val displayCurrentPrice: Long
        get() = when (listingMode) {
            AuctionListingMode.BIN -> binPrice ?: startingPrice
            AuctionListingMode.AUCTION -> highestBid ?: startingPrice
            AuctionListingMode.BOTH -> highestBid ?: binPrice ?: startingPrice
        }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is AuctionListingRecord) return false
        return listingId == other.listingId &&
            sellerUuid == other.sellerUuid &&
            status == other.status &&
            highestBid == other.highestBid &&
            bidCount == other.bidCount &&
            expiresAt == other.expiresAt
    }

    override fun hashCode(): Int = listingId.hashCode()
}

data class AuctionBidRecord(
    val bidId: Long,
    val listingId: Long,
    val bidderUuid: UUID,
    val bidAmount: Long,
    val createdAt: Instant
)

data class AuctionDeliveryRecord(
    val deliveryId: Long,
    val ownerUuid: UUID,
    val listingId: Long,
    val kind: AuctionDeliveryKind,
    val reason: AuctionDeliveryReason,
    val coinAmount: Long,
    val itemId: String?,
    val itemCount: Int,
    val itemDisplayName: String?,
    val itemPayloadBytes: ByteArray?,
    val status: AuctionDeliveryStatus,
    val deliveryToken: UUID?,
    val reservedAt: Instant?,
    val deliveredAt: Instant?,
    val createdAt: Instant
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is AuctionDeliveryRecord) return false
        return deliveryId == other.deliveryId && status == other.status && deliveryToken == other.deliveryToken
    }

    override fun hashCode(): Int = deliveryId.hashCode()
}

data class AuctionItemDeliveryReservation(
    val deliveryId: Long,
    val ownerUuid: UUID,
    val listingId: Long,
    val itemId: String,
    val itemCount: Int,
    val itemDisplayName: String?,
    val itemPayloadBytes: ByteArray,
    val deliveryToken: UUID
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is AuctionItemDeliveryReservation) return false
        return deliveryId == other.deliveryId && deliveryToken == other.deliveryToken
    }

    override fun hashCode(): Int = deliveryId.hashCode()
}

data class AuctionQueryFilter(
    val category: AuctionCategory = AuctionCategory.ALL,
    val modeFilter: AuctionBrowseModeFilter = AuctionBrowseModeFilter.ALL,
    val sortOrder: AuctionSortOrder = AuctionSortOrder.ENDING_SOON,
    val searchQuery: String = "",
    val sellerUuid: UUID? = null,
    val onlyPromotedShowroom: Boolean = false,
    val includeOnlyActive: Boolean = true,
    val page: Int = 0,
    val pageSize: Int = 36
)

data class AuctionPageResult(
    val items: List<AuctionListingRecord>,
    val totalCount: Int,
    val page: Int,
    val pageSize: Int
)

data class AuctionListRequest(
    val sellerUuid: UUID,
    val idempotencyKey: UUID,
    val category: AuctionCategory,
    val listingMode: AuctionListingMode,
    val itemId: String,
    val itemCount: Int,
    val itemDisplayName: String,
    val itemPayloadBytes: ByteArray,
    val specSummaryJson: String = "{}",
    val suitLoadoutCode: String? = null,
    val cosmeticHintJson: String = "{}",
    val buildingEditionUuid: UUID? = null,
    val startingPrice: Long,
    val binPrice: Long?,
    val duration: AuctionDurationBucket,
    val requestShowroom: Boolean = false
)

data class AuctionActionResult<T>(
    val success: Boolean,
    val message: String,
    val data: T? = null,
    val idempotentReplay: Boolean = false
) {
    companion object {
        fun <T> ok(data: T, message: String = "완료", idempotentReplay: Boolean = false): AuctionActionResult<T> =
            AuctionActionResult(true, message, data, idempotentReplay)

        fun <T> fail(message: String): AuctionActionResult<T> =
            AuctionActionResult(false, message, null, false)
    }
}
