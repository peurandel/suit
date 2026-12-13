package prd.minecraft.suit.auction

import java.sql.Connection
import java.sql.ResultSet
import java.sql.Timestamp
import java.sql.Types
import java.time.Instant
import java.util.UUID

/**
 * Shared PostgreSQL JDBC helpers and row mappers for [AuctionService] (`ADR-025`, `INV-AUC-001 ~ 004`).
 */
internal object AuctionSqlSupport {

    fun findByIdempotencyTx(conn: Connection, sellerUuid: UUID, idempotencyKey: UUID): AuctionListingRecord? =
        conn.prepareStatement(
            "SELECT * FROM auction_listings WHERE seller_uuid = ? AND idempotency_key = ?"
        ).use { st ->
            st.setObject(1, sellerUuid)
            st.setObject(2, idempotencyKey)
            st.executeQuery().use { rs -> if (rs.next()) rs.toAuctionListingRecord() else null }
        }

    fun countActiveForSellerTx(conn: Connection, sellerUuid: UUID): Int =
        conn.prepareStatement(
            "SELECT COUNT(*) FROM auction_listings WHERE seller_uuid = ? AND status = 'ACTIVE'"
        ).use { st ->
            st.setObject(1, sellerUuid)
            st.executeQuery().use { rs -> if (rs.next()) rs.getInt(1) else 0 }
        }

    fun countRecent24hForSellerTx(conn: Connection, sellerUuid: UUID, cutoff: Instant): Int =
        conn.prepareStatement(
            "SELECT COUNT(*) FROM auction_listings WHERE seller_uuid = ? AND created_at >= ? AND NOT (status = 'CANCELLED' AND expires_at = created_at)"
        ).use { st ->
            st.setObject(1, sellerUuid)
            st.setTimestamp(2, Timestamp.from(cutoff))
            st.executeQuery().use { rs -> if (rs.next()) rs.getInt(1) else 0 }
        }

    fun lockListingForUpdate(conn: Connection, listingId: Long): AuctionListingRecord? =
        conn.prepareStatement("SELECT * FROM auction_listings WHERE listing_id = ? FOR UPDATE").use { st ->
            st.setLong(1, listingId)
            st.executeQuery().use { rs -> if (rs.next()) rs.toAuctionListingRecord() else null }
        }

    fun peekSellerAndHighestBidder(conn: Connection, listingId: Long): Triple<Boolean, UUID?, UUID?> =
        conn.prepareStatement(
            "SELECT seller_uuid, highest_bidder_uuid FROM auction_listings WHERE listing_id = ?"
        ).use { st ->
            st.setLong(1, listingId)
            st.executeQuery().use { rs ->
                if (!rs.next()) {
                    Triple(false, null, null)
                } else {
                    Triple(
                        true,
                        rs.getObject("seller_uuid", UUID::class.java),
                        rs.getObject("highest_bidder_uuid")?.let { it as UUID }
                    )
                }
            }
        }

    fun insertListingTx(
        conn: Connection,
        req: AuctionListRequest,
        effectiveStartingPrice: Long,
        listingFeePaid: Long,
        showroomPromoted: Boolean,
        showroomFeePaid: Long,
        createdAt: Instant,
        expiresAt: Instant,
        status: AuctionListingStatus = AuctionListingStatus.ACTIVE,
        settledAt: Instant? = null
    ): AuctionListingRecord = conn.prepareStatement(
        """
        INSERT INTO auction_listings (
            seller_uuid, idempotency_key, category, listing_mode,
            item_id, item_count, item_display_name, item_payload_bytes,
            spec_summary_json, suit_loadout_code, cosmetic_hint_json, building_edition_uuid,
            showroom_promoted, showroom_fee_paid,
            starting_price, bin_price, highest_bid, highest_bidder_uuid, bid_count,
            listing_fee_paid, sales_tax_paid, duration_hours, extended_seconds,
            status, expires_at, created_at, settled_at
        ) VALUES (
            ?, ?, ?, ?,
            ?, ?, ?, ?,
            ?::jsonb, ?, ?::jsonb, ?,
            ?, ?,
            ?, ?, NULL, NULL, 0,
            ?, 0, ?, 0,
            ?, ?, ?, ?
        )
        RETURNING *
        """.trimIndent()
    ).use { st ->
        st.setObject(1, req.sellerUuid)
        st.setObject(2, req.idempotencyKey)
        st.setString(3, req.category.name)
        st.setString(4, req.listingMode.name)
        st.setString(5, req.itemId.take(128))
        st.setInt(6, req.itemCount)
        st.setString(7, req.itemDisplayName.take(160))
        st.setBytes(8, req.itemPayloadBytes)
        st.setString(9, req.specSummaryJson.ifBlank { "{}" })
        if (req.suitLoadoutCode != null) st.setString(10, req.suitLoadoutCode) else st.setNull(10, Types.VARCHAR)
        st.setString(11, req.cosmeticHintJson.ifBlank { "{}" })
        if (req.buildingEditionUuid != null) st.setObject(12, req.buildingEditionUuid) else st.setNull(12, Types.OTHER)
        st.setBoolean(13, showroomPromoted)
        st.setLong(14, showroomFeePaid)
        st.setLong(15, effectiveStartingPrice)
        if (req.binPrice != null) st.setLong(16, req.binPrice) else st.setNull(16, Types.BIGINT)
        st.setLong(17, listingFeePaid)
        st.setShort(18, req.duration.hours.toShort())
        st.setString(19, status.name)
        st.setTimestamp(20, Timestamp.from(expiresAt))
        st.setTimestamp(21, Timestamp.from(createdAt))
        if (settledAt != null) st.setTimestamp(22, Timestamp.from(settledAt)) else st.setNull(22, Types.TIMESTAMP_WITH_TIMEZONE)
        st.executeQuery().use { rs ->
            check(rs.next())
            rs.toAuctionListingRecord()
        }
    }

    fun insertBidTx(
        conn: Connection,
        listingId: Long,
        bidderUuid: UUID,
        bidAmount: Long,
        createdAt: Instant
    ): AuctionBidRecord = conn.prepareStatement(
        """
        INSERT INTO auction_bids (listing_id, bidder_uuid, bid_amount, created_at)
        VALUES (?, ?, ?, ?)
        RETURNING *
        """.trimIndent()
    ).use { st ->
        st.setLong(1, listingId)
        st.setObject(2, bidderUuid)
        st.setLong(3, bidAmount)
        st.setTimestamp(4, Timestamp.from(createdAt))
        st.executeQuery().use { rs ->
            check(rs.next())
            AuctionBidRecord(
                bidId = rs.getLong("bid_id"),
                listingId = rs.getLong("listing_id"),
                bidderUuid = rs.getObject("bidder_uuid", UUID::class.java),
                bidAmount = rs.getLong("bid_amount"),
                createdAt = rs.getTimestamp("created_at").toInstant()
            )
        }
    }

    fun insertCoinDeliveryTx(
        conn: Connection,
        ownerUuid: UUID,
        listingId: Long,
        reason: AuctionDeliveryReason,
        coinAmount: Long,
        createdAt: Instant
    ): AuctionDeliveryRecord {
        require(coinAmount > 0L)
        return conn.prepareStatement(
            """
            INSERT INTO auction_deliveries (
                owner_uuid, listing_id, kind, reason, coin_amount, item_id, item_count, item_display_name, item_payload_bytes, status, created_at
            ) VALUES (?, ?, 'COIN', ?, ?, NULL, 0, NULL, NULL, 'AVAILABLE', ?)
            RETURNING *
            """.trimIndent()
        ).use { st ->
            st.setObject(1, ownerUuid)
            st.setLong(2, listingId)
            st.setString(3, reason.name)
            st.setLong(4, coinAmount)
            st.setTimestamp(5, Timestamp.from(createdAt))
            st.executeQuery().use { rs ->
                check(rs.next())
                rs.toAuctionDeliveryRecord()
            }
        }
    }

    fun insertItemDeliveryTx(
        conn: Connection,
        ownerUuid: UUID,
        listingId: Long,
        reason: AuctionDeliveryReason,
        itemId: String,
        itemCount: Int,
        itemDisplayName: String,
        payloadBytes: ByteArray,
        createdAt: Instant
    ): AuctionDeliveryRecord = conn.prepareStatement(
        """
        INSERT INTO auction_deliveries (
            owner_uuid, listing_id, kind, reason, coin_amount, item_id, item_count, item_display_name, item_payload_bytes, status, created_at
        ) VALUES (?, ?, 'ITEM', ?, 0, ?, ?, ?, ?, 'AVAILABLE', ?)
        RETURNING *
        """.trimIndent()
    ).use { st ->
        st.setObject(1, ownerUuid)
        st.setLong(2, listingId)
        st.setString(3, reason.name)
        st.setString(4, itemId.take(128))
        st.setInt(5, itemCount)
        st.setString(6, itemDisplayName.take(160))
        st.setBytes(7, payloadBytes)
        st.setTimestamp(8, Timestamp.from(createdAt))
        st.executeQuery().use { rs ->
            check(rs.next())
            rs.toAuctionDeliveryRecord()
        }
    }

    fun formatStaleDeliverySummary(record: AuctionDeliveryRecord): String =
        "#${record.deliveryId} | owner=${record.ownerUuid} | listing=${record.listingId} | " +
            "item=${record.itemId ?: "-"} x${record.itemCount} | reservedAt=${record.reservedAt} | token=${record.deliveryToken}"
}

internal fun ResultSet.toAuctionListingRecord(): AuctionListingRecord = AuctionListingRecord(
    listingId = getLong("listing_id"),
    sellerUuid = getObject("seller_uuid", UUID::class.java),
    idempotencyKey = getObject("idempotency_key", UUID::class.java),
    category = AuctionCategory.fromStorage(getString("category")),
    listingMode = AuctionListingMode.fromStorage(getString("listing_mode")),
    itemId = getString("item_id"),
    itemCount = getInt("item_count"),
    itemDisplayName = getString("item_display_name"),
    itemPayloadBytes = getBytes("item_payload_bytes"),
    specSummaryJson = getString("spec_summary_json") ?: "{}",
    suitLoadoutCode = getString("suit_loadout_code"),
    cosmeticHintJson = getString("cosmetic_hint_json") ?: "{}",
    buildingEditionUuid = getObject("building_edition_uuid")?.let { it as UUID },
    showroomPromoted = getBoolean("showroom_promoted"),
    showroomFeePaid = getLong("showroom_fee_paid"),
    startingPrice = getLong("starting_price"),
    binPrice = getObject("bin_price")?.let { (it as Number).toLong() },
    highestBid = getObject("highest_bid")?.let { (it as Number).toLong() },
    highestBidderUuid = getObject("highest_bidder_uuid")?.let { it as UUID },
    bidCount = getInt("bid_count"),
    listingFeePaid = getLong("listing_fee_paid"),
    salesTaxPaid = getLong("sales_tax_paid"),
    durationHours = getInt("duration_hours"),
    extendedSeconds = getInt("extended_seconds"),
    status = AuctionListingStatus.valueOf(getString("status")),
    expiresAt = getTimestamp("expires_at").toInstant(),
    createdAt = getTimestamp("created_at").toInstant(),
    settledAt = getTimestamp("settled_at")?.toInstant(),
    buyerUuid = getObject("buyer_uuid")?.let { it as UUID },
    finalPrice = getObject("final_price")?.let { (it as Number).toLong() }
)

internal fun ResultSet.toAuctionDeliveryRecord(): AuctionDeliveryRecord = AuctionDeliveryRecord(
    deliveryId = getLong("delivery_id"),
    ownerUuid = getObject("owner_uuid", UUID::class.java),
    listingId = getLong("listing_id"),
    kind = AuctionDeliveryKind.valueOf(getString("kind")),
    reason = AuctionDeliveryReason.valueOf(getString("reason")),
    coinAmount = getLong("coin_amount"),
    itemId = getString("item_id"),
    itemCount = getInt("item_count"),
    itemDisplayName = getString("item_display_name"),
    itemPayloadBytes = getBytes("item_payload_bytes"),
    status = AuctionDeliveryStatus.valueOf(getString("status")),
    deliveryToken = getObject("delivery_token")?.let { it as UUID },
    reservedAt = getTimestamp("reserved_at")?.toInstant(),
    deliveredAt = getTimestamp("delivered_at")?.toInstant(),
    createdAt = getTimestamp("created_at").toInstant()
)
