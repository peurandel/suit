-- suit-economy V2: Sell idempotency keys (Audit C-04) and partial active order book / settlement indexes (Audit O-04).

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

CREATE INDEX IF NOT EXISTS idx_bazaar_orders_active_sell
    ON bazaar_orders (item_id, unit_price ASC, created_at ASC, id ASC)
    WHERE status = 'ACTIVE' AND side = 'SELL';

CREATE INDEX IF NOT EXISTS idx_bazaar_orders_active_buy
    ON bazaar_orders (item_id, unit_price DESC, created_at ASC, id ASC)
    WHERE status = 'ACTIVE' AND side = 'BUY';

CREATE INDEX IF NOT EXISTS idx_bazaar_orders_active_summary
    ON bazaar_orders (item_id, side, unit_price)
    INCLUDE (initial_amount, filled_amount)
    WHERE status = 'ACTIVE';

CREATE INDEX IF NOT EXISTS idx_bazaar_settlements_owner_recent
    ON bazaar_settlements (owner_uuid, created_at DESC, id DESC);
