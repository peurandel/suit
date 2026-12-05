-- Rollback for suit-news-quest V1.
DROP INDEX IF EXISTS idx_quest_claims_contract_claimer;
DROP INDEX IF EXISTS uq_quest_claims_active_per_player;
DROP TABLE IF EXISTS quest_claims;
DROP INDEX IF EXISTS idx_quest_contracts_status_expires;
DROP INDEX IF EXISTS uq_quest_contracts_idempotency;
DROP TABLE IF EXISTS quest_contracts;
