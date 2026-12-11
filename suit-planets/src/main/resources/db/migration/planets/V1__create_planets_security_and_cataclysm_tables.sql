-- suit-planets V1 (ADR-024): Planetary registry, Council-governed security ratings,
-- personal security standing & 4 recovery tracks, organizational guild collective liability,
-- and non-scheduled operator-declared Cataclysm sabotage state machine (`INV-SEC-001 ~ 004`).

CREATE TABLE IF NOT EXISTS planet_registry (
    planet_key VARCHAR(64) PRIMARY KEY,
    dimension_id VARCHAR(128) NOT NULL UNIQUE,
    display_name VARCHAR(128) NOT NULL,
    resource_tier VARCHAR(24) NOT NULL,
    base_security_milli INTEGER NOT NULL DEFAULT 0,
    min_security_milli INTEGER NOT NULL DEFAULT -1000,
    max_security_milli INTEGER NOT NULL DEFAULT 900,
    orbital_altitude_y DOUBLE PRECISION NOT NULL DEFAULT 320.0,
    orbital_dimension_id VARCHAR(128) NULL,
    warp_x DOUBLE PRECISION NOT NULL DEFAULT 0.0,
    warp_y DOUBLE PRECISION NOT NULL DEFAULT 192.0,
    warp_z DOUBLE PRECISION NOT NULL DEFAULT 0.0,
    enabled BOOLEAN NOT NULL DEFAULT TRUE,
    updated_by_proposal_id UUID NULL REFERENCES mothership_council_proposals(proposal_id) ON DELETE SET NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT chk_planet_resource_tier CHECK (resource_tier IN ('LOW_TIER', 'MID_TIER', 'HIGH_TIER_CATALYST', 'HUB')),
    CONSTRAINT chk_planet_base_sec_range CHECK (base_security_milli BETWEEN -1000 AND 1000),
    CONSTRAINT chk_planet_min_sec_range CHECK (min_security_milli BETWEEN -1000 AND 1000),
    CONSTRAINT chk_planet_max_sec_range CHECK (max_security_milli BETWEEN -1000 AND 1000),
    CONSTRAINT chk_planet_sec_bounds CHECK (min_security_milli <= base_security_milli AND base_security_milli <= max_security_milli)
);

CREATE TABLE IF NOT EXISTS security_statute_indemnity_tiers (
    tier_key VARCHAR(64) PRIMARY KEY,
    min_standing_milli INTEGER NOT NULL,
    max_standing_milli INTEGER NOT NULL,
    track VARCHAR(24) NOT NULL,
    indemnity_coins BIGINT NOT NULL,
    material_quota_json JSONB NOT NULL DEFAULT '{}'::jsonb,
    probation_hours INTEGER NOT NULL DEFAULT 24,
    updated_by_proposal_id UUID NULL REFERENCES mothership_council_proposals(proposal_id) ON DELETE SET NULL,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT chk_statute_track CHECK (track IN ('STANDARD_STATUTORY', 'STATUTORY_FALLBACK')),
    CONSTRAINT chk_statute_standing_bounds CHECK (min_standing_milli >= -20000 AND max_standing_milli <= -10001 AND min_standing_milli <= max_standing_milli),
    CONSTRAINT chk_statute_coins_nonneg CHECK (indemnity_coins >= 0),
    CONSTRAINT chk_statute_probation_nonneg CHECK (probation_hours >= 0)
);

INSERT INTO security_statute_indemnity_tiers (
    tier_key, min_standing_milli, max_standing_milli, track, indemnity_coins, material_quota_json, probation_hours
) VALUES
    ('standard_10_1_to_15_0', -15000, -10001, 'STANDARD_STATUTORY', 500000, '{"repair_kits": 32}'::jsonb, 24),
    ('fallback_15_1_to_20_0', -20000, -15001, 'STATUTORY_FALLBACK', 5000000, '{"repair_kits": 256}'::jsonb, 168)
ON CONFLICT (tier_key) DO NOTHING;

CREATE TABLE IF NOT EXISTS player_security_standings (
    user_uuid UUID PRIMARY KEY REFERENCES users(uuid) ON DELETE CASCADE,
    standing_milli INTEGER NOT NULL DEFAULT 0,
    safety_pin_enabled BOOLEAN NOT NULL DEFAULT TRUE,
    criminal_flag_until TIMESTAMPTZ NULL,
    outlaw_since TIMESTAMPTZ NULL,
    fine_count_today INTEGER NOT NULL DEFAULT 0,
    fine_window_started_at TIMESTAMPTZ NULL,
    last_fine_at TIMESTAMPTZ NULL,
    total_fine_recoveries INTEGER NOT NULL DEFAULT 0,
    enlistment_permanently_banned BOOLEAN NOT NULL DEFAULT FALSE,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT chk_player_standing_range CHECK (standing_milli BETWEEN -20000 AND 5000),
    CONSTRAINT chk_player_fine_counts_nonneg CHECK (fine_count_today >= 0 AND total_fine_recoveries >= 0)
);

CREATE TABLE IF NOT EXISTS security_standing_ledger (
    id BIGSERIAL PRIMARY KEY,
    user_uuid UUID NOT NULL REFERENCES users(uuid) ON DELETE CASCADE,
    event_kind VARCHAR(32) NOT NULL,
    delta_milli INTEGER NOT NULL,
    standing_before_milli INTEGER NOT NULL,
    standing_after_milli INTEGER NOT NULL,
    coins_paid BIGINT NOT NULL DEFAULT 0,
    reference_id UUID NULL,
    idempotency_key UUID NULL,
    reason VARCHAR(255) NOT NULL DEFAULT '',
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT chk_standing_ledger_coins_nonneg CHECK (coins_paid >= 0),
    CONSTRAINT chk_standing_ledger_bounds CHECK (standing_before_milli BETWEEN -20000 AND 5000 AND standing_after_milli BETWEEN -20000 AND 5000)
);

CREATE UNIQUE INDEX IF NOT EXISTS uq_security_standing_ledger_idempotency
    ON security_standing_ledger (user_uuid, idempotency_key)
    WHERE idempotency_key IS NOT NULL;

CREATE INDEX IF NOT EXISTS idx_security_standing_ledger_user_created
    ON security_standing_ledger (user_uuid, created_at DESC);

CREATE TABLE IF NOT EXISTS security_outlaw_kill_cooldowns (
    killer_uuid UUID NOT NULL REFERENCES users(uuid) ON DELETE CASCADE,
    victim_uuid UUID NOT NULL REFERENCES users(uuid) ON DELETE CASCADE,
    last_credited_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    PRIMARY KEY (killer_uuid, victim_uuid),
    CONSTRAINT chk_outlaw_kill_not_self CHECK (killer_uuid <> victim_uuid)
);

CREATE TABLE IF NOT EXISTS security_enlistments (
    enlistment_id UUID PRIMARY KEY,
    user_uuid UUID NOT NULL REFERENCES users(uuid) ON DELETE CASCADE,
    status VARCHAR(32) NOT NULL DEFAULT 'ACTIVE',
    starting_standing_milli INTEGER NOT NULL,
    min_service_ends_at TIMESTAMPTZ NOT NULL,
    quota_required INTEGER NOT NULL,
    quota_completed INTEGER NOT NULL DEFAULT 0,
    temp_pass_min_security_milli INTEGER NOT NULL DEFAULT 500,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    completed_at TIMESTAMPTZ NULL,
    discharged_reason VARCHAR(255) NOT NULL DEFAULT '',
    CONSTRAINT chk_enlistments_status CHECK (status IN ('ACTIVE', 'COMPLETED', 'DISHONORABLY_DISCHARGED')),
    CONSTRAINT chk_enlistments_starting_range CHECK (starting_standing_milli BETWEEN -5000 AND -1),
    CONSTRAINT chk_enlistments_quota CHECK (quota_required >= 1 AND quota_completed >= 0)
);

CREATE UNIQUE INDEX IF NOT EXISTS uq_security_enlistments_one_active
    ON security_enlistments (user_uuid)
    WHERE status = 'ACTIVE';

CREATE TABLE IF NOT EXISTS security_amnesty_deals (
    deal_id UUID PRIMARY KEY,
    user_uuid UUID NOT NULL REFERENCES users(uuid) ON DELETE CASCADE,
    deal_track VARCHAR(24) NOT NULL,
    proposal_id UUID NULL REFERENCES mothership_council_proposals(proposal_id) ON DELETE SET NULL,
    status VARCHAR(24) NOT NULL DEFAULT 'PENDING_PAYMENT',
    indemnity_coins BIGINT NOT NULL DEFAULT 0,
    paid_coins BIGINT NOT NULL DEFAULT 0,
    material_quota_json JSONB NOT NULL DEFAULT '{}'::jsonb,
    material_delivered_json JSONB NOT NULL DEFAULT '{}'::jsonb,
    probation_hours INTEGER NOT NULL DEFAULT 24,
    probation_ends_at TIMESTAMPTZ NULL,
    target_standing_milli INTEGER NOT NULL DEFAULT -10000,
    idempotency_key UUID NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    completed_at TIMESTAMPTZ NULL,
    CONSTRAINT chk_amnesty_track CHECK (deal_track IN ('STANDARD_STATUTORY', 'COUNCIL_PLENARY', 'STATUTORY_FALLBACK')),
    CONSTRAINT chk_amnesty_status CHECK (status IN ('PENDING_PAYMENT', 'PROBATION', 'COMPLETED', 'REVOKED', 'EXPIRED')),
    CONSTRAINT chk_amnesty_coins CHECK (indemnity_coins >= 0 AND paid_coins >= 0 AND paid_coins <= indemnity_coins),
    CONSTRAINT chk_amnesty_target_standing CHECK (target_standing_milli BETWEEN -20000 AND -10000)
);

CREATE UNIQUE INDEX IF NOT EXISTS uq_security_amnesty_idempotency
    ON security_amnesty_deals (user_uuid, idempotency_key)
    WHERE idempotency_key IS NOT NULL;

CREATE TABLE IF NOT EXISTS security_guild_attack_incidents (
    incident_id UUID PRIMARY KEY,
    guild_id UUID NOT NULL,
    attacker_uuid UUID NOT NULL REFERENCES users(uuid) ON DELETE CASCADE,
    target_kind VARCHAR(32) NOT NULL,
    target_ref_id UUID NULL,
    attacker_is_officer BOOLEAN NOT NULL DEFAULT FALSE,
    destroyed_core_facility BOOLEAN NOT NULL DEFAULT FALSE,
    collective_triggered BOOLEAN NOT NULL DEFAULT FALSE,
    occurred_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_guild_attack_incidents_guild_time
    ON security_guild_attack_incidents (guild_id, occurred_at DESC);

CREATE TABLE IF NOT EXISTS cataclysm_campaigns (
    campaign_id UUID PRIMARY KEY,
    season_key VARCHAR(64) NOT NULL,
    status VARCHAR(24) NOT NULL DEFAULT 'PEACETIME',
    unlock_criteria_json JSONB NOT NULL DEFAULT '{}'::jsonb,
    selected_route_key VARCHAR(64) NULL,
    rebel_escrow_coins BIGINT NOT NULL DEFAULT 0,
    required_rebel_escrow_coins BIGINT NOT NULL DEFAULT 0,
    anti_mothership_gear_ready BOOLEAN NOT NULL DEFAULT FALSE,
    eligible_at TIMESTAMPTZ NULL,
    declared_by UUID NULL REFERENCES users(uuid) ON DELETE SET NULL,
    declared_at TIMESTAMPTZ NULL,
    activated_at TIMESTAMPTZ NULL,
    concluded_at TIMESTAMPTZ NULL,
    outcome VARCHAR(32) NOT NULL DEFAULT '',
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT chk_cataclysm_status CHECK (status IN ('PEACETIME', 'ELIGIBLE', 'CATACLYSM_PREP', 'CATACLYSM_ACTIVE', 'CONCLUDED', 'ABORTED')),
    CONSTRAINT chk_cataclysm_escrow_nonneg CHECK (rebel_escrow_coins >= 0 AND required_rebel_escrow_coins >= 0)
);

CREATE UNIQUE INDEX IF NOT EXISTS uq_cataclysm_one_open_campaign
    ON cataclysm_campaigns ((1))
    WHERE status NOT IN ('CONCLUDED', 'ABORTED');

CREATE TABLE IF NOT EXISTS cataclysm_sabotage_nodes (
    node_id UUID PRIMARY KEY,
    campaign_id UUID NOT NULL REFERENCES cataclysm_campaigns(campaign_id) ON DELETE CASCADE,
    route_key VARCHAR(64) NOT NULL,
    zone_id UUID NULL,
    node_kind VARCHAR(32) NOT NULL,
    display_name VARCHAR(128) NOT NULL,
    max_hp BIGINT NOT NULL,
    current_hp BIGINT NOT NULL,
    status VARCHAR(32) NOT NULL DEFAULT 'INVULNERABLE_PEACETIME',
    suppression_effect_bps INTEGER NOT NULL DEFAULT 1000,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT chk_sabotage_node_hp CHECK (max_hp > 0 AND current_hp >= 0 AND current_hp <= max_hp),
    CONSTRAINT chk_sabotage_node_status CHECK (status IN ('INVULNERABLE_PEACETIME', 'VULNERABLE', 'DESTROYED', 'REPAIRED')),
    CONSTRAINT chk_sabotage_node_bps CHECK (suppression_effect_bps BETWEEN 0 AND 10000)
);

CREATE INDEX IF NOT EXISTS idx_cataclysm_sabotage_nodes_campaign
    ON cataclysm_sabotage_nodes (campaign_id, route_key);

-- Seed data-driven Security Law parameters (`access_tier = 'DEV_DEBUG'` so council_member cannot bypass
-- Council vote + Ops manual review via `/ops config set`, `INV-MSH-002`).
INSERT INTO system_parameters (
    param_key, category, access_tier, value_type, param_value, min_value, max_value, description
) VALUES
    ('planets.orbital_security_enabled', 'SECURITY_LAW', 'DEV_DEBUG', 'BOOLEAN', 'false', NULL, NULL, 'Master activation gate for ADR-024 orbital security (false during CBT/Season 1)'),
    ('planets.law.high_sec_min_milli', 'SECURITY_LAW', 'DEV_DEBUG', 'INT', '500', '100', '900', 'Minimum planetary security rating (milli) for High-Sec immediate retaliation'),
    ('planets.law.low_sec_min_milli', 'SECURITY_LAW', 'DEV_DEBUG', 'INT', '0', '-500', '400', 'Minimum planetary security rating (milli) for Low-Sec outlaw flagging'),
    ('planets.law.low_sec_war_exempt', 'SECURITY_LAW', 'DEV_DEBUG', 'BOOLEAN', 'true', NULL, NULL, 'Whether formal guild WAR/DUEL and GUILD_OUTPOST sieges are legal exceptions in Low-Sec'),
    ('planets.law.high_sec_delay_1_0_ms', 'SECURITY_LAW', 'DEV_DEBUG', 'LONG', '1000', '0', '10000', 'High-Sec retaliation response delay at 1.0 rating in ms'),
    ('planets.law.high_sec_delay_0_5_ms', 'SECURITY_LAW', 'DEV_DEBUG', 'LONG', '18000', '3000', '60000', 'High-Sec retaliation response delay at 0.5 rating in ms'),
    ('planets.law.ordinary_pvp_penalty_milli', 'SECURITY_LAW', 'DEV_DEBUG', 'INT', '-500', '-5000', '-50', 'Personal security standing penalty (milli) per illegal PvP crime'),
    ('planets.law.ordinary_pvp_floor_milli', 'SECURITY_LAW', 'DEV_DEBUG', 'INT', '-10000', '-10000', '-5000', 'Lowest personal standing reachable by ordinary PvP crimes (-10.0)'),
    ('planets.law.mothership_attack_penalty_milli', 'SECURITY_LAW', 'DEV_DEBUG', 'INT', '-3000', '-10000', '-500', 'Standing penalty (milli) for direct Mothership facility/hull attacks (pushes below -10.0)'),
    ('planets.law.ban_standing_step_milli', 'SECURITY_LAW', 'DEV_DEBUG', 'INT', '500', '100', '2000', 'Standing drop step (milli, default 0.5) that expands forbidden security tier'),
    ('planets.law.ban_security_step_milli', 'SECURITY_LAW', 'DEV_DEBUG', 'INT', '100', '50', '500', 'Forbidden security tier expansion per step (milli, default 0.1)'),
    ('planets.law.fine_base_coins_per_100milli', 'SECURITY_LAW', 'DEV_DEBUG', 'LONG', '5000', '100', '10000000', 'Base coin cost per 0.1 standing recovered via fine'),
    ('planets.law.fine_escalation_factor', 'SECURITY_LAW', 'DEV_DEBUG', 'DOUBLE', '1.5', '1.0', '5.0', 'Exponential fine escalation multiplier per prior fine recovery'),
    ('planets.law.fine_daily_cap_milli', 'SECURITY_LAW', 'DEV_DEBUG', 'INT', '2000', '100', '10000', 'Maximum standing (milli) recoverable via fine per 24h window'),
    ('planets.law.fine_cooldown_seconds', 'SECURITY_LAW', 'DEV_DEBUG', 'LONG', '300', '0', '86400', 'Cooldown in seconds between fine recovery payments'),
    ('planets.law.fine_sink_mode', 'SECURITY_LAW', 'DEV_DEBUG', 'STRING', 'TREASURY', NULL, NULL, 'Destination for fine recovery coins: TREASURY or BURN'),
    ('planets.law.outlaw_kill_recovery_milli', 'SECURITY_LAW', 'DEV_DEBUG', 'INT', '250', '50', '2000', 'Standing recovery (milli) for killing a valid flagged outlaw'),
    ('planets.law.outlaw_kill_repeat_cooldown_sec', 'SECURITY_LAW', 'DEV_DEBUG', 'LONG', '3600', '60', '604800', 'Anti-farming cooldown in seconds for crediting the same outlaw victim'),
    ('planets.law.outlaw_kill_min_gear_value', 'SECURITY_LAW', 'DEV_DEBUG', 'LONG', '10000', '0', '100000000', 'Minimum estimated victim gear value for outlaw kill standing credit'),
    ('planets.law.enlistment_min_standing_milli', 'SECURITY_LAW', 'DEV_DEBUG', 'INT', '-3000', '-5000', '-500', 'Lowest standing eligible for Mothership Trooper enlistment (default -3.0)'),
    ('planets.law.enlistment_min_hours', 'SECURITY_LAW', 'DEV_DEBUG', 'INT', '24', '1', '720', 'Minimum mandatory service duration in hours for Mothership Trooper enlistment'),
    ('planets.law.enlistment_default_quota', 'SECURITY_LAW', 'DEV_DEBUG', 'INT', '10', '1', '500', 'Default completed mission quota required for honorable discharge'),
    ('planets.law.enlistment_desertion_standing_milli', 'SECURITY_LAW', 'DEV_DEBUG', 'INT', '-5500', '-10000', '-5000', 'Standing ceiling applied on dishonorable discharge / desertion (<= -5.0)'),
    ('planets.law.guild_collective_min_attackers', 'SECURITY_LAW', 'DEV_DEBUG', 'INT', '3', '2', '50', 'Distinct guild members attacking Mothership within window to trigger collective liability'),
    ('planets.law.guild_collective_window_minutes', 'SECURITY_LAW', 'DEV_DEBUG', 'INT', '30', '1', '1440', 'Sliding window in minutes for multi-member guild collective liability'),
    ('planets.law.guild_leave_lookback_hours', 'SECURITY_LAW', 'DEV_DEBUG', 'INT', '24', '1', '168', 'Hours of guild_membership_history included in organizational collective liability'),
    ('planets.law.trade_sanction_standing_milli', 'SECURITY_LAW', 'DEV_DEBUG', 'INT', '-5500', '-10000', '-500', 'Standing threshold at or below which Mothership Bazaar/Cargo trade sanctions apply'),
    ('planets.law.loot_theft_window_seconds', 'SECURITY_LAW', 'DEV_DEBUG', 'INT', '120', '10', '600', 'Seconds after a High-Sec illegal kill during which looting victim drops flags thief as accomplice'),
    ('planets.law.max_concurrent_interceptions', 'SECURITY_LAW', 'DEV_DEBUG', 'INT', '16', '1', '64', 'Maximum concurrent High-Sec orbital interception sessions to protect 20 TPS (INV-SEC-004)')
ON CONFLICT (param_key) DO NOTHING;
