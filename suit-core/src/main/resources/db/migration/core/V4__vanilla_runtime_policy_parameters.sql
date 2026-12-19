-- suit-core V4 (ADR-029): Toggleable vanilla runtime optimization & dimension/villager policy parameters.

INSERT INTO system_parameters (
    param_key, category, access_tier, value_type, param_value, min_value, max_value, description
)
VALUES
    ('core.vanilla.apply_recommended_gamerules', 'CORE', 'DEV_DEBUG', 'BOOLEAN', 'true', NULL, NULL, 'Apply safe conservative MC 26.3 GameRules on boot (never disables global mobs, random ticks, or weather)'),
    ('core.vanilla.block_villager_trading', 'CORE', 'DEV_DEBUG', 'BOOLEAN', 'true', NULL, NULL, 'Block vanilla Villager/WanderingTrader trading UI for non-admins (redirects to /bazaar and /ah; allows name tags and spawn eggs)'),
    ('core.vanilla.block_nether_dimension', 'CORE', 'DEV_DEBUG', 'BOOLEAN', 'true', NULL, NULL, 'Disable vanilla Nether portal ignition/entry (global ALLOW_ENTERING_NETHER_USING_PORTALS=false while enabled; admins bypass ignition/teleport bounce)'),
    ('core.vanilla.block_end_dimension', 'CORE', 'DEV_DEBUG', 'BOOLEAN', 'true', NULL, NULL, 'Disable vanilla End portal activation and dimension access for non-admins (resources supplied via Bazaar/Planets/Supply)')
ON CONFLICT (param_key) DO NOTHING;
