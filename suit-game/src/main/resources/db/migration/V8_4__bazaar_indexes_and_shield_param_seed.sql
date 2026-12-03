-- Audit Batch 3 (M-16, O-04):
-- 1. M-16: Seed missing dynamic parameter zone.shield.coin_per_hp so COUNCIL/ADMIN can inspect & tune shield recharge pricing.
-- 2. O-04: Partial active Bazaar order book indexes (SELL asc, BUY desc, summary covering INCLUDE) and settlements owner sort index.

INSERT INTO system_parameters (
    param_key, category, access_tier, value_type, param_value, min_value, max_value, description
)
VALUES (
    'zone.shield.coin_per_hp',
    'WORLD',
    'COUNCIL',
    'LONG',
    '10',
    '1',
    '1000000',
    'Coins required per 1 HP of Plasma Shield battery recharge'
)
ON CONFLICT (param_key) DO NOTHING;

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
