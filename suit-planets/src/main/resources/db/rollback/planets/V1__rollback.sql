-- Rollback plan for suit-planets V1 (ADR-024).

DROP INDEX IF EXISTS idx_cataclysm_sabotage_nodes_campaign;
DROP TABLE IF EXISTS cataclysm_sabotage_nodes;

DROP INDEX IF EXISTS uq_cataclysm_one_open_campaign;
DROP TABLE IF EXISTS cataclysm_campaigns;

DROP INDEX IF EXISTS idx_guild_attack_incidents_guild_time;
DROP TABLE IF EXISTS security_guild_attack_incidents;

DROP INDEX IF EXISTS uq_security_amnesty_idempotency;
DROP TABLE IF EXISTS security_amnesty_deals;

DROP INDEX IF EXISTS uq_security_enlistments_one_active;
DROP TABLE IF EXISTS security_enlistments;

DROP TABLE IF EXISTS security_outlaw_kill_cooldowns;

DROP INDEX IF EXISTS idx_security_standing_ledger_user_created;
DROP INDEX IF EXISTS uq_security_standing_ledger_idempotency;
DROP TABLE IF EXISTS security_standing_ledger;

DROP TABLE IF EXISTS player_security_standings;
DROP TABLE IF EXISTS security_statute_indemnity_tiers;
DROP TABLE IF EXISTS planet_registry;

DELETE FROM parameter_audit_log WHERE param_key LIKE 'planets.%';
DELETE FROM system_parameters WHERE param_key LIKE 'planets.%';
