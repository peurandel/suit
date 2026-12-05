-- suit-mothership V2 (AUD-34, INV-MSH-001, INV-IDN-001, INV-MOD-002):
-- Scope shipyard order idempotency index to (buyer_uuid, idempotency_key) so two distinct buyers
-- cannot collide or replay each other's shipyard orders.

DROP INDEX IF EXISTS uq_shipyard_orders_idempotency;

CREATE UNIQUE INDEX IF NOT EXISTS uq_shipyard_orders_idempotency
    ON mothership_shipyard_orders (buyer_uuid, idempotency_key)
    WHERE idempotency_key IS NOT NULL;
