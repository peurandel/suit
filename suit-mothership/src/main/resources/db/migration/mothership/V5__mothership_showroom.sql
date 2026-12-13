-- suit-mothership V5 (ADR-027 Phase 1): Luxury & Curated Trend Suit Showroom + COUNCIL Parameters.

CREATE TABLE IF NOT EXISTS mothership_showroom_slots (
    slot_index SMALLINT PRIMARY KEY CHECK (slot_index BETWEEN 1 AND 32),
    dimension_id VARCHAR(128) NOT NULL DEFAULT 'minecraft:overworld',
    pos_x DOUBLE PRECISION NOT NULL,
    pos_y DOUBLE PRECISION NOT NULL,
    pos_z DOUBLE PRECISION NOT NULL,
    yaw REAL NOT NULL DEFAULT 0.0,
    zone_kind VARCHAR(16) NOT NULL DEFAULT 'LUXURY',
    enabled BOOLEAN NOT NULL DEFAULT TRUE,
    updated_by_uuid UUID NULL REFERENCES users(uuid),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT chk_showroom_slot_zone_kind CHECK (zone_kind IN ('LUXURY', 'CURATED'))
);

CREATE TABLE IF NOT EXISTS mothership_showroom_curated (
    curated_id BIGSERIAL PRIMARY KEY,
    title VARCHAR(96) NOT NULL,
    curator_note VARCHAR(256) NOT NULL DEFAULT '',
    suit_loadout_code TEXT NOT NULL,
    cosmetic_hint_json JSONB NOT NULL DEFAULT '{}'::jsonb,
    display_order INTEGER NOT NULL DEFAULT 100,
    active BOOLEAN NOT NULL DEFAULT TRUE,
    created_by_uuid UUID NULL REFERENCES users(uuid),
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT chk_showroom_curated_title_nonblank CHECK (LENGTH(TRIM(title)) > 0),
    CONSTRAINT chk_showroom_curated_code_nonblank CHECK (LENGTH(TRIM(suit_loadout_code)) > 0)
);

CREATE INDEX IF NOT EXISTS idx_showroom_curated_active_order
    ON mothership_showroom_curated (active, display_order ASC, curated_id ASC)
    WHERE active = TRUE;

INSERT INTO system_parameters (
    param_key, category, access_tier, value_type, param_value, min_value, max_value, description
)
VALUES
    ('showroom.suit_min_price', 'SHOWROOM', 'COUNCIL', 'LONG', '50000', '0', '100000000', 'Minimum Auction listing price required to promote a SUIT into the Luxury Showroom'),
    ('showroom.suit_listing_fee', 'SHOWROOM', 'COUNCIL', 'LONG', '2500', '0', '10000000', 'Upfront non-refundable promotion fee for Luxury Suit Showroom booth placement'),
    ('showroom.rotation_interval_sec', 'SHOWROOM', 'COUNCIL', 'INT', '60', '5', '3600', 'Seconds between Showroom display booth rotations when active entries exceed booth slots'),
    ('showroom.max_slots', 'SHOWROOM', 'COUNCIL', 'INT', '8', '1', '32', 'Maximum number of active Showroom booths rendered concurrently on the Mothership'),
    ('showroom.enabled', 'SHOWROOM', 'COUNCIL', 'BOOLEAN', 'true', NULL, NULL, 'Whether visual Suit Showroom booths are enabled on the Mothership')
ON CONFLICT (param_key) DO NOTHING;
