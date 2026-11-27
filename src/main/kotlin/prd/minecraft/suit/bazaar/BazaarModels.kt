package prd.minecraft.suit.bazaar

import java.time.Instant
import java.util.UUID

enum class OrderSide { BUY, SELL }

enum class OrderStatus { ACTIVE, FILLED, CANCELLED }

enum class EscrowStatus { LOCKED, RELEASED, CONSUMED }

enum class SettlementKind { COIN, ITEM }

enum class SettlementReason {
    MAKER_SELL_PROCEEDS,
    MAKER_BUY_ITEMS,
    CANCEL_BUY_REFUND,
    CANCEL_SELL_RETURN,
    PRICE_IMPROVEMENT_REFUND,
    INSTANT_BUY_REMAINDER,
    INSTANT_SELL_RETURN
}

enum class SettlementStatus { AVAILABLE, DELIVERING, DELIVERED }

enum class StaleResolutionAction {
    CONFIRM_DELIVERED,
    REOPEN_AVAILABLE
}

data class BazaarPricingConfig(
    val storageFeeRatePerHour: Double = 0.0
) {
    init {
        require(storageFeeRatePerHour >= 0.0 && storageFeeRatePerHour.isFinite()) {
            "storageFeeRatePerHour must be finite and non-negative"
        }
    }
}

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
    val totalBuyVolume: Int,
    val totalSellVolume: Int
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
    val updatedAt: Instant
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

data class InstantBuyResult(
    val filledQuantity: Int,
    val totalSpent: Long,
    val trades: List<BazaarTradeRecord>
)

data class InstantSellResult(
    val filledQuantity: Int,
    val totalEarned: Long,
    val unfilledQuantity: Int,
    val trades: List<BazaarTradeRecord>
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

