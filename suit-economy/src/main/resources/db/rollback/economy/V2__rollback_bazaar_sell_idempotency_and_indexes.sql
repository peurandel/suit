-- Rollback plan for suit-economy V2 (sell idempotency keys and partial indexes).
DROP INDEX IF EXISTS idx_bazaar_settlements_owner_recent;
DROP INDEX IF EXISTS idx_bazaar_orders_active_summary;
DROP INDEX IF EXISTS idx_bazaar_orders_active_buy;
DROP INDEX IF EXISTS idx_bazaar_orders_active_sell;
DROP INDEX IF EXISTS idx_bazaar_idempotency_owner_created;
DROP TABLE IF EXISTS bazaar_idempotency_keys;
