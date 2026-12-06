-- Rollback for Suit Storage V3 (INV-STR-001, INV-MOD-002):
-- Deduplicate any cross-actor idempotency_key collisions (keeping the earliest record),
-- restore single-column PRIMARY KEY (idempotency_key), and drop actor_uuid.

DELETE FROM storage_deposit_idempotency d
USING (
    SELECT ctid
    FROM (
        SELECT ctid,
               ROW_NUMBER() OVER (PARTITION BY idempotency_key ORDER BY created_at ASC, actor_uuid ASC) AS rn
        FROM storage_deposit_idempotency
    ) ranked
    WHERE ranked.rn > 1
) dup
WHERE d.ctid = dup.ctid;

ALTER TABLE storage_deposit_idempotency
    DROP CONSTRAINT IF EXISTS storage_deposit_idempotency_pkey;

ALTER TABLE storage_deposit_idempotency
    DROP CONSTRAINT IF EXISTS storage_deposit_idempotency_actor_uuid_fkey;

ALTER TABLE storage_deposit_idempotency
    DROP COLUMN IF EXISTS actor_uuid;

ALTER TABLE storage_deposit_idempotency
    ADD CONSTRAINT storage_deposit_idempotency_pkey
    PRIMARY KEY (idempotency_key);
