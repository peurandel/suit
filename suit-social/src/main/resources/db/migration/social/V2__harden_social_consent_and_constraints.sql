-- Phase 3P Stage 1 hardening: mutual diplomacy proposals, mercenary offer/accept consent,
-- and guild_roles single-default / case-insensitive uniqueness constraints.

CREATE UNIQUE INDEX IF NOT EXISTS uq_guild_roles_single_default
    ON guild_roles (guild_id)
    WHERE is_default = TRUE;

CREATE UNIQUE INDEX IF NOT EXISTS uq_guild_roles_guild_name_lower
    ON guild_roles (guild_id, LOWER(name));

CREATE TABLE IF NOT EXISTS guild_diplomacy_proposals (
    guild_a UUID NOT NULL REFERENCES guilds(guild_id) ON DELETE CASCADE,
    guild_b UUID NOT NULL REFERENCES guilds(guild_id) ON DELETE CASCADE,
    proposer_guild_id UUID NOT NULL REFERENCES guilds(guild_id) ON DELETE CASCADE,
    proposed_status VARCHAR(16) NOT NULL,
    proposed_by UUID REFERENCES users(uuid) ON DELETE SET NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    expires_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (guild_a, guild_b),
    CONSTRAINT chk_guild_dip_prop_canonical CHECK (guild_a < guild_b),
    CONSTRAINT chk_guild_dip_prop_proposer CHECK (proposer_guild_id = guild_a OR proposer_guild_id = guild_b),
    CONSTRAINT chk_guild_dip_prop_status CHECK (proposed_status IN ('ALLY', 'NEUTRAL')),
    CONSTRAINT chk_guild_dip_prop_expires CHECK (expires_at > created_at)
);

CREATE INDEX IF NOT EXISTS idx_guild_dip_prop_guild_b ON guild_diplomacy_proposals (guild_b);

ALTER TABLE guild_mercenary_contracts
    ADD COLUMN IF NOT EXISTS status VARCHAR(16) NOT NULL DEFAULT 'ACCEPTED',
    ADD COLUMN IF NOT EXISTS accepted_at TIMESTAMPTZ NULL;

UPDATE guild_mercenary_contracts
SET accepted_at = COALESCE(accepted_at, created_at)
WHERE status = 'ACCEPTED' AND accepted_at IS NULL;

ALTER TABLE guild_mercenary_contracts
    DROP CONSTRAINT IF EXISTS chk_guild_merc_status,
    DROP CONSTRAINT IF EXISTS chk_guild_merc_accepted_at;

ALTER TABLE guild_mercenary_contracts
    ADD CONSTRAINT chk_guild_merc_status CHECK (status IN ('PENDING', 'ACCEPTED')),
    ADD CONSTRAINT chk_guild_merc_accepted_at CHECK (
        (status = 'PENDING' AND accepted_at IS NULL) OR
        (status = 'ACCEPTED' AND accepted_at IS NOT NULL)
    );
