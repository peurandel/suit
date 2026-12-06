-- suit-mothership V3 (ADR-021): Public Mothership Treasury (non-inflationary sink ledger)
-- and Council appointment/treasury proposal types (`REQ-EVT-001`, `REQ-AUTHZ-005`).

CREATE TABLE IF NOT EXISTS mothership_treasury (
    treasury_id VARCHAR(32) PRIMARY KEY,
    balance BIGINT NOT NULL DEFAULT 0,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT chk_mothership_treasury_nonneg CHECK (balance >= 0)
);

INSERT INTO mothership_treasury (treasury_id, balance)
VALUES ('MAIN', 0)
ON CONFLICT (treasury_id) DO NOTHING;

CREATE TABLE IF NOT EXISTS mothership_treasury_ledger (
    id BIGSERIAL PRIMARY KEY,
    treasury_id VARCHAR(32) NOT NULL REFERENCES mothership_treasury(treasury_id) ON DELETE CASCADE,
    delta BIGINT NOT NULL,
    balance_after BIGINT NOT NULL,
    source_tag VARCHAR(32) NOT NULL,
    reference_id UUID NULL,
    actor_uuid UUID NULL REFERENCES users(uuid) ON DELETE SET NULL,
    reason VARCHAR(255) NOT NULL DEFAULT '',
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT chk_mothership_treasury_ledger_after CHECK (balance_after >= 0)
);

CREATE INDEX IF NOT EXISTS idx_mothership_treasury_ledger_created
    ON mothership_treasury_ledger (treasury_id, created_at DESC);

ALTER TABLE mothership_council_proposals
    ADD COLUMN IF NOT EXISTS proposal_type VARCHAR(24) NOT NULL DEFAULT 'GENERAL',
    ADD COLUMN IF NOT EXISTS target_user_uuid UUID NULL REFERENCES users(uuid) ON DELETE SET NULL,
    ADD COLUMN IF NOT EXISTS target_role VARCHAR(64) NULL,
    ADD COLUMN IF NOT EXISTS role_ttl_seconds BIGINT NULL;

ALTER TABLE mothership_council_proposals
    DROP CONSTRAINT IF EXISTS chk_council_proposals_type_valid;

ALTER TABLE mothership_council_proposals
    ADD CONSTRAINT chk_council_proposals_type_valid
    CHECK (proposal_type IN ('GENERAL', 'APPOINT_ROLE', 'TREASURY_EVENT'));
