-- Audit C-04: Client-generated idempotency keys for instantSell / placeSellOrder
-- so indeterminate post-commit JDBC/socket exceptions are probed & reconciled rather than blindly refunded.

CREATE TABLE IF NOT EXISTS bazaar_idempotency_keys (
    idempotency_key UUID PRIMARY KEY,
    owner_uuid UUID NOT NULL REFERENCES users (uuid),
    operation VARCHAR(32) NOT NULL,
    item_id VARCHAR(128) NOT NULL REFERENCES bazaar_items (item_id),
    requested_quantity INTEGER NOT NULL,
    filled_quantity INTEGER NOT NULL DEFAULT 0,
    total_earned BIGINT NOT NULL DEFAULT 0,
    unfilled_quantity INTEGER NOT NULL DEFAULT 0,
    order_id BIGINT REFERENCES bazaar_orders (id),
    return_settlement_id BIGINT REFERENCES bazaar_settlements (id),
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT chk_bazaar_idem_op_valid CHECK (operation IN ('INSTANT_SELL', 'PLACE_SELL_ORDER')),
    CONSTRAINT chk_bazaar_idem_qty_valid CHECK (
        requested_quantity > 0
        AND filled_quantity >= 0
        AND unfilled_quantity >= 0
        AND filled_quantity + unfilled_quantity <= requested_quantity
    ),
    CONSTRAINT chk_bazaar_idem_earned_non_neg CHECK (total_earned >= 0)
);

CREATE INDEX IF NOT EXISTS idx_bazaar_idempotency_owner_created
    ON bazaar_idempotency_keys (owner_uuid, created_at DESC);
