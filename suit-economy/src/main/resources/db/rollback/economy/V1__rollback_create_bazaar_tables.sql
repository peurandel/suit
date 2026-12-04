-- Rollback plan for suit-economy V1 (drops all Bazaar tables and pricing parameters).
DROP TABLE IF EXISTS bazaar_settlements;
DROP TABLE IF EXISTS bazaar_trades;
DROP TABLE IF EXISTS bazaar_escrow_ledger;
DROP TABLE IF EXISTS bazaar_orders;
DROP TABLE IF EXISTS bazaar_items;

DELETE FROM parameter_audit_log
WHERE param_key IN ('bazaar.trade_tax_rate', 'bazaar.storage_fee_rate_per_hour');

DELETE FROM system_parameters
WHERE param_key IN ('bazaar.trade_tax_rate', 'bazaar.storage_fee_rate_per_hour');
