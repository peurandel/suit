-- suit-guild-ships V1: Guild ship registry and mutual-consent duel contracts backing ZoneDuelVerifier.

CREATE TABLE IF NOT EXISTS guild_ship_registry (
    ship_uuid UUID PRIMARY KEY REFERENCES vessels(vessel_uuid) ON DELETE RESTRICT,
    guild_id UUID NOT NULL REFERENCES guilds(guild_id) ON DELETE RESTRICT,
    zone_id UUID NOT NULL REFERENCES zones(zone_id) ON DELETE RESTRICT,
    ship_name VARCHAR(128) NOT NULL,
    hull_class VARCHAR(32) NOT NULL DEFAULT 'FRIGATE',
    max_passengers INTEGER NOT NULL DEFAULT 16,
    boarding_fee_coins BIGINT NOT NULL DEFAULT 0,
    status VARCHAR(16) NOT NULL DEFAULT 'ACTIVE',
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT chk_guild_ship_passengers_positive CHECK (max_passengers >= 1),
    CONSTRAINT chk_guild_ship_fee_nonneg CHECK (boarding_fee_coins >= 0),
    CONSTRAINT chk_guild_ship_status_valid CHECK (status IN ('ACTIVE', 'IN_DUEL', 'DISABLED'))
);

CREATE UNIQUE INDEX IF NOT EXISTS uq_guild_ship_zone
    ON guild_ship_registry (zone_id);

CREATE INDEX IF NOT EXISTS idx_guild_ship_guild
    ON guild_ship_registry (guild_id, status);

CREATE TABLE IF NOT EXISTS guild_ship_duel_contracts (
    duel_id UUID PRIMARY KEY,
    challenger_guild_id UUID NOT NULL REFERENCES guilds(guild_id),
    defender_guild_id UUID NOT NULL REFERENCES guilds(guild_id),
    target_zone_id UUID NOT NULL REFERENCES zones(zone_id),
    status VARCHAR(16) NOT NULL DEFAULT 'PROPOSED',
    proposed_by_uuid UUID NOT NULL REFERENCES users(uuid),
    accepted_by_uuid UUID NULL REFERENCES users(uuid),
    starts_at TIMESTAMPTZ NULL,
    expires_at TIMESTAMPTZ NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT chk_guild_ship_duel_distinct_guilds CHECK (challenger_guild_id <> defender_guild_id),
    CONSTRAINT chk_guild_ship_duel_status_valid CHECK (status IN ('PROPOSED', 'ACTIVE', 'COMPLETED', 'CANCELLED')),
    CONSTRAINT chk_guild_ship_duel_acceptance CHECK (
        (status = 'PROPOSED' AND accepted_by_uuid IS NULL AND starts_at IS NULL)
        OR (status IN ('ACTIVE', 'COMPLETED') AND accepted_by_uuid IS NOT NULL AND starts_at IS NOT NULL)
        OR (status = 'CANCELLED')
    )
);

-- At most one ACTIVE duel contract per target zone at a time.
CREATE UNIQUE INDEX IF NOT EXISTS uq_guild_ship_duel_active_zone
    ON guild_ship_duel_contracts (target_zone_id)
    WHERE status = 'ACTIVE';

CREATE INDEX IF NOT EXISTS idx_guild_ship_duel_status_expires
    ON guild_ship_duel_contracts (status, expires_at);
