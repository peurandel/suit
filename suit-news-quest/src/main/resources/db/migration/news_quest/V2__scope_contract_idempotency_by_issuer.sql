-- suit-news-quest V2 (INV-QST-001, INV-CNC-005, INV-MOD-002):
-- Scope quest_contracts idempotency unique index by (issuer_uuid, idempotency_key)
-- so distinct issuers cannot collide or probe each other's idempotency keys.

DROP INDEX IF EXISTS uq_quest_contracts_idempotency;

CREATE UNIQUE INDEX IF NOT EXISTS uq_quest_contracts_idempotency
    ON quest_contracts (issuer_uuid, idempotency_key)
    WHERE idempotency_key IS NOT NULL;
