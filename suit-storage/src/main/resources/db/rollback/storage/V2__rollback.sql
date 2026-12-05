-- Rollback for Suit Storage V2 (AUD-05, INV-MOD-002):
-- Clear any provenance entry_id values whose source storage_entries row was already deleted,
-- then restore the original V1 ON DELETE SET NULL foreign key constraint.

UPDATE storage_deliveries d
SET entry_id = NULL
WHERE d.entry_id IS NOT NULL
  AND NOT EXISTS (
      SELECT 1 FROM storage_entries e WHERE e.entry_id = d.entry_id
  );

ALTER TABLE storage_deliveries
    DROP CONSTRAINT IF EXISTS storage_deliveries_entry_id_fkey;

ALTER TABLE storage_deliveries
    ADD CONSTRAINT storage_deliveries_entry_id_fkey
    FOREIGN KEY (entry_id) REFERENCES storage_entries(entry_id) ON DELETE SET NULL;
