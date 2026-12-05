-- Rollback for suit-mothership V2 (AUD-34, INV-MOD-002):
-- Restore global uq_shipyard_orders_idempotency index on (idempotency_key).

DROP INDEX IF EXISTS uq_shipyard_orders_idempotency;

CREATE UNIQUE INDEX IF NOT EXISTS uq_shipyard_orders_idempotency
    ON mothership_shipyard_orders (idempotency_key)
    WHERE idempotency_key IS NOT NULL;
