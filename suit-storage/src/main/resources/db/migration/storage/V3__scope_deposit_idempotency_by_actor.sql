-- Suit Storage V3 (INV-STR-001, INV-CNC-005, INV-MOD-002):
-- Scope storage_deposit_idempotency primary key by (actor_uuid, idempotency_key) so
-- distinct actors cannot collide on idempotency keys or replay another actor's guild deposit.

ALTER TABLE storage_deposit_idempotency
    ADD COLUMN IF NOT EXISTS actor_uuid UUID NULL;

-- Backfill existing PLAYER-owned container rows from storage_containers.owner_id when present in users.
UPDATE storage_deposit_idempotency d
SET actor_uuid = c.owner_id
FROM storage_containers c
WHERE d.actor_uuid IS NULL
  AND d.container_uuid = c.container_uuid
  AND c.owner_type = 'PLAYER'
  AND EXISTS (SELECT 1 FROM users u WHERE u.uuid = c.owner_id);

-- Backfill any remaining legacy GUILD container rows (whose original depositor was not stored in V1/V2)
-- using a deterministic sentinel user row only if such legacy rows exist.
DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM storage_deposit_idempotency WHERE actor_uuid IS NULL) THEN
        INSERT INTO users (uuid, username, balance, first_joined_at, last_seen_at)
        VALUES ('00000000-0000-4000-8000-000000000000', 'legacy_storage_migr', 0, NOW(), NOW())
        ON CONFLICT (uuid) DO NOTHING;

        UPDATE storage_deposit_idempotency
        SET actor_uuid = '00000000-0000-4000-8000-000000000000'
        WHERE actor_uuid IS NULL;
    END IF;
END $$;

ALTER TABLE storage_deposit_idempotency
    ALTER COLUMN actor_uuid SET NOT NULL;

ALTER TABLE storage_deposit_idempotency
    DROP CONSTRAINT IF EXISTS storage_deposit_idempotency_actor_uuid_fkey;

ALTER TABLE storage_deposit_idempotency
    ADD CONSTRAINT storage_deposit_idempotency_actor_uuid_fkey
    FOREIGN KEY (actor_uuid) REFERENCES users(uuid) ON DELETE RESTRICT;

ALTER TABLE storage_deposit_idempotency
    DROP CONSTRAINT IF EXISTS storage_deposit_idempotency_pkey;

ALTER TABLE storage_deposit_idempotency
    ADD CONSTRAINT storage_deposit_idempotency_pkey
    PRIMARY KEY (actor_uuid, idempotency_key);
