-- Suit Research V1 (flyway_history_research — ADR-017, ADR-018, ADR-020 M3, INV-RES-001)
-- Global Mothership tech tree nodes, idempotent contributions with Pacing Cap, and permanent account cosmetic entitlements.

CREATE TABLE IF NOT EXISTS research_nodes (
    node_key VARCHAR(128) PRIMARY KEY,
    season_id VARCHAR(64) NOT NULL,
    tier INT NOT NULL CHECK (tier >= 1 AND tier <= 10),
    status VARCHAR(16) NOT NULL CHECK (status IN ('LOCKED', 'ACTIVE', 'UNLOCKED')),
    required_points BIGINT NOT NULL CHECK (required_points > 0),
    current_points BIGINT NOT NULL DEFAULT 0 CHECK (current_points >= 0),
    donation_points_applied BIGINT NOT NULL DEFAULT 0 CHECK (donation_points_applied >= 0),
    max_donation_ratio DOUBLE PRECISION NOT NULL DEFAULT 0.30 CHECK (max_donation_ratio >= 0.0 AND max_donation_ratio <= 1.0),
    min_unlock_at TIMESTAMPTZ NOT NULL,
    unlocked_at TIMESTAMPTZ NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT chk_research_unlocked_timestamp CHECK (
        (status = 'UNLOCKED' AND unlocked_at IS NOT NULL) OR
        (status <> 'UNLOCKED' AND unlocked_at IS NULL)
    )
);

CREATE INDEX IF NOT EXISTS idx_research_nodes_season_status
    ON research_nodes (season_id, status, tier);

CREATE TABLE IF NOT EXISTS research_contributions (
    contribution_id UUID PRIMARY KEY,
    node_key VARCHAR(128) NOT NULL REFERENCES research_nodes(node_key) ON DELETE RESTRICT,
    actor_uuid UUID NULL REFERENCES users(uuid) ON DELETE RESTRICT,
    source_type VARCHAR(24) NOT NULL CHECK (source_type IN ('TIME', 'INGAME_RESOURCE', 'QUEST', 'DONATION')),
    points_delta BIGINT NOT NULL CHECK (points_delta > 0),
    receipt_id VARCHAR(128) NULL UNIQUE,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_research_contributions_node
    ON research_contributions (node_key, created_at DESC);

CREATE TABLE IF NOT EXISTS account_cosmetic_entitlements (
    entitlement_id UUID PRIMARY KEY,
    account_uuid UUID NOT NULL REFERENCES users(uuid) ON DELETE RESTRICT,
    cosmetic_key VARCHAR(128) NOT NULL,
    kind VARCHAR(16) NOT NULL CHECK (kind IN ('TITLE', 'SKIN')),
    source_node_key VARCHAR(128) NULL,
    permanent BOOLEAN NOT NULL DEFAULT TRUE CHECK (permanent = TRUE),
    granted_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    UNIQUE (account_uuid, cosmetic_key)
);

CREATE INDEX IF NOT EXISTS idx_account_cosmetics_account
    ON account_cosmetic_entitlements (account_uuid, granted_at DESC);
