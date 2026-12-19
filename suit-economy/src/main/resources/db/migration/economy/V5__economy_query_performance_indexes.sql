-- ADR-029 (D-3): Economy query performance indexes eliminating periodic full table scans
-- 1) 5-minute anomaly monitor COIN aggregation on bazaar_settlements / auction_deliveries
-- 2) 5-second auction expiry sweep on ACTIVE auction_listings
-- 3) 60-second ColdStartMarketMaker daily buy-budget sum on bazaar_orders

CREATE INDEX IF NOT EXISTS idx_bazaar_settlements_kind_created
    ON bazaar_settlements (kind, created_at);

CREATE INDEX IF NOT EXISTS idx_auction_deliveries_kind_created
    ON auction_deliveries (kind, created_at);

CREATE INDEX IF NOT EXISTS idx_auction_listings_active_expires
    ON auction_listings (expires_at)
    WHERE status = 'ACTIVE';

CREATE INDEX IF NOT EXISTS idx_bazaar_orders_owner_side_created
    ON bazaar_orders (owner_uuid, side, created_at);
