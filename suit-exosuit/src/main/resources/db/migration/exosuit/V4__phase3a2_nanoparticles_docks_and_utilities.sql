-- suit-exosuit V4: Phase 3A-2 docked armor stand persistence and ADR-012 non-combat utility parts.

CREATE TABLE IF NOT EXISTS suit_docked_stands (
    dock_id UUID PRIMARY KEY,
    suit_uuid UUID NOT NULL REFERENCES suits(suit_uuid) ON DELETE RESTRICT,
    owner_uuid UUID NOT NULL REFERENCES users(uuid),
    dimension_id VARCHAR(128) NOT NULL,
    pos_x DOUBLE PRECISION NOT NULL,
    pos_y DOUBLE PRECISION NOT NULL,
    pos_z DOUBLE PRECISION NOT NULL,
    encryption_uuid UUID NULL,
    carrier_nbt_json TEXT NOT NULL,
    status VARCHAR(16) NOT NULL DEFAULT 'DOCKED',
    claimed_by_uuid UUID NULL REFERENCES users(uuid),
    docked_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    resolved_at TIMESTAMPTZ NULL,
    CONSTRAINT chk_suit_docked_stands_status_valid CHECK (
        status IN ('DOCKED', 'RECLAIMED', 'CAPTURED')
    ),
    CONSTRAINT chk_suit_docked_stands_lifecycle CHECK (
        (status = 'DOCKED' AND claimed_by_uuid IS NULL AND resolved_at IS NULL)
        OR (status IN ('RECLAIMED', 'CAPTURED') AND claimed_by_uuid IS NOT NULL AND resolved_at IS NOT NULL)
    ),
    CONSTRAINT chk_suit_docked_stands_payload_nonempty CHECK (length(carrier_nbt_json) > 0)
);

-- At most one active DOCKED stand per suit_uuid while allowing dock -> reclaim -> dock again.
CREATE UNIQUE INDEX IF NOT EXISTS uq_suit_docked_stands_active_suit
    ON suit_docked_stands (suit_uuid)
    WHERE status = 'DOCKED';

CREATE INDEX IF NOT EXISTS idx_suit_docked_stands_dim_status
    ON suit_docked_stands (dimension_id, status);

CREATE INDEX IF NOT EXISTS idx_suit_docked_stands_owner_status
    ON suit_docked_stands (owner_uuid, status, docked_at DESC);

-- Seed ADR-012 / REQ-3A2-006 non-combat utility parts (mining, construction, engineering).
INSERT INTO suit_part_definitions (
    part_id, revision, slot_type, display_name, summary, behavior_key, detach_policy, spec_json, active
) VALUES
    (
        'muzzle_mining_laser',
        1,
        'MUZZLE',
        '광산 채굴 레이저 (Mining Laser)',
        '비전투 광석·암반 절단용 집속 레이저 (구역 보호 경계 준수, PvP 피해 0)',
        'UTILITY_MINING_LASER',
        'RECOVERABLE',
        '{
          "cost_coins": 6500,
          "projection_item_id": "minecraft:golden_pickaxe",
          "weapon_range": 16.0,
          "weapon_damage": 0.0,
          "weapon_fuel_cost": 15,
          "weapon_heat_gain": 6.0,
          "weapon_cooldown_ms": 250,
          "weapon_offensive": false
        }'::jsonb,
        TRUE
    ),
    (
        'tac_ore_scanner',
        1,
        'TACTICAL',
        '지질 광맥 스캐너 (Ore Scanner)',
        '반경 내 희귀 광맥 분포를 탐지하는 비전투 지질 스캐너',
        'UTILITY_ORE_SCANNER',
        'RECOVERABLE',
        '{
          "cost_coins": 5500,
          "projection_item_id": "minecraft:compass",
          "effect_radius": 16.0,
          "weapon_fuel_cost": 25,
          "weapon_heat_gain": 8.0,
          "weapon_cooldown_ms": 5000,
          "weapon_offensive": false
        }'::jsonb,
        TRUE
    ),
    (
        'tac_precision_hover',
        1,
        'TACTICAL',
        '정밀 호버 안정기 (Precision Hover)',
        '고소 건축·정비 작업 시 수직 드리프트를 억제하는 정밀 자세 유지 모듈',
        'UTILITY_PRECISION_HOVER',
        'RECOVERABLE',
        '{
          "cost_coins": 6000,
          "projection_item_id": "minecraft:feather",
          "effect_duration_ticks": 200,
          "effect_amplifier": 1,
          "weapon_fuel_cost": 20,
          "weapon_heat_gain": 5.0,
          "weapon_cooldown_ms": 4000,
          "weapon_offensive": false
        }'::jsonb,
        TRUE
    ),
    (
        'tac_repair_beam',
        1,
        'TACTICAL',
        '공병 수리 빔 (Repair Beam)',
        '자신 또는 아군 외골격 갑옷 내구도를 현장에서 복구하는 비전투 공병 빔',
        'UTILITY_REPAIR_BEAM',
        'RECOVERABLE',
        '{
          "cost_coins": 7000,
          "projection_item_id": "minecraft:blaze_rod",
          "weapon_range": 10.0,
          "effect_amplifier": 15,
          "weapon_fuel_cost": 30,
          "weapon_heat_gain": 10.0,
          "weapon_cooldown_ms": 3000,
          "weapon_offensive": false
        }'::jsonb,
        TRUE
    )
ON CONFLICT (part_id) DO NOTHING;
