-- Rollback plan for suit-social V4 (guild_membership_history).

DROP INDEX IF EXISTS idx_guild_membership_history_user_time;
DROP INDEX IF EXISTS idx_guild_membership_history_guild_time;
DROP TABLE IF EXISTS guild_membership_history;
