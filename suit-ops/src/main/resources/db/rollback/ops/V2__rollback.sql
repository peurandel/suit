-- Rollback for suit-ops V2 (C1-08, INV-MOD-002):
-- Restore NOT NULL and original V1 foreign key constraints on ops_scheduled_events and ops_system_faucet_ledger.
-- NOTE: In production with existing NULL console rows, delete or backfill NULL host_uuid/actor_uuid rows before running.

ALTER TABLE ops_system_faucet_ledger
    DROP CONSTRAINT IF EXISTS ops_system_faucet_ledger_actor_uuid_fkey,
    ALTER COLUMN actor_uuid SET NOT NULL,
    ADD CONSTRAINT ops_system_faucet_ledger_actor_uuid_fkey
        FOREIGN KEY (actor_uuid) REFERENCES users(uuid);

ALTER TABLE ops_scheduled_events
    DROP CONSTRAINT IF EXISTS chk_ops_events_personal_requires_host,
    DROP CONSTRAINT IF EXISTS ops_scheduled_events_host_uuid_fkey,
    ALTER COLUMN host_uuid SET NOT NULL,
    ADD CONSTRAINT ops_scheduled_events_host_uuid_fkey
        FOREIGN KEY (host_uuid) REFERENCES users(uuid);
