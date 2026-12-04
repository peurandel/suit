-- suit-core V1: Core user ledger (INV-CONS-004), dynamic system parameters, and audit log (ADR-017).
-- Domain-specific parameters (bazaar.*, zone.*, suit.*) are seeded idempotently by their respective modules.

CREATE TABLE IF NOT EXISTS users (
    uuid UUID PRIMARY KEY,
    username VARCHAR(32) NOT NULL,
    balance BIGINT NOT NULL DEFAULT 0,
    first_joined_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    last_seen_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT chk_users_balance_non_negative CHECK (balance >= 0)
);

CREATE INDEX IF NOT EXISTS idx_users_username ON users (username);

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

-- Seed core world, atmosphere, physics, and stale-monitor parameters (idempotent).
INSERT INTO system_parameters (
    param_key, category, access_tier, value_type, param_value, min_value, max_value, description
)
VALUES
    ('mothership.safezone.enabled', 'WORLD', 'COUNCIL', 'BOOLEAN', 'true', NULL, NULL, 'Whether Mothership PvP/damage safezone protection is active'),
    ('mothership.safezone.dimension_id', 'WORLD', 'DEV_DEBUG', 'STRING', 'minecraft:overworld', NULL, NULL, 'Dimension ID for Mothership safezone'),
    ('mothership.safezone.center_x', 'WORLD', 'DEV_DEBUG', 'DOUBLE', '0.0', '-30000000.0', '30000000.0', 'Mothership safezone center X coordinate'),
    ('mothership.safezone.center_z', 'WORLD', 'DEV_DEBUG', 'DOUBLE', '0.0', '-30000000.0', '30000000.0', 'Mothership safezone center Z coordinate'),
    ('mothership.safezone.radius', 'WORLD', 'COUNCIL', 'DOUBLE', '64.0', '0.0', '100000.0', 'Mothership safezone radius in blocks'),
    ('mothership.safezone.protect_blocks', 'WORLD', 'COUNCIL', 'BOOLEAN', 'false', NULL, NULL, 'Whether Mothership safezone blocks non-OP block breaking inside its radius'),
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
