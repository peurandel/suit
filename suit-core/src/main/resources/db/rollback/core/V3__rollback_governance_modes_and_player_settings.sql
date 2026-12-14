-- Rollback for suit-core V3 (ADR-028).

DROP TABLE IF EXISTS player_ui_settings;

DELETE FROM parameter_audit_log
WHERE param_key IN (
    'mothership.governance.master_mode',
    'mothership.governance.mode.bazaar',
    'mothership.governance.mode.auction',
    'mothership.governance.mode.showroom',
    'mothership.governance.mode.treasury_events',
    'mothership.governance.mode.safezone_armory',
    'mothership.governance.mode.civic_sanctions',
    'mothership.governance.mode.navigation_security',
    'mothership.governance.mode.council_appointments',
    'mothership.council.default_quorum',
    'mothership.starter_supply.enabled',
    'bazaar.cold_start_mm.enabled',
    'bazaar.order_ttl_days',
    'ops.anomaly.coin_spike_threshold',
    'ops.anomaly.price_deviation_min_total',
    'ops.anomaly.faucet_hourly_threshold',
    'combat.exosuit_require_belt_ammo',
    'combat.explosive_block_break',
    'core.vanilla_commands.disabled'
);

DELETE FROM system_parameters
WHERE param_key IN (
    'mothership.governance.master_mode',
    'mothership.governance.mode.bazaar',
    'mothership.governance.mode.auction',
    'mothership.governance.mode.showroom',
    'mothership.governance.mode.treasury_events',
    'mothership.governance.mode.safezone_armory',
    'mothership.governance.mode.civic_sanctions',
    'mothership.governance.mode.navigation_security',
    'mothership.governance.mode.council_appointments',
    'mothership.council.default_quorum',
    'mothership.starter_supply.enabled',
    'bazaar.cold_start_mm.enabled',
    'bazaar.order_ttl_days',
    'ops.anomaly.coin_spike_threshold',
    'ops.anomaly.price_deviation_min_total',
    'ops.anomaly.faucet_hourly_threshold',
    'combat.exosuit_require_belt_ammo',
    'combat.explosive_block_break',
    'core.vanilla_commands.disabled'
);
