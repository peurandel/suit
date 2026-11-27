-- V3: Exosuit persistence, 3-step delivery preservation, permadeath audit trail,
-- and trade_tax separation in bazaar_trades (Phase 2 MVP).
-- Enforces DB-level CHECK constraints for suit lifecycle, delivery state, fuel, heat, and trade fees.

CREATE TABLE IF NOT EXISTS suits (
    suit_uuid UUID PRIMARY KEY,
    owner_uuid UUID NOT NULL REFERENCES users(uuid),
    model_id VARCHAR(64) NOT NULL,
    status VARCHAR(16) NOT NULL,
    delivery_status VARCHAR(16) NOT NULL DEFAULT 'AVAILABLE',
    delivery_token UUID NULL,
    delivery_reserved_at TIMESTAMPTZ NULL,
    delivered_at TIMESTAMPTZ NULL,
    fuel INTEGER NOT NULL,
    max_fuel INTEGER NOT NULL,
    heat DOUBLE PRECISION NOT NULL DEFAULT 0.0,
    max_heat DOUBLE PRECISION NOT NULL DEFAULT 100.0,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    destroyed_at TIMESTAMPTZ NULL,
    destruction_cause VARCHAR(64) NULL,
    CONSTRAINT chk_suits_status_valid CHECK (status IN ('ACTIVE', 'DESTROYED')),
    CONSTRAINT chk_suits_delivery_status_valid CHECK (delivery_status IN ('AVAILABLE', 'DELIVERING', 'DELIVERED')),
    CONSTRAINT chk_suits_delivery_state_consistency CHECK (
        (delivery_status = 'AVAILABLE' AND delivery_token IS NULL AND delivery_reserved_at IS NULL AND delivered_at IS NULL)
        OR (delivery_status = 'DELIVERING' AND delivery_token IS NOT NULL AND delivery_reserved_at IS NOT NULL AND delivered_at IS NULL)
        OR (delivery_status = 'DELIVERED' AND delivered_at IS NOT NULL)
    ),
    CONSTRAINT chk_suits_fuel_bounds CHECK (max_fuel > 0 AND fuel >= 0 AND fuel <= max_fuel),
    CONSTRAINT chk_suits_heat_bounds CHECK (max_heat > 0.0 AND heat >= 0.0),
    CONSTRAINT chk_suits_destroyed_timestamp CHECK (
        (status = 'ACTIVE' AND destroyed_at IS NULL)
        OR (status = 'DESTROYED' AND destroyed_at IS NOT NULL)
    )
);

CREATE INDEX IF NOT EXISTS idx_suits_owner_status
    ON suits (owner_uuid, status, created_at DESC);

CREATE INDEX IF NOT EXISTS idx_suits_owner_delivery
    ON suits (owner_uuid, delivery_status, created_at DESC);

CREATE INDEX IF NOT EXISTS idx_suits_stale_delivery
    ON suits (delivery_status, delivery_reserved_at)
    WHERE delivery_status = 'DELIVERING';

CREATE TABLE IF NOT EXISTS suit_events (
    id BIGSERIAL PRIMARY KEY,
    suit_uuid UUID NOT NULL REFERENCES suits(suit_uuid),
    actor_uuid UUID NOT NULL REFERENCES users(uuid),
    event_type VARCHAR(32) NOT NULL,
    detail TEXT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT chk_suit_events_type_valid CHECK (
        event_type IN ('MINTED', 'PURCHASED', 'DELIVERED', 'REFUELED', 'DESTROYED')
    )
);

CREATE INDEX IF NOT EXISTS idx_suit_events_suit_created
    ON suit_events (suit_uuid, created_at ASC);

ALTER TABLE bazaar_trades
    ADD COLUMN IF NOT EXISTS trade_tax BIGINT NOT NULL DEFAULT 0;

ALTER TABLE bazaar_trades
    DROP CONSTRAINT IF EXISTS chk_trades_storage_fee_bounds;

ALTER TABLE bazaar_trades
    ADD CONSTRAINT chk_trades_storage_fee_bounds CHECK (
        storage_fee >= 0
        AND trade_tax >= 0
        AND (storage_fee + trade_tax) <= total_price
    );
