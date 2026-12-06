-- Rollback V5 (exosuit): Drop suit_loadout_blueprints and restore V3 variable slot bounds CHECK

DROP INDEX IF EXISTS idx_suit_loadout_blueprints_owner_updated;
DROP TABLE IF EXISTS suit_loadout_blueprints;

-- Strip V5 keys and restore V2 seed software_slot_count / clamp custom rows so V3 CHECK succeeds
UPDATE suit_part_definitions
SET spec_json = spec_json - 'active_slot_count' - 'weapon_hardpoint_count' - 'weapon_hardpoint_modifier';

UPDATE suit_part_definitions
SET spec_json = jsonb_set(spec_json, '{software_slot_count}', '1'::jsonb, true)
WHERE part_id IN ('core_standard_mk1', 'core_mhd_plasma', 'core_sealed_prototype');

UPDATE suit_part_definitions
SET spec_json = jsonb_set(spec_json, '{software_slot_count}', '2'::jsonb, true)
WHERE part_id IN ('core_cryo_endothermic', 'core_nano_mk61');

UPDATE suit_part_definitions
SET spec_json = jsonb_set(spec_json, '{software_slot_count}', '4'::jsonb, true)
WHERE (spec_json ? 'software_slot_count')
  AND jsonb_typeof(spec_json->'software_slot_count') = 'number'
  AND (spec_json->>'software_slot_count')::int > 4;

UPDATE suit_part_definitions
SET spec_json = jsonb_set(spec_json, '{tactical_slot_count}', '6'::jsonb, true)
WHERE (spec_json ? 'tactical_slot_count')
  AND jsonb_typeof(spec_json->'tactical_slot_count') = 'number'
  AND (spec_json->>'tactical_slot_count')::int > 6;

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
