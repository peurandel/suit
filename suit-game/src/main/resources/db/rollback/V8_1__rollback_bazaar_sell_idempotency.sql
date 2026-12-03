-- Rollback plan for V8_1__bazaar_sell_idempotency.sql (Audit C-04).
-- Purely additive table; dropping removes idempotency audit rows without affecting orders, trades, or settlements.

DROP INDEX IF EXISTS idx_bazaar_idempotency_owner_created;
DROP TABLE IF EXISTS bazaar_idempotency_keys;
