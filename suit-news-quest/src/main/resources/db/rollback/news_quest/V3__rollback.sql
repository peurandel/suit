-- Rollback for suit-news-quest V3 (ADR-021).

DROP TABLE IF EXISTS quest_campaign_contributions;
DROP INDEX IF EXISTS idx_quest_contracts_parent_event;

ALTER TABLE quest_contracts
    DROP CONSTRAINT IF EXISTS chk_quest_contracts_ranked_objective,
    DROP CONSTRAINT IF EXISTS chk_quest_contracts_phase_index,
    DROP CONSTRAINT IF EXISTS chk_quest_contracts_campaign_mode;

ALTER TABLE quest_contracts
    DROP COLUMN IF EXISTS rank_payouts_json,
    DROP COLUMN IF EXISTS phase_index,
    DROP COLUMN IF EXISTS parent_event_id,
    DROP COLUMN IF EXISTS campaign_mode;

ALTER TABLE quest_contracts
    DROP CONSTRAINT IF EXISTS chk_quest_contracts_objective_type;

ALTER TABLE quest_contracts
    ADD CONSTRAINT chk_quest_contracts_objective_type
    CHECK (objective_type IN ('DELIVERY', 'MINING', 'COORDINATE_REACH', 'KILL'));

ALTER TABLE quest_contracts
    DROP CONSTRAINT IF EXISTS chk_quest_contracts_status;

ALTER TABLE quest_contracts
    ADD CONSTRAINT chk_quest_contracts_status
    CHECK (status IN ('OPEN', 'COMPLETED', 'CANCELLED', 'EXPIRED'));
