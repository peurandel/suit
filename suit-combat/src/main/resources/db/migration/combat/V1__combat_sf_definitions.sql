-- Suit Combat V1 (flyway_history_combat — ADR-014, ADR-017, ADR-020 M3)
-- Strictly EULA-compliant SF energy/rail/plasma/sonic/nano weaponry, ammo cores, and attachment definitions.

CREATE TABLE IF NOT EXISTS combat_ammo_definitions (
    ammo_key VARCHAR(64) PRIMARY KEY,
    display_name VARCHAR(96) NOT NULL,
    shield_damage_kind VARCHAR(32) NOT NULL CHECK (
        shield_damage_kind IN ('BALLISTIC_LIGHT', 'BALLISTIC_HEAVY', 'SIEGE_EXPLOSION', 'SUIT_WEAPON', 'VANILLA_PROJECTILE')
    ),
    base_damage DOUBLE PRECISION NOT NULL CHECK (base_damage > 0.0),
    muzzle_velocity_bpt DOUBLE PRECISION NOT NULL CHECK (muzzle_velocity_bpt > 0.0),
    gravity_drop_bpt2 DOUBLE PRECISION NOT NULL DEFAULT 0.02 CHECK (gravity_drop_bpt2 >= 0.0),
    air_drag DOUBLE PRECISION NOT NULL DEFAULT 0.01 CHECK (air_drag >= 0.0 AND air_drag < 1.0),
    armor_ignore DOUBLE PRECISION NOT NULL DEFAULT 0.0 CHECK (armor_ignore >= 0.0 AND armor_ignore <= 1.0),
    headshot_armor_ignore DOUBLE PRECISION NOT NULL DEFAULT 0.0 CHECK (headshot_armor_ignore >= 0.0 AND headshot_armor_ignore <= 1.0),
    headshot_multiplier DOUBLE PRECISION NOT NULL DEFAULT 1.75 CHECK (headshot_multiplier >= 1.0),
    penetration_power DOUBLE PRECISION NOT NULL DEFAULT 0.5 CHECK (penetration_power >= 0.0),
    max_entity_pierce INT NOT NULL DEFAULT 0 CHECK (max_entity_pierce >= 0 AND max_entity_pierce <= 16),
    hitscan BOOLEAN NOT NULL DEFAULT FALSE,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE TABLE IF NOT EXISTS combat_weapon_definitions (
    weapon_key VARCHAR(64) PRIMARY KEY,
    display_name VARCHAR(96) NOT NULL,
    default_ammo_key VARCHAR(64) NOT NULL REFERENCES combat_ammo_definitions(ammo_key) ON DELETE RESTRICT,
    fire_modes VARCHAR(64) NOT NULL,
    rpm INT NOT NULL CHECK (rpm > 0 AND rpm <= 2400),
    burst_count INT NOT NULL DEFAULT 3 CHECK (burst_count >= 1 AND burst_count <= 10),
    magazine_capacity INT NOT NULL CHECK (magazine_capacity >= 1 AND magazine_capacity <= 500),
    supports_chamber_plus_one BOOLEAN NOT NULL DEFAULT TRUE,
    draw_time_ms INT NOT NULL DEFAULT 450 CHECK (draw_time_ms >= 0 AND draw_time_ms <= 5000),
    tactical_reload_ms INT NOT NULL DEFAULT 1600 CHECK (tactical_reload_ms >= 100 AND tactical_reload_ms <= 15000),
    empty_reload_ms INT NOT NULL DEFAULT 2200 CHECK (empty_reload_ms >= 100 AND empty_reload_ms <= 15000),
    base_spread_deg DOUBLE PRECISION NOT NULL DEFAULT 1.2 CHECK (base_spread_deg >= 0.0),
    ads_spread_multiplier DOUBLE PRECISION NOT NULL DEFAULT 0.35 CHECK (ads_spread_multiplier > 0.0 AND ads_spread_multiplier <= 1.0),
    vertical_recoil_deg DOUBLE PRECISION NOT NULL DEFAULT 1.0 CHECK (vertical_recoil_deg >= 0.0),
    horizontal_recoil_deg DOUBLE PRECISION NOT NULL DEFAULT 0.4 CHECK (horizontal_recoil_deg >= 0.0),
    falloff_near_m DOUBLE PRECISION NOT NULL DEFAULT 20.0 CHECK (falloff_near_m >= 0.0),
    falloff_far_m DOUBLE PRECISION NOT NULL DEFAULT 60.0 CHECK (falloff_far_m >= falloff_near_m),
    falloff_min_ratio DOUBLE PRECISION NOT NULL DEFAULT 0.5 CHECK (falloff_min_ratio > 0.0 AND falloff_min_ratio <= 1.0),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE TABLE IF NOT EXISTS combat_attachment_definitions (
    attachment_key VARCHAR(64) PRIMARY KEY,
    slot VARCHAR(24) NOT NULL CHECK (slot IN ('OPTIC', 'EMITTER', 'STABILIZER', 'CELL_PACK', 'FRAME')),
    display_name VARCHAR(96) NOT NULL,
    spread_multiplier DOUBLE PRECISION NOT NULL DEFAULT 1.0 CHECK (spread_multiplier > 0.0),
    recoil_multiplier DOUBLE PRECISION NOT NULL DEFAULT 1.0 CHECK (recoil_multiplier > 0.0),
    velocity_multiplier DOUBLE PRECISION NOT NULL DEFAULT 1.0 CHECK (velocity_multiplier > 0.0),
    damage_multiplier DOUBLE PRECISION NOT NULL DEFAULT 1.0 CHECK (damage_multiplier > 0.0),
    magazine_bonus INT NOT NULL DEFAULT 0,
    draw_time_delta_ms INT NOT NULL DEFAULT 0,
    reload_time_multiplier DOUBLE PRECISION NOT NULL DEFAULT 1.0 CHECK (reload_time_multiplier > 0.0),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

-- Seed EULA-compliant SF ammo cores (`ADR-020`)
INSERT INTO combat_ammo_definitions (
    ammo_key, display_name, shield_damage_kind, base_damage, muzzle_velocity_bpt, gravity_drop_bpt2, air_drag,
    armor_ignore, headshot_armor_ignore, headshot_multiplier, penetration_power, max_entity_pierce, hitscan
) VALUES
    ('pulse_cell_std', 'Pulse Cell (Standard)', 'BALLISTIC_LIGHT', 6.5, 4.2, 0.015, 0.008, 0.25, 0.40, 1.75, 0.45, 0, FALSE),
    ('nano_dart_pod', 'Nano-Dart Pod', 'BALLISTIC_LIGHT', 4.0, 3.6, 0.025, 0.015, 0.15, 0.30, 1.50, 0.25, 0, FALSE),
    ('plasma_core_heavy', 'Plasma Core (Heavy)', 'BALLISTIC_HEAVY', 11.0, 3.8, 0.018, 0.010, 0.45, 0.60, 1.85, 0.70, 1, FALSE),
    ('rail_slug_piercing', 'Rail Slug (Piercing)', 'BALLISTIC_HEAVY', 16.0, 9.5, 0.004, 0.002, 0.70, 0.85, 2.20, 1.35, 3, FALSE),
    ('sonic_resonator', 'Sonic Resonator Wave', 'BALLISTIC_LIGHT', 7.5, 999.0, 0.0, 0.0, 0.55, 0.65, 1.50, 0.40, 1, TRUE),
    ('siege_charge_orbital', 'Siege Plasma Charge', 'SIEGE_EXPLOSION', 24.0, 2.8, 0.035, 0.012, 0.65, 0.75, 1.50, 1.50, 2, FALSE),
    ('exosuit_etc_slug', 'Exosuit ETC Rail Slug', 'SUIT_WEAPON', 14.0, 8.5, 0.006, 0.003, 0.60, 0.75, 2.00, 1.10, 2, FALSE)
ON CONFLICT (ammo_key) DO NOTHING;

-- Seed EULA-compliant SF weapon platforms (`ADR-020`)
INSERT INTO combat_weapon_definitions (
    weapon_key, display_name, default_ammo_key, fire_modes, rpm, burst_count, magazine_capacity,
    supports_chamber_plus_one, draw_time_ms, tactical_reload_ms, empty_reload_ms,
    base_spread_deg, ads_spread_multiplier, vertical_recoil_deg, horizontal_recoil_deg,
    falloff_near_m, falloff_far_m, falloff_min_ratio
) VALUES
    ('pulse_carbine_mk1', 'Pulse Carbine Mk.I', 'pulse_cell_std', 'SEMI,BURST,AUTO', 650, 3, 30, TRUE, 400, 1500, 2100, 1.2, 0.35, 1.1, 0.45, 20.0, 55.0, 0.55),
    ('nano_scatter_mk1', 'Nano-Dart Scatter Emitter', 'nano_dart_pod', 'SEMI', 180, 1, 8, FALSE, 450, 1700, 2300, 3.8, 0.65, 2.4, 0.90, 8.0, 25.0, 0.35),
    ('plasma_repeater_mk1', 'Plasma Repeater Mk.I', 'plasma_core_heavy', 'SEMI,AUTO', 480, 3, 24, TRUE, 500, 1800, 2450, 1.5, 0.40, 1.4, 0.60, 24.0, 65.0, 0.60),
    ('rail_lance_mk1', 'Precision Rail Lance Mk.I', 'rail_slug_piercing', 'SEMI', 90, 1, 6, TRUE, 650, 2000, 2800, 0.5, 0.15, 2.8, 0.30, 50.0, 140.0, 0.75),
    ('sonic_projector_mk1', 'Sonic Resonator Projector', 'sonic_resonator', 'SEMI,BURST', 420, 3, 20, FALSE, 350, 1400, 1900, 0.8, 0.30, 0.7, 0.25, 15.0, 40.0, 0.45),
    ('exosuit_etc_rail_mk1', 'Exosuit ETC Rail Muzzle', 'exosuit_etc_slug', 'SEMI,AUTO', 300, 3, 40, FALSE, 300, 1600, 2200, 0.9, 0.35, 1.0, 0.35, 35.0, 95.0, 0.65)
ON CONFLICT (weapon_key) DO NOTHING;

-- Seed 5-slot SF attachment modules (`ADR-020`)
INSERT INTO combat_attachment_definitions (
    attachment_key, slot, display_name, spread_multiplier, recoil_multiplier, velocity_multiplier,
    damage_multiplier, magazine_bonus, draw_time_delta_ms, reload_time_multiplier
) VALUES
    ('optic_holo_2x', 'OPTIC', 'Holo Telemetry Optic 2x', 0.85, 0.95, 1.0, 1.0, 0, 30, 1.0),
    ('emitter_focused_lens', 'EMITTER', 'Focused Magnetic Emitter', 0.80, 1.05, 1.15, 1.05, 0, 40, 1.0),
    ('stabilizer_gyro_dampener', 'STABILIZER', 'Gyro Recoil Stabilizer', 0.92, 0.75, 1.0, 1.0, 0, 25, 1.0),
    ('cell_pack_extended', 'CELL_PACK', 'High-Capacity Energy Cell Pack', 1.05, 1.0, 1.0, 1.0, 12, 60, 1.12),
    ('frame_carbon_light', 'FRAME', 'Ultralight Alloy Frame', 1.0, 1.08, 1.0, 1.0, 0, -100, 0.90)
ON CONFLICT (attachment_key) DO NOTHING;
