-- Rollback for suit-mothership V3 (ADR-021).

ALTER TABLE mothership_council_proposals
    DROP CONSTRAINT IF EXISTS chk_council_proposals_type_valid;

ALTER TABLE mothership_council_proposals
    DROP COLUMN IF EXISTS role_ttl_seconds,
    DROP COLUMN IF EXISTS target_role,
    DROP COLUMN IF EXISTS target_user_uuid,
    DROP COLUMN IF EXISTS proposal_type;

DROP TABLE IF EXISTS mothership_treasury_ledger;
DROP TABLE IF EXISTS mothership_treasury;
