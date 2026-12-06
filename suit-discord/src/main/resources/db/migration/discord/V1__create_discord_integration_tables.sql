-- suit-discord V1 (ADR-021): 1:1 OTP account linking, Zanzibar role mappings,
-- and crash-safe PostgreSQL Outbox queue (`REQ-DSC-001 ~ 003`, `INV-DSC-001`).

CREATE TABLE IF NOT EXISTS discord_account_links (
    minecraft_uuid UUID PRIMARY KEY REFERENCES users(uuid) ON DELETE CASCADE,
    discord_user_id VARCHAR(32) NULL UNIQUE,
    linked_at TIMESTAMPTZ NULL,
    relink_cooldown_until TIMESTAMPTZ NULL,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT chk_discord_link_id_non_blank CHECK (discord_user_id IS NULL OR LENGTH(TRIM(discord_user_id)) > 0)
);

CREATE TABLE IF NOT EXISTS discord_link_challenges (
    code VARCHAR(16) PRIMARY KEY,
    minecraft_uuid UUID NOT NULL REFERENCES users(uuid) ON DELETE CASCADE,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    expires_at TIMESTAMPTZ NOT NULL,
    consumed_at TIMESTAMPTZ NULL,
    CONSTRAINT chk_discord_challenge_window CHECK (expires_at > created_at)
);

CREATE INDEX IF NOT EXISTS idx_discord_challenges_user
    ON discord_link_challenges (minecraft_uuid, expires_at DESC);

CREATE TABLE IF NOT EXISTS discord_role_mappings (
    mapping_id UUID PRIMARY KEY,
    zanzibar_namespace VARCHAR(64) NOT NULL,
    zanzibar_object_id VARCHAR(128) NOT NULL,
    zanzibar_relation VARCHAR(64) NOT NULL,
    discord_role_id VARCHAR(32) NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT uq_discord_role_mapping UNIQUE (zanzibar_namespace, zanzibar_object_id, zanzibar_relation, discord_role_id)
);

CREATE TABLE IF NOT EXISTS discord_outbox (
    id BIGSERIAL PRIMARY KEY,
    route_bucket VARCHAR(64) NOT NULL,
    http_method VARCHAR(8) NOT NULL,
    endpoint_path VARCHAR(255) NOT NULL,
    payload_json TEXT NOT NULL DEFAULT '{}',
    status VARCHAR(16) NOT NULL DEFAULT 'PENDING',
    attempt_count INTEGER NOT NULL DEFAULT 0,
    max_attempts INTEGER NOT NULL DEFAULT 5,
    next_attempt_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    last_error VARCHAR(255) NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT chk_discord_outbox_method CHECK (http_method IN ('GET', 'POST', 'PUT', 'PATCH', 'DELETE')),
    CONSTRAINT chk_discord_outbox_status CHECK (status IN ('PENDING', 'SENDING', 'SENT', 'DEAD_LETTER')),
    CONSTRAINT chk_discord_outbox_attempts CHECK (attempt_count >= 0 AND max_attempts >= 1)
);

CREATE INDEX IF NOT EXISTS idx_discord_outbox_pending
    ON discord_outbox (status, next_attempt_at, id)
    WHERE status IN ('PENDING', 'SENDING');
