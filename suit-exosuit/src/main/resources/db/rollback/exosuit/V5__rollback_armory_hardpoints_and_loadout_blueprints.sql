-- Rollback for suit-exosuit V5__armory_hardpoints_and_loadout_blueprints.sql

DROP INDEX IF EXISTS idx_suit_loadout_blueprints_public;
DROP INDEX IF EXISTS idx_suit_loadout_blueprints_owner;
DROP TABLE IF EXISTS suit_loadout_blueprints;

UPDATE suit_part_definitions
SET spec_json = spec_json - 'muzzle_slot_count',
    updated_at = NOW()
WHERE part_id IN ('frame_standard', 'frame_gyro_damper', 'frame_servo_stabilizer')
  AND slot_type = 'FRAME';

UPDATE suit_part_definitions
SET spec_json = jsonb_set(spec_json, '{software_slot_count}', '1'::jsonb, TRUE),
    updated_at = NOW()
WHERE part_id IN ('core_standard_mk1', 'core_mhd_plasma', 'core_sealed_prototype')
  AND slot_type = 'CORE';

UPDATE suit_part_definitions
SET spec_json = jsonb_set(spec_json, '{software_slot_count}', '2'::jsonb, TRUE),
    updated_at = NOW()
WHERE part_id IN ('core_cryo_endothermic', 'core_nano_mk61')
  AND slot_type = 'CORE';

ALTER TABLE suit_part_definitions
    DROP CONSTRAINT IF EXISTS chk_suit_part_defs_variable_slot_bounds;

ALTER TABLE suit_part_definitions
    ADD CONSTRAINT chk_suit_part_defs_variable_slot_bounds CHECK (
        (NOT (spec_json ? 'tactical_slot_count')
            OR jsonb_typeof(spec_json->'tactical_slot_count') = 'null'
            OR (jsonb_typeof(spec_json->'tactical_slot_count') = 'number'
                AND (spec_json->>'tactical_slot_count')::int BETWEEN 0 AND 6))
        AND (NOT (spec_json ? 'software_slot_count')
            OR jsonb_typeof(spec_json->'software_slot_count') = 'null'
            OR (jsonb_typeof(spec_json->'software_slot_count') = 'number'
                AND (spec_json->>'software_slot_count')::int BETWEEN 0 AND 4))
    );
