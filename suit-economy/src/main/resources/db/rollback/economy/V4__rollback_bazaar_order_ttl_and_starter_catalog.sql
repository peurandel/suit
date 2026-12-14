-- Rollback for suit-economy V4 (ADR-028 / A-06).

DROP INDEX IF EXISTS idx_bazaar_orders_active_expires;

UPDATE bazaar_orders
SET status = 'CANCELLED', updated_at = NOW()
WHERE status = 'EXPIRED';

UPDATE bazaar_settlements
SET reason = 'CANCEL_BUY_REFUND'
WHERE reason = 'EXPIRE_BUY_REFUND';

UPDATE bazaar_settlements
SET reason = 'CANCEL_SELL_RETURN'
WHERE reason = 'EXPIRE_SELL_RETURN';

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
            'PRICE_IMPROVEMENT_REFUND',
            'INSTANT_BUY_REMAINDER',
            'INSTANT_SELL_RETURN'
        )
    );

ALTER TABLE bazaar_orders
    DROP CONSTRAINT IF EXISTS chk_orders_status_valid;

ALTER TABLE bazaar_orders
    ADD CONSTRAINT chk_orders_status_valid
    CHECK (status IN ('ACTIVE', 'FILLED', 'CANCELLED'));

ALTER TABLE bazaar_orders
    DROP COLUMN IF EXISTS expires_at;

DELETE FROM bazaar_items
WHERE item_id IN (
    'minecraft:iron_ingot',
    'minecraft:copper_ingot',
    'minecraft:gold_ingot',
    'minecraft:coal',
    'minecraft:redstone',
    'minecraft:diamond',
    'minecraft:oak_log',
    'minecraft:cobblestone',
    'minecraft:glass',
    'minecraft:cooked_beef'
)
AND NOT EXISTS (SELECT 1 FROM bazaar_orders o WHERE o.item_id = bazaar_items.item_id)
AND NOT EXISTS (SELECT 1 FROM bazaar_trades t WHERE t.item_id = bazaar_items.item_id)
AND NOT EXISTS (SELECT 1 FROM bazaar_settlements s WHERE s.item_id = bazaar_items.item_id)
AND NOT EXISTS (SELECT 1 FROM bazaar_escrow_ledger e WHERE e.item_id = bazaar_items.item_id)
AND NOT EXISTS (SELECT 1 FROM bazaar_idempotency_keys k WHERE k.item_id = bazaar_items.item_id);
