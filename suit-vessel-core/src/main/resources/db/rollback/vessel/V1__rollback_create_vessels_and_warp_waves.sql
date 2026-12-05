-- Rollback for suit-vessel-core V1.
DROP INDEX IF EXISTS idx_vessel_warp_waves_active;
DROP TABLE IF EXISTS vessel_warp_waves;
DROP INDEX IF EXISTS uq_vessels_zone_active;
DROP INDEX IF EXISTS idx_vessels_owner;
DROP TABLE IF EXISTS vessels;
