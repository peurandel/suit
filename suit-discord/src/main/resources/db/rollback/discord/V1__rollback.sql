-- Rollback for suit-discord V1 (ADR-021).

DROP TABLE IF EXISTS discord_outbox;
DROP TABLE IF EXISTS discord_role_mappings;
DROP TABLE IF EXISTS discord_link_challenges;
DROP TABLE IF EXISTS discord_account_links;
