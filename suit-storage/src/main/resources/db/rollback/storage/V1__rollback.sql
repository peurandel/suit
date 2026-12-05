-- Explicit rollback plan for storage V1 (flyway_history_storage)
DROP TABLE IF EXISTS storage_sanction_audit;
DROP TABLE IF EXISTS storage_deliveries;
DROP TABLE IF EXISTS storage_deposit_idempotency;
DROP TABLE IF EXISTS storage_entries;
DROP TABLE IF EXISTS storage_containers;
