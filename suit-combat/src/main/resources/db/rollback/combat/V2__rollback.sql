-- Rollback plan for combat V2 (ADR-023 SF Ballistics v2)
DELETE FROM combat_weapon_definitions WHERE weapon_key = 'exosuit_rotary_mk1';
DELETE FROM combat_ammo_definitions WHERE ammo_key IN ('pulse_cell_ap', 'pulse_cell_he', 'pulse_cell_inc', 'exosuit_rotary_cell');

UPDATE combat_ammo_definitions SET base_damage = 4.0 WHERE ammo_key = 'nano_dart_pod';
UPDATE combat_ammo_definitions SET max_entity_pierce = 2 WHERE ammo_key = 'siege_charge_orbital';

ALTER TABLE combat_attachment_definitions
    DROP COLUMN IF EXISTS heat_multiplier,
    DROP COLUMN IF EXISTS armor_pen_multiplier,
    DROP COLUMN IF EXISTS weight_kg;

ALTER TABLE combat_weapon_definitions
    DROP COLUMN IF EXISTS recoil_push_json,
    DROP COLUMN IF EXISTS inaccuracy_json,
    DROP COLUMN IF EXISTS weight_kg,
    DROP COLUMN IF EXISTS cool_in_inventory,
    DROP COLUMN IF EXISTS cool_per_sec,
    DROP COLUMN IF EXISTS heat_per_shot,
    DROP COLUMN IF EXISTS max_heat,
    DROP COLUMN IF EXISTS charge_max_pen_mult,
    DROP COLUMN IF EXISTS charge_max_velocity_mult,
    DROP COLUMN IF EXISTS charge_max_damage_mult,
    DROP COLUMN IF EXISTS charge_time_ms,
    DROP COLUMN IF EXISTS unscope_on_bolt,
    DROP COLUMN IF EXISTS bolt_time_ms,
    DROP COLUMN IF EXISTS burst_continuous_hold,
    DROP COLUMN IF EXISTS burst_interval_ms,
    DROP COLUMN IF EXISTS burst_rpm,
    DROP COLUMN IF EXISTS per_round_feed_ms,
    DROP COLUMN IF EXISTS empty_feed_ms,
    DROP COLUMN IF EXISTS tactical_feed_ms,
    DROP COLUMN IF EXISTS velocity_inheritance,
    DROP COLUMN IF EXISTS compatible_ammo_keys,
    DROP COLUMN IF EXISTS feed_type;

ALTER TABLE combat_ammo_definitions
    DROP COLUMN IF EXISTS dot_damage_per_sec,
    DROP COLUMN IF EXISTS dot_duration_ms,
    DROP COLUMN IF EXISTS dot_kind,
    DROP COLUMN IF EXISTS detonate_on_ricochet,
    DROP COLUMN IF EXISTS detonate_on_blunt,
    DROP COLUMN IF EXISTS explosion_damage,
    DROP COLUMN IF EXISTS explosion_radius,
    DROP COLUMN IF EXISTS blunt_damage_ratio,
    DROP COLUMN IF EXISTS max_ricochets,
    DROP COLUMN IF EXISTS water_drag,
    DROP COLUMN IF EXISTS pellet_count;
