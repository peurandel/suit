package prd.minecraft.suit.bazaar

import prd.minecraft.suit.config.SystemParameterSnapshot
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID

/**
 * Pure pricing parameters for Bazaar lazy storage fee and trade tax (read lock-free from [SystemParameterSnapshot]).
 */
data class BazaarPricingConfig(
    val storageFeeRatePerHour: Double = 0.0,
    val tradeTaxRate: Double = 0.0
) {
    val storageFeeRatePerHourBd: BigDecimal = BigDecimal.valueOf(storageFeeRatePerHour)
    val tradeTaxRateBd: BigDecimal = BigDecimal.valueOf(tradeTaxRate)

    init {
        require(storageFeeRatePerHour >= 0.0 && storageFeeRatePerHour.isFinite()) {
            "storageFeeRatePerHour must be finite and non-negative"
        }
        require(tradeTaxRate >= 0.0 && tradeTaxRate <= 1.0 && tradeTaxRate.isFinite()) {
            "tradeTaxRate must be finite and in [0.0, 1.0]"
        }
    }

    companion object {
        /** Phase 2 default: 2% basic trade tax. */
        val PHASE2_DEFAULT = BazaarPricingConfig(
            storageFeeRatePerHour = 0.0,
            tradeTaxRate = 0.02
        )

        fun from(snapshot: SystemParameterSnapshot): BazaarPricingConfig = BazaarPricingConfig(
            storageFeeRatePerHour = snapshot.doubleOr("bazaar.storage_fee_rate_per_hour", PHASE2_DEFAULT.storageFeeRatePerHour),
            tradeTaxRate = snapshot.doubleOr("bazaar.trade_tax_rate", PHASE2_DEFAULT.tradeTaxRate)
        )
    }
}

val SystemParameterSnapshot.bazaarPricing: BazaarPricingConfig
    get() = BazaarPricingConfig.from(this)

enum class OrderSide { BUY, SELL }

enum class OrderStatus { ACTIVE, FILLED, CANCELLED, EXPIRED }

enum class EscrowStatus { LOCKED, RELEASED, CONSUMED }

enum class SettlementKind { COIN, ITEM }

enum class SettlementReason {
    MAKER_SELL_PROCEEDS,
    MAKER_BUY_ITEMS,
    CANCEL_BUY_REFUND,
    CANCEL_SELL_RETURN,
    EXPIRE_BUY_REFUND,
    EXPIRE_SELL_RETURN,
    PRICE_IMPROVEMENT_REFUND,
    INSTANT_BUY_REMAINDER,
    INSTANT_SELL_RETURN
}

enum class SettlementStatus { AVAILABLE, DELIVERING, DELIVERED }

data class BazaarItemRecord(
    val itemId: String,
    val displayName: String,
    val category: String,
    val active: Boolean
)

data class OrderBookSummary(
    val itemId: String,
    val bestBuyPrice: Long?,
    val bestSellPrice: Long?,
    val totalBuyVolume: Long,
    val totalSellVolume: Long
)

data class BazaarOrderRecord(
    val id: Long,
    val ownerUuid: UUID,
    val itemId: String,
    val side: OrderSide,
    val unitPrice: Long,
    val initialAmount: Int,
    val filledAmount: Int,
    val status: OrderStatus,
    val createdAt: Instant,
    val updatedAt: Instant,
    val expiresAt: Instant? = null
) {
    val remainingAmount: Int
        get() = initialAmount - filledAmount
}

data class BazaarEscrowRecord(
    val id: Long,
    val orderId: Long,
    val ownerUuid: UUID,
    val itemId: String,
    val initialDepositedQty: Int,
    val remainingQty: Int,
    val status: EscrowStatus
)

data class BazaarTradeRecord(
    val id: Long,
    val orderId: Long,
    val itemId: String,
    val makerUuid: UUID,
    val takerUuid: UUID,
    val makerSide: OrderSide,
    val quantity: Int,
    val unitPrice: Long,
    val totalPrice: Long,
    val storageFee: Long,
    val tradeTax: Long = 0L,
    val createdAt: Instant
)

data class BazaarSettlementRecord(
    val id: Long,
    val ownerUuid: UUID,
    val kind: SettlementKind,
    val reason: SettlementReason,
    val itemId: String?,
    val coinAmount: Long,
    val initialItemAmount: Int,
    val itemAmount: Int,
    val orderId: Long?,
    val tradeId: Long?,
    val parentSettlementId: Long?,
    val status: SettlementStatus,
    val deliveryToken: UUID?,
    val reservedAt: Instant?,
    val deliveredAt: Instant?,
    val createdAt: Instant
)

enum class BazaarSellOperationKind {
    INSTANT_SELL,
    PLACE_SELL_ORDER
}

data class CommittedSellOperation(
    val idempotencyKey: UUID,
    val ownerUuid: UUID,
    val operation: BazaarSellOperationKind,
    val itemId: String,
    val requestedQuantity: Int,
    val filledQuantity: Int,
    val totalEarned: Long,
    val unfilledQuantity: Int,
    val orderId: Long?,
    val returnReservation: ItemReservation?
)

data class InstantBuyResult(
    val filledQuantity: Int,
    val totalSpent: Long,
    val trades: List<BazaarTradeRecord>,
    val deliveryReservation: ItemReservation? = null
)

data class InstantSellResult(
    val filledQuantity: Int,
    val totalEarned: Long,
    val unfilledQuantity: Int,
    val trades: List<BazaarTradeRecord>,
    val returnReservation: ItemReservation? = null
)

data class CancelOrderResult(
    val orderId: Long,
    val side: OrderSide,
    val refundedQuantity: Int,
    val refundedCoins: Long,
    val settlementId: Long?
)

data class ItemReservation(
    val settlementId: Long,
    val ownerUuid: UUID,
    val itemId: String,
    val itemAmount: Int,
    val deliveryToken: UUID
)

data class DeliveryCompletionResult(
    val settlementId: Long,
    val deliveredQuantity: Int,
    val remainderSettlementId: Long?,
    val releasedToAvailable: Boolean
)

