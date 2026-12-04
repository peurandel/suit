-- Explicit rollback plan for V7__create_social_tables.sql (ADR-007).
DROP TABLE IF EXISTS guild_mercenary_contracts;
DROP TABLE IF EXISTS guild_diplomacy;
DROP TABLE IF EXISTS guild_members;
DROP TABLE IF EXISTS guild_roles;
DROP TABLE IF EXISTS guilds;
DROP TABLE IF EXISTS social_blocks;
DROP TABLE IF EXISTS social_friends;
