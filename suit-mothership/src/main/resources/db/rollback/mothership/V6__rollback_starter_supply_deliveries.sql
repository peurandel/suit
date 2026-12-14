-- Rollback for suit-mothership V6 (ADR-028).

DROP INDEX IF EXISTS idx_mothership_starter_deliveries_stale;
DROP TABLE IF EXISTS mothership_starter_deliveries;
