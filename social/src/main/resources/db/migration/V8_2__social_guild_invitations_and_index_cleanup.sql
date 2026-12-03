-- Audit Batch 3 (M-05, O-03):
-- 1. M-05: Two-step guild invitation table (inviteToGuild + acceptGuildInvite) with explicit invitee consent.
-- 2. O-03: Drop redundant B-tree index idx_guild_roles_guild and low-cardinality idx_social_friends_status.

CREATE TABLE IF NOT EXISTS guild_invitations (
    invitation_id UUID PRIMARY KEY,
    guild_id UUID NOT NULL REFERENCES guilds(guild_id) ON DELETE CASCADE,
    invitee_uuid UUID NOT NULL REFERENCES users(uuid) ON DELETE CASCADE,
    inviter_uuid UUID NOT NULL REFERENCES users(uuid) ON DELETE CASCADE,
    role_id UUID NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    expires_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT uq_guild_invitations_guild_invitee UNIQUE (guild_id, invitee_uuid),
    CONSTRAINT chk_guild_invitations_expires_after_created CHECK (expires_at > created_at),
    CONSTRAINT fk_guild_invitations_role_same_guild
        FOREIGN KEY (guild_id, role_id) REFERENCES guild_roles(guild_id, role_id) ON DELETE SET NULL (role_id)
);

CREATE INDEX IF NOT EXISTS idx_guild_invitations_invitee_expires
    ON guild_invitations (invitee_uuid, expires_at);

DROP INDEX IF EXISTS idx_guild_roles_guild;
DROP INDEX IF EXISTS idx_social_friends_status;
