-- Rollback for suit-mothership V4 (ADR-024).

DROP TABLE IF EXISTS mothership_state;
DROP INDEX IF EXISTS idx_council_proposals_status_created;

ALTER TABLE mothership_council_proposals
    DROP CONSTRAINT IF EXISTS chk_council_proposals_execution_mode;

ALTER TABLE mothership_council_proposals
    DROP COLUMN IF EXISTS execution_result,
    DROP COLUMN IF EXISTS review_note,
    DROP COLUMN IF EXISTS reviewed_at,
    DROP COLUMN IF EXISTS reviewed_by,
    DROP COLUMN IF EXISTS enacted_at,
    DROP COLUMN IF EXISTS execution_mode,
    DROP COLUMN IF EXISTS payload_json;

UPDATE mothership_council_proposals
SET status = 'PASSED'
WHERE status IN ('AWAITING_OPS_REVIEW', 'ENACTED');

UPDATE mothership_council_proposals
SET status = 'REJECTED'
WHERE status = 'VETOED';

UPDATE mothership_council_proposals
SET proposal_type = 'GENERAL'
WHERE proposal_type NOT IN ('GENERAL', 'APPOINT_ROLE', 'TREASURY_EVENT');

ALTER TABLE mothership_council_proposals
    DROP CONSTRAINT IF EXISTS chk_council_proposals_type_valid;

ALTER TABLE mothership_council_proposals
    ADD CONSTRAINT chk_council_proposals_type_valid
    CHECK (proposal_type IN ('GENERAL', 'APPOINT_ROLE', 'TREASURY_EVENT'));

ALTER TABLE mothership_council_proposals
    DROP CONSTRAINT IF EXISTS chk_council_proposals_status_valid;

ALTER TABLE mothership_council_proposals
    ALTER COLUMN status TYPE VARCHAR(16);

ALTER TABLE mothership_council_proposals
    ADD CONSTRAINT chk_council_proposals_status_valid
    CHECK (status IN ('OPEN', 'PASSED', 'REJECTED', 'EXPIRED'));
