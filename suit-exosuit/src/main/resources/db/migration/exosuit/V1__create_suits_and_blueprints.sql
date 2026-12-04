-- suit-exosuit V1: Exosuit persistence, 3-step delivery preservation, permadeath audit trail,
-- and data-driven suit blueprint library (Phase 2 & 2.5, ADR-008/010/017).

CREATE TABLE IF NOT EXISTS suits (
    suit_uuid UUID PRIMARY KEY,
    owner_uuid UUID NOT NULL REFERENCES users(uuid),
    model_id VARCHAR(64) NOT NULL,
    blueprint_revision INTEGER NOT NULL DEFAULT 1,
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
    CONSTRAINT chk_suits_blueprint_revision_positive CHECK (blueprint_revision >= 1),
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

CREATE TABLE IF NOT EXISTS suit_blueprints (
    blueprint_id VARCHAR(64) PRIMARY KEY,
    revision INTEGER NOT NULL DEFAULT 1,
    display_name VARCHAR(128) NOT NULL,
    purchase_price BIGINT NOT NULL,
    spec_json JSONB NOT NULL,
    encoded_blueprint TEXT NOT NULL,
    active BOOLEAN NOT NULL DEFAULT TRUE,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT chk_suit_blueprints_revision_positive CHECK (revision >= 1),
    CONSTRAINT chk_suit_blueprints_price_positive CHECK (purchase_price > 0)
);

INSERT INTO suit_blueprints (
    blueprint_id, revision, display_name, purchase_price, spec_json, encoded_blueprint, active
)
VALUES (
    'standard_mk1',
    1,
    '표준 슈트 Mk.1',
    10000,
    '{
      "blueprintId": "standard_mk1",
      "revision": 1,
      "displayName": "표준 슈트 Mk.1",
      "purchasePrice": 10000,
      "projectionItemId": "minecraft:netherite_chestplate",
      "tintRgb": null,
      "trimPattern": null,
      "trimMaterial": null,
      "bakedSpec": {
        "maxFuel": 1000,
        "impulseFuelCost": 40,
        "impulseHeatGain": 18.0,
        "maxHeat": 100.0,
        "passiveCoolingPerSecond": 8.0,
        "maxImpulseCharges": 2,
        "chargeRegenMs": 4000,
        "alpha": 0.3,
        "beta": 0.5,
        "baseThrustSpeed": 1.15,
        "verticalLift": 0.65
      }
    }'::jsonb,
    'SBP1:SEED_V4_STANDARD_MK1',
    TRUE
)
ON CONFLICT (blueprint_id) DO NOTHING;
