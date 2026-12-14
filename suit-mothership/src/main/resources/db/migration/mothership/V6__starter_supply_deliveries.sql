-- suit-mothership V6 (ADR-028): Durable 2-phase delivery ledger for /hub supply (`INV-CONS-001`, `INV-CNC-003`, `INV-CNC-005`).

CREATE TABLE IF NOT EXISTS mothership_starter_deliveries (
    delivery_id UUID PRIMARY KEY,
    buyer_uuid UUID NOT NULL REFERENCES users(uuid),
    offer_id VARCHAR(64) NOT NULL,
    price_coins BIGINT NOT NULL CHECK (price_coins > 0),
    delivery_status VARCHAR(16) NOT NULL CHECK (delivery_status IN ('DELIVERING', 'DELIVERED', 'REFUNDED')),
    delivery_token UUID NULL,
    delivery_reserved_at TIMESTAMPTZ NULL,
    resolved_at TIMESTAMPTZ NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT chk_mothership_starter_deliveries_state_consistency CHECK (
        (delivery_status = 'DELIVERING' AND delivery_token IS NOT NULL AND delivery_reserved_at IS NOT NULL AND resolved_at IS NULL)
        OR (delivery_status IN ('DELIVERED', 'REFUNDED') AND delivery_token IS NULL AND delivery_reserved_at IS NULL AND resolved_at IS NOT NULL)
    )
);

CREATE INDEX IF NOT EXISTS idx_mothership_starter_deliveries_stale
    ON mothership_starter_deliveries (delivery_reserved_at)
    WHERE delivery_status = 'DELIVERING';
