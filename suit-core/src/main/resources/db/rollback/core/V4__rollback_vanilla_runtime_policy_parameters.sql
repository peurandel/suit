-- Rollback for suit-core V4__vanilla_runtime_policy_parameters.sql

DELETE FROM parameter_audit_log
WHERE param_key IN (
    'core.vanilla.apply_recommended_gamerules',
    'core.vanilla.block_villager_trading',
    'core.vanilla.block_nether_dimension',
    'core.vanilla.block_end_dimension'
);

DELETE FROM system_parameters
WHERE param_key IN (
    'core.vanilla.apply_recommended_gamerules',
    'core.vanilla.block_villager_trading',
    'core.vanilla.block_nether_dimension',
    'core.vanilla.block_end_dimension'
);
