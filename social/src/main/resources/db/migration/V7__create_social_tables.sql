-- Phase 3P Stage 1 (ADR-014 / ADR-015): Unified social graph (friends, blocks, guilds, RBAC roles, diplomacy, mercenary contracts).
-- Invariants:
--   INV-SOC-001: 1 player belongs to at most 1 guild (guild_members PK = user_uuid) + cross-guild role mismatch prevented via composite FK.

CREATE TABLE IF NOT EXISTS social_friends (
    user_a UUID NOT NULL REFERENCES users(uuid) ON DELETE CASCADE,
    user_b UUID NOT NULL REFERENCES users(uuid) ON DELETE CASCADE,
    requester_uuid UUID NOT NULL REFERENCES users(uuid) ON DELETE CASCADE,
    status VARCHAR(16) NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    PRIMARY KEY (user_a, user_b),
    CONSTRAINT chk_social_friends_canonical CHECK (user_a < user_b),
    CONSTRAINT chk_social_friends_requester CHECK (requester_uuid = user_a OR requester_uuid = user_b),
    CONSTRAINT chk_social_friends_status CHECK (status IN ('PENDING', 'ACCEPTED'))
);

CREATE INDEX IF NOT EXISTS idx_social_friends_user_b ON social_friends (user_b);
CREATE INDEX IF NOT EXISTS idx_social_friends_status ON social_friends (status);

CREATE TABLE IF NOT EXISTS social_blocks (
    blocker_uuid UUID NOT NULL REFERENCES users(uuid) ON DELETE CASCADE,
    blocked_uuid UUID NOT NULL REFERENCES users(uuid) ON DELETE CASCADE,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    PRIMARY KEY (blocker_uuid, blocked_uuid),
    CONSTRAINT chk_social_blocks_not_self CHECK (blocker_uuid <> blocked_uuid)
);

CREATE INDEX IF NOT EXISTS idx_social_blocks_blocked ON social_blocks (blocked_uuid);

CREATE TABLE IF NOT EXISTS guilds (
    guild_id UUID PRIMARY KEY,
    name VARCHAR(48) NOT NULL,
    tag VARCHAR(8) NOT NULL,
    leader_uuid UUID NOT NULL REFERENCES users(uuid),
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT chk_guilds_name_non_blank CHECK (LENGTH(TRIM(name)) >= 2),
    CONSTRAINT chk_guilds_tag_non_blank CHECK (LENGTH(TRIM(tag)) >= 2)
);

CREATE UNIQUE INDEX IF NOT EXISTS uq_guilds_name_lower ON guilds (LOWER(name));
CREATE UNIQUE INDEX IF NOT EXISTS uq_guilds_tag_lower ON guilds (LOWER(tag));
CREATE UNIQUE INDEX IF NOT EXISTS uq_guilds_leader_uuid ON guilds (leader_uuid);

CREATE TABLE IF NOT EXISTS guild_roles (
    role_id UUID PRIMARY KEY,
    guild_id UUID NOT NULL REFERENCES guilds(guild_id) ON DELETE CASCADE,
    name VARCHAR(32) NOT NULL,
    permissions_mask BIGINT NOT NULL DEFAULT 0,
    priority INT NOT NULL DEFAULT 0,
    is_default BOOLEAN NOT NULL DEFAULT FALSE,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT uq_guild_roles_guild_name UNIQUE (guild_id, name),
    CONSTRAINT uq_guild_roles_guild_role UNIQUE (guild_id, role_id),
    CONSTRAINT chk_guild_roles_permissions_non_negative CHECK (permissions_mask >= 0)
);

CREATE INDEX IF NOT EXISTS idx_guild_roles_guild ON guild_roles (guild_id);

CREATE TABLE IF NOT EXISTS guild_members (
    user_uuid UUID PRIMARY KEY REFERENCES users(uuid) ON DELETE CASCADE,
    guild_id UUID NOT NULL REFERENCES guilds(guild_id) ON DELETE CASCADE,
    role_id UUID NOT NULL,
    joined_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT fk_guild_members_role_same_guild
        FOREIGN KEY (guild_id, role_id) REFERENCES guild_roles(guild_id, role_id)
);

CREATE INDEX IF NOT EXISTS idx_guild_members_guild ON guild_members (guild_id);

CREATE TABLE IF NOT EXISTS guild_diplomacy (
    guild_a UUID NOT NULL REFERENCES guilds(guild_id) ON DELETE CASCADE,
    guild_b UUID NOT NULL REFERENCES guilds(guild_id) ON DELETE CASCADE,
    status VARCHAR(16) NOT NULL,
    updated_by UUID REFERENCES users(uuid) ON DELETE SET NULL,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    PRIMARY KEY (guild_a, guild_b),
    CONSTRAINT chk_guild_diplomacy_canonical CHECK (guild_a < guild_b),
    CONSTRAINT chk_guild_diplomacy_status CHECK (status IN ('ALLY', 'NEUTRAL', 'HOSTILE', 'WAR'))
);

CREATE INDEX IF NOT EXISTS idx_guild_diplomacy_guild_b ON guild_diplomacy (guild_b);

CREATE TABLE IF NOT EXISTS guild_mercenary_contracts (
    contract_id UUID PRIMARY KEY,
    employer_guild_id UUID NOT NULL REFERENCES guilds(guild_id) ON DELETE CASCADE,
    mercenary_uuid UUID NOT NULL REFERENCES users(uuid) ON DELETE CASCADE,
    created_by UUID NOT NULL REFERENCES users(uuid),
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    expires_at TIMESTAMPTZ NOT NULL,
    revoked_at TIMESTAMPTZ NULL,
    CONSTRAINT chk_guild_merc_expires_after_created CHECK (expires_at > created_at)
);

CREATE INDEX IF NOT EXISTS idx_guild_merc_user_expires
    ON guild_mercenary_contracts (mercenary_uuid, expires_at)
    WHERE revoked_at IS NULL;

CREATE INDEX IF NOT EXISTS idx_guild_merc_guild_expires
    ON guild_mercenary_contracts (employer_guild_id, expires_at)
    WHERE revoked_at IS NULL;
