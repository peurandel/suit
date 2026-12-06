-- Rollback for suit-core V2 (ADR-021 Zanzibar authz ledger).

DELETE FROM system_parameters
WHERE param_key IN ('discord.public_chat_bridge.enabled', 'discord.presence_feed.enabled');

DROP TABLE IF EXISTS authz_audit_log;
DROP TABLE IF EXISTS authz_relation_tuples;
DROP TABLE IF EXISTS authz_changelog;
