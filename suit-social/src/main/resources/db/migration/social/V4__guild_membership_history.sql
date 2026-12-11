-- suit-social V4 (ADR-024): Guild membership departure history for organizational guild collective liability (`INV-SEC-003`).
-- Intentionally does NOT put ON DELETE CASCADE on guild_id so disbanding a guild after an attack cannot erase audit history.

CREATE TABLE IF NOT EXISTS guild_membership_history (
    history_id BIGSERIAL PRIMARY KEY,
    guild_id UUID NOT NULL,
    user_uuid UUID NOT NULL REFERENCES users(uuid) ON DELETE CASCADE,
    role_name VARCHAR(64) NOT NULL,
    permissions_mask BIGINT NOT NULL DEFAULT 0,
    was_leader BOOLEAN NOT NULL DEFAULT FALSE,
    event_type VARCHAR(16) NOT NULL,
    occurred_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT chk_guild_membership_history_event CHECK (event_type IN ('LEFT', 'KICKED', 'DISBANDED')),
    CONSTRAINT chk_guild_membership_history_mask_nonneg CHECK (permissions_mask >= 0)
);

CREATE INDEX IF NOT EXISTS idx_guild_membership_history_guild_time
    ON guild_membership_history (guild_id, occurred_at DESC);

CREATE INDEX IF NOT EXISTS idx_guild_membership_history_user_time
    ON guild_membership_history (user_uuid, occurred_at DESC);
