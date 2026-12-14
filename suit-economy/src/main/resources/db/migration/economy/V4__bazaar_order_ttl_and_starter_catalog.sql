-- suit-economy V4 (ADR-028 / A-06): Bazaar 14-day order TTL, expiry settlement reasons, and starter Day-1 commodities.

ALTER TABLE bazaar_orders
    ADD COLUMN IF NOT EXISTS expires_at TIMESTAMPTZ;

UPDATE bazaar_orders
SET expires_at = created_at + INTERVAL '14 days'
WHERE expires_at IS NULL;

ALTER TABLE bazaar_orders
    ALTER COLUMN expires_at SET NOT NULL,
    ALTER COLUMN expires_at SET DEFAULT (NOW() + INTERVAL '14 days');

ALTER TABLE bazaar_orders
    DROP CONSTRAINT IF EXISTS chk_orders_status_valid;

ALTER TABLE bazaar_orders
    ADD CONSTRAINT chk_orders_status_valid
    CHECK (status IN ('ACTIVE', 'FILLED', 'CANCELLED', 'EXPIRED'));

ALTER TABLE bazaar_settlements
    DROP CONSTRAINT IF EXISTS chk_settlements_reason_valid;

ALTER TABLE bazaar_settlements
    ADD CONSTRAINT chk_settlements_reason_valid
    CHECK (
        reason IN (
            'MAKER_SELL_PROCEEDS',
            'MAKER_BUY_ITEMS',
            'CANCEL_BUY_REFUND',
            'CANCEL_SELL_RETURN',
            'EXPIRE_BUY_REFUND',
            'EXPIRE_SELL_RETURN',
            'PRICE_IMPROVEMENT_REFUND',
            'INSTANT_BUY_REMAINDER',
            'INSTANT_SELL_RETURN'
        )
    );

CREATE INDEX IF NOT EXISTS idx_bazaar_orders_active_expires
    ON bazaar_orders (expires_at, id)
    WHERE status = 'ACTIVE';

INSERT INTO bazaar_items (item_id, display_name, category, active)
VALUES
    ('minecraft:iron_ingot', '철 주괴', 'MATERIALS', TRUE),
    ('minecraft:copper_ingot', '구리 주괴', 'MATERIALS', TRUE),
    ('minecraft:gold_ingot', '금 주괴', 'MATERIALS', TRUE),
    ('minecraft:coal', '석탄', 'AMMO_FUEL', TRUE),
    ('minecraft:redstone', '레드스톤', 'MATERIALS', TRUE),
    ('minecraft:diamond', '다이아몬드', 'MATERIALS', TRUE),
    ('minecraft:oak_log', '참나무 원목', 'MATERIALS', TRUE),
    ('minecraft:cobblestone', '조약돌', 'MATERIALS', TRUE),
    ('minecraft:glass', '유리', 'MATERIALS', TRUE),
    ('minecraft:cooked_beef', '구운 소고기', 'GENERAL', TRUE)
ON CONFLICT (item_id) DO NOTHING;
