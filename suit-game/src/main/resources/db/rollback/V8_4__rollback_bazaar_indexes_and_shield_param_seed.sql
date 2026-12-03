-- Explicit rollback plan for V8_4__bazaar_indexes_and_shield_param_seed.sql (ADR-007).
DROP INDEX IF EXISTS idx_bazaar_settlements_owner_recent;
DROP INDEX IF EXISTS idx_bazaar_orders_active_summary;
DROP INDEX IF EXISTS idx_bazaar_orders_active_buy;
DROP INDEX IF EXISTS idx_bazaar_orders_active_sell;

DELETE FROM parameter_audit_log
WHERE param_key = 'zone.shield.coin_per_hp';

DELETE FROM system_parameters
WHERE param_key = 'zone.shield.coin_per_hp';
