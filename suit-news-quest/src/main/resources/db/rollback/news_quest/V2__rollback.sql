-- Rollback for suit-news-quest V2 (INV-QST-001, INV-MOD-002):
-- Deduplicate any cross-issuer idempotency_key collisions (keeping earliest created_at),
-- then restore global unique index on (idempotency_key).

DELETE FROM quest_contracts q
USING (
    SELECT ctid
    FROM (
        SELECT ctid,
               ROW_NUMBER() OVER (PARTITION BY idempotency_key ORDER BY created_at ASC, contract_id ASC) AS rn
        FROM quest_contracts
        WHERE idempotency_key IS NOT NULL
    ) ranked
    WHERE ranked.rn > 1
) dup
WHERE q.ctid = dup.ctid;

DROP INDEX IF EXISTS uq_quest_contracts_idempotency;

CREATE UNIQUE INDEX IF NOT EXISTS uq_quest_contracts_idempotency
    ON quest_contracts (idempotency_key)
    WHERE idempotency_key IS NOT NULL;
