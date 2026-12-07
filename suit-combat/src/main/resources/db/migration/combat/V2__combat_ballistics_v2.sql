-- Suit Combat V2 (flyway_history_combat — ADR-023 SF Ballistics v2)
-- Adds shotgun pellets, underwater drag, 3-state angular armor penetration & ricochet,
-- HE/APHE detonation fuze flags, DoT, FeedType (incl. BELT_FED_DIRECT suit linked ammo),
-- 2-stage feed/cooldown reload, burst sub-tuning, bolt-action, charge-up, lazy heat, and weight.

ALTER TABLE combat_ammo_definitions
    ADD COLUMN IF NOT EXISTS pellet_count INT NOT NULL DEFAULT 1 CHECK (pellet_count >= 1 AND pellet_count <= 32),
    ADD COLUMN IF NOT EXISTS water_drag DOUBLE PRECISION NOT NULL DEFAULT 0.50 CHECK (water_drag >= 0.0 AND water_drag < 1.0),
    ADD COLUMN IF NOT EXISTS max_ricochets INT NOT NULL DEFAULT 1 CHECK (max_ricochets >= 0 AND max_ricochets <= 2),
    ADD COLUMN IF NOT EXISTS blunt_damage_ratio DOUBLE PRECISION NOT NULL DEFAULT 0.10 CHECK (blunt_damage_ratio >= 0.0 AND blunt_damage_ratio <= 1.0),
    ADD COLUMN IF NOT EXISTS explosion_radius DOUBLE PRECISION NOT NULL DEFAULT 0.0 CHECK (explosion_radius >= 0.0 AND explosion_radius <= 16.0),
    ADD COLUMN IF NOT EXISTS explosion_damage DOUBLE PRECISION NOT NULL DEFAULT 0.0 CHECK (explosion_damage >= 0.0),
    ADD COLUMN IF NOT EXISTS detonate_on_blunt BOOLEAN NOT NULL DEFAULT TRUE,
    ADD COLUMN IF NOT EXISTS detonate_on_ricochet BOOLEAN NOT NULL DEFAULT FALSE,
    ADD COLUMN IF NOT EXISTS dot_kind VARCHAR(24) NOT NULL DEFAULT 'NONE' CHECK (dot_kind IN ('NONE', 'IGNITE', 'CORROSIVE')),
    ADD COLUMN IF NOT EXISTS dot_duration_ms INT NOT NULL DEFAULT 0 CHECK (dot_duration_ms >= 0 AND dot_duration_ms <= 30000),
    ADD COLUMN IF NOT EXISTS dot_damage_per_sec DOUBLE PRECISION NOT NULL DEFAULT 0.0 CHECK (dot_damage_per_sec >= 0.0);

ALTER TABLE combat_weapon_definitions
    ADD COLUMN IF NOT EXISTS feed_type VARCHAR(24) NOT NULL DEFAULT 'MAGAZINE' CHECK (feed_type IN ('MAGAZINE', 'ROUND_BY_ROUND', 'BELT_FED_DIRECT')),
    ADD COLUMN IF NOT EXISTS compatible_ammo_keys TEXT NOT NULL DEFAULT '',
    ADD COLUMN IF NOT EXISTS velocity_inheritance DOUBLE PRECISION NOT NULL DEFAULT 0.15 CHECK (velocity_inheritance >= 0.0 AND velocity_inheritance <= 1.0),
    ADD COLUMN IF NOT EXISTS tactical_feed_ms INT NOT NULL DEFAULT 1200 CHECK (tactical_feed_ms >= 50 AND tactical_feed_ms <= 15000),
    ADD COLUMN IF NOT EXISTS empty_feed_ms INT NOT NULL DEFAULT 1700 CHECK (empty_feed_ms >= 50 AND empty_feed_ms <= 15000),
    ADD COLUMN IF NOT EXISTS per_round_feed_ms INT NOT NULL DEFAULT 420 CHECK (per_round_feed_ms >= 50 AND per_round_feed_ms <= 5000),
    ADD COLUMN IF NOT EXISTS burst_rpm INT NOT NULL DEFAULT 0 CHECK (burst_rpm >= 0 AND burst_rpm <= 2400),
    ADD COLUMN IF NOT EXISTS burst_interval_ms INT NOT NULL DEFAULT 200 CHECK (burst_interval_ms >= 0 AND burst_interval_ms <= 5000),
    ADD COLUMN IF NOT EXISTS burst_continuous_hold BOOLEAN NOT NULL DEFAULT FALSE,
    ADD COLUMN IF NOT EXISTS bolt_time_ms INT NOT NULL DEFAULT 0 CHECK (bolt_time_ms >= 0 AND bolt_time_ms <= 5000),
    ADD COLUMN IF NOT EXISTS unscope_on_bolt BOOLEAN NOT NULL DEFAULT FALSE,
    ADD COLUMN IF NOT EXISTS charge_time_ms INT NOT NULL DEFAULT 0 CHECK (charge_time_ms >= 0 AND charge_time_ms <= 5000),
    ADD COLUMN IF NOT EXISTS charge_max_damage_mult DOUBLE PRECISION NOT NULL DEFAULT 1.0 CHECK (charge_max_damage_mult >= 1.0),
    ADD COLUMN IF NOT EXISTS charge_max_velocity_mult DOUBLE PRECISION NOT NULL DEFAULT 1.0 CHECK (charge_max_velocity_mult >= 1.0),
    ADD COLUMN IF NOT EXISTS charge_max_pen_mult DOUBLE PRECISION NOT NULL DEFAULT 1.0 CHECK (charge_max_pen_mult >= 1.0),
    ADD COLUMN IF NOT EXISTS max_heat DOUBLE PRECISION NOT NULL DEFAULT 0.0 CHECK (max_heat >= 0.0),
    ADD COLUMN IF NOT EXISTS heat_per_shot DOUBLE PRECISION NOT NULL DEFAULT 0.0 CHECK (heat_per_shot >= 0.0),
    ADD COLUMN IF NOT EXISTS cool_per_sec DOUBLE PRECISION NOT NULL DEFAULT 0.0 CHECK (cool_per_sec >= 0.0),
    ADD COLUMN IF NOT EXISTS cool_in_inventory BOOLEAN NOT NULL DEFAULT TRUE,
    ADD COLUMN IF NOT EXISTS weight_kg DOUBLE PRECISION NOT NULL DEFAULT 3.0 CHECK (weight_kg >= 0.0 AND weight_kg <= 50.0),
    ADD COLUMN IF NOT EXISTS inaccuracy_json TEXT NOT NULL DEFAULT '{}',
    ADD COLUMN IF NOT EXISTS recoil_push_json TEXT NOT NULL DEFAULT '{}';

ALTER TABLE combat_attachment_definitions
    ADD COLUMN IF NOT EXISTS weight_kg DOUBLE PRECISION NOT NULL DEFAULT 0.0 CHECK (weight_kg >= -10.0 AND weight_kg <= 20.0),
    ADD COLUMN IF NOT EXISTS armor_pen_multiplier DOUBLE PRECISION NOT NULL DEFAULT 1.0 CHECK (armor_pen_multiplier > 0.0),
    ADD COLUMN IF NOT EXISTS heat_multiplier DOUBLE PRECISION NOT NULL DEFAULT 1.0 CHECK (heat_multiplier > 0.0);

-- Align existing V1 ammo seeds with V2 mechanics
UPDATE combat_ammo_definitions
SET pellet_count = 8, base_damage = 28.0, max_ricochets = 0
WHERE ammo_key = 'nano_dart_pod';

UPDATE combat_ammo_definitions
SET max_ricochets = 0
WHERE ammo_key = 'sonic_resonator';

UPDATE combat_ammo_definitions
SET explosion_radius = 4.0, explosion_damage = 28.0, detonate_on_blunt = TRUE, detonate_on_ricochet = TRUE, max_entity_pierce = 0
WHERE ammo_key = 'siege_charge_orbital';

-- Seed additional compatible SF ammo variants (EULA-compliant non-realistic energy/plasma)
INSERT INTO combat_ammo_definitions (
    ammo_key, display_name, shield_damage_kind, base_damage, muzzle_velocity_bpt, gravity_drop_bpt2, air_drag,
    armor_ignore, headshot_armor_ignore, headshot_multiplier, penetration_power, max_entity_pierce, hitscan,
    pellet_count, water_drag, max_ricochets, blunt_damage_ratio, explosion_radius, explosion_damage,
    detonate_on_blunt, detonate_on_ricochet, dot_kind, dot_duration_ms, dot_damage_per_sec
) VALUES
    ('pulse_cell_ap', 'Pulse Cell (Piercing)', 'BALLISTIC_LIGHT', 5.8, 4.8, 0.012, 0.006, 0.50, 0.65, 1.80, 0.95, 1, FALSE, 1, 0.45, 1, 0.10, 0.0, 0.0, TRUE, FALSE, 'NONE', 0, 0.0),
    ('pulse_cell_he', 'Pulse Cell (Explosive)', 'BALLISTIC_HEAVY', 4.5, 3.6, 0.020, 0.010, 0.15, 0.25, 1.00, 0.25, 0, FALSE, 1, 0.55, 1, 0.10, 2.2, 7.5, TRUE, FALSE, 'NONE', 0, 0.0),
    ('pulse_cell_inc', 'Pulse Cell (Thermal)', 'BALLISTIC_LIGHT', 5.6, 4.0, 0.016, 0.009, 0.20, 0.35, 1.65, 0.40, 0, FALSE, 1, 0.60, 0, 0.10, 0.0, 0.0, TRUE, FALSE, 'IGNITE', 2000, 1.5),
    ('exosuit_rotary_cell', 'Exosuit Rotary Link Cell', 'SUIT_WEAPON', 5.0, 5.2, 0.012, 0.007, 0.35, 0.50, 1.60, 0.65, 0, FALSE, 1, 0.45, 1, 0.10, 0.0, 0.0, TRUE, FALSE, 'NONE', 0, 0.0)
ON CONFLICT (ammo_key) DO NOTHING;

-- Align existing V1 weapon seeds with V2 state machine settings
UPDATE combat_weapon_definitions
SET compatible_ammo_keys = 'pulse_cell_std,pulse_cell_ap,pulse_cell_he,pulse_cell_inc',
    tactical_feed_ms = 1150, empty_feed_ms = 1650, burst_rpm = 900, burst_interval_ms = 220, weight_kg = 3.2
WHERE weapon_key = 'pulse_carbine_mk1';

UPDATE combat_weapon_definitions
SET feed_type = 'ROUND_BY_ROUND', compatible_ammo_keys = 'nano_dart_pod', per_round_feed_ms = 420, weight_kg = 3.8
WHERE weapon_key = 'nano_scatter_mk1';

UPDATE combat_weapon_definitions
SET compatible_ammo_keys = 'plasma_core_heavy', tactical_feed_ms = 1350, empty_feed_ms = 1900,
    max_heat = 100.0, heat_per_shot = 6.5, cool_per_sec = 20.0, weight_kg = 4.5
WHERE weapon_key = 'plasma_repeater_mk1';

UPDATE combat_weapon_definitions
SET compatible_ammo_keys = 'rail_slug_piercing', tactical_feed_ms = 1500, empty_feed_ms = 2200,
    bolt_time_ms = 550, unscope_on_bolt = TRUE,
    charge_time_ms = 600, charge_max_damage_mult = 1.6, charge_max_velocity_mult = 1.35, charge_max_pen_mult = 1.5,
    weight_kg = 6.2
WHERE weapon_key = 'rail_lance_mk1';

UPDATE combat_weapon_definitions
SET compatible_ammo_keys = 'sonic_resonator', tactical_feed_ms = 1050, empty_feed_ms = 1450, weight_kg = 2.6
WHERE weapon_key = 'sonic_projector_mk1';

UPDATE combat_weapon_definitions
SET feed_type = 'BELT_FED_DIRECT', compatible_ammo_keys = 'exosuit_etc_slug,rail_slug_piercing',
    velocity_inheritance = 0.25, max_heat = 100.0, heat_per_shot = 12.0, cool_per_sec = 18.0, weight_kg = 0.0
WHERE weapon_key = 'exosuit_etc_rail_mk1';

INSERT INTO combat_weapon_definitions (
    weapon_key, display_name, default_ammo_key, fire_modes, rpm, burst_count, magazine_capacity,
    supports_chamber_plus_one, draw_time_ms, tactical_reload_ms, empty_reload_ms,
    base_spread_deg, ads_spread_multiplier, vertical_recoil_deg, horizontal_recoil_deg,
    falloff_near_m, falloff_far_m, falloff_min_ratio,
    feed_type, compatible_ammo_keys, velocity_inheritance, max_heat, heat_per_shot, cool_per_sec, weight_kg
) VALUES (
    'exosuit_rotary_mk1', 'Exosuit Rotary Link Muzzle', 'exosuit_rotary_cell', 'AUTO', 1200, 3, 200,
    FALSE, 250, 1000, 1000, 1.8, 0.55, 0.55, 0.40, 22.0, 60.0, 0.50,
    'BELT_FED_DIRECT', 'exosuit_rotary_cell,pulse_cell_std', 0.25, 100.0, 4.0, 22.0, 0.0
) ON CONFLICT (weapon_key) DO NOTHING;

UPDATE combat_attachment_definitions SET weight_kg = 0.3 WHERE attachment_key = 'optic_holo_2x';
UPDATE combat_attachment_definitions SET weight_kg = 0.5, armor_pen_multiplier = 1.15 WHERE attachment_key = 'emitter_focused_lens';
UPDATE combat_attachment_definitions SET weight_kg = 0.6, heat_multiplier = 0.90 WHERE attachment_key = 'stabilizer_gyro_dampener';
UPDATE combat_attachment_definitions SET weight_kg = 0.9 WHERE attachment_key = 'cell_pack_extended';
UPDATE combat_attachment_definitions SET weight_kg = -0.8 WHERE attachment_key = 'frame_carbon_light';
