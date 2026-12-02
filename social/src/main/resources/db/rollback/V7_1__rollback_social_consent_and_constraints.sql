-- Explicit rollback plan for V7_1__harden_social_consent_and_constraints.sql (ADR-007).
ALTER TABLE guild_mercenary_contracts
    DROP CONSTRAINT IF EXISTS chk_guild_merc_accepted_at,
    DROP CONSTRAINT IF EXISTS chk_guild_merc_status,
    DROP COLUMN IF EXISTS accepted_at,
    DROP COLUMN IF EXISTS status;

DROP TABLE IF EXISTS guild_diplomacy_proposals;

DROP INDEX IF EXISTS uq_guild_roles_guild_name_lower;
DROP INDEX IF EXISTS uq_guild_roles_single_default;
