-- Explicit rollback plan for V5__create_suit_cores_and_armory.sql (Phase 3A-1 Redesign).
-- WARNING: Destroys part definitions, physical core ledger, and armory assembly/tuning snapshots.

DELETE FROM parameter_audit_log
WHERE param_key IN (
    'suit.armory.default_tuning_fee_coins',
    'suit.armory.require_zone',
    'suit.death.part_drop_rate'
);

DELETE FROM system_parameters
WHERE param_key IN (
    'suit.armory.default_tuning_fee_coins',
    'suit.armory.require_zone',
    'suit.death.part_drop_rate'
);

DROP INDEX IF EXISTS uq_suits_core_uuid;

ALTER TABLE suits
    DROP CONSTRAINT IF EXISTS chk_suits_deployment_mode_valid;

ALTER TABLE suits
    DROP CONSTRAINT IF EXISTS chk_suits_tuning_count_non_negative;

ALTER TABLE suits
    DROP COLUMN IF EXISTS armor_snapshot_json;

ALTER TABLE suits
    DROP COLUMN IF EXISTS loadout_json;

ALTER TABLE suits
    DROP COLUMN IF EXISTS baked_spec_json;

ALTER TABLE suits
    DROP COLUMN IF EXISTS tuning_count;

ALTER TABLE suits
    DROP COLUMN IF EXISTS sealed;

ALTER TABLE suits
    DROP COLUMN IF EXISTS deployment_mode;

ALTER TABLE suits
    DROP COLUMN IF EXISTS core_uuid;

DELETE FROM suit_events WHERE event_type IN ('ASSEMBLED', 'TUNED', 'SEALED');

ALTER TABLE suit_events
    DROP CONSTRAINT IF EXISTS chk_suit_events_type_valid;

ALTER TABLE suit_events
    ADD CONSTRAINT chk_suit_events_type_valid CHECK (
        event_type IN ('MINTED', 'PURCHASED', 'DELIVERED', 'REFUELED', 'DESTROYED')
    );

DROP TABLE IF EXISTS suit_cores;
DROP TABLE IF EXISTS suit_part_definitions;
