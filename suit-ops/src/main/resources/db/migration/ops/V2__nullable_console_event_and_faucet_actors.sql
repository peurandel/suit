-- suit-ops V2 (C1-08, INV-EVT-001, INV-MOD-002):
-- Allow NULL actor/host UUIDs for console-executed scheduled events, treasury escrows,
-- and system faucet ledger entries so Console execution never fabricates phantom UUID(0, 0) rows in users.

ALTER TABLE ops_scheduled_events
    DROP CONSTRAINT IF EXISTS chk_ops_events_personal_requires_host,
    DROP CONSTRAINT IF EXISTS ops_scheduled_events_host_uuid_fkey,
    ALTER COLUMN host_uuid DROP NOT NULL;

ALTER TABLE ops_scheduled_events
    ADD CONSTRAINT ops_scheduled_events_host_uuid_fkey
        FOREIGN KEY (host_uuid) REFERENCES users(uuid) ON DELETE SET NULL,
    ADD CONSTRAINT chk_ops_events_personal_requires_host
        CHECK (funding_source <> 'PERSONAL_ESCROW' OR host_uuid IS NOT NULL);

ALTER TABLE ops_system_faucet_ledger
    DROP CONSTRAINT IF EXISTS ops_system_faucet_ledger_actor_uuid_fkey,
    ALTER COLUMN actor_uuid DROP NOT NULL;

ALTER TABLE ops_system_faucet_ledger
    ADD CONSTRAINT ops_system_faucet_ledger_actor_uuid_fkey
        FOREIGN KEY (actor_uuid) REFERENCES users(uuid) ON DELETE SET NULL;
