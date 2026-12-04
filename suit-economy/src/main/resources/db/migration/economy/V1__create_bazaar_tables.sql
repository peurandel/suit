-- suit-economy V1: Bazaar catalog, orderbook, SELL escrow ledger, immutable trades (with trade_tax), settlements, and pricing seeds.

CREATE TABLE IF NOT EXISTS bazaar_items (
    item_id VARCHAR(128) PRIMARY KEY,
    display_name VARCHAR(128) NOT NULL,
    category VARCHAR(64) NOT NULL DEFAULT 'GENERAL',
    active BOOLEAN NOT NULL DEFAULT TRUE,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE TABLE IF NOT EXISTS bazaar_orders (
    id BIGSERIAL PRIMARY KEY,
    owner_uuid UUID NOT NULL REFERENCES users (uuid),
    item_id VARCHAR(128) NOT NULL REFERENCES bazaar_items (item_id),
    side VARCHAR(8) NOT NULL,
    unit_price BIGINT NOT NULL,
    initial_amount INTEGER NOT NULL,
    filled_amount INTEGER NOT NULL DEFAULT 0,
    status VARCHAR(16) NOT NULL DEFAULT 'ACTIVE',
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT chk_orders_side_valid CHECK (side IN ('BUY', 'SELL')),
    CONSTRAINT chk_orders_price_positive CHECK (unit_price > 0),
    CONSTRAINT chk_orders_amounts_valid CHECK (
        initial_amount > 0
        AND filled_amount >= 0
        AND filled_amount <= initial_amount
    ),
    CONSTRAINT chk_orders_status_valid CHECK (status IN ('ACTIVE', 'FILLED', 'CANCELLED'))
);

CREATE INDEX IF NOT EXISTS idx_bazaar_orders_book
    ON bazaar_orders (item_id, side, status, unit_price, created_at, id);

CREATE INDEX IF NOT EXISTS idx_bazaar_orders_owner
    ON bazaar_orders (owner_uuid, status, created_at DESC);

CREATE TABLE IF NOT EXISTS bazaar_escrow_ledger (
    id BIGSERIAL PRIMARY KEY,
    order_id BIGINT NOT NULL UNIQUE REFERENCES bazaar_orders (id),
    owner_uuid UUID NOT NULL REFERENCES users (uuid),
    item_id VARCHAR(128) NOT NULL REFERENCES bazaar_items (item_id),
    initial_deposited_qty INTEGER NOT NULL,
    remaining_qty INTEGER NOT NULL,
    status VARCHAR(16) NOT NULL DEFAULT 'LOCKED',
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT chk_escrow_qty_valid CHECK (
        initial_deposited_qty > 0
        AND remaining_qty >= 0
        AND remaining_qty <= initial_deposited_qty
    ),
    CONSTRAINT chk_escrow_status_valid CHECK (status IN ('LOCKED', 'RELEASED', 'CONSUMED'))
);

CREATE INDEX IF NOT EXISTS idx_bazaar_escrow_created_item
    ON bazaar_escrow_ledger (created_at, item_id);

CREATE TABLE IF NOT EXISTS bazaar_trades (
    id BIGSERIAL PRIMARY KEY,
    order_id BIGINT NOT NULL REFERENCES bazaar_orders (id),
    item_id VARCHAR(128) NOT NULL REFERENCES bazaar_items (item_id),
    maker_uuid UUID NOT NULL REFERENCES users (uuid),
    taker_uuid UUID NOT NULL REFERENCES users (uuid),
    maker_side VARCHAR(8) NOT NULL,
    quantity INTEGER NOT NULL,
    unit_price BIGINT NOT NULL,
    total_price BIGINT NOT NULL,
    storage_fee BIGINT NOT NULL DEFAULT 0,
    trade_tax BIGINT NOT NULL DEFAULT 0,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT chk_trades_maker_side_valid CHECK (maker_side IN ('BUY', 'SELL')),
    CONSTRAINT chk_trades_quantity_positive CHECK (quantity > 0),
    CONSTRAINT chk_trades_price_positive CHECK (unit_price > 0 AND total_price > 0),
    CONSTRAINT chk_trades_storage_fee_bounds CHECK (
        storage_fee >= 0
        AND trade_tax >= 0
        AND (storage_fee + trade_tax) <= total_price
    )
);

CREATE INDEX IF NOT EXISTS idx_bazaar_trades_created_total
    ON bazaar_trades (created_at, total_price);

CREATE INDEX IF NOT EXISTS idx_bazaar_trades_order
    ON bazaar_trades (order_id);

CREATE TABLE IF NOT EXISTS bazaar_settlements (
    id BIGSERIAL PRIMARY KEY,
    owner_uuid UUID NOT NULL REFERENCES users (uuid),
    kind VARCHAR(8) NOT NULL,
    reason VARCHAR(32) NOT NULL,
    item_id VARCHAR(128) REFERENCES bazaar_items (item_id),
    coin_amount BIGINT NOT NULL DEFAULT 0,
    initial_item_amount INTEGER NOT NULL DEFAULT 0,
    item_amount INTEGER NOT NULL DEFAULT 0,
    order_id BIGINT REFERENCES bazaar_orders (id),
    trade_id BIGINT REFERENCES bazaar_trades (id),
    parent_settlement_id BIGINT REFERENCES bazaar_settlements (id),
    status VARCHAR(16) NOT NULL DEFAULT 'AVAILABLE',
    delivery_token UUID,
    reserved_at TIMESTAMPTZ,
    delivered_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT chk_settlements_kind_valid CHECK (kind IN ('COIN', 'ITEM')),
    CONSTRAINT chk_settlements_reason_valid CHECK (
        reason IN (
            'MAKER_SELL_PROCEEDS',
            'MAKER_BUY_ITEMS',
            'CANCEL_BUY_REFUND',
            'CANCEL_SELL_RETURN',
            'PRICE_IMPROVEMENT_REFUND',
            'INSTANT_BUY_REMAINDER',
            'INSTANT_SELL_RETURN'
        )
    ),
    CONSTRAINT chk_settlements_amount_non_negative CHECK (
        coin_amount >= 0
        AND initial_item_amount >= 0
        AND item_amount >= 0
        AND item_amount <= initial_item_amount
    ),
    CONSTRAINT chk_settlements_payload_matches_kind CHECK (
        (kind = 'COIN' AND coin_amount > 0 AND initial_item_amount = 0 AND item_amount = 0)
        OR
        (kind = 'ITEM' AND item_id IS NOT NULL AND initial_item_amount > 0 AND item_amount > 0 AND coin_amount = 0)
    ),
    CONSTRAINT chk_settlements_status_valid CHECK (status IN ('AVAILABLE', 'DELIVERING', 'DELIVERED'))
);

CREATE INDEX IF NOT EXISTS idx_bazaar_settlements_owner_status
    ON bazaar_settlements (owner_uuid, status, created_at DESC);

CREATE INDEX IF NOT EXISTS idx_bazaar_settlements_stale
    ON bazaar_settlements (status, reserved_at)
    WHERE status = 'DELIVERING';

INSERT INTO system_parameters (
    param_key, category, access_tier, value_type, param_value, min_value, max_value, description
)
VALUES
    ('bazaar.trade_tax_rate', 'BAZAAR', 'COUNCIL', 'DOUBLE', '0.02', '0.0', '0.50', 'Bazaar trade tax rate (0.0 to 0.50)'),
    ('bazaar.storage_fee_rate_per_hour', 'BAZAAR', 'COUNCIL', 'DOUBLE', '0.0', '0.0', '1.0', 'Bazaar hourly lazy storage fee rate')
ON CONFLICT (param_key) DO NOTHING;
