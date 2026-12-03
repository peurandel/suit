-- Explicit rollback plan for V6__harden_armory_integrity_and_deliveries.sql (ADR-007).
-- WARNING: Destroys armory_deliveries pending packages and removes bidirectional core<->suit FKs.

DROP INDEX IF EXISTS idx_armory_deliveries_stale;
DROP INDEX IF EXISTS idx_armory_deliveries_owner_status;
DROP INDEX IF EXISTS uq_armory_deliveries_idempotency_key;
DROP TABLE IF EXISTS armory_deliveries;

DELETE FROM parameter_audit_log
WHERE param_key IN (
    'suit.legacy_direct_buy_enabled',
    'mothership.safezone.protect_blocks'
);

DELETE FROM system_parameters
WHERE param_key IN (
    'suit.legacy_direct_buy_enabled',
    'mothership.safezone.protect_blocks'
);

ALTER TABLE suit_part_definitions
    DROP CONSTRAINT IF EXISTS chk_suit_part_defs_variable_slot_bounds;

DROP INDEX IF EXISTS uq_suits_assembly_idempotency_key;

ALTER TABLE suits
    DROP COLUMN IF EXISTS display_name;

ALTER TABLE suits
    DROP COLUMN IF EXISTS assembly_idempotency_key;

ALTER TABLE suits
    DROP CONSTRAINT IF EXISTS fk_suits_core_assembled_pair;

ALTER TABLE suit_cores
    DROP CONSTRAINT IF EXISTS fk_suit_cores_assembled_suit_pair;

ALTER TABLE suit_cores
    DROP CONSTRAINT IF EXISTS uq_suit_cores_core_suit_pair;

ALTER TABLE suits
    DROP CONSTRAINT IF EXISTS uq_suits_suit_core_pair;

DROP INDEX IF EXISTS uq_suit_cores_assembled_suit_uuid;

ALTER TABLE suit_cores
    DROP CONSTRAINT IF EXISTS chk_suit_cores_lifecycle_consistency;

ALTER TABLE suit_cores
    ADD CONSTRAINT chk_suit_cores_lifecycle_consistency CHECK (
        (status = 'AVAILABLE' AND assembled_suit_uuid IS NULL AND assembled_at IS NULL)
        OR (status = 'ASSEMBLED' AND assembled_suit_uuid IS NOT NULL AND assembled_at IS NOT NULL)
        OR (status = 'DESTROYED')
    );

ALTER TABLE suit_cores
    DROP COLUMN IF EXISTS destroyed_at;
