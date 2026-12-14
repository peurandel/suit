-- Rollback for suit-exosuit V6 (ADR-028).

DELETE FROM parameter_audit_log
WHERE param_key IN (
    'suit.starter_core.part_id',
    'suit.starter_core.required_research_node',
    'suit.starter_core.default_grants'
);

DELETE FROM system_parameters
WHERE param_key IN (
    'suit.starter_core.part_id',
    'suit.starter_core.required_research_node',
    'suit.starter_core.default_grants'
);

DROP INDEX IF EXISTS idx_suit_starter_core_grant_audit_user_created;
DROP TABLE IF EXISTS suit_starter_core_grant_audit;
DROP TABLE IF EXISTS suit_starter_core_grants;

DELETE FROM armory_deliveries
WHERE package_type = 'STARTER_CORE_GRANT';

ALTER TABLE armory_deliveries
    DROP CONSTRAINT IF EXISTS chk_armory_deliveries_package_type_valid;

ALTER TABLE armory_deliveries
    ADD CONSTRAINT chk_armory_deliveries_package_type_valid
    CHECK (package_type IN ('CORE_PURCHASE', 'TUNED_OUTPUT', 'DETACHED_SALVAGE', 'ROLLBACK_ESCROW'));
