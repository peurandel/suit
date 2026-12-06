-- V5 (exosuit): GUI v2 & Armory Loadout Redesign (ADR-022)
-- 1. Expand suit_part_definitions variable slot & weapon hardpoint CHECK constraints
--    (active_slot_count 1..8, tactical_slot_count 0..8, software_slot_count 0..27,
--     weapon_hardpoint_count 0..8, weapon_hardpoint_modifier -8..8).
-- 2. Seed differentiated capacities onto default CORE / FRAME / ARMOR definitions.
-- 3. Create player-owned suit_loadout_blueprints table (max 18 per account enforced in TX).

ALTER TABLE suit_part_definitions
    DROP CONSTRAINT IF EXISTS chk_suit_part_defs_variable_slot_bounds;

ALTER TABLE suit_part_definitions
    ADD CONSTRAINT chk_suit_part_defs_variable_slot_bounds CHECK (
        (NOT (spec_json ? 'tactical_slot_count')
            OR jsonb_typeof(spec_json->'tactical_slot_count') = 'null'
            OR (jsonb_typeof(spec_json->'tactical_slot_count') = 'number'
                AND (spec_json->>'tactical_slot_count')::int BETWEEN 0 AND 8))
        AND (NOT (spec_json ? 'active_slot_count')
            OR jsonb_typeof(spec_json->'active_slot_count') = 'null'
            OR (jsonb_typeof(spec_json->'active_slot_count') = 'number'
                AND (spec_json->>'active_slot_count')::int BETWEEN 1 AND 8))
        AND (NOT (spec_json ? 'software_slot_count')
            OR jsonb_typeof(spec_json->'software_slot_count') = 'null'
            OR (jsonb_typeof(spec_json->'software_slot_count') = 'number'
                AND (spec_json->>'software_slot_count')::int BETWEEN 0 AND 27))
        AND (NOT (spec_json ? 'weapon_hardpoint_count')
            OR jsonb_typeof(spec_json->'weapon_hardpoint_count') = 'null'
            OR (jsonb_typeof(spec_json->'weapon_hardpoint_count') = 'number'
                AND (spec_json->>'weapon_hardpoint_count')::int BETWEEN 0 AND 8))
        AND (NOT (spec_json ? 'weapon_hardpoint_modifier')
            OR jsonb_typeof(spec_json->'weapon_hardpoint_modifier') = 'null'
            OR (jsonb_typeof(spec_json->'weapon_hardpoint_modifier') = 'number'
                AND (spec_json->>'weapon_hardpoint_modifier')::int BETWEEN -8 AND 8))
    );

-- Seed differentiated capacities on default COREs (active 3..5, software 2..6)
UPDATE suit_part_definitions
SET spec_json = spec_json || '{"active_slot_count": 3, "software_slot_count": 3}'::jsonb
WHERE part_id = 'core_standard_mk1';

UPDATE suit_part_definitions
SET spec_json = spec_json || '{"active_slot_count": 4, "software_slot_count": 2}'::jsonb
WHERE part_id = 'core_mhd_plasma';

UPDATE suit_part_definitions
SET spec_json = spec_json || '{"active_slot_count": 5, "software_slot_count": 6}'::jsonb
WHERE part_id = 'core_cryo_endothermic';

UPDATE suit_part_definitions
SET spec_json = spec_json || '{"active_slot_count": 4, "software_slot_count": 6}'::jsonb
WHERE part_id = 'core_nano_mk61';

UPDATE suit_part_definitions
SET spec_json = spec_json || '{"active_slot_count": 4, "software_slot_count": 4}'::jsonb
WHERE part_id = 'core_sealed_prototype';

-- Seed weapon hardpoint capacities on default FRAMEs (1..2)
UPDATE suit_part_definitions
SET spec_json = spec_json || '{"weapon_hardpoint_count": 1}'::jsonb
WHERE part_id = 'frame_standard';

UPDATE suit_part_definitions
SET spec_json = spec_json || '{"weapon_hardpoint_count": 2}'::jsonb
WHERE part_id IN ('frame_gyro_damper', 'frame_servo_stabilizer');

-- Seed weapon hardpoint modifiers on default ARMORs (0..+1)
UPDATE suit_part_definitions
SET spec_json = spec_json || '{"weapon_hardpoint_modifier": 1}'::jsonb
WHERE part_id = 'armor_spaced_hull';

UPDATE suit_part_definitions
SET spec_json = spec_json || '{"weapon_hardpoint_modifier": 0}'::jsonb
WHERE part_id IN ('armor_era_cassette', 'armor_stf_nanomesh');

-- Player-owned personal Armory loadout blueprints (INV-PART-CONSERVATION: stores part IDs only, never spawns items)
CREATE TABLE IF NOT EXISTS suit_loadout_blueprints (
    blueprint_uuid UUID PRIMARY KEY,
    owner_uuid UUID NOT NULL REFERENCES users(uuid) ON DELETE CASCADE,
    name VARCHAR(32) NOT NULL,
    payload_json JSONB NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT chk_suit_loadout_blueprints_name_non_blank CHECK (length(btrim(name)) BETWEEN 1 AND 32),
    CONSTRAINT chk_suit_loadout_blueprints_payload_object CHECK (jsonb_typeof(payload_json) = 'object')
);

CREATE INDEX IF NOT EXISTS idx_suit_loadout_blueprints_owner_updated
    ON suit_loadout_blueprints (owner_uuid, updated_at DESC, blueprint_uuid ASC);
