-- suit-news-quest V5: transactional idempotency ledger for /quest deliver (S2-02, INV-QST-001, INV-CNC-005).

CREATE TABLE IF NOT EXISTS quest_delivery_idempotency (
    claimer_uuid UUID NOT NULL REFERENCES users(uuid),
    idempotency_key UUID NOT NULL,
    contract_id UUID NOT NULL REFERENCES quest_contracts(contract_id) ON DELETE CASCADE,
    progress_delta BIGINT NOT NULL CHECK (progress_delta > 0),
    settled_now BOOLEAN NOT NULL DEFAULT FALSE,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    PRIMARY KEY (claimer_uuid, idempotency_key)
);

CREATE INDEX IF NOT EXISTS idx_quest_delivery_idempotency_created
    ON quest_delivery_idempotency (created_at);
