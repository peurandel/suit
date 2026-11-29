-- V4: Data-driven suit blueprint library, dynamic system parameters with audit log,
-- and suits.blueprint_revision for immutable vintage spec tracking (Phase 2.5).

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

CREATE TABLE IF NOT EXISTS system_parameters (
    param_key VARCHAR(128) PRIMARY KEY,
    category VARCHAR(32) NOT NULL,
    access_tier VARCHAR(16) NOT NULL DEFAULT 'DEV_DEBUG',
    value_type VARCHAR(16) NOT NULL,
    param_value TEXT NOT NULL,
    min_value TEXT NULL,
    max_value TEXT NULL,
    description TEXT NOT NULL DEFAULT '',
    updated_by UUID NULL REFERENCES users(uuid),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT chk_system_parameters_access_tier CHECK (access_tier IN ('COUNCIL', 'DEV_DEBUG')),
    CONSTRAINT chk_system_parameters_value_type CHECK (value_type IN ('DOUBLE', 'LONG', 'INT', 'BOOLEAN', 'STRING'))
);

CREATE TABLE IF NOT EXISTS parameter_audit_log (
    id BIGSERIAL PRIMARY KEY,
    param_key VARCHAR(128) NOT NULL REFERENCES system_parameters(param_key),
    old_value TEXT NULL,
    new_value TEXT NOT NULL,
    actor_uuid UUID NULL REFERENCES users(uuid),
    reason TEXT NOT NULL DEFAULT '',
    changed_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_parameter_audit_log_key_changed
    ON parameter_audit_log (param_key, changed_at DESC);

ALTER TABLE suits
    ADD COLUMN IF NOT EXISTS blueprint_revision INTEGER NOT NULL DEFAULT 1;

ALTER TABLE suits
    DROP CONSTRAINT IF EXISTS chk_suits_blueprint_revision_positive;

ALTER TABLE suits
    ADD CONSTRAINT chk_suits_blueprint_revision_positive CHECK (blueprint_revision >= 1);

-- Seed dynamic governance and system parameters (idempotent).
INSERT INTO system_parameters (
    param_key, category, access_tier, value_type, param_value, min_value, max_value, description
)
VALUES
    ('bazaar.trade_tax_rate', 'BAZAAR', 'COUNCIL', 'DOUBLE', '0.02', '0.0', '0.50', 'Bazaar trade tax rate (0.0 to 0.50)'),
    ('bazaar.storage_fee_rate_per_hour', 'BAZAAR', 'COUNCIL', 'DOUBLE', '0.0', '0.0', '1.0', 'Bazaar hourly lazy storage fee rate'),
    ('mothership.safezone.enabled', 'WORLD', 'COUNCIL', 'BOOLEAN', 'true', NULL, NULL, 'Whether Mothership PvP/damage safezone protection is active'),
    ('mothership.safezone.dimension_id', 'WORLD', 'DEV_DEBUG', 'STRING', 'minecraft:overworld', NULL, NULL, 'Dimension ID for Mothership safezone'),
    ('mothership.safezone.center_x', 'WORLD', 'DEV_DEBUG', 'DOUBLE', '0.0', '-30000000.0', '30000000.0', 'Mothership safezone center X coordinate'),
    ('mothership.safezone.center_z', 'WORLD', 'DEV_DEBUG', 'DOUBLE', '0.0', '-30000000.0', '30000000.0', 'Mothership safezone center Z coordinate'),
    ('mothership.safezone.radius', 'WORLD', 'COUNCIL', 'DOUBLE', '64.0', '0.0', '100000.0', 'Mothership safezone radius in blocks'),
    ('atmosphere.default.y_base', 'ATMOSPHERE', 'DEV_DEBUG', 'DOUBLE', '64.0', '-2048.0', '4096.0', 'Default baseline altitude for unregistered dimensions'),
    ('atmosphere.default.rho0', 'ATMOSPHERE', 'DEV_DEBUG', 'DOUBLE', '0.0', '0.0', '10.0', 'Default sea-level density for unregistered dimensions (0.0 = vacuum)'),
    ('atmosphere.default.atmosphere_height', 'ATMOSPHERE', 'DEV_DEBUG', 'DOUBLE', '256.0', '1.0', '100000.0', 'Default atmospheric scale height for unregistered dimensions'),
    ('atmosphere.minecraft:overworld.y_base', 'ATMOSPHERE', 'DEV_DEBUG', 'DOUBLE', '64.0', '-2048.0', '4096.0', 'Overworld baseline sea-level altitude'),
    ('atmosphere.minecraft:overworld.rho0', 'ATMOSPHERE', 'DEV_DEBUG', 'DOUBLE', '1.0', '0.0', '10.0', 'Overworld sea-level atmospheric density'),
    ('atmosphere.minecraft:overworld.atmosphere_height', 'ATMOSPHERE', 'DEV_DEBUG', 'DOUBLE', '256.0', '1.0', '100000.0', 'Overworld atmospheric scale height'),
    ('physics.impulse.max_thrust_density_cap', 'PHYSICS', 'DEV_DEBUG', 'DOUBLE', '1.5', '0.1', '10.0', 'Maximum atmospheric density cap for Impulse thrust multiplier'),
    ('physics.impulse.min_vertical_boost_offset', 'PHYSICS', 'DEV_DEBUG', 'DOUBLE', '0.35', '0.0', '5.0', 'Minimum upward boost added to look.y * speed on Impulse'),
    ('physics.flight.sneak_cooldown_ms', 'PHYSICS', 'DEV_DEBUG', 'LONG', '600', '50', '60000', 'Sneak-jump mid-air Impulse trigger cooldown in milliseconds'),
    ('physics.flight.hud_interval_ticks', 'PHYSICS', 'DEV_DEBUG', 'INT', '10', '1', '200', 'ActionBar HUD refresh interval in server ticks'),
    ('monitor.stale.threshold_minutes', 'MONITOR', 'DEV_DEBUG', 'LONG', '5', '0', '10080', 'Minutes before a DELIVERING row is flagged as stale'),
    ('monitor.stale.check_interval_ms', 'MONITOR', 'DEV_DEBUG', 'LONG', '900000', '1000', '86400000', 'StaleDeliveryMonitor polling interval in milliseconds')
ON CONFLICT (param_key) DO NOTHING;

-- Seed Standard Suit Mk.1 blueprint (idempotent).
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
