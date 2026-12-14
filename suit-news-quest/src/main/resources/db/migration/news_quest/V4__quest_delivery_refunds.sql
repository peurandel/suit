-- suit-news-quest V4 (ADR-028): 3-step recovery table for failed/offline quest delivery returns (H-10, INV-CONS-001, INV-CNC-003).

CREATE TABLE IF NOT EXISTS quest_delivery_refunds (
    refund_id UUID PRIMARY KEY,
    owner_uuid UUID NOT NULL REFERENCES users(uuid),
    contract_id UUID NULL,
    item_id VARCHAR(128) NOT NULL,
    quantity INT NOT NULL CHECK (quantity > 0),
    delivery_status VARCHAR(16) NOT NULL CHECK (delivery_status IN ('AVAILABLE', 'DELIVERING', 'DELIVERED')),
    delivery_token UUID NULL,
    delivery_reserved_at TIMESTAMPTZ NULL,
    delivered_at TIMESTAMPTZ NULL,
    reason VARCHAR(128) NOT NULL DEFAULT '',
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT chk_quest_delivery_refunds_state_consistency CHECK (
        (delivery_status = 'AVAILABLE' AND delivery_token IS NULL AND delivery_reserved_at IS NULL AND delivered_at IS NULL)
        OR (delivery_status = 'DELIVERING' AND delivery_token IS NOT NULL AND delivery_reserved_at IS NOT NULL AND delivered_at IS NULL)
        OR (delivery_status = 'DELIVERED' AND delivery_token IS NULL AND delivery_reserved_at IS NULL AND delivered_at IS NOT NULL)
    )
);

CREATE INDEX IF NOT EXISTS idx_quest_delivery_refunds_owner_status
    ON quest_delivery_refunds (owner_uuid, delivery_status, created_at ASC);

CREATE INDEX IF NOT EXISTS idx_quest_delivery_refunds_stale
    ON quest_delivery_refunds (delivery_reserved_at)
    WHERE delivery_status = 'DELIVERING';
