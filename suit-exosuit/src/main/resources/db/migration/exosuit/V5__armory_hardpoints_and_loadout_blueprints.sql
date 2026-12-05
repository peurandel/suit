-- suit-exosuit V5: Frame-owned variable MUZZLE hardpoint capacities, per-core expanded SOFTWARE capacities,
-- and player/official DB loadout blueprint library (`suit_loadout_blueprints`, SBP2 share codes).

-- 0. Expand variable slot CHECK constraint to align with SuitSlotLimits (muzzle 0..8, tactical 0..8, software 0..36).
ALTER TABLE suit_part_definitions
    DROP CONSTRAINT IF EXISTS chk_suit_part_defs_variable_slot_bounds;

ALTER TABLE suit_part_definitions
    ADD CONSTRAINT chk_suit_part_defs_variable_slot_bounds CHECK (
        (NOT (spec_json ? 'muzzle_slot_count')
            OR jsonb_typeof(spec_json->'muzzle_slot_count') = 'null'
            OR (jsonb_typeof(spec_json->'muzzle_slot_count') = 'number'
                AND (spec_json->>'muzzle_slot_count')::int BETWEEN 0 AND 8))
        AND (NOT (spec_json ? 'tactical_slot_count')
            OR jsonb_typeof(spec_json->'tactical_slot_count') = 'null'
            OR (jsonb_typeof(spec_json->'tactical_slot_count') = 'number'
                AND (spec_json->>'tactical_slot_count')::int BETWEEN 0 AND 8))
        AND (NOT (spec_json ? 'software_slot_count')
            OR jsonb_typeof(spec_json->'software_slot_count') = 'null'
            OR (jsonb_typeof(spec_json->'software_slot_count') = 'number'
                AND (spec_json->>'software_slot_count')::int BETWEEN 0 AND 36))
    );

-- 1. Seed frame-owned MUZZLE hardpoint limits (0..8, optional) on default FRAME definitions.
UPDATE suit_part_definitions
SET spec_json = jsonb_set(spec_json, '{muzzle_slot_count}', '1'::jsonb, TRUE),
    updated_at = NOW()
WHERE part_id = 'frame_standard' AND slot_type = 'FRAME' AND NOT (spec_json ? 'muzzle_slot_count');

UPDATE suit_part_definitions
SET spec_json = jsonb_set(spec_json, '{muzzle_slot_count}', '2'::jsonb, TRUE),
    updated_at = NOW()
WHERE part_id IN ('frame_gyro_damper', 'frame_servo_stabilizer')
  AND slot_type = 'FRAME'
  AND NOT (spec_json ? 'muzzle_slot_count');

-- 2. Differentiate per-core SOFTWARE chip capacities for the paginated Software sub-view (up to 36).
UPDATE suit_part_definitions
SET spec_json = jsonb_set(spec_json, '{software_slot_count}', '4'::jsonb, TRUE),
    updated_at = NOW()
WHERE part_id = 'core_standard_mk1' AND slot_type = 'CORE';

UPDATE suit_part_definitions
SET spec_json = jsonb_set(spec_json, '{software_slot_count}', '6'::jsonb, TRUE),
    updated_at = NOW()
WHERE part_id = 'core_mhd_plasma' AND slot_type = 'CORE';

UPDATE suit_part_definitions
SET spec_json = jsonb_set(spec_json, '{software_slot_count}', '8'::jsonb, TRUE),
    updated_at = NOW()
WHERE part_id = 'core_cryo_endothermic' AND slot_type = 'CORE';

UPDATE suit_part_definitions
SET spec_json = jsonb_set(spec_json, '{software_slot_count}', '10'::jsonb, TRUE),
    updated_at = NOW()
WHERE part_id = 'core_sealed_prototype' AND slot_type = 'CORE';

UPDATE suit_part_definitions
SET spec_json = jsonb_set(spec_json, '{software_slot_count}', '12'::jsonb, TRUE),
    updated_at = NOW()
WHERE part_id = 'core_nano_mk61' AND slot_type = 'CORE';

-- 3. Player & official shareable Armory Loadout Blueprints (recipe-only, never mints free parts).
CREATE TABLE IF NOT EXISTS suit_loadout_blueprints (
    blueprint_id UUID PRIMARY KEY,
    owner_uuid UUID NULL REFERENCES users(uuid),
    name VARCHAR(64) NOT NULL,
    description VARCHAR(200) NOT NULL DEFAULT '',
    is_public BOOLEAN NOT NULL DEFAULT FALSE,
    is_official BOOLEAN NOT NULL DEFAULT FALSE,
    recipe_json JSONB NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT chk_loadout_bp_name_nonblank CHECK (length(btrim(name)) > 0),
    CONSTRAINT chk_loadout_bp_official_owner CHECK (
        (is_official = TRUE AND owner_uuid IS NULL AND is_public = TRUE)
        OR (is_official = FALSE AND owner_uuid IS NOT NULL)
    )
);

CREATE INDEX IF NOT EXISTS idx_suit_loadout_blueprints_owner
    ON suit_loadout_blueprints (owner_uuid, updated_at DESC)
    WHERE owner_uuid IS NOT NULL;

CREATE INDEX IF NOT EXISTS idx_suit_loadout_blueprints_public
    ON suit_loadout_blueprints (is_official DESC, updated_at DESC)
    WHERE is_public = TRUE;

INSERT INTO suit_loadout_blueprints (
    blueprint_id, owner_uuid, name, description, is_public, is_official, recipe_json
) VALUES
    (
        '00000000-0000-4000-8000-000000000001'::uuid,
        NULL,
        '기동형 인터셉터 슈트',
        'STF 나노메쉬 + TVC 가변 노즐 + ETC 레일 포구 + 위상 점멸',
        TRUE,
        TRUE,
        '{
          "core_part_id": "core_standard_mk1",
          "armor_part_id": "armor_stf_nanomesh",
          "propulsion_part_id": "prop_tvc_vector",
          "frame_part_id": "frame_servo_stabilizer",
          "hotbar_slots": {
            "0": "muzzle_etc_rail",
            "1": "tactical_phase_blink",
            "2": "tactical_thermal_feedback"
          },
          "software_part_ids": ["software_ballistic_copilot"]
        }'::jsonb
    ),
    (
        '00000000-0000-4000-8000-000000000002'::uuid,
        NULL,
        '중장갑 돌격 슈트',
        '공간 장갑(Scale 1.35) + MHD 플라즈마 코어 + 자이로 댐퍼 + 로터리 포구',
        TRUE,
        TRUE,
        '{
          "core_part_id": "core_mhd_plasma",
          "armor_part_id": "armor_spaced_hull",
          "propulsion_part_id": "prop_reaper_impulse",
          "frame_part_id": "frame_gyro_damper",
          "hotbar_slots": {
            "0": "muzzle_rotary_venturi",
            "1": "tactical_nano_coating",
            "2": "tactical_corrosive_shell"
          },
          "software_part_ids": ["software_thermal_governor"]
        }'::jsonb
    ),
    (
        '00000000-0000-4000-8000-000000000003'::uuid,
        NULL,
        '공병·지원형 슈트',
        '크라이오 저발열 코어 + ERA 반응장갑 + 나노 용해 스트림 + 응급 코팅',
        TRUE,
        TRUE,
        '{
          "core_part_id": "core_cryo_endothermic",
          "armor_part_id": "armor_era_cassette",
          "propulsion_part_id": "prop_reaper_impulse",
          "frame_part_id": "frame_standard",
          "hotbar_slots": {
            "0": "muzzle_nano_corrosive",
            "1": "tactical_nano_coating",
            "2": "tactical_corrosive_shell"
          },
          "software_part_ids": ["software_thermal_governor"]
        }'::jsonb
    )
ON CONFLICT (blueprint_id) DO NOTHING;
