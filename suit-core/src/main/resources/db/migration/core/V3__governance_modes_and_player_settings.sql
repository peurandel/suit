-- suit-core V3 (ADR-028): Mothership per-service governance modes, persisted player UI settings, and previously unseeded dynamic parameters.

CREATE TABLE IF NOT EXISTS player_ui_settings (
    player_uuid UUID PRIMARY KEY REFERENCES users(uuid) ON DELETE CASCADE,
    recoil_kick BOOLEAN NOT NULL DEFAULT TRUE,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

INSERT INTO system_parameters (
    param_key, category, access_tier, value_type, param_value, min_value, max_value, description
)
VALUES
    ('mothership.governance.master_mode', 'GOVERNANCE', 'DEV_DEBUG', 'STRING', 'PER_SERVICE', NULL, NULL, 'Master governance override: PER_SERVICE or OPERATOR (emergency lock)'),
    ('mothership.governance.mode.bazaar', 'GOVERNANCE', 'DEV_DEBUG', 'STRING', 'OPERATOR', NULL, NULL, 'Governance mode for Mothership Bazaar policies (OPERATOR, SUPERVISED, COUNCIL)'),
    ('mothership.governance.mode.auction', 'GOVERNANCE', 'DEV_DEBUG', 'STRING', 'OPERATOR', NULL, NULL, 'Governance mode for Mothership Auction policies (OPERATOR, SUPERVISED, COUNCIL)'),
    ('mothership.governance.mode.showroom', 'GOVERNANCE', 'DEV_DEBUG', 'STRING', 'OPERATOR', NULL, NULL, 'Governance mode for Mothership Showroom policies and curation (OPERATOR, SUPERVISED, COUNCIL)'),
    ('mothership.governance.mode.treasury_events', 'GOVERNANCE', 'DEV_DEBUG', 'STRING', 'OPERATOR', NULL, NULL, 'Governance mode for Mothership treasury events (OPERATOR, SUPERVISED, COUNCIL)'),
    ('mothership.governance.mode.safezone_armory', 'GOVERNANCE', 'DEV_DEBUG', 'STRING', 'OPERATOR', NULL, NULL, 'Governance mode for Mothership safezone, armory, and shield pricing (OPERATOR, SUPERVISED, COUNCIL)'),
    ('mothership.governance.mode.civic_sanctions', 'GOVERNANCE', 'DEV_DEBUG', 'STRING', 'OPERATOR', NULL, NULL, 'Governance mode for Mothership civic sanctions and judiciary (OPERATOR, SUPERVISED, COUNCIL)'),
    ('mothership.governance.mode.navigation_security', 'GOVERNANCE', 'DEV_DEBUG', 'STRING', 'OPERATOR', NULL, NULL, 'Governance mode for Mothership movement, planet security, amnesty, and security laws (OPERATOR, SUPERVISED, COUNCIL)'),
    ('mothership.governance.mode.council_appointments', 'GOVERNANCE', 'DEV_DEBUG', 'STRING', 'OPERATOR', NULL, NULL, 'Governance mode for Council role appointments (OPERATOR, SUPERVISED, COUNCIL)'),
    ('mothership.council.default_quorum', 'COUNCIL', 'DEV_DEBUG', 'INT', '3', '1', '100', 'Default quorum required for Council proposals when created by Council members'),
    ('mothership.starter_supply.enabled', 'WORLD', 'DEV_DEBUG', 'BOOLEAN', 'true', NULL, NULL, 'Whether Day-1 Mothership starter equipment supply shop (/hub supply) is enabled'),
    ('bazaar.cold_start_mm.enabled', 'BAZAAR', 'DEV_DEBUG', 'BOOLEAN', 'true', NULL, NULL, 'Whether ColdStartMarketMaker scheduled cycle is active'),
    ('bazaar.order_ttl_days', 'BAZAAR', 'COUNCIL', 'INT', '14', '1', '90', 'Default TTL in days for newly created Bazaar limit orders'),
    ('ops.anomaly.coin_spike_threshold', 'MONITOR', 'DEV_DEBUG', 'LONG', '500000', '1000', '100000000000', 'Economy anomaly alert threshold for single-player coin inflow spikes'),
    ('ops.anomaly.price_deviation_min_total', 'MONITOR', 'DEV_DEBUG', 'LONG', '50000', '100', '100000000000', 'Economy anomaly minimum trade total for price deviation alerts'),
    ('ops.anomaly.faucet_hourly_threshold', 'MONITOR', 'DEV_DEBUG', 'LONG', '500000', '1000', '100000000000', 'Economy anomaly hourly system faucet alert threshold'),
    ('combat.exosuit_require_belt_ammo', 'COMBAT', 'DEV_DEBUG', 'BOOLEAN', 'false', NULL, NULL, 'Whether Exosuit rail/rotary muzzles consume belt ammo items'),
    ('combat.explosive_block_break', 'COMBAT', 'DEV_DEBUG', 'BOOLEAN', 'false', NULL, NULL, 'Whether SF explosive projectiles can break terrain blocks outside protected zones'),
    ('core.vanilla_commands.disabled', 'CORE', 'DEV_DEBUG', 'STRING', 'advancement,bossbar,chase,compute,data,datapack,debug,dialog,execute,function,jfr,loot,me,perf,random,recipe,return,schedule,scoreboard,stopwatch,swing,tag,team,teammsg,tick,trigger,waypoint', NULL, NULL, 'Comma-separated vanilla commands unloaded from Brigadier memory on boot (none = keep all loaded)')
ON CONFLICT (param_key) DO NOTHING;
