-- suit-vessel-core V1: Shared vessel core ledger (vessels, fuel, warp coordinates, residual warp waves).

CREATE TABLE IF NOT EXISTS vessels (
    vessel_uuid UUID PRIMARY KEY,
    vessel_class VARCHAR(32) NOT NULL,
    owner_type VARCHAR(16) NOT NULL,
    owner_id UUID NOT NULL,
    zone_id UUID NULL,
    display_name VARCHAR(128) NOT NULL,
    hull_tier INTEGER NOT NULL DEFAULT 1,
    fuel BIGINT NOT NULL DEFAULT 0,
    max_fuel BIGINT NOT NULL DEFAULT 10000,
    warp_dim_id VARCHAR(128) NOT NULL DEFAULT 'minecraft:overworld',
    warp_x DOUBLE PRECISION NOT NULL DEFAULT 0.0,
    warp_y DOUBLE PRECISION NOT NULL DEFAULT 128.0,
    warp_z DOUBLE PRECISION NOT NULL DEFAULT 0.0,
    warp_cooldown_until TIMESTAMPTZ NULL,
    status VARCHAR(24) NOT NULL DEFAULT 'DOCKED',
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT chk_vessels_class_valid CHECK (vessel_class IN ('MOTHERSHIP', 'GUILD_SHIP', 'PERSONAL_CRAFT')),
    CONSTRAINT chk_vessels_owner_type_valid CHECK (owner_type IN ('PUBLIC', 'GUILD', 'PLAYER')),
    CONSTRAINT chk_vessels_hull_tier_bounds CHECK (hull_tier BETWEEN 1 AND 10),
    CONSTRAINT chk_vessels_fuel_bounds CHECK (max_fuel > 0 AND fuel >= 0 AND fuel <= max_fuel),
    CONSTRAINT chk_vessels_status_valid CHECK (status IN ('DOCKED', 'IN_TRANSIT', 'DEPLOYED', 'DECOMMISSIONED'))
);

CREATE INDEX IF NOT EXISTS idx_vessels_owner
    ON vessels (owner_type, owner_id, status);

CREATE UNIQUE INDEX IF NOT EXISTS uq_vessels_zone_active
    ON vessels (zone_id)
    WHERE zone_id IS NOT NULL AND status <> 'DECOMMISSIONED';

CREATE TABLE IF NOT EXISTS vessel_warp_waves (
    wave_id UUID PRIMARY KEY,
    vessel_uuid UUID NOT NULL REFERENCES vessels(vessel_uuid) ON DELETE CASCADE,
    origin_dim_id VARCHAR(128) NOT NULL,
    origin_x DOUBLE PRECISION NOT NULL,
    origin_y DOUBLE PRECISION NOT NULL,
    origin_z DOUBLE PRECISION NOT NULL,
    dest_dim_id VARCHAR(128) NOT NULL,
    dest_x DOUBLE PRECISION NOT NULL,
    dest_y DOUBLE PRECISION NOT NULL,
    dest_z DOUBLE PRECISION NOT NULL,
    fuel_spent BIGINT NOT NULL,
    signature_expires_at TIMESTAMPTZ NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT chk_vessel_warp_waves_fuel_nonneg CHECK (fuel_spent >= 0)
);

CREATE INDEX IF NOT EXISTS idx_vessel_warp_waves_active
    ON vessel_warp_waves (signature_expires_at DESC, vessel_uuid);
