-- Suit Storage V2 (AUD-05, INV-STR-001, INV-CNC-003, INV-MOD-002):
-- Drop FK storage_deliveries.entry_id -> storage_entries(entry_id) ON DELETE SET NULL so
-- storage_deliveries.entry_id serves as an immutable audit provenance UUID.
-- Eliminates deterministic 2-TX PostgreSQL 40P01 deadlock between partial finishDelivery()
-- and full reserveWithdrawal()/confiscateEntry(), and eliminates O(N) unindexed ON DELETE SET NULL scans.

ALTER TABLE storage_deliveries
    DROP CONSTRAINT IF EXISTS storage_deliveries_entry_id_fkey;
