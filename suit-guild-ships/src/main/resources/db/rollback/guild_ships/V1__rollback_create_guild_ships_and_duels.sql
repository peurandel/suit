-- Rollback for suit-guild-ships V1.
DROP INDEX IF EXISTS idx_guild_ship_duel_status_expires;
DROP INDEX IF EXISTS uq_guild_ship_duel_active_zone;
DROP TABLE IF EXISTS guild_ship_duel_contracts;
DROP INDEX IF EXISTS idx_guild_ship_guild;
DROP INDEX IF EXISTS uq_guild_ship_zone;
DROP TABLE IF EXISTS guild_ship_registry;
