-- Rollback for suit-economy V3

DELETE FROM parameter_audit_log
WHERE param_key IN (
    'auction.min_listing_fee',
    'auction.listing_fee_rate_12h',
    'auction.listing_fee_rate_24h',
    'auction.listing_fee_rate_48h',
    'auction.listing_fee_rate_72h',
    'auction.sales_tax_rate',
    'auction.max_active_per_player',
    'auction.max_daily_listings_per_player',
    'auction.min_start_price',
    'auction.min_bid_increment_rate',
    'auction.anti_snipe_window_sec',
    'auction.anti_snipe_extend_sec',
    'auction.anti_snipe_max_total_extend_sec',
    'auction.treasury_share_rate',
    'bazaar.treasury_share_rate'
);

DELETE FROM system_parameters
WHERE param_key IN (
    'auction.min_listing_fee',
    'auction.listing_fee_rate_12h',
    'auction.listing_fee_rate_24h',
    'auction.listing_fee_rate_48h',
    'auction.listing_fee_rate_72h',
    'auction.sales_tax_rate',
    'auction.max_active_per_player',
    'auction.max_daily_listings_per_player',
    'auction.min_start_price',
    'auction.min_bid_increment_rate',
    'auction.anti_snipe_window_sec',
    'auction.anti_snipe_extend_sec',
    'auction.anti_snipe_max_total_extend_sec',
    'auction.treasury_share_rate',
    'bazaar.treasury_share_rate'
);

DROP INDEX IF EXISTS idx_bazaar_trades_unswept;
ALTER TABLE bazaar_trades DROP COLUMN IF EXISTS treasury_swept;

DROP TABLE IF EXISTS auction_deliveries;
DROP TABLE IF EXISTS auction_bids;
DROP TABLE IF EXISTS auction_listings;
DROP TABLE IF EXISTS bazaar_treasury_sweeps;
