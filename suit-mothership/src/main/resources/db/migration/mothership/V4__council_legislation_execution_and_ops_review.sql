-- suit-mothership V4 (ADR-024): Council Legislation & Execution Engine (`INV-MSH-002`)
-- Adds structured proposal payloads, AUTO_ENACT vs OPS_MANUAL_REVIEW boundary,
-- operator review audit columns, and singleton mothership_state orbital anchor.

ALTER TABLE mothership_council_proposals
    ALTER COLUMN status TYPE VARCHAR(24);

ALTER TABLE mothership_council_proposals
    DROP CONSTRAINT IF EXISTS chk_council_proposals_status_valid;

ALTER TABLE mothership_council_proposals
    ADD CONSTRAINT chk_council_proposals_status_valid
    CHECK (status IN ('OPEN', 'PASSED', 'AWAITING_OPS_REVIEW', 'ENACTED', 'REJECTED', 'EXPIRED', 'VETOED'));

ALTER TABLE mothership_council_proposals
    DROP CONSTRAINT IF EXISTS chk_council_proposals_type_valid;

ALTER TABLE mothership_council_proposals
    ADD CONSTRAINT chk_council_proposals_type_valid
    CHECK (proposal_type IN (
        'GENERAL',
        'APPOINT_ROLE',
        'TREASURY_EVENT',
        'MOVE_MOTHERSHIP',
        'SET_PLANET_SECURITY',
        'AMNESTY_DEAL',
        'AMEND_SECURITY_LAW'
    ));

ALTER TABLE mothership_council_proposals
    ADD COLUMN IF NOT EXISTS payload_json JSONB NOT NULL DEFAULT '{}'::jsonb,
    ADD COLUMN IF NOT EXISTS execution_mode VARCHAR(24) NOT NULL DEFAULT 'DECLARATIVE',
    ADD COLUMN IF NOT EXISTS enacted_at TIMESTAMPTZ NULL,
    ADD COLUMN IF NOT EXISTS reviewed_by UUID NULL REFERENCES users(uuid) ON DELETE SET NULL,
    ADD COLUMN IF NOT EXISTS reviewed_at TIMESTAMPTZ NULL,
    ADD COLUMN IF NOT EXISTS review_note TEXT NOT NULL DEFAULT '',
    ADD COLUMN IF NOT EXISTS execution_result TEXT NOT NULL DEFAULT '';

ALTER TABLE mothership_council_proposals
    DROP CONSTRAINT IF EXISTS chk_council_proposals_execution_mode;

ALTER TABLE mothership_council_proposals
    ADD CONSTRAINT chk_council_proposals_execution_mode
    CHECK (execution_mode IN ('DECLARATIVE', 'AUTO_ENACT', 'OPS_MANUAL_REVIEW'));

CREATE INDEX IF NOT EXISTS idx_council_proposals_status_created
    ON mothership_council_proposals (status, created_at DESC);

CREATE TABLE IF NOT EXISTS mothership_state (
    state_id VARCHAR(16) PRIMARY KEY,
    mothership_vessel_uuid UUID NULL REFERENCES vessels(vessel_uuid) ON DELETE SET NULL,
    orbited_planet_key VARCHAR(64) NULL,
    orbited_dimension_id VARCHAR(128) NULL,
    last_moved_proposal_id UUID NULL REFERENCES mothership_council_proposals(proposal_id) ON DELETE SET NULL,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT chk_mothership_state_singleton CHECK (state_id = 'MAIN')
);

INSERT INTO mothership_state (state_id)
VALUES ('MAIN')
ON CONFLICT (state_id) DO NOTHING;
