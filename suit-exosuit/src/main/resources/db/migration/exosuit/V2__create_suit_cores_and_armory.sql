-- V5: Data-driven part/core registry, tradable physical core ledger, armory snapshots,
-- mutability/tuning/sealing, and dynamic armory/death parameters (Phase 3A-1 Redesign, ADR-011).
-- Enforces 1-core -> at-most-1-suit invariant (INV-CORE-ONCE) via suit_cores status CHECK
-- and partial unique index on suits.core_uuid while allowing free physical core trading.

CREATE TABLE IF NOT EXISTS suit_part_definitions (
    part_id VARCHAR(64) PRIMARY KEY,
    revision INTEGER NOT NULL DEFAULT 1,
    slot_type VARCHAR(24) NOT NULL,
    display_name TEXT NOT NULL,
    summary TEXT NOT NULL DEFAULT '',
    behavior_key VARCHAR(64) NULL,
    detach_policy VARCHAR(24) NOT NULL DEFAULT 'RECOVERABLE',
    spec_json JSONB NOT NULL,
    active BOOLEAN NOT NULL DEFAULT TRUE,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT chk_suit_part_defs_revision_positive CHECK (revision >= 1),
    CONSTRAINT chk_suit_part_defs_slot_valid CHECK (
        slot_type IN ('CORE', 'ARMOR', 'PROPULSION', 'FRAME', 'MUZZLE', 'TACTICAL', 'SOFTWARE')
    ),
    CONSTRAINT chk_suit_part_defs_detach_valid CHECK (
        detach_policy IN ('RECOVERABLE', 'DESTROY_ON_REMOVE')
    )
);

CREATE INDEX IF NOT EXISTS idx_suit_part_defs_slot_active
    ON suit_part_definitions (slot_type, active, part_id);

CREATE TABLE IF NOT EXISTS suit_cores (
    core_uuid UUID PRIMARY KEY,
    core_part_id VARCHAR(64) NOT NULL,
    core_part_revision INTEGER NOT NULL DEFAULT 1,
    minted_by_uuid UUID NOT NULL REFERENCES users(uuid),
    baked_core_spec_json JSONB NOT NULL,
    status VARCHAR(16) NOT NULL DEFAULT 'AVAILABLE',
    assembled_suit_uuid UUID NULL REFERENCES suits(suit_uuid),
    purchase_price BIGINT NOT NULL DEFAULT 0,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    assembled_at TIMESTAMPTZ NULL,
    CONSTRAINT chk_suit_cores_revision_positive CHECK (core_part_revision >= 1),
    CONSTRAINT chk_suit_cores_status_valid CHECK (status IN ('AVAILABLE', 'ASSEMBLED', 'DESTROYED')),
    CONSTRAINT chk_suit_cores_price_non_negative CHECK (purchase_price >= 0),
    CONSTRAINT chk_suit_cores_lifecycle_consistency CHECK (
        (status = 'AVAILABLE' AND assembled_suit_uuid IS NULL AND assembled_at IS NULL)
        OR (status = 'ASSEMBLED' AND assembled_suit_uuid IS NOT NULL AND assembled_at IS NOT NULL)
        OR (status = 'DESTROYED')
    )
);

CREATE INDEX IF NOT EXISTS idx_suit_cores_minted_status
    ON suit_cores (minted_by_uuid, status, created_at DESC);

ALTER TABLE suits
    ADD COLUMN IF NOT EXISTS core_uuid UUID NULL REFERENCES suit_cores(core_uuid);

ALTER TABLE suits
    ADD COLUMN IF NOT EXISTS deployment_mode VARCHAR(32) NOT NULL DEFAULT 'DIRECT_CHEST';

ALTER TABLE suits
    ADD COLUMN IF NOT EXISTS sealed BOOLEAN NOT NULL DEFAULT FALSE;

ALTER TABLE suits
    ADD COLUMN IF NOT EXISTS tuning_count INTEGER NOT NULL DEFAULT 0;

ALTER TABLE suits
    ADD COLUMN IF NOT EXISTS baked_spec_json JSONB NULL;

ALTER TABLE suits
    ADD COLUMN IF NOT EXISTS loadout_json JSONB NULL;

ALTER TABLE suits
    ADD COLUMN IF NOT EXISTS armor_snapshot_json JSONB NULL;

ALTER TABLE suits
    DROP CONSTRAINT IF EXISTS chk_suits_tuning_count_non_negative;

ALTER TABLE suits
    ADD CONSTRAINT chk_suits_tuning_count_non_negative CHECK (tuning_count >= 0);

ALTER TABLE suits
    DROP CONSTRAINT IF EXISTS chk_suits_deployment_mode_valid;

ALTER TABLE suits
    ADD CONSTRAINT chk_suits_deployment_mode_valid CHECK (
        deployment_mode IN ('DIRECT_CHEST', 'ARMORY_GANTRY', 'ARMOR_STAND_DOCK', 'REMOTE_PARTS_SUMMON', 'NANO_DEPLOY')
    );

CREATE UNIQUE INDEX IF NOT EXISTS uq_suits_core_uuid
    ON suits (core_uuid)
    WHERE core_uuid IS NOT NULL;

ALTER TABLE suit_events
    DROP CONSTRAINT IF EXISTS chk_suit_events_type_valid;

ALTER TABLE suit_events
    ADD CONSTRAINT chk_suit_events_type_valid CHECK (
        event_type IN ('MINTED', 'PURCHASED', 'ASSEMBLED', 'TUNED', 'SEALED', 'DELIVERED', 'REFUELED', 'DESTROYED')
    );

-- Seed V5 dynamic system parameters
INSERT INTO system_parameters (param_key, category, access_tier, value_type, param_value, min_value, max_value, description)
VALUES
    ('suit.armory.default_tuning_fee_coins', 'armory', 'COUNCIL', 'LONG', '500', '0', '1000000', 'Default armory re-tuning fee in coins when core does not override tuning_fee_coins'),
    ('suit.armory.require_zone', 'armory', 'COUNCIL', 'BOOLEAN', 'false', NULL, NULL, 'Whether armory stations require safezone/authorized zone placement to operate'),
    ('suit.death.part_drop_rate', 'armory', 'COUNCIL', 'DOUBLE', '1.0', '0.0', '1.0', 'Drop probability (0.0-1.0) for RECOVERABLE functional parts on confirmed pilot death')
ON CONFLICT (param_key) DO NOTHING;

-- Seed default data-driven core, armor, propulsion, frame, muzzle, tactical, and software definitions
INSERT INTO suit_part_definitions (part_id, revision, slot_type, display_name, summary, behavior_key, detach_policy, spec_json)
VALUES
    -- CORES
    (
        'core_standard_mk1', 1, 'CORE', '표준 Mk.1 동력 코어',
        '균형 잡힌 출력과 발열 특성을 지닌 범용 코어 (가변 전술 2 / 소프트웨어 1)',
        NULL, 'RECOVERABLE',
        '{
          "cost_coins": 5000,
          "projection_item_id": "minecraft:heart_of_the_sea",
          "deployment_mode": "DIRECT_CHEST",
          "mutability_policy": "MUTABLE_AT_ARMORY",
          "armor_constraint": {"mode": "ANY"},
          "tactical_slot_count": 2,
          "software_slot_count": 1,
          "uses_nanoparticles": false,
          "tuning_fee_coins": 500
        }'::jsonb
    ),
    (
        'core_mhd_plasma', 1, 'CORE', 'MHD 펄스 플라즈마 코어',
        '고출력(+400 연료, 추력 +20%) 대신 발열 누적 +45%, 중장갑(다이아/네더라이트) 전용',
        NULL, 'RECOVERABLE',
        '{
          "cost_coins": 9500,
          "projection_item_id": "minecraft:nether_star",
          "fuel_delta": 400,
          "heat_capacity_delta": 20.0,
          "heat_gain_multiplier": 1.45,
          "thrust_multiplier": 1.20,
          "deployment_mode": "ARMORY_GANTRY",
          "mutability_policy": "MUTABLE_AT_ARMORY",
          "armor_constraint": {"mode": "MATERIAL_WHITELIST", "allowed_materials": ["diamond", "netherite"]},
          "tactical_slot_count": 2,
          "software_slot_count": 1,
          "uses_nanoparticles": false,
          "tuning_fee_coins": 800
        }'::jsonb
    ),
    (
        'core_cryo_endothermic', 1, 'CORE', '극저온 흡열 크라이오 코어',
        '발열 누적 -65% 억제 및 냉각 +40%, 아머스탠드 도킹형(전술 3 / 소프트웨어 2)',
        NULL, 'RECOVERABLE',
        '{
          "cost_coins": 8500,
          "projection_item_id": "minecraft:blue_ice",
          "fuel_delta": -100,
          "cooling_per_sec_multiplier": 1.40,
          "heat_gain_multiplier": 0.35,
          "fuel_cost_multiplier": 1.20,
          "deployment_mode": "ARMOR_STAND_DOCK",
          "mutability_policy": "MUTABLE_AT_ARMORY",
          "armor_constraint": {"mode": "ANY"},
          "tactical_slot_count": 3,
          "software_slot_count": 2,
          "uses_nanoparticles": false,
          "tuning_fee_coins": 700
        }'::jsonb
    ),
    (
        'core_nano_mk61', 1, 'CORE', '나노 매트릭스 Mk.61 코어',
        '나노입자 전개 대응 고집적 코어 (가변 전술 2 / 소프트웨어 2, 경량 기동)',
        NULL, 'RECOVERABLE',
        '{
          "cost_coins": 12000,
          "projection_item_id": "minecraft:amethyst_cluster",
          "fuel_delta": 200,
          "thrust_multiplier": 1.10,
          "deployment_mode": "NANO_DEPLOY",
          "mutability_policy": "MUTABLE_AT_ARMORY",
          "armor_constraint": {"mode": "ANY"},
          "tactical_slot_count": 2,
          "software_slot_count": 2,
          "uses_nanoparticles": true,
          "tuning_fee_coins": 1000
        }'::jsonb
    ),
    (
        'core_sealed_prototype', 1, 'CORE', '봉인형 프로토타입 코어 (Mk.42)',
        '출하 즉시 영구 봉인(SEALED)되는 원격 파츠 호출 고출력 프로토타입 코어',
        NULL, 'RECOVERABLE',
        '{
          "cost_coins": 11000,
          "projection_item_id": "minecraft:heavy_core",
          "fuel_delta": 300,
          "thrust_multiplier": 1.15,
          "cooling_per_sec_multiplier": 1.15,
          "deployment_mode": "REMOTE_PARTS_SUMMON",
          "mutability_policy": "SEALED_ON_SHIP",
          "armor_constraint": {"mode": "ANY"},
          "tactical_slot_count": 2,
          "software_slot_count": 1,
          "uses_nanoparticles": false,
          "tuning_fee_coins": 0
        }'::jsonb
    ),

    -- ARMOR MODULES
    (
        'armor_spaced_hull', 1, 'ARMOR', '중공형 다층 복합 공간 장갑',
        '실탄 -45% / 폭발 -60% 경감, 대신 체적(Scale) 1.35배 및 추력 -20%',
        NULL, 'RECOVERABLE',
        '{
          "cost_coins": 3500,
          "projection_item_id": "minecraft:netherite_chestplate",
          "thrust_multiplier": 0.80,
          "vertical_lift_multiplier": 0.85,
          "fuel_cost_multiplier": 1.20,
          "scale_modifier": 1.35,
          "ballistic_mitigation": 0.45,
          "explosion_mitigation": 0.60
        }'::jsonb
    ),
    (
        'armor_era_cassette', 1, 'ARMOR', '방향성 폭발 반응장갑 (ERA)',
        '폭발 -45% / 실탄 -25% 방호, 질량 증가로 연료 소모 +10% (탈착 시 소각)',
        NULL, 'DESTROY_ON_REMOVE',
        '{
          "cost_coins": 3000,
          "projection_item_id": "minecraft:diamond_chestplate",
          "fuel_cost_multiplier": 1.10,
          "scale_modifier": 1.08,
          "ballistic_mitigation": 0.25,
          "explosion_mitigation": 0.45
        }'::jsonb
    ),
    (
        'armor_stf_nanomesh', 1, 'ARMOR', '전단농화 유체(STF) 나노메쉬',
        '체적 페널티 0(Scale 1.0), 고속탄 -35% 방호 및 경량 기동(+5% 추력)',
        NULL, 'RECOVERABLE',
        '{
          "cost_coins": 3200,
          "projection_item_id": "minecraft:chainmail_chestplate",
          "thrust_multiplier": 1.05,
          "scale_modifier": 1.0,
          "ballistic_mitigation": 0.35,
          "explosion_mitigation": 0.10
        }'::jsonb
    ),

    -- PROPULSION
    (
        'prop_reaper_impulse', 1, 'PROPULSION', '사신식 로켓 도약 추진기',
        '2스택 Impulse 도약(alpha=0.3, beta=0.5), 범용 안정성',
        NULL, 'RECOVERABLE',
        '{
          "cost_coins": 2500,
          "projection_item_id": "minecraft:firework_rocket",
          "alpha_override": 0.3,
          "beta_override": 0.5,
          "max_charges_override": 2
        }'::jsonb
    ),
    (
        'prop_tvc_vector', 1, 'PROPULSION', '3차원 추력편향 가변 노즐 (TVC)',
        '3스택 고기동 도약(+15% 추력), 선회 연료 소모 +35%',
        NULL, 'RECOVERABLE',
        '{
          "cost_coins": 4000,
          "projection_item_id": "minecraft:breeze_rod",
          "fuel_cost_multiplier": 1.35,
          "thrust_multiplier": 1.15,
          "vertical_lift_multiplier": 1.10,
          "alpha_override": 0.15,
          "beta_override": 0.35,
          "max_charges_override": 3
        }'::jsonb
    ),
    (
        'prop_pd_ramjet', 1, 'PROPULSION', '펄스 데토네이션 램제트',
        '저고도 폭발적 가속(+30% 추력), 외기 의존도 극대(alpha=0.8, beta=2.0)',
        NULL, 'RECOVERABLE',
        '{
          "cost_coins": 3800,
          "projection_item_id": "minecraft:blaze_rod",
          "thrust_multiplier": 1.30,
          "heat_gain_multiplier": 1.25,
          "alpha_override": 0.8,
          "beta_override": 2.0,
          "max_charges_override": 2
        }'::jsonb
    ),

    -- FRAME
    (
        'frame_standard', 1, 'FRAME', '표준 외골격 프레임',
        '균형 잡힌 관절 응답과 반동 20% 저감',
        NULL, 'RECOVERABLE',
        '{
          "cost_coins": 1500,
          "projection_item_id": "minecraft:piston",
          "recoil_reduction": 0.20
        }'::jsonb
    ),
    (
        'frame_gyro_damper', 1, 'FRAME', '카운터-토크 자이로 댐퍼 암',
        '사격 수직 반동 85% 상쇄, 관성 증가로 추력 -5%',
        NULL, 'RECOVERABLE',
        '{
          "cost_coins": 3000,
          "projection_item_id": "minecraft:sticky_piston",
          "thrust_multiplier": 0.95,
          "recoil_reduction": 0.85
        }'::jsonb
    ),
    (
        'frame_servo_stabilizer', 1, 'FRAME', '3축 서보 유압식 관성 분배기',
        '공중 사격 넉백 상쇄(반동 65% 저감) 및 수직 기동 +10%',
        NULL, 'RECOVERABLE',
        '{
          "cost_coins": 2800,
          "projection_item_id": "minecraft:observer",
          "vertical_lift_multiplier": 1.10,
          "recoil_reduction": 0.65
        }'::jsonb
    ),

    -- MUZZLES (behavior_key driven)
    (
        'muzzle_etc_rail', 1, 'MUZZLE', 'ETC 전열화학 차징 포구',
        '장거리 고속 관통탄(고피해, 높은 발열/연료 소모)',
        'RAYCAST_RAIL', 'RECOVERABLE',
        '{
          "cost_coins": 3500,
          "projection_item_id": "minecraft:crossbow",
          "heat_gain_multiplier": 1.10,
          "weapon_range": 48.0,
          "weapon_damage": 10.0,
          "weapon_fuel_cost": 25,
          "weapon_heat_gain": 22.0,
          "weapon_cooldown_ms": 1500
        }'::jsonb
    ),
    (
        'muzzle_rotary_venturi', 1, 'MUZZLE', '벤투리 다총열 로터리 포구',
        '짧은 쿨다운 속사 제압 포구(연속 사격 시 빠른 과열)',
        'RAYCAST_ROTARY', 'RECOVERABLE',
        '{
          "cost_coins": 3200,
          "projection_item_id": "minecraft:dispenser",
          "weapon_range": 28.0,
          "weapon_damage": 4.5,
          "weapon_fuel_cost": 8,
          "weapon_heat_gain": 7.0,
          "weapon_cooldown_ms": 250
        }'::jsonb
    ),
    (
        'muzzle_acoustic_cavitation', 1, 'MUZZLE', '공진 주파수 음향 집속 포구',
        '근중거리 공간 장갑 무시 음파 충격 및 추진체 교란',
        'ACOUSTIC_PULSE', 'RECOVERABLE',
        '{
          "cost_coins": 3400,
          "projection_item_id": "minecraft:echo_shard",
          "weapon_range": 15.0,
          "weapon_damage": 7.0,
          "weapon_fuel_cost": 18,
          "weapon_heat_gain": 15.0,
          "weapon_cooldown_ms": 1200
        }'::jsonb
    ),
    (
        'muzzle_nano_corrosive', 1, 'MUZZLE', '고압 나노 용해 스트림',
        '연속 명중 시 피해 증폭(1x -> 2x -> 3.5x) 중장갑 분쇄 빔',
        'NANO_CORROSIVE_BEAM', 'RECOVERABLE',
        '{
          "cost_coins": 3800,
          "projection_item_id": "minecraft:end_rod",
          "weapon_range": 24.0,
          "weapon_damage": 4.0,
          "weapon_fuel_cost": 15,
          "weapon_heat_gain": 14.0,
          "weapon_cooldown_ms": 600
        }'::jsonb
    ),

    -- TACTICALS (behavior_key driven)
    (
        'tactical_corrosive_shell', 1, 'TACTICAL', '표식형 장갑 부식탄',
        '착탄 반경 5블록 적에게 발광(Glowing) + 부식 표식 부여',
        'CORROSIVE_AOE', 'RECOVERABLE',
        '{
          "cost_coins": 2200,
          "projection_item_id": "minecraft:magma_cream",
          "weapon_range": 36.0,
          "weapon_damage": 4.0,
          "weapon_fuel_cost": 30,
          "weapon_heat_gain": 16.0,
          "weapon_cooldown_ms": 8000,
          "weapon_offensive": true,
          "effect_radius": 5.0
        }'::jsonb
    ),
    (
        'tactical_phase_blink', 1, 'TACTICAL', '위상 점멸기 (Phase Blink)',
        '시선 방향 최대 12블록 벽 비투과 순간이동',
        'PHASE_BLINK', 'RECOVERABLE',
        '{
          "cost_coins": 2800,
          "projection_item_id": "minecraft:ender_pearl",
          "weapon_range": 12.0,
          "weapon_fuel_cost": 35,
          "weapon_heat_gain": 18.0,
          "weapon_cooldown_ms": 6000,
          "weapon_offensive": false
        }'::jsonb
    ),
    (
        'tactical_nano_coating', 1, 'TACTICAL', '나노 응급 장갑 코팅',
        '10초간 피해를 흡수하는 일회성 나노 보호막(Absorption) 부여',
        'NANO_COATING', 'RECOVERABLE',
        '{
          "cost_coins": 2500,
          "projection_item_id": "minecraft:golden_apple",
          "weapon_fuel_cost": 25,
          "weapon_heat_gain": 8.0,
          "weapon_cooldown_ms": 12000,
          "weapon_offensive": false,
          "effect_duration_ticks": 200,
          "effect_amplifier": 2
        }'::jsonb
    ),
    (
        'tactical_thermal_feedback', 1, 'TACTICAL', '적 에너지 역폭발 (환류)',
        '대상 슈트의 누적 열량을 강제 증발시키고 고정 피해 부여',
        'THERMAL_FEEDBACK', 'RECOVERABLE',
        '{
          "cost_coins": 3000,
          "projection_item_id": "minecraft:blaze_powder",
          "weapon_range": 32.0,
          "weapon_damage": 5.0,
          "weapon_fuel_cost": 30,
          "weapon_heat_gain": 12.0,
          "weapon_cooldown_ms": 10000,
          "weapon_offensive": true
        }'::jsonb
    ),

    -- SOFTWARE / PASSIVE CHIPS
    (
        'software_thermal_governor', 1, 'SOFTWARE', '열역학 제어 펌웨어 v1',
        '패시브 냉각 +15%, 발열 누적 -10% 최적화 칩',
        'PASSIVE_COOLING', 'RECOVERABLE',
        '{
          "cost_coins": 2000,
          "projection_item_id": "minecraft:comparator",
          "cooling_per_sec_multiplier": 1.15,
          "heat_gain_multiplier": 0.90
        }'::jsonb
    ),
    (
        'software_ballistic_copilot', 1, 'SOFTWARE', '탄도 보정 코파일럿 칩',
        '반동 추가 -15% 저감 및 연료 효율 +5%',
        'PASSIVE_STABILIZER', 'RECOVERABLE',
        '{
          "cost_coins": 2200,
          "projection_item_id": "minecraft:repeater",
          "fuel_cost_multiplier": 0.95,
          "recoil_reduction": 0.15
        }'::jsonb
    )
ON CONFLICT (part_id) DO NOTHING;
