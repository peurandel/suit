-- Rollback for economy V5__economy_query_performance_indexes.sql

DROP INDEX IF EXISTS idx_bazaar_orders_owner_side_created;
DROP INDEX IF EXISTS idx_auction_listings_active_expires;
DROP INDEX IF EXISTS idx_auction_deliveries_kind_created;
DROP INDEX IF EXISTS idx_bazaar_settlements_kind_created;
