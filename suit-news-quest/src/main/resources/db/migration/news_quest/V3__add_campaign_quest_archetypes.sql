-- suit-news-quest V3 (ADR-021): 3 campaign quest archetypes (GLOBAL_COOP, COMPETITIVE_RANKED, PHASED_CAMPAIGN)
-- linked to :suit-ops scheduled events (`REQ-EVT-003`, `INV-EVT-001`).

ALTER TABLE quest_contracts
    ADD COLUMN IF NOT EXISTS campaign_mode VARCHAR(24) NOT NULL DEFAULT 'INDIVIDUAL',
    ADD COLUMN IF NOT EXISTS parent_event_id UUID NULL,
    ADD COLUMN IF NOT EXISTS phase_index INTEGER NOT NULL DEFAULT 1,
    ADD COLUMN IF NOT EXISTS rank_payouts_json TEXT NULL;

ALTER TABLE quest_contracts
    DROP CONSTRAINT IF EXISTS chk_quest_contracts_status;

ALTER TABLE quest_contracts
    ADD CONSTRAINT chk_quest_contracts_status
    CHECK (status IN ('OPEN', 'LOCKED_STAGE', 'COMPLETED', 'CANCELLED', 'EXPIRED'));

ALTER TABLE quest_contracts
    DROP CONSTRAINT IF EXISTS chk_quest_contracts_objective_type;

ALTER TABLE quest_contracts
    ADD CONSTRAINT chk_quest_contracts_objective_type
    CHECK (objective_type IN ('DELIVERY', 'MINING', 'COORDINATE_REACH', 'KILL', 'RESEARCH_CONTRIBUTION'));

ALTER TABLE quest_contracts
    DROP CONSTRAINT IF EXISTS chk_quest_contracts_campaign_mode;

ALTER TABLE quest_contracts
    ADD CONSTRAINT chk_quest_contracts_campaign_mode
    CHECK (campaign_mode IN ('INDIVIDUAL', 'GLOBAL_COOP', 'COMPETITIVE_RANKED', 'PHASED_CAMPAIGN'));

ALTER TABLE quest_contracts
    DROP CONSTRAINT IF EXISTS chk_quest_contracts_phase_index;

ALTER TABLE quest_contracts
    ADD CONSTRAINT chk_quest_contracts_phase_index
    CHECK (phase_index >= 1);

ALTER TABLE quest_contracts
    DROP CONSTRAINT IF EXISTS chk_quest_contracts_ranked_objective;

ALTER TABLE quest_contracts
    ADD CONSTRAINT chk_quest_contracts_ranked_objective
    CHECK (
        campaign_mode <> 'COMPETITIVE_RANKED'
        OR objective_type IN ('DELIVERY', 'RESEARCH_CONTRIBUTION')
    );

CREATE INDEX IF NOT EXISTS idx_quest_contracts_parent_event
    ON quest_contracts (parent_event_id, phase_index)
    WHERE parent_event_id IS NOT NULL;

CREATE TABLE IF NOT EXISTS quest_campaign_contributions (
    contract_id UUID NOT NULL REFERENCES quest_contracts(contract_id) ON DELETE CASCADE,
    contributor_uuid UUID NOT NULL REFERENCES users(uuid) ON DELETE CASCADE,
    contribution_amount BIGINT NOT NULL DEFAULT 0,
    payout_coins BIGINT NOT NULL DEFAULT 0,
    settled BOOLEAN NOT NULL DEFAULT FALSE,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    PRIMARY KEY (contract_id, contributor_uuid),
    CONSTRAINT chk_quest_campaign_contrib_nonneg CHECK (contribution_amount >= 0 AND payout_coins >= 0)
);
