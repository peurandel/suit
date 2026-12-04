-- Explicit rollback plan for V8_2__social_guild_invitations_and_index_cleanup.sql (ADR-007).
DROP INDEX IF EXISTS idx_guild_invitations_invitee_expires;
DROP TABLE IF EXISTS guild_invitations;

CREATE INDEX IF NOT EXISTS idx_guild_roles_guild ON guild_roles (guild_id);
CREATE INDEX IF NOT EXISTS idx_social_friends_status ON social_friends (status);
